<script setup>
/**
 * 模块 1：4 层审讯分析 & 笔录原文高亮视图
 *
 * 模块职责：
 * - 左侧常驻实时可编辑审讯笔录工作台（无需在“只读/编辑”间来回切换）：民警可直接改字、增删问答行，同时通过镜像底层叠加实时渲染错字/法条/矛盾高亮与点击聚焦；
 * - 通过 SSE 长连接渐进承接 L0（AC 自动机硬错字）→ L1（语境质检/六要素/事实卡）→ L2（跨笔录矛盾/智能量裁）→ L3（追问建议/八章报告）推送；
 * - 支持右侧分析卡片与左侧原文字符级偏移区间双向高亮定位、采纳/忽略（写 Redis 去重指纹）/误报回流 Eval，以及打印签字前强拦截审计。
 *
 * 对接微服务（事件驱动解耦）：
 * - lexguard-biz-server（业务中台）：`GET /api/inquest/list`、`GET /api/inquest/{id}` 读取笔录，
 *   `PUT /api/inquest/{id}` 权威保存落库 MySQL + 本地 ES 投影并投递 Redis Stream 领域事件；
 * - lexguard-ai-server（AI 编排服务）：`GET /api/analyze/sse/inquest/{id}` 常驻订阅事件驱动推送通道、
 *   `POST /api/analyze/trigger` 手动重算、`POST /api/analyze/dispose`、`POST /api/analyze/print-check`。
 */
import { ref, reactive, watch, onMounted, onUnmounted, nextTick } from 'vue';
import { apiJson, jwtToken, resolveApiUrl } from '../api/client';

/** 通知父组件 App.vue 刷新顶部 Redisson GPU 配额池状态 */
const emit = defineEmits(['refresh-status']);

// ==================== 笔录选择与界面交互状态 ====================
/** 审讯笔录下拉选项列表（来自业务中台） */
const inquestList = ref([]);
/** 当前选中的审讯笔录 ID */
const selectedInquestId = ref('');
/** 当前笔录详情对象（含 caseInfo、documentId、noteSegments、初始 parsedLines） */
const currentInquest = ref(null);
/** 是否展开底层原始 HTML 调试框（默认关闭；仅用于开发/演示验证 NoteHtmlParser 清洗 <b>/&nbsp; 能力） */
const showRawHtmlDebug = ref(false);
/** 常驻可编辑结构化问答行数组：[{ qaId, qaRole, dataTime, plainText }]，由系统自动维护 p_id 与时间戳 */
const editableRows = ref([]);
/** 原始 HTML 调试文本（仅开启 showRawHtmlDebug 时使用） */
const editableSegmentsText = ref('');
/** 当前是否存在尚未保存到业务中台的本地修改 */
const hasUnsavedChanges = ref(false);
/** 已被本地编辑且尚未重新保存分析的问答行 qaId 集合（仅隐藏已改动行的旧高亮防错位，其余未改动行保留高亮便于对照修改） */
const dirtyQaIds = ref(new Set());
/** 保存笔录请求是否进行中（仅短暂锁定业务中台写盘，不被 AI 分析阻塞） */
const saving = ref(false);
/** 告警人工处置请求是否进行中（防止重复双击） */
const disposing = ref(false);
/** 4 层分析流水线是否正在执行中 */
const analyzing = ref(false);
/** 常驻事件驱动 SSE 通道连接状态（true=已连接 AI 编排服务，false=断开或重连中） */
const sseConnected = ref(false);
/** 右侧分析结果面板当前激活的子 Tab（qc | elements | conflicts | sentencing | l3 | trace） */
const analyzeSubTab = ref('qc');
/** 顶部保存/流水线进度与结果状态提示条 */
const analyzeBanner = reactive({ type: 'info', text: '' });
/** 当前用户点击右侧证据卡片后需要高亮聚焦的原文区间集合 [{ qaId, start, end }]（支持矛盾双侧同时聚焦） */
const focusedHighlights = ref([]);
/** 当前审讯笔录对应的常驻 EventSource 实例（仅切换笔录或组件卸载时关闭） */
let currentSse = null;

// ==================== 4 层审讯分析流水线结果状态 ====================
const analyzeState = reactive({
  clientId: '',               // 本次触发分析对应的后端 SSE 会话标识
  parsedLines: [],            // NOTE_PARSED 返回的后端唯一清洗权威行（含 qaId/qaRole/plainText）
  qcItems: [],                // L0 硬错字 + L1 语境错字/口语规范/法条纠正合并质检列表
  triggeredContextRules: [],  // L0 AC 自动机命中的语境词规则（将按需注入 L1 Prompt 末尾）
  elements: [],               // L1 六要素核查表（必填/选填、覆盖状态及证据区间）
  factCard: null,             // L1 结构化事实卡（后端同步写 ES/Redis 并旁路触发 Neo4j 图谱更新）
  conflicts: [],              // L2 笔录内/跨笔录供述矛盾列表
  sentencing: null,           // L2-B 智能量裁建议（支持 Java 侧门控短路与权威法条反查）
  suggestions: [],            // L3-A 审讯追问建议列表
  report: null,               // L3-B 八章分析报告（仅第 3/7 章由模型生成）
  traces: []                  // 全链路 LLM 调用遥测（耗时、Prefix Caching cachedTokens 命中率、思考片段）
});

/** 格式化当前本地时间为审讯笔录标准时间戳 YYYY-MM-DD HH:mm:ss */
function formatNowTime() {
  const d = new Date();
  const pad = n => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`;
}

/** 用权威清洗行数组刷新常驻可编辑问答行，并清空行级脏标记 */
function applyAuthoritativeLines(lines) {
  editableRows.value = (lines || []).map((l, idx) => ({
    qaId: l.qaId || `QA_${String(idx + 1).padStart(2, '0')}`,
    qaRole: l.qaRole === 'Q' ? 'Q' : 'A',
    dataTime: l.dataTime || formatNowTime(),
    plainText: l.plainText || ''
  }));
  dirtyQaIds.value = new Set();
}

/** 根据后端清洗后的问答行初始化常驻编辑器行数据与底层 HTML 调试文本 */
function syncEditorFromInquest(inquest) {
  applyAuthoritativeLines(inquest?.parsedLines || []);
  editableSegmentsText.value = (inquest?.noteSegments || []).join('\n');
  hasUnsavedChanges.value = false;
  showRawHtmlDebug.value = false;
}

/**
 * 标记单行正文已被本地编辑：
 * - 仅将当前改动行加入 dirtyQaIds，隐藏该行过期的字符级偏移高亮以防错位；
 * - 其他未编辑行的高亮与右侧质检/矛盾卡片均保持可见，方便民警逐条对照修正后一次性点保存。
 */
function markRowDirty(qaId) {
  hasUnsavedChanges.value = true;
  if (qaId) {
    const next = new Set(dirtyQaIds.value);
    next.add(qaId);
    dirtyQaIds.value = next;
    if (focusedHighlights.value.some(f => f.qaId === qaId)) {
      focusedHighlights.value = focusedHighlights.value.filter(f => f.qaId !== qaId);
    }
  }
}

/** 标记整份笔录已通过底层 HTML 调试框被整体修改 */
function markAllDirty() {
  hasUnsavedChanges.value = true;
  dirtyQaIds.value = new Set(editableRows.value.map(r => r.qaId));
  focusedHighlights.value = [];
}

/** 自动分配下一递增 QA 序号（如 QA_04 → QA_05）并追加一条新问/答行 */
function addQaRow(role) {
  let maxNum = editableRows.value.length;
  for (const r of editableRows.value) {
    const m = /^QA_(\d+)$/i.exec(r.qaId || '');
    if (m) maxNum = Math.max(maxNum, parseInt(m[1], 10));
  }
  const nextId = `QA_${String(maxNum + 1).padStart(2, '0')}`;
  editableRows.value.push({
    qaId: nextId,
    qaRole: role,
    dataTime: formatNowTime(),
    plainText: role === 'Q' ? '问：' : '答：'
  });
  markRowDirty(nextId);
  // 新增行后平滑滚到新行并聚焦输入框，方便民警直接继续键入
  nextTick(() => {
    const el = document.getElementById('qa-line-' + nextId);
    if (el) {
      el.scrollIntoView({ behavior: 'smooth', block: 'nearest' });
      const ta = el.querySelector('textarea');
      if (ta) ta.focus();
    }
  });
}

/** 删除指定问答行 */
function removeQaRow(index) {
  const removed = editableRows.value[index];
  editableRows.value.splice(index, 1);
  markRowDirty(removed?.qaId);
}

/** 将结构化问答行自动封装为标准富文本 <p id="..." class="question|answer" data-time="..."> 段落数组 */
function buildSegmentsFromRows() {
  return editableRows.value
    .filter(r => (r.plainText || '').trim().length > 0)
    .map((r, idx) => {
      const id = (r.qaId || `QA_${String(idx + 1).padStart(2, '0')}`).replace(/"/g, '');
      const cls = r.qaRole === 'Q' ? 'question' : 'answer';
      const dt = (r.dataTime || formatNowTime()).replace(/"/g, '');
      const safeText = escapeHtml(r.plainText.trim());
      return `<p id="${id}" class="${cls}" data-time="${dt}">${safeText}</p>`;
    });
}

/** 在可视化编辑与底层 HTML 调试框之间双向切换，保证切换不丢内容 */
function toggleRawHtmlDebug() {
  if (!showRawHtmlDebug.value) {
    editableSegmentsText.value = buildSegmentsFromRows().join('\n');
    showRawHtmlDebug.value = true;
  } else {
    // 切回可视化行时用浏览器原生 DOMParser 解析段落，保留用户在调试框中的编辑
    const parser = new DOMParser();
    const lines = editableSegmentsText.value.split('\n').map(s => s.trim()).filter(Boolean);
    editableRows.value = lines.map((seg, idx) => {
      const doc = parser.parseFromString(seg, 'text/html');
      const p = doc.body.firstElementChild;
      const text = (doc.body.textContent || '').trim();
      const cls = (p?.getAttribute('class') || '').toLowerCase();
      const qaRole = cls.includes('question') || text.startsWith('问') ? 'Q' : 'A';
      return {
        qaId: p?.getAttribute('p_id') || p?.getAttribute('id') || `QA_${String(idx + 1).padStart(2, '0')}`,
        qaRole,
        dataTime: p?.getAttribute('data-time') || formatNowTime(),
        plainText: text
      };
    });
    if (hasUnsavedChanges.value) {
      dirtyQaIds.value = new Set(editableRows.value.map(r => r.qaId));
    }
    showRawHtmlDebug.value = false;
  }
}

/** 从 biz-server（业务中台）加载全部演示笔录，并默认选中首条有权限的笔录加载详情 */
async function loadInquests(keepSelection = false) {
  try {
    inquestList.value = await apiJson('/api/inquest/list');
    if (inquestList.value.length > 0) {
      if (!keepSelection || !selectedInquestId.value || !inquestList.value.some(i => i.inquestId === selectedInquestId.value)) {
        const firstAuthorized = inquestList.value.find(i => i.authorized) || inquestList.value[0];
        selectedInquestId.value = firstAuthorized.inquestId;
      }
      await loadInquestDetail();
    }
  } catch (err) {
    analyzeBanner.type = 'danger';
    analyzeBanner.text = '加载笔录列表（业务中台）失败：' + err.message;
  }
}

/**
 * 加载当前选中笔录的完整原文段落，并回显该笔录最近一次持久化的分析结果快照：
 * - 若当前民警无权访问该笔录（403 ABAC 拦截），立即清空旧笔录与旧分析结果并置红告警，绝不残留他案正文；
 * - 若有权限，加载权威原文 + 回显 ES 最近一次质检/要素/事实卡/矛盾快照 + 建立常驻 SSE 频道。
 */
async function loadInquestDetail() {
  if (!selectedInquestId.value) return;
  closeSse();
  clearAnalysisResults();
  analyzing.value = false;
  analyzeBanner.text = '';
  try {
    currentInquest.value = await apiJson('/api/inquest/' + encodeURIComponent(selectedInquestId.value));
    syncEditorFromInquest(currentInquest.value);
    connectPersistentSse(selectedInquestId.value);
    // 回显该笔录最近一次落盘在 ES 中的分析快照（切换/刷新页面后不丢失质检高亮与要素/矛盾结论）
    try {
      const snap = await apiJson('/api/analyze/latest/' + encodeURIComponent(selectedInquestId.value));
      if (snap) {
        analyzeState.qcItems = snap.qcItems || [];
        analyzeState.elements = snap.elements || [];
        analyzeState.factCard = snap.factCard || null;
        analyzeState.conflicts = snap.conflicts || [];
      }
    } catch (_) {
      // AI 服务暂未启动或尚无历史分析时静默忽略，不影响主业务编辑保存
    }
  } catch (err) {
    currentInquest.value = null;
    editableRows.value = [];
    editableSegmentsText.value = '';
    hasUnsavedChanges.value = false;
    dirtyQaIds.value = new Set();
    analyzeBanner.type = 'danger';
    analyzeBanner.text = '⛔ ' + (err.message || '加载笔录详情失败');
  }
}

/** 仅清空右侧 4 层分析结果状态（不关闭当前笔录的常驻 SSE 长连接） */
function clearAnalysisResults() {
  analyzeState.clientId = '';
  analyzeState.parsedLines = [];
  analyzeState.qcItems = [];
  analyzeState.triggeredContextRules = [];
  analyzeState.elements = [];
  analyzeState.factCard = null;
  analyzeState.conflicts = [];
  analyzeState.sentencing = null;
  analyzeState.suggestions = [];
  analyzeState.report = null;
  analyzeState.traces = [];
  focusedHighlights.value = [];
}

/** 安全关闭常驻 SSE 连接并复位连接标记 */
function closeSse() {
  if (currentSse) {
    currentSse.close();
    currentSse = null;
  }
  sseConnected.value = false;
}

/** 构造发送给业务中台的原始富文本段落数组（默认由结构化问答行自动封装 <p> 标签，开启底层 HTML 调试时取调试框原文） */
function currentSegmentsPayload() {
  if (showRawHtmlDebug.value) {
    return editableSegmentsText.value.split('\n').map(s => s.trim()).filter(Boolean);
  }
  return buildSegmentsFromRows();
}

/**
 * 为当前选中的笔录建立常驻 SSE 事件驱动订阅通道（GET /api/analyze/sse/inquest/{inquestId}）。
 *
 * <p>单轮 FINAL_SUCCESS 后连接不关闭，可连续承接后续每次业务中台保存笔录经 Redis Stream 异步驱动的多轮分析推送。
 */
function connectPersistentSse(inquestId) {
  closeSse();
  if (!inquestId) return;
  const sseUrl = resolveApiUrl(
    `/api/analyze/sse/inquest/${encodeURIComponent(inquestId)}?token=${encodeURIComponent(jwtToken.value)}`
  );
  currentSse = new EventSource(sseUrl);

  currentSse.onopen = () => {
    sseConnected.value = true;
  };
  currentSse.addEventListener('CHANNEL_READY', () => {
    sseConnected.value = true;
  });

  // 新一轮分析启动（由业务中台保存事件经 Redis Stream 消费触发或手动重算触发）
  currentSse.addEventListener('ANALYSIS_STARTED', e => {
    const d = JSON.parse(e.data);
    clearAnalysisResults();
    analyzing.value = true;
    analyzeState.clientId = d.eventId || d.runId || '';
    const srcLabel = d.source === 'EVENT_STREAM' ? '事件流驱动' : '手动重算';
    analyzeBanner.type = 'info';
    analyzeBanner.text = `AI 编排服务已接单（${srcLabel} · trigger=${d.triggerType}），正在拉取业务中台权威笔录执行 4 层分析...`;
  });

  // 阶段 0：权威 HTML 清洗与问答行切分就绪（仅记录后端分析行快照，绝不用异步重放事件覆盖当前常驻编辑器的更新正文）
  currentSse.addEventListener('NOTE_PARSED', e => {
    const d = JSON.parse(e.data);
    analyzeState.parsedLines = d.lines || [];
    if (editableRows.value.length === 0 && Array.isArray(d.lines) && d.lines.length > 0) {
      applyAuthoritativeLines(d.lines);
    }
    analyzeBanner.text = `已加载权威笔录 ${d.lines?.length || 0} 行（共 ${d.totalChars} 字，变动 ${d.deltaChars} 字），正在执行 L0+L1...`;
  });

  // 阶段 L0：AC 自动机毫秒级检出红线硬错字及命中的语境词规则（与实时编辑器正文对账防极窄网络窗口旧包回魂）
  currentSse.addEventListener('QC_TYPO_RULE', e => {
    const d = JSON.parse(e.data);
    analyzeState.qcItems = reconcileIncomingQc(d.strictItems || []);
    analyzeState.triggeredContextRules = d.triggeredContextRules || [];
    analyzeBanner.text = `L0 AC 自动机 ${d.costMs}ms 检出 ${analyzeState.qcItems.length} 处硬错字，L1 三路并行分析中...`;
  });

  // 旁路遥测：实时追加 LLM Trace（含 Prefix Caching cachedTokens 命中率）
  currentSse.addEventListener('TRACE_LOG', e => {
    analyzeState.traces.push(JSON.parse(e.data));
  });

  // 阶段 L1：质检纠正、六要素核查与结构化事实卡三路并行完成（与实时编辑器正文对账，确保在 L1 期间已采纳替换的项绝不回弹）
  currentSse.addEventListener('QC_DONE', e => {
    const d = JSON.parse(e.data);
    analyzeState.qcItems = reconcileIncomingQc(d.qcItems || []);
    analyzeState.elements = d.elements || [];
    analyzeState.factCard = d.factCard || null;
    analyzeBanner.text = 'L1 质检/要素/事实卡完成（已异步触发 Neo4j 图谱重建），正在执行 L2 深度推理...';
  });

  // 阶段 L2：跨笔录/笔录内矛盾分析与智能量裁完成
  currentSse.addEventListener('L2_DONE', e => {
    const d = JSON.parse(e.data);
    analyzeState.conflicts = d.conflicts || [];
    analyzeState.sentencing = d.sentencing || null;
    analyzeBanner.text = `L2 完成（检出 ${analyzeState.conflicts.length} 条矛盾），正在生成 L3 追问与报告...`;
  });

  // 阶段 L3 / 单轮终态：保持常驻 SSE 通道在线以便接收下一次保存事件
  currentSse.addEventListener('FINAL_SUCCESS', e => {
    const d = JSON.parse(e.data);
    analyzeState.suggestions = d.suggestions || [];
    analyzeState.report = d.report || null;
    analyzeBanner.type = 'ok';
    analyzeBanner.text = d.skipped || d.deepLayerSkipped
      ? `本轮分析完成（命中 50 字增量门控：${d.reason || ''}）`
      : `4 层审讯分析全部完成！共记录 ${analyzeState.traces.length} 次模型调用 Trace。`;
    analyzing.value = false;
    emit('refresh-status');
  });

  // 并发防抖合并：保持常驻通道在线，等待在跑轮次自动续跑最新版
  currentSse.addEventListener('QUEUED_MERGED', e => {
    const d = JSON.parse(e.data);
    analyzeBanner.type = 'info';
    analyzeBanner.text = d.message || '已合入防抖合并槽，等待当前轮次完成后自动续跑最新版...';
  });

  // 后端显式推送的业务/模型错误事件（不关闭常驻通道）
  currentSse.addEventListener('ERROR', e => {
    const d = JSON.parse(e.data);
    analyzeBanner.type = 'danger';
    analyzeBanner.text = '分析出错：' + (d.message || '未知错误');
    analyzing.value = false;
  });

  // AI 编排服务暂不可用或网络抖动时仅置灰连接徽章，由浏览器 EventSource 携 Last-Event-ID 自动重连
  currentSse.onerror = () => {
    sseConnected.value = false;
    analyzing.value = false;
  };
}

/**
 * 权威保存审讯笔录至 biz-server 业务中台（PUT /api/inquest/{inquestId}）：
 * - 业务中台校验 ABAC 写权限 → 事务落盘 MySQL → 本地投影 ES lg_note_qa → 投递 Redis Stream 领域事件；
 * - 即使 AI 编排服务离线，笔录也 100% 安全落库；AI 编排服务在线时将自动消费事件并经上方常驻 SSE 推送分析结果。
 *
 * @param {1 | 2 | 3} triggerType 1=自动保存(50字门控) | 2=手动保存全量分析 | 3=结束审讯并保存(含量裁+报告)
 */
async function saveInquestNote(triggerType) {
  if (!selectedInquestId.value || saving.value) return;
  const savedSegments = currentSegmentsPayload();
  if (savedSegments.length === 0) {
    analyzeBanner.type = 'warn';
    analyzeBanner.text = '笔录内容不能为空，请至少保留一条有效问答行后再保存。';
    return;
  }
  saving.value = true;
  analyzeBanner.type = 'info';
  analyzeBanner.text = '正在经业务中台执行 ABAC 鉴权与权威落库（MySQL + ES 投影）...';

  try {
    const res = await apiJson(`/api/inquest/${encodeURIComponent(selectedInquestId.value)}`, {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        noteSegments: savedSegments,
        triggerType
      })
    });
    // 立即用业务中台返回的权威落盘清洗结果同步刷新左侧常驻编辑器，并清除脏标记
    if (currentInquest.value) {
      currentInquest.value.noteSegments = savedSegments;
      currentInquest.value.parsedLines = res.parsedLines || currentInquest.value.parsedLines;
    }
    if (Array.isArray(res.parsedLines) && res.parsedLines.length > 0) {
      analyzeState.parsedLines = res.parsedLines;
    }
    syncEditorFromInquest(currentInquest.value);
    analyzeState.clientId = res.eventId || '';
    if (res.eventPublished) {
      analyzeBanner.type = 'info';
      analyzeBanner.text = `业务中台笔录已落库 MySQL + ES（共 ${res.totalChars} 字，变动 ${res.deltaChars} 字）· 已投递事件 ${res.eventId}，等待 AI 编排服务异步消费分析...`;
      if (!sseConnected.value) {
        connectPersistentSse(selectedInquestId.value);
      }
    } else {
      analyzeBanner.type = 'warn';
      analyzeBanner.text = `笔录已安全落库 MySQL（共 ${res.totalChars} 字），但异步事件通道暂不可用（不影响主业务保存）`;
    }
  } catch (err) {
    analyzeBanner.type = 'danger';
    analyzeBanner.text = '保存笔录失败：' + err.message;
  } finally {
    saving.value = false;
  }
}

/**
 * 仅手动触发 AI 编排服务重新分析已落盘的权威笔录（不写库、不修改正文）。
 */
async function triggerManualReanalyze() {
  if (!selectedInquestId.value || analyzing.value) return;
  if (!sseConnected.value) {
    connectPersistentSse(selectedInquestId.value);
  }
  analyzeBanner.type = 'info';
  analyzeBanner.text = '正在通知 AI 编排服务读取已落盘权威笔录重新执行全量分析...';
  try {
    await apiJson('/api/analyze/trigger', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        inquestId: selectedInquestId.value,
        triggerType: 2
      })
    });
  } catch (err) {
    analyzeBanner.type = 'danger';
    analyzeBanner.text = '触发重新分析失败：' + err.message;
  }
}

/** 对原文纯文本进行 HTML 实体转义，确保拼接高亮 <span> 后交给 v-html 安全无注入 */
function escapeHtml(str) {
  return (str || '').replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
}

/** 判断矛盾项的 B 侧对照供述是否同属当前笔录（只有同篇内部矛盾才在左侧正文高亮 B 侧，跨笔录不误标） */
function isSameDocConflictSideB(c) {
  if (!c || !c.qaIdB) return false;
  const curDocId = currentInquest.value?.documentId;
  return !c.docIdB || !curDocId || c.docIdB === curDocId;
}

/** 获取矛盾项 B 侧在当前行中的有效高亮区间 [start, end)（优先使用后端定位偏移，缺失时兼容旧数据用 quoteB 兜底定位） */
function resolveConflictSideBRange(c, lineText) {
  if (!isSameDocConflictSideB(c)) return null;
  if (c.endOffsetB > c.startOffsetB) {
    return { start: c.startOffsetB, end: c.endOffsetB };
  }
  if (c.quoteB && lineText) {
    return findBestReplaceSpan(lineText, c.quoteB, 0, 0);
  }
  return null;
}

/**
 * 将单行权威笔录文本按后端三级重定位坐标 [startOffset, endOffset) 渲染为带高亮标注的 HTML。
 *
 * 高亮优先级与区间合并逻辑：
 * 1. 收集当前行内未被忽略（status !== 2）的质检错字（红/蓝/琥珀）与矛盾供述 A/B 双侧（粉红）区间；
 * 2. 追加用户当前点击右侧卡片选中的全部聚焦证据区间（hl-active，支持矛盾双侧同时蓝框聚焦）；
 * 3. 按起始偏移升序排序（起点相同时聚焦高亮优先），使用单向游标跳过重叠片段，保证输出合法无嵌套 HTML。
 *
 * @param {object} line 笔录清洗行对象 { qaId, plainText }
 * @returns {string} 可直接供 v-html 渲染的高亮 HTML 片段
 */
function renderHighlightedLine(line) {
  const text = line.plainText || '';
  // 若当前行已被本地编辑但尚未保存重算，隐藏该行旧偏移高亮，防止旧坐标错位标在新字上
  if (dirtyQaIds.value.has(line.qaId)) {
    return escapeHtml(text) + '\u200B';
  }
  const spans = [];

  // 收集本行仍处于「待处理(status === 0)」的 L0/L1 质检错字与法条纠正区间（已采纳替换或已忽略的不再标错）
  for (const item of analyzeState.qcItems) {
    if (item.qaId === line.qaId && item.status !== 2 && item.endOffset > item.startOffset) {
      const cls = item.checkType === 0 ? 'hl-strict' : (item.checkType === 3 ? 'hl-law' : 'hl-context');
      spans.push({ start: item.startOffset, end: item.endOffset, cls, tip: `${item.wrongText}→${item.suggestText}` });
    }
  }
  // 收集本行有效的 L2 矛盾证据 A 侧与同篇 B 侧双区间（避免内部矛盾只高亮前半句、漏标后半句）
  for (const c of analyzeState.conflicts) {
    if (c.status === 2) continue;
    if (c.qaIdA === line.qaId && c.endOffsetA > c.startOffsetA) {
      spans.push({ start: c.startOffsetA, end: c.endOffsetA, cls: 'hl-conflict', tip: `矛盾A：${c.summary}` });
    }
    if (c.qaIdB === line.qaId) {
      const bRange = resolveConflictSideBRange(c, text);
      if (bRange && bRange.end > bRange.start) {
        spans.push({ start: bRange.start, end: bRange.end, cls: 'hl-conflict', tip: `矛盾B：${c.summary}` });
      }
    }
  }
  // 叠加当前手动点击聚焦的证据区间（支持矛盾双侧同时亮蓝框）
  for (const fh of focusedHighlights.value) {
    if (fh.qaId === line.qaId && fh.end > fh.start) {
      spans.push({ start: fh.start, end: fh.end, cls: 'hl-active', tip: '当前聚焦证据' });
    }
  }
  // 尾部追加零宽空格 \u200B：确保空行或末尾换行符在镜像 div 中渲染出与 textarea 完全一致的高度
  if (spans.length === 0) return escapeHtml(text) + '\u200B';

  // 按起点升序排列；起点一致时优先保留 hl-active 聚焦高亮
  spans.sort((a, b) => a.start - b.start || (b.cls === 'hl-active' ? 1 : -1));
  let html = '';
  let cursor = 0;
  for (const sp of spans) {
    const s = Math.max(0, Math.min(text.length, sp.start));
    const e = Math.max(s, Math.min(text.length, sp.end));
    // 跳过与前面已渲染区间重叠或空长度的片段，避免标签错位
    if (s < cursor || e <= s) continue;
    html += escapeHtml(text.slice(cursor, s));
    html += `<span class="hl ${sp.cls}" title="${escapeHtml(sp.tip)}">${escapeHtml(text.slice(s, e))}</span>`;
    cursor = e;
  }
  html += escapeHtml(text.slice(cursor));
  return html + '\u200B';
}

/**
 * 右侧单点证据点击联动：记录单个聚焦区间并平滑滚动左侧对应问答行至视口居中位置。
 */
function focusRange(qaId, start, end) {
  if (!qaId) return;
  focusedHighlights.value = [{ qaId, start: start || 0, end: end || 0 }];
  nextTick(() => {
    const el = document.getElementById('qa-line-' + qaId);
    if (el) el.scrollIntoView({ behavior: 'smooth', block: 'center' });
  });
}

/**
 * 右侧矛盾卡片点击联动：同时聚焦高亮同篇矛盾的 A 侧与 B 侧两处原文，并滚动至目标侧（默认 A 侧，点击 B 框时滚向 B 侧）。
 */
function focusConflict(c, scrollSide = 'A') {
  const ranges = [];
  if (c.qaIdA && c.endOffsetA > c.startOffsetA) {
    ranges.push({ qaId: c.qaIdA, start: c.startOffsetA, end: c.endOffsetA });
  }
  if (isSameDocConflictSideB(c)) {
    const rowB = editableRows.value.find(r => r.qaId === c.qaIdB);
    const bRange = resolveConflictSideBRange(c, rowB?.plainText || '');
    if (bRange && bRange.end > bRange.start) {
      ranges.push({ qaId: c.qaIdB, start: bRange.start, end: bRange.end });
    }
  }
  focusedHighlights.value = ranges;
  const targetQaId = (scrollSide === 'B' && isSameDocConflictSideB(c)) ? c.qaIdB : c.qaIdA;
  if (!targetQaId) return;
  nextTick(() => {
    const el = document.getElementById('qa-line-' + targetQaId);
    if (el) el.scrollIntoView({ behavior: 'smooth', block: 'center' });
  });
}

/** 判断某问答行当前是否处于聚焦状态（支持单点及矛盾双侧聚焦边框） */
function isLineFocused(qaId) {
  return focusedHighlights.value.some(f => f.qaId === qaId);
}

/** 质检类型枚举转展示文案（0=L0 硬错字，1=L1 语境错字，2=口语规范，3=法条纠正） */
function qcTypeLabel(t) {
  return { 0: 'L0 红线硬错字', 1: 'L1 语境错别字', 2: 'L1 口语规范建议', 3: 'L1 法条纠正' }[t] || '质检';
}
/** 质检类型枚举转对应徽章语义色类 */
function qcBadgeClass(t) {
  return { 0: 'badge-red', 1: 'badge-amber', 2: 'badge-gray', 3: 'badge-blue' }[t] || 'badge-gray';
}

/**
 * 前端纵深防御：将推送到达的质检项与当前实时编辑器正文做最终对账。
 * 即使后端刚读完权威正文、SSE 数据包还在网络传输的几十毫秒内民警恰好点完「采纳并替换」，
 * 前端也会自动滤除在实时编辑器里已经不存在的 wrongText，并校准幸存项的高亮坐标。
 */
function reconcileIncomingQc(items) {
  if (!Array.isArray(items) || items.length === 0) return [];
  const rowByQa = new Map(editableRows.value.map(r => [r.qaId, r]));
  const out = [];
  for (const item of items) {
    const row = rowByQa.get(item.qaId);
    if (!row) continue;
    const wrong = item.wrongText || '';
    if (wrong.trim()) {
      const span = findBestReplaceSpan(row.plainText, wrong, item.startOffset, item.endOffset)
        || (wrong !== wrong.trim() ? findBestReplaceSpan(row.plainText, wrong.trim(), item.startOffset, item.endOffset) : null);
      if (!span) continue;
      item.startOffset = span.start;
      item.endOffset = span.end;
    }
    out.push(item);
  }
  return out;
}

/**
 * 在目标问答行文本中精准定位待替换片段 [start, end)：
 * 1. 优先验证后端三级重定位坐标 [hintStart, hintEnd) 是否严格等于 wrongText；
 * 2. 若因该行之前已发生编辑导致偏移漂移，则按离 hintStart 最近的精确子串匹配定位。
 */
function findBestReplaceSpan(text, wrongText, hintStart, hintEnd) {
  if (!text || !wrongText) return null;
  if (hintEnd > hintStart && text.slice(hintStart, hintEnd) === wrongText) {
    return { start: hintStart, end: hintEnd };
  }
  const anchor = Math.max(0, hintStart || 0);
  let bestIdx = -1;
  let bestDist = Infinity;
  let from = 0;
  while (from <= text.length - wrongText.length) {
    const idx = text.indexOf(wrongText, from);
    if (idx === -1) break;
    const dist = Math.abs(idx - anchor);
    if (dist < bestDist) {
      bestDist = dist;
      bestIdx = idx;
    }
    from = idx + 1;
  }
  return bestIdx >= 0 ? { start: bestIdx, end: bestIdx + wrongText.length } : null;
}

/**
 * 采纳并一键替换单条质检纠正项（真正修改左侧笔录正文 + 原子静默落盘 MySQL/ES + 标记处置态）：
 * 1. 在左侧对应问答行精准替换 wrongText → suggestText；
 * 2. 数学平移同行后续其他质检/矛盾/要素项的字符偏移量，确保同一行多处错别字可连续一键采纳且高亮零错位；
 * 3. 调用业务中台 PUT /api/inquest/{id}（triggerType=0 静默落盘，走完整 ABAC 校验并同步更新 MySQL + ES，
 *    但不发重算事件避免冲刷当前质检面板）；
 * 4. 落盘成功后再调 /api/analyze/dispose 写入 status=1；任意一步失败则自动回滚文本与偏移，杜绝“假采纳”。
 */
async function adoptQcItem(item) {
  if (!currentInquest.value || saving.value || disposing.value) return;
  const row = editableRows.value.find(r => r.qaId === item.qaId);
  if (!row) {
    analyzeBanner.type = 'warn';
    analyzeBanner.text = `未在左侧笔录中找到问答行 ${item.qaId}，无法自动替换。`;
    return;
  }
  const wrongText = item.wrongText || '';
  const suggestText = (item.suggestText || '').trim();
  if (!suggestText) {
    analyzeBanner.type = 'warn';
    analyzeBanner.text = `该质检项未给出具体替换文本，请直接在左侧 ${item.qaId} 手动编辑后保存。`;
    focusRange(item.qaId, item.startOffset, item.endOffset);
    return;
  }

  const span = findBestReplaceSpan(row.plainText, wrongText, item.startOffset, item.endOffset);
  if (!span) {
    // 若原文已不含 wrongText 且已包含 suggestText，视为民警已手动修好，仅同步处置状态
    if (wrongText && row.plainText.includes(suggestText)) {
      analyzeState.qcItems = analyzeState.qcItems.filter(q => q !== item);
      analyzeBanner.type = 'ok';
      analyzeBanner.text = `${item.qaId} 原文已修正为「${suggestText}」，已同步标记为已采纳。`;
      return;
    }
    analyzeBanner.type = 'warn';
    analyzeBanner.text = `无法在 ${item.qaId} 中精确匹配原文「${wrongText}」（可能已手动修改或属于整句规范建议），已定位至对应行，请直接手动修改后点击保存。`;
    focusRange(item.qaId, item.startOffset, item.endOffset);
    return;
  }

  // 记录回滚快照，确保业务中台 ABAC 拦截或网络异常时前端正文与偏移 100% 还原
  const prevText = row.plainText;
  const prevItemStart = item.startOffset;
  const prevItemEnd = item.endOffset;
  const qcSnapshots = analyzeState.qcItems.map(q => ({ ref: q, s: q.startOffset, e: q.endOffset }));
  const cfSnapshots = analyzeState.conflicts.map(c => ({ ref: c, sA: c.startOffsetA, eA: c.endOffsetA, sB: c.startOffsetB, eB: c.endOffsetB }));
  const elSnapshots = analyzeState.elements.map(e => ({ ref: e, s: e.startOffset, e: e.endOffset }));

  const delta = suggestText.length - (span.end - span.start);
  row.plainText = prevText.slice(0, span.start) + suggestText + prevText.slice(span.end);
  if (showRawHtmlDebug.value) {
    editableSegmentsText.value = buildSegmentsFromRows().join('\n');
  }

  // 平移同一问答行中位于替换区间之后的兄弟项偏移，防止连续点击“采纳并替换”出现坐标错位
  for (const q of analyzeState.qcItems) {
    if (q !== item && q.qaId === item.qaId && q.endOffset > q.startOffset && q.startOffset >= span.end) {
      q.startOffset += delta;
      q.endOffset += delta;
    }
  }
  for (const c of analyzeState.conflicts) {
    if (c.qaIdA === item.qaId && c.endOffsetA > c.startOffsetA && c.startOffsetA >= span.end) {
      c.startOffsetA += delta;
      c.endOffsetA += delta;
    }
    if (isSameDocConflictSideB(c) && c.qaIdB === item.qaId && c.endOffsetB > c.startOffsetB && c.startOffsetB >= span.end) {
      c.startOffsetB += delta;
      c.endOffsetB += delta;
    }
  }
  for (const el of analyzeState.elements) {
    if (el.qaId === item.qaId && el.endOffset > el.startOffset && el.startOffset >= span.end) {
      el.startOffset += delta;
      el.endOffset += delta;
    }
  }
  item.startOffset = span.start;
  item.endOffset = span.start + suggestText.length;

  saving.value = true;
  disposing.value = true;
  try {
    const savedSegments = buildSegmentsFromRows();
    const res = await apiJson(`/api/inquest/${encodeURIComponent(selectedInquestId.value)}`, {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        noteSegments: savedSegments,
        triggerType: 0
      })
    });
    if (currentInquest.value) {
      currentInquest.value.noteSegments = savedSegments;
      currentInquest.value.parsedLines = res.parsedLines || currentInquest.value.parsedLines;
    }
    hasUnsavedChanges.value = false;
    const nextDirty = new Set(dirtyQaIds.value);
    nextDirty.delete(item.qaId);
    dirtyQaIds.value = nextDirty;

    // 采纳=正文已真实修改并落盘，无需再写任何“已采纳”状态；该项使命完成，直接从待办列表移除
    analyzeState.qcItems = analyzeState.qcItems.filter(q => q !== item);
    analyzeBanner.type = 'ok';
    analyzeBanner.text = `已将 ${item.qaId} 中的「${wrongText}」替换为「${suggestText}」并同步落盘业务中台（MySQL + ES）。`;
  } catch (err) {
    // 任一步骤失败：严格回滚本地正文与全部偏移坐标，绝不造成前后端状态不一致
    row.plainText = prevText;
    item.startOffset = prevItemStart;
    item.endOffset = prevItemEnd;
    for (const s of qcSnapshots) { s.ref.startOffset = s.s; s.ref.endOffset = s.e; }
    for (const s of cfSnapshots) { s.ref.startOffsetA = s.sA; s.ref.endOffsetA = s.eA; s.ref.startOffsetB = s.sB; s.ref.endOffsetB = s.eB; }
    for (const s of elSnapshots) { s.ref.startOffset = s.s; s.ref.endOffset = s.e; }
    if (showRawHtmlDebug.value) {
      editableSegmentsText.value = buildSegmentsFromRows().join('\n');
    }
    analyzeBanner.type = 'danger';
    analyzeBanner.text = '采纳替换失败（已自动回滚正文）：' + err.message;
  } finally {
    saving.value = false;
    disposing.value = false;
  }
}

/**
 * 提交民警对质检项或矛盾项的人工处置决策（忽略 / 确认矛盾 / 误报回流 Eval）：
 * - status=1 确认矛盾；status=2 忽略（后端写入 Redis 指纹，下次分析自动去重继承）；
 * - feedbackToEval=true 时同步携带真实案件上下文与笔录原文沉淀为离线 Eval 误报回归样例。
 */
async function disposeItem(item, status, feedbackToEval) {
  if (!currentInquest.value || disposing.value) return;
  disposing.value = true;
  try {
    await apiJson('/api/analyze/dispose', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        inquestId: selectedInquestId.value,
        documentId: currentInquest.value.documentId,
        resultId: item.resultId,
        fingerprint: item.fingerprint,
        qaId: item.qaId,
        wrongText: item.wrongText || '',
        checkType: item.checkType ?? 0,
        startOffset: item.startOffset ?? 0,
        status,
        feedbackToEval,
        sampleTitle: feedbackToEval ? `误报回流: ${item.wrongText || item.summary || ''}` : ''
      })
    });
    item.status = status;
    if (feedbackToEval) {
      analyzeBanner.type = 'ok';
      analyzeBanner.text = `已忽略该告警并沉淀至离线 Eval 评测集（可在 Tab 5「离线 Eval」查看待审核样本）。`;
    }
  } catch (err) {
    analyzeBanner.type = 'danger';
    analyzeBanner.text = '处置操作失败：' + err.message;
  } finally {
    disposing.value = false;
  }
}

// ==================== 打印签字合规强拦截弹窗状态与逻辑 ====================
/** 打印签字拦截弹窗状态：visible 显隐、remark 强制放行审计说明、error 校验提示、data 后端校验结论 */
const printModal = reactive({ visible: false, remark: '', error: '', data: {} });

/**
 * 执行打印签字前合规强拦截校验：
 * - forcePrint=false：常规预检，若存在未处理的红线错字/高危项则返回 blocked=true 强拦截；
 * - forcePrint=true：校验审计说明非空后强制放行，后端持久化审计日志至 lg_print_audit 表。
 *
 * @param {boolean} forcePrint 是否记录审计并强制放行
 */
async function runPrintCheck(forcePrint) {
  if (!selectedInquestId.value) return;
  printModal.error = '';
  if (!forcePrint) {
    printModal.remark = '';
  } else if (!printModal.remark.trim()) {
    printModal.error = '特批强制打印必须填写明确的审计说明理由。';
    return;
  }
  try {
    printModal.data = await apiJson('/api/analyze/print-check', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        inquestId: selectedInquestId.value,
        noteSegments: currentSegmentsPayload(),
        forcePrint,
        forceRemark: printModal.remark.trim()
      })
    });
    printModal.visible = true;
  } catch (err) {
    if (printModal.visible) {
      printModal.error = err.message || '打印合规校验失败';
    } else {
      analyzeBanner.type = 'danger';
      analyzeBanner.text = '打印签字核查失败：' + err.message;
    }
  }
}

onMounted(() => loadInquests(false));
// 切换顶部民警身份时重新拉取授权清单、实时执行 ABAC 权限校验并以新 JWT 重连常驻 SSE
watch(jwtToken, (val, oldVal) => {
  if (val && val !== oldVal) {
    loadInquests(true);
  }
});
// 组件销毁时主动关闭未断开的 SSE 长连接，释放浏览器连接槽位与后端发射器资源
onUnmounted(closeSse);
</script>

<template>
  <section class="grid-2">
    <!-- 左侧：审讯笔录原文与高亮 -->
    <div class="card">
      <div class="card-header">
        <h3 class="card-title">审讯笔录权威原文（业务中台权威保存 + 事件流异步驱动 AI 分析）</h3>
        <div style="display:flex;gap:6px;align-items:center;">
          <span class="badge" :class="sseConnected ? 'badge-green' : 'badge-amber'">
            {{ sseConnected ? '事件通道已连' : '事件通道重连中' }}
          </span>
          <span class="badge badge-blue" v-if="currentInquest">{{ currentInquest.caseInfo?.caseType }} · {{ currentInquest.caseInfo?.caseReason }}</span>
        </div>
      </div>

      <!-- 笔录选择器、业务中台权威保存（事件驱动触发分析）工具栏与 SSE 进度横幅 -->
      <div class="toolbar">
        <select class="select" v-model="selectedInquestId" @change="loadInquestDetail" style="flex:1;min-width:220px;">
          <option v-for="inq in inquestList" :key="inq.inquestId" :value="inq.inquestId">
            {{ inq.authorized === false ? '🔒[跨所无权] ' : '' }}{{ inq.inquestId }} | {{ inq.caseId }} {{ inq.caseName }}（{{ inq.personName }}·{{ inq.recordType }}）
          </option>
        </select>
        <span v-if="hasUnsavedChanges" class="badge badge-amber">有未保存修改</span>
      </div>

      <div class="toolbar">
        <button class="btn" :disabled="saving || !currentInquest" @click="saveInquestNote(1)">保存笔录 (自动触发·50字门控)</button>
        <button class="btn btn-primary" :disabled="saving || !currentInquest" @click="saveInquestNote(2)">保存并全量分析 (L0→L3)</button>
        <button class="btn btn-ok" :disabled="saving || !currentInquest" @click="saveInquestNote(3)">结束审讯并保存 (量裁+报告)</button>
        <button class="btn btn-sm" :disabled="analyzing || !currentInquest" @click="triggerManualReanalyze">仅重新分析</button>
        <button class="btn btn-danger" :disabled="!selectedInquestId" @click="runPrintCheck(false)">打印签字强拦截</button>
      </div>

      <div v-if="analyzeBanner.text" class="status-banner" :class="analyzeBanner.type">
        <span>{{ analyzeBanner.text }}</span>
        <span class="mono" v-if="analyzeState.clientId">{{ analyzeState.clientId }}</span>
      </div>

      <!-- 增删行工具条 + 实时高亮图例 + 可选底层 HTML 调试开关（仅当前笔录通过 ABAC 鉴权加载后展示） -->
      <template v-if="currentInquest">
        <div class="toolbar" style="justify-content:space-between;margin-bottom:8px;">
          <div style="display:flex;gap:6px;flex-wrap:wrap;align-items:center;">
            <button class="btn btn-sm btn-primary" @click="addQaRow('Q')">+ 新增「问」行</button>
            <button class="btn btn-sm btn-ok" @click="addQaRow('A')">+ 新增「答」行</button>
            <div class="hl-legend">
              <span><i class="hl-dot" style="background:#fca5a5;border-bottom:2px solid #dc2626;"></i>硬错字</span>
              <span><i class="hl-dot" style="background:#fde68a;border-bottom:2px solid #d97706;"></i>语境</span>
              <span><i class="hl-dot" style="background:#bae6fd;border-bottom:2px solid #0284c7;"></i>法条</span>
              <span><i class="hl-dot" style="background:#fbcfe8;border-bottom:2px solid #db2777;"></i>矛盾</span>
            </div>
          </div>
          <button class="btn btn-sm" @click="toggleRawHtmlDebug">
            {{ showRawHtmlDebug ? '切回编辑高亮视图' : '底层 HTML 调试' }}
          </button>
        </div>

        <!-- 底层原始 HTML 调试框（仅开发调试验证 NoteHtmlParser 时手动展开） -->
        <div v-if="showRawHtmlDebug">
          <p class="muted">高级调试模式：可直接粘贴含 &lt;b&gt;/&amp;nbsp; 的原始富文本段落验证后端 NoteHtmlParser 清洗能力：</p>
          <textarea class="textarea mono" rows="12" v-model="editableSegmentsText" @input="markAllDirty"></textarea>
        </div>

        <!-- 常驻可编辑 + 镜像高亮层叠笔录正文区：所见即所得，无需切换只读/编辑态 -->
        <div v-else>
          <div
            v-for="(row, rIdx) in editableRows"
            :key="row.qaId"
            :id="'qa-line-' + row.qaId"
            class="note-line"
            :class="[row.qaRole === 'Q' ? 'q' : 'a', { focused: isLineFocused(row.qaId) }]"
          >
            <div class="note-meta">
              <div style="display:flex;gap:6px;align-items:center;">
                <span class="mono"><strong>{{ row.qaId }}</strong></span>
                <select class="select" style="padding:1px 6px;font-size:11px;" v-model="row.qaRole" @change="markRowDirty(row.qaId)">
                  <option value="Q">讯问/询问（问）</option>
                  <option value="A">被讯问人答复（答）</option>
                </select>
                <span class="mono">{{ row.dataTime }}</span>
                <span v-if="dirtyQaIds.has(row.qaId)" class="badge badge-amber" style="padding:0 6px;font-size:10px;">已改待保存</span>
              </div>
              <button class="btn btn-sm btn-danger" style="padding:1px 6px;font-size:11px;" @click="removeQaRow(rIdx)">删除</button>
            </div>

            <div class="note-editor-stack">
              <div class="note-highlight-backdrop" aria-hidden="true" v-html="renderHighlightedLine(row)"></div>
              <textarea
                class="note-editor-textarea"
                rows="1"
                spellcheck="false"
                v-model="row.plainText"
                @input="markRowDirty(row.qaId)"
                placeholder="直接在此录入或修改问/答内容，完成后点击上方「保存」落盘并触发分析..."
              ></textarea>
            </div>
          </div>
          <p class="muted" v-if="editableRows.length === 0">当前笔录暂无问答行，可点击上方「+ 新增「问」行」开始录入。</p>
        </div>
      </template>
      <p class="muted" v-else>请选择一份您有权访问的审讯笔录，或切换顶部民警身份后重试。</p>
    </div>

    <!-- 右侧：6 大分析结果子 Tab -->
    <div class="card">
      <div class="sub-tabs">
        <button class="sub-tab" :class="{ active: analyzeSubTab === 'qc' }" @click="analyzeSubTab = 'qc'">质检纠正 ({{ analyzeState.qcItems.length }})</button>
        <button class="sub-tab" :class="{ active: analyzeSubTab === 'elements' }" @click="analyzeSubTab = 'elements'">六要素/事实卡 ({{ analyzeState.elements.length }})</button>
        <button class="sub-tab" :class="{ active: analyzeSubTab === 'conflicts' }" @click="analyzeSubTab = 'conflicts'">矛盾分析 ({{ analyzeState.conflicts.length }})</button>
        <button class="sub-tab" :class="{ active: analyzeSubTab === 'sentencing' }" @click="analyzeSubTab = 'sentencing'">智能量裁</button>
        <button class="sub-tab" :class="{ active: analyzeSubTab === 'l3' }" @click="analyzeSubTab = 'l3'">追问 &amp; 8章报告</button>
        <button class="sub-tab" :class="{ active: analyzeSubTab === 'trace' }" @click="analyzeSubTab = 'trace'">Trace / Cache ({{ analyzeState.traces.length }})</button>
      </div>

      <!-- 子 Tab 1：L0+L1 质检纠正与人工处置/误报回流 -->
      <div v-if="analyzeSubTab === 'qc'">
        <div v-if="analyzeState.triggeredContextRules.length" class="status-banner info">
          <span>L0 AC自动机按需触发语境规则：{{ analyzeState.triggeredContextRules.map(r => r.triggerWord + '→' + r.suggestWord).join('、') }}</span>
        </div>
        <div
          v-for="item in analyzeState.qcItems"
          :key="item.resultId || (item.qaId + item.wrongText)"
          class="item-card"
          @click="focusRange(item.qaId, item.startOffset, item.endOffset)"
        >
          <div class="item-top">
            <div>
              <span class="badge" :class="qcBadgeClass(item.checkType)">{{ qcTypeLabel(item.checkType) }}</span>
              <strong style="margin-left:6px;">{{ item.wrongText }} → {{ item.suggestText }}</strong>
            </div>
            <span class="mono muted">{{ item.qaId }} [{{ item.startOffset }},{{ item.endOffset }}] {{ item.locateLevel }}</span>
          </div>
          <div class="muted">{{ item.reason }}</div>
          <div v-if="item.verifiedLawId" class="quote-box">
            权威法条反查通过：<span class="badge badge-green">{{ item.verifiedLawId }}</span> 《{{ item.verifiedLawName }}》{{ item.verifiedArticleNo }}
          </div>
          <div class="toolbar" style="margin-top:8px;margin-bottom:0;" @click.stop>
            <span class="badge" :class="item.status === 1 ? 'badge-green' : (item.status === 2 ? 'badge-gray' : 'badge-amber')">
              {{ item.status === 2 ? '已忽略' : '待处理' }}
            </span>
            <button class="btn btn-sm btn-primary" :disabled="saving || disposing" @click="adoptQcItem(item)">采纳并替换</button>
            <button class="btn btn-sm" :disabled="disposing || item.status === 2" @click="disposeItem(item, 2, false)">忽略（写Redis指纹）</button>
            <button class="btn btn-sm" :disabled="disposing || item.status === 2" @click="disposeItem(item, 2, true)">误报回流Eval</button>
          </div>
        </div>
        <p class="muted" v-if="analyzeState.qcItems.length === 0">点击左侧分析按钮运行 L0 AC 自动机 + L1 三路质检。</p>
      </div>

      <!-- 子 Tab 2：L1 六要素覆盖检查表 & 结构化事实卡 -->
      <div v-if="analyzeSubTab === 'elements'">
        <table class="table" v-if="analyzeState.elements.length">
          <thead>
            <tr><th>大类</th><th>检查项</th><th>必填</th><th>覆盖状态</th><th>证据行</th></tr>
          </thead>
          <tbody>
            <tr v-for="el in analyzeState.elements" :key="el.elementCode" style="cursor:pointer;" @click="focusRange(el.qaId, el.startOffset, el.endOffset)">
              <td>{{ el.parentCode }} {{ el.parentName }}</td>
              <td>{{ el.elementName }}</td>
              <td><span class="badge" :class="el.isRequired ? 'badge-red' : 'badge-gray'">{{ el.isRequired ? '必填' : '选填' }}</span></td>
              <td>
                <span class="badge" :class="el.coverStatus === 2 ? 'badge-green' : (el.coverStatus === 1 ? 'badge-amber' : 'badge-red')">
                  {{ el.coverStatus === 2 ? '完整覆盖' : (el.coverStatus === 1 ? '部分覆盖' : '未覆盖') }}
                </span>
              </td>
              <td class="mono">{{ el.qaId }} {{ el.quote ? ('「' + el.quote.slice(0, 22) + '」') : '' }}</td>
            </tr>
          </tbody>
        </table>
        <div v-if="analyzeState.factCard && analyzeState.factCard.facts" style="margin-top:14px;">
          <h4 style="margin:0 0 8px;">结构化事实卡（已双写 ES + Redis 2h，并旁路触发 Neo4j 图谱重建）</h4>
          <div v-for="(f, idx) in analyzeState.factCard.facts" :key="idx" class="quote-box">
            <strong>[{{ f.dim }}]</strong> {{ f.value }} <span class="mono muted">({{ f.qaId }})</span>
          </div>
        </div>
      </div>

      <!-- 子 Tab 3：L2 笔录内/跨笔录供述矛盾分析 -->
      <div v-if="analyzeSubTab === 'conflicts'">
        <div
          v-for="c in analyzeState.conflicts"
          :key="c.resultId || c.summary"
          class="item-card"
          @click="focusConflict(c, 'A')"
        >
          <div class="item-top">
            <div>
              <span class="badge badge-red">{{ c.subType }} · 风险L{{ c.riskLevel }}</span>
              <strong style="margin-left:6px;">{{ c.summary }}</strong>
            </div>
            <span class="badge" :class="c.status === 1 ? 'badge-green' : (c.status === 2 ? 'badge-gray' : 'badge-amber')">
              {{ c.status === 1 ? '已采纳' : (c.status === 2 ? '已忽略' : '待核实') }}
            </span>
          </div>
          <div class="quote-box" style="cursor:pointer;" title="点击滚动定位供述 A（并同时双侧高亮）" @click.stop="focusConflict(c, 'A')">
            <strong>供述 A ({{ c.qaIdA }})：</strong>{{ c.quoteA }}
          </div>
          <div
            class="quote-box"
            v-if="c.quoteB"
            :style="{ cursor: isSameDocConflictSideB(c) ? 'pointer' : 'default' }"
            :title="isSameDocConflictSideB(c) ? '点击滚动定位本篇对照 B（并同时双侧高亮）' : '来自同案其他笔录'"
            @click.stop="focusConflict(c, 'B')"
          >
            <strong>对照 B ({{ c.docIdB }} {{ c.qaIdB }}{{ isSameDocConflictSideB(c) ? ' · 本篇双侧高亮' : ' · 跨笔录' }})：</strong>{{ c.quoteB }}
          </div>
          <div class="toolbar" style="margin-top:6px;margin-bottom:0;" @click.stop>
            <button class="btn btn-sm" :disabled="disposing || c.status === 1" @click="disposeItem(c, 1, false)">确认矛盾</button>
            <button class="btn btn-sm" :disabled="disposing || c.status === 2" @click="disposeItem(c, 2, false)">忽略（下次锚点+向量去重继承）</button>
          </div>
        </div>
        <p class="muted" v-if="analyzeState.conflicts.length === 0">暂无矛盾输出（自动保存增量不足50字时跳过L2）。</p>
      </div>

      <!-- 子 Tab 4：L2-B 智能量裁建议与权威法条原文反查 -->
      <div v-if="analyzeSubTab === 'sentencing'">
        <div v-if="!analyzeState.sentencing" class="muted">等待 L2-B 智能量裁执行...</div>
        <div v-else-if="analyzeState.sentencing.skipped" class="status-banner info">
          <span>已触发 Java 侧业务门控短路（0 GPU 消耗）：{{ analyzeState.sentencing.skipReason }}</span>
        </div>
        <div v-else>
          <div class="quote-box"><strong>案情摘要：</strong>{{ analyzeState.sentencing.caseSummary }}</div>
          <div class="quote-box"><strong>要素完整度提示：</strong>{{ analyzeState.sentencing.completeness }}</div>
          <div class="status-banner ok"><span><strong>量裁参考建议：</strong>{{ analyzeState.sentencing.suggestion }}</span></div>
          <div v-if="analyzeState.sentencing.verifiedLawId" class="item-card">
            <div class="item-top">
              <strong>服务端 law_id 原文反查通过</strong>
              <span class="badge badge-green">{{ analyzeState.sentencing.verifiedLawId }}</span>
            </div>
            <div class="muted">《{{ analyzeState.sentencing.verifiedLawName }}》{{ analyzeState.sentencing.verifiedArticleNo }}</div>
            <div class="quote-box">{{ analyzeState.sentencing.verifiedFullText }}</div>
          </div>
          <div v-else class="status-banner danger"><span>模型引用的法律依据未通过现行法条库原文反查，已自动剥离防幻觉。</span></div>
        </div>
      </div>

      <!-- 子 Tab 5：L3-A 追问建议 & L3-B 八章分析报告 -->
      <div v-if="analyzeSubTab === 'l3'">
        <h4 style="margin:0 0 8px;">L3-A 审讯追问建议（融合缺失要素 + 矛盾 + 他方事实）</h4>
        <div v-for="(s, idx) in analyzeState.suggestions" :key="idx" class="item-card">
          <span class="badge badge-blue">{{ s.targetType }}</span>
          <strong style="margin-left:6px;">{{ s.question }}</strong>
          <div class="muted" style="margin-top:4px;">依据：{{ s.reason }}</div>
        </div>
        <div v-if="analyzeState.report && !analyzeState.report.skipped" style="margin-top:14px;">
          <h4 style="margin:0 0 8px;">L3-B 八章分析报告（仅第3/7章由模型生成，其余6章程序确定性直拼）</h4>
          <template v-if="analyzeState.report.fullEightChapters">
            <div class="quote-box">
              <strong>第1章 案件与审讯基础信息：</strong><br />
              案号：{{ analyzeState.report.fullEightChapters.ch1_basicInfo?.caseNo }} ·
              案名：{{ analyzeState.report.fullEightChapters.ch1_basicInfo?.caseName }} ·
              被讯问/询问人：{{ analyzeState.report.fullEightChapters.ch1_basicInfo?.personName }}
            </div>
            <div class="quote-box">
              <strong>第2章 六要素覆盖概览：</strong>
              已完整覆盖 {{ (analyzeState.report.fullEightChapters.ch2_elementMatrix || []).filter(e => e.coverStatus === 2).length }} /
              {{ (analyzeState.report.fullEightChapters.ch2_elementMatrix || []).length }} 项
              （未覆盖 {{ (analyzeState.report.fullEightChapters.ch2_elementMatrix || []).filter(e => e.coverStatus === 0).length }} 项）
            </div>
            <div class="quote-box"><strong>第3章 案件脉络梳理（LLM）：</strong><br />{{ analyzeState.report.chapter3Timeline }}</div>
            <div class="quote-box">
              <strong>第4章 结构化事实摘要：</strong>
              <div v-for="(f, fi) in (analyzeState.report.fullEightChapters.ch4_factCard || [])" :key="fi">
                · [{{ f.dim }}] {{ f.value }} ({{ f.qaId }})
              </div>
            </div>
            <div class="quote-box">
              <strong>第5章 供述矛盾汇总：</strong>
              <span v-if="!(analyzeState.report.fullEightChapters.ch5_conflicts || []).length">未发现实质供述矛盾</span>
              <div v-for="(cf, ci) in (analyzeState.report.fullEightChapters.ch5_conflicts || [])" :key="ci">
                · [{{ cf.subType }}·L{{ cf.riskLevel }}] {{ cf.summary }}
              </div>
            </div>
            <div class="quote-box">
              <strong>第6章 智能量裁参考：</strong><br />
              {{ analyzeState.report.fullEightChapters.ch6_sentencing?.skipped
                ? ('已门控跳过：' + analyzeState.report.fullEightChapters.ch6_sentencing?.skipReason)
                : (analyzeState.report.fullEightChapters.ch6_sentencing?.suggestion || '无') }}
            </div>
            <div class="quote-box"><strong>第7章 下一步侦查建议（LLM）：</strong><br />{{ analyzeState.report.chapter7NextSteps }}</div>
            <div class="quote-box muted"><strong>第8章 合规声明：</strong>{{ analyzeState.report.fullEightChapters.ch8_disclaimer }}</div>
          </template>
          <template v-else>
            <div class="quote-box"><strong>第3章 案件脉络梳理：</strong><br />{{ analyzeState.report.chapter3Timeline }}</div>
            <div class="quote-box"><strong>第7章 下一步侦查建议：</strong><br />{{ analyzeState.report.chapter7NextSteps }}</div>
          </template>
        </div>
      </div>

      <!-- 子 Tab 6：全链路模型调用 Trace 与 Prefix Caching 命中率监控 -->
      <div v-if="analyzeSubTab === 'trace'">
        <table class="table" v-if="analyzeState.traces.length">
          <thead>
            <tr><th>阶段</th><th>模型</th><th>思考</th><th>Prompt / Cached (命中率)</th><th>推理Token</th><th>耗时</th></tr>
          </thead>
          <tbody>
            <tr v-for="(t, i) in analyzeState.traces" :key="i">
              <td class="mono">{{ t.stage }}</td>
              <td class="mono">{{ t.model }}</td>
              <td><span class="badge" :class="t.thinkingEnabled ? 'badge-amber' : 'badge-gray'">{{ t.thinkingEnabled ? 'ON' : 'OFF' }}</span></td>
              <td class="mono">
                {{ t.promptTokens }} / <strong>{{ t.cachedTokens }}</strong>
                <span class="badge badge-green" v-if="t.promptTokens > 0">{{ Math.round(t.cachedTokens * 100 / t.promptTokens) }}%</span>
              </td>
              <td class="mono">{{ t.reasoningTokens }}</td>
              <td class="mono">{{ t.costMs }}ms</td>
            </tr>
          </tbody>
        </table>
        <div v-for="(t, i) in analyzeState.traces.filter(x => x.reasoningPreview)" :key="'r' + i" class="quote-box" style="margin-top:8px;">
          <strong>{{ t.stage }} 深度思考流片段：</strong><br />{{ t.reasoningPreview }}
        </div>
        <p class="muted" v-if="analyzeState.traces.length === 0">运行分析后此处实时展示各层模型耗时、Prefix Caching 真实 cached_tokens 命中率与思考过程。</p>
      </div>
    </div>

    <!-- 打印签字强拦截弹窗 -->
    <div v-if="printModal.visible" class="modal-mask" @click.self="printModal.visible = false">
      <div class="modal-box">
        <h3 style="margin-top:0;">
          {{ printModal.data.blocked ? '⛔ 打印签字合规强拦截' : (printModal.data.forceAllowed ? '⚠️ 已记录审计并特批放行' : '✅ 打印签字合规放行') }}
        </h3>
        <p>{{ printModal.data.reason }}</p>
        <div v-if="printModal.data.unresolvedStrictTypos?.length" class="quote-box">
          <strong>未处置红线硬错字（{{ printModal.data.unresolvedStrictTypos.length }} 处）：</strong>
          <div v-for="(t, ti) in printModal.data.unresolvedStrictTypos" :key="ti" class="mono">
            · {{ t.qaId }}：「{{ t.wrongText }}」→「{{ t.suggestText }}」
          </div>
        </div>
        <div v-if="printModal.data.missingRequiredElements?.length" class="quote-box">
          <strong>缺失必填法定要素（{{ printModal.data.missingRequiredElements.length }} 项）：</strong>
          <div v-for="(el, ei) in printModal.data.missingRequiredElements" :key="ei">
            · [{{ el.parentName }}] {{ el.elementName }}
          </div>
        </div>
        <div v-if="printModal.data.blocked" style="margin-top:10px;">
          <label class="muted">若确需特殊强制打印，请填写审计说明（必填，将持久化写入 lg_print_audit）：</label>
          <input class="input" style="width:100%;margin:8px 0 8px;" v-model="printModal.remark" placeholder="例：已核实嫌疑人原话口误并当场宣读确认" />
          <div v-if="printModal.error" class="status-banner danger" style="margin-bottom:8px;"><span>{{ printModal.error }}</span></div>
        </div>
        <div class="toolbar" style="justify-content:flex-end;margin-bottom:0;">
          <button class="btn" @click="printModal.visible = false">关闭</button>
          <button v-if="printModal.data.blocked" class="btn btn-danger" @click="runPrintCheck(true)">记录审计并强制放行</button>
        </div>
      </div>
    </div>
  </section>
</template>
