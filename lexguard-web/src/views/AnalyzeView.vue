<script setup>
import { ref, reactive, computed, onMounted, onUnmounted, nextTick } from 'vue';
import { apiJson, jwtToken, resolveApiUrl } from '../api/client';

const emit = defineEmits(['refresh-status']);

const inquestList = ref([]);
const selectedInquestId = ref('');
const currentInquest = ref(null);
const editRawMode = ref(false);
const editableSegmentsText = ref('');
const analyzing = ref(false);
const analyzeSubTab = ref('qc');
const analyzeBanner = reactive({ type: 'info', text: '' });
const focusedHighlight = ref(null);
let currentSse = null;

const analyzeState = reactive({
  clientId: '',
  parsedLines: [],
  qcItems: [],
  triggeredContextRules: [],
  elements: [],
  factCard: null,
  conflicts: [],
  sentencing: null,
  suggestions: [],
  report: null,
  traces: []
});

const displayLines = computed(() => {
  if (analyzeState.parsedLines.length > 0) return analyzeState.parsedLines;
  return currentInquest.value?.parsedLines || [];
});

async function loadInquests() {
  try {
    inquestList.value = await apiJson('/api/inquest/list');
    if (inquestList.value.length > 0 && !selectedInquestId.value) {
      selectedInquestId.value = inquestList.value[0].inquestId;
      await loadInquestDetail();
    }
  } catch (err) {
    console.warn('加载笔录列表(8083)失败:', err.message);
  }
}

async function loadInquestDetail() {
  if (!selectedInquestId.value) return;
  currentInquest.value = await apiJson('/api/inquest/' + selectedInquestId.value);
  editableSegmentsText.value = (currentInquest.value.noteSegments || []).join('\n');
  resetAnalyzeState();
}

function resetAnalyzeState() {
  if (currentSse) {
    currentSse.close();
    currentSse = null;
  }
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
  focusedHighlight.value = null;
  analyzeBanner.text = '';
}

function currentSegmentsPayload() {
  return editableSegmentsText.value.split('\n').map(s => s.trim()).filter(Boolean);
}

async function triggerAnalysis(triggerType) {
  if (!selectedInquestId.value) return;
  resetAnalyzeState();
  analyzing.value = true;
  editRawMode.value = false;
  analyzeBanner.type = 'info';
  analyzeBanner.text = '正在触发 4 层审讯分析流水线，等待 SSE 渐进推送...';

  try {
    const res = await apiJson('/api/analyze/trigger', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        inquestId: selectedInquestId.value,
        triggerType,
        noteSegments: currentSegmentsPayload()
      })
    });
    analyzeState.clientId = res.clientId;
    const sseUrl = resolveApiUrl(`/api/analyze/sse/${encodeURIComponent(res.clientId)}?token=${encodeURIComponent(jwtToken.value)}`);
    currentSse = new EventSource(sseUrl);

    currentSse.addEventListener('NOTE_PARSED', e => {
      const d = JSON.parse(e.data);
      analyzeState.parsedLines = d.lines || [];
      analyzeBanner.text = `已解析 ${d.lines?.length || 0} 行（共 ${d.totalChars} 字，增量 ${d.deltaChars} 字），正在执行 L0+L1...`;
    });
    currentSse.addEventListener('QC_TYPO_RULE', e => {
      const d = JSON.parse(e.data);
      analyzeState.qcItems = d.strictItems || [];
      analyzeState.triggeredContextRules = d.triggeredContextRules || [];
      analyzeBanner.text = `L0 AC 自动机 ${d.costMs}ms 检出 ${analyzeState.qcItems.length} 处硬错字，L1 三路并行分析中...`;
    });
    currentSse.addEventListener('TRACE_LOG', e => {
      analyzeState.traces.push(JSON.parse(e.data));
    });
    currentSse.addEventListener('QC_DONE', e => {
      const d = JSON.parse(e.data);
      analyzeState.qcItems = d.qcItems || [];
      analyzeState.elements = d.elements || [];
      analyzeState.factCard = d.factCard || null;
      analyzeBanner.text = 'L1 质检/要素/事实卡完成（已异步触发 Neo4j 图谱重建），正在执行 L2 深度推理...';
    });
    currentSse.addEventListener('L2_DONE', e => {
      const d = JSON.parse(e.data);
      analyzeState.conflicts = d.conflicts || [];
      analyzeState.sentencing = d.sentencing || null;
      analyzeBanner.text = `L2 完成（检出 ${analyzeState.conflicts.length} 条矛盾），正在生成 L3 追问与报告...`;
    });
    currentSse.addEventListener('FINAL_SUCCESS', e => {
      const d = JSON.parse(e.data);
      analyzeState.suggestions = d.suggestions || [];
      analyzeState.report = d.report || null;
      analyzeBanner.type = 'ok';
      analyzeBanner.text = d.skipped || d.deepLayerSkipped
        ? `分析完成（已触发增量门控：${d.reason || ''}）`
        : `4 层审讯分析全部完成！共记录 ${analyzeState.traces.length} 次模型调用 Trace。`;
      analyzing.value = false;
      if (currentSse) { currentSse.close(); currentSse = null; }
      emit('refresh-status');
    });
    currentSse.addEventListener('QUEUED_MERGED', e => {
      const d = JSON.parse(e.data);
      analyzeBanner.type = 'info';
      analyzeBanner.text = d.message;
      analyzing.value = false;
      if (currentSse) { currentSse.close(); currentSse = null; }
    });
    currentSse.addEventListener('ERROR', e => {
      const d = JSON.parse(e.data);
      analyzeBanner.type = 'danger';
      analyzeBanner.text = '分析出错：' + (d.message || '未知错误');
      analyzing.value = false;
      if (currentSse) { currentSse.close(); currentSse = null; }
    });
    currentSse.onerror = () => {
      if (analyzing.value) {
        analyzing.value = false;
        if (currentSse) { currentSse.close(); currentSse = null; }
      }
    };
  } catch (err) {
    analyzeBanner.type = 'danger';
    analyzeBanner.text = err.message;
    analyzing.value = false;
  }
}

function escapeHtml(str) {
  return (str || '').replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
}

function renderHighlightedLine(line) {
  const text = line.plainText || '';
  const spans = [];

  for (const item of analyzeState.qcItems) {
    if (item.qaId === line.qaId && item.status !== 2 && item.endOffset > item.startOffset) {
      const cls = item.checkType === 0 ? 'hl-strict' : (item.checkType === 3 ? 'hl-law' : 'hl-context');
      spans.push({ start: item.startOffset, end: item.endOffset, cls, tip: `${item.wrongText}→${item.suggestText}` });
    }
  }
  for (const c of analyzeState.conflicts) {
    if (c.qaIdA === line.qaId && c.status !== 2 && c.endOffsetA > c.startOffsetA) {
      spans.push({ start: c.startOffsetA, end: c.endOffsetA, cls: 'hl-conflict', tip: c.summary });
    }
  }
  if (focusedHighlight.value && focusedHighlight.value.qaId === line.qaId && focusedHighlight.value.end > focusedHighlight.value.start) {
    spans.push({ start: focusedHighlight.value.start, end: focusedHighlight.value.end, cls: 'hl-active', tip: '当前聚焦证据' });
  }
  if (spans.length === 0) return escapeHtml(text);

  spans.sort((a, b) => a.start - b.start || (b.cls === 'hl-active' ? 1 : -1));
  let html = '';
  let cursor = 0;
  for (const sp of spans) {
    const s = Math.max(0, Math.min(text.length, sp.start));
    const e = Math.max(s, Math.min(text.length, sp.end));
    if (s < cursor || e <= s) continue;
    html += escapeHtml(text.slice(cursor, s));
    html += `<span class="hl ${sp.cls}" title="${escapeHtml(sp.tip)}">${escapeHtml(text.slice(s, e))}</span>`;
    cursor = e;
  }
  html += escapeHtml(text.slice(cursor));
  return html;
}

function focusRange(qaId, start, end) {
  focusedHighlight.value = { qaId, start: start || 0, end: end || 0 };
  nextTick(() => {
    const el = document.getElementById('qa-line-' + qaId);
    if (el) el.scrollIntoView({ behavior: 'smooth', block: 'center' });
  });
}

function qcTypeLabel(t) {
  return { 0: 'L0 红线硬错字', 1: 'L1 语境错别字', 2: 'L1 口语规范建议', 3: 'L1 法条纠正' }[t] || '质检';
}
function qcBadgeClass(t) {
  return { 0: 'badge-red', 1: 'badge-amber', 2: 'badge-gray', 3: 'badge-blue' }[t] || 'badge-gray';
}

async function disposeItem(item, status, feedbackToEval) {
  if (!currentInquest.value) return;
  await apiJson('/api/analyze/dispose', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      documentId: currentInquest.value.documentId,
      resultId: item.resultId,
      fingerprint: item.fingerprint,
      status,
      feedbackToEval,
      sampleTitle: feedbackToEval ? `误报回流: ${item.wrongText || item.summary || ''}` : ''
    })
  });
  item.status = status;
}

const printModal = reactive({ visible: false, remark: '', data: {} });
async function runPrintCheck(forcePrint) {
  printModal.data = await apiJson('/api/analyze/print-check', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      inquestId: selectedInquestId.value,
      noteSegments: currentSegmentsPayload(),
      forcePrint,
      forceRemark: printModal.remark
    })
  });
  printModal.visible = true;
}

onMounted(loadInquests);
onUnmounted(() => {
  if (currentSse) {
    currentSse.close();
    currentSse = null;
  }
});
</script>

<template>
  <section class="grid-2">
    <!-- 左侧：审讯笔录原文与高亮 -->
    <div class="card">
      <div class="card-header">
        <h3 class="card-title">审讯笔录权威原文（后端唯一清洗 + 三级重定位高亮）</h3>
        <span class="badge badge-blue" v-if="currentInquest">{{ currentInquest.caseInfo?.caseType }} · {{ currentInquest.caseInfo?.caseReason }}</span>
      </div>

      <div class="toolbar">
        <select class="select" v-model="selectedInquestId" @change="loadInquestDetail" style="flex:1;min-width:220px;">
          <option v-for="inq in inquestList" :key="inq.inquestId" :value="inq.inquestId">
            {{ inq.inquestId }} | {{ inq.caseId }} {{ inq.caseName }}（{{ inq.personName }}·{{ inq.recordType }}）
          </option>
        </select>
        <button class="btn btn-sm" @click="editRawMode = !editRawMode">{{ editRawMode ? '返回高亮视图' : '编辑笔录测试增量' }}</button>
      </div>

      <div class="toolbar">
        <button class="btn" :disabled="analyzing" @click="triggerAnalysis(1)">自动保存分析 (50字门控)</button>
        <button class="btn btn-primary" :disabled="analyzing" @click="triggerAnalysis(2)">手动全量分析 (L0→L3)</button>
        <button class="btn btn-ok" :disabled="analyzing" @click="triggerAnalysis(3)">审讯结束 (含量裁+报告)</button>
        <button class="btn btn-danger" @click="runPrintCheck(false)">打印签字强拦截</button>
      </div>

      <div v-if="analyzeBanner.text" class="status-banner" :class="analyzeBanner.type">
        <span>{{ analyzeBanner.text }}</span>
        <span class="mono" v-if="analyzeState.clientId">{{ analyzeState.clientId }}</span>
      </div>

      <div v-if="editRawMode">
        <p class="muted">每行对应一条原始富文本 &lt;p&gt; 段落，修改后直接点上方分析按钮验证实时清洗与重定位：</p>
        <textarea class="textarea mono" rows="12" v-model="editableSegmentsText"></textarea>
      </div>

      <div v-else>
        <div
          v-for="line in displayLines"
          :key="line.qaId"
          :id="'qa-line-' + line.qaId"
          class="note-line"
          :class="[line.qaRole === 'Q' ? 'q' : 'a', { focused: focusedHighlight && focusedHighlight.qaId === line.qaId }]"
        >
          <div class="note-meta">
            <span class="mono"><strong>{{ line.qaId }}</strong> · {{ line.qaRole === 'Q' ? '讯问/询问' : '被讯问人答复' }}</span>
            <span>{{ line.dataTime || '' }}</span>
          </div>
          <div class="note-text" v-html="renderHighlightedLine(line)"></div>
        </div>
        <p class="muted" v-if="displayLines.length === 0">请选择一份审讯笔录。</p>
      </div>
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
              {{ item.status === 1 ? '已采纳' : (item.status === 2 ? '已忽略' : '待处理') }}
            </span>
            <button class="btn btn-sm" @click="disposeItem(item, 1, false)">采纳</button>
            <button class="btn btn-sm" @click="disposeItem(item, 2, false)">忽略（写Redis指纹）</button>
            <button class="btn btn-sm" @click="disposeItem(item, 2, true)">误报回流Eval</button>
          </div>
        </div>
        <p class="muted" v-if="analyzeState.qcItems.length === 0">点击左侧分析按钮运行 L0 AC 自动机 + L1 三路质检。</p>
      </div>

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

      <div v-if="analyzeSubTab === 'conflicts'">
        <div
          v-for="c in analyzeState.conflicts"
          :key="c.resultId || c.summary"
          class="item-card"
          @click="focusRange(c.qaIdA, c.startOffsetA, c.endOffsetA)"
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
          <div class="quote-box"><strong>供述 A ({{ c.qaIdA }})：</strong>{{ c.quoteA }}</div>
          <div class="quote-box" v-if="c.quoteB"><strong>对照 B ({{ c.docIdB }} {{ c.qaIdB }})：</strong>{{ c.quoteB }}</div>
          <div class="toolbar" style="margin-top:6px;margin-bottom:0;" @click.stop>
            <button class="btn btn-sm" @click="disposeItem(c, 1, false)">采纳矛盾</button>
            <button class="btn btn-sm" @click="disposeItem(c, 2, false)">忽略（下次锚点+向量去重继承）</button>
          </div>
        </div>
        <p class="muted" v-if="analyzeState.conflicts.length === 0">暂无矛盾输出（自动保存增量不足50字时跳过L2）。</p>
      </div>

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

      <div v-if="analyzeSubTab === 'l3'">
        <h4 style="margin:0 0 8px;">L3-A 审讯追问建议（融合缺失要素 + 矛盾 + 他方事实）</h4>
        <div v-for="(s, idx) in analyzeState.suggestions" :key="idx" class="item-card">
          <span class="badge badge-blue">{{ s.targetType }}</span>
          <strong style="margin-left:6px;">{{ s.question }}</strong>
          <div class="muted" style="margin-top:4px;">依据：{{ s.reason }}</div>
        </div>
        <div v-if="analyzeState.report && !analyzeState.report.skipped" style="margin-top:14px;">
          <h4 style="margin:0 0 8px;">L3-B 八章分析报告（仅第3/7章由模型生成，其余6章程序直拼）</h4>
          <div class="quote-box"><strong>第3章 案件脉络梳理：</strong><br />{{ analyzeState.report.chapter3Timeline }}</div>
          <div class="quote-box"><strong>第7章 下一步侦查建议：</strong><br />{{ analyzeState.report.chapter7NextSteps }}</div>
        </div>
      </div>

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
        <h3 style="margin-top:0;">{{ printModal.data.blocked ? '⛔ 打印签字合规强拦截' : '✅ 打印签字合规放行' }}</h3>
        <p>{{ printModal.data.reason }}</p>
        <div v-if="printModal.data.blocked">
          <label class="muted">若确需特殊强制打印，请填写审计说明（将持久化写入 lg_print_audit）：</label>
          <input class="input" style="width:100%;margin:8px 0 12px;" v-model="printModal.remark" placeholder="例：已核实嫌疑人原话口误并当场宣读确认" />
        </div>
        <div class="toolbar" style="justify-content:flex-end;margin-bottom:0;">
          <button class="btn" @click="printModal.visible = false">关闭</button>
          <button v-if="printModal.data.blocked" class="btn btn-danger" @click="runPrintCheck(true)">记录审计并强制放行</button>
        </div>
      </div>
    </div>
  </section>
</template>
