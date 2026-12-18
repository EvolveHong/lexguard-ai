<script setup>
/**
 * 模块 2：案件级流式智能问答 & MCP/ABAC 联调视图
 *
 * 模块职责：
 * - 通过 `fetch + ReadableStream` 消费 AI 编排服务推送的 POST SSE `BlockAssembler` 交错块事件流；
 * - 将 Markdown 正文块（`text`）与内联可折叠 MCP 工具调用卡片（`tool`）按发生时间顺序原地交错渲染；
 * - 实现智能贴底滚动跟随（用户上翻历史时不抢占滚动条）、一键通过 Redis RTopic 停止生成、权威法条原文折叠抽屉与确定性合规溯源底栏。
 *
 * 对接微服务：
 * - lexguard-ai-server（AI 编排服务）：`POST /api/qa/stream`（流式问答）、`POST /api/qa/stop`（经 RTopic 中断生成）；
 * - 后端透明链路：AI 编排服务 → 纯薄 MCP 网关透传 JWT → 业务中台 ABAC 鉴权与笔录/图谱查询 + 法律检索服务现行法条检索。
 */
import { reactive, nextTick } from 'vue';
import { apiJson, authHeaders, resolveApiUrl } from '../api/client';
import { renderMarkdown } from '../utils/markdown';

defineProps({
  /** 由 App.vue 传入的当前模拟民警角色文案，用于在标题栏提示生效的 ABAC 身份 */
  roleLabel: { type: String, default: '' }
});
/** 问答结束或异常收口后通知父组件刷新顶部 GPU 配额池状态 */
const emit = defineEmits(['refresh-status']);

// ==================== 会话与流式消息列表状态 ====================
const qaState = reactive({
  /** 本页多轮对话会话 ID（随机生成，用于后端隔离多轮对话记忆） */
  sessionId: 'SES_' + Math.random().toString(36).slice(2, 10),
  /** 当前绑定的焦点案件 ID（留空表示纯法条/程序咨询，不绑定具体案件） */
  caseId: 'C001',
  /** 底部输入框当前提问草稿 */
  question: '',
  /** 是否有流式回答正在输出（用于互斥防重发与启用停止按钮） */
  streaming: false,
  /** 当前活跃流的后端 streamId（用于点击「停止生成」时精确广播 RTopic 取消信号） */
  streamId: '',
  /** 历史问答消息列表（user 气泡 + ai 交错块时间线消息） */
  messages: []
});

// ==================== 智能滚动跟随机制 ====================
/**
 * 判断问答消息容器是否处于接近底部位置（距底 < 96px）。
 * 这样在流式吐字期间，若用户主动向上滚动查看历史工具返回或前文，页面不会强行把滚动条拉回底部。
 */
function isNearBottom() {
  const box = document.getElementById('qa-scroll-box');
  if (!box) return true;
  return box.scrollHeight - box.scrollTop - box.clientHeight < 96;
}

/**
 * 滚动消息容器到底部：
 * - force=true（用户刚发送新提问时）：无条件贴底；
 * - force=false（流式增量事件到达时）：仅当用户本就在底部附近才自动跟随。
 */
function scrollToBottom(force = false) {
  const shouldScroll = force || isNearBottom();
  if (!shouldScroll) return;
  nextTick(() => {
    const box = document.getElementById('qa-scroll-box');
    if (box) box.scrollTop = box.scrollHeight;
  });
}

// ==================== MCP 工具状态与合规底栏样式映射 ====================
/** MCP 工具执行状态转右上角徽章语义色（RUNNING 蓝 / OK 绿 / EMPTY 琥珀 / BLOCKED|ERROR 红） */
function toolStatusBadgeClass(status) {
  if (status === 'RUNNING') return 'badge-blue';
  if (status === 'OK') return 'badge-green';
  if (status === 'EMPTY') return 'badge-amber';
  if (status === 'BLOCKED' || status === 'ERROR') return 'badge-red';
  return 'badge-gray';
}

/** MCP 工具状态转内联卡片左边框/底色状态类 */
function toolStatusCardClass(status) {
  if (status === 'RUNNING') return 'status-running';
  if (status === 'OK') return 'status-ok';
  if (status === 'EMPTY') return 'status-empty';
  if (status === 'BLOCKED' || status === 'ERROR') return 'status-blocked';
  return '';
}

/** MCP 工具状态枚举转中文展示文案（直观区分正常命中、未收录与 ABAC 越权拦截） */
function toolStatusLabel(status) {
  if (status === 'RUNNING') return '执行中...';
  if (status === 'OK') return '命中返回';
  if (status === 'EMPTY') return '0 条/未收录';
  if (status === 'BLOCKED') return 'ABAC 拦截';
  if (status === 'ERROR') return '调用异常';
  return status || '';
}

/** 合规溯源底栏等级样式映射（现行法条已核验 / 法典未收录 / 未验证引用告警 / 普通咨询） */
function complianceBarClass(level) {
  if (level === 'VERIFIED_LAW') return 'level-verified';
  if (level === 'LAW_UNINDEXED') return 'level-unindexed';
  if (level === 'UNVERIFIED_CITATION') return 'level-alert';
  return 'level-general';
}

/** 将工具入参/返回 JSON 字符串格式化为 2 空格缩进，非合法 JSON 时安全原样返回 */
function prettyJson(str) {
  if (!str) return '';
  try {
    return JSON.stringify(JSON.parse(str), null, 2);
  } catch (_) {
    return str;
  }
}

// ==================== BlockAssembler 交错块流装配辅助 ====================
/**
 * 按后端 `blockId` 查找或按需创建响应式 Markdown 正文块。
 * 当一轮问答中穿插多次工具调用时，前后多段正文各自拥有独立 `blockId`，
 * 从而按发生顺序与 `tool` 卡片交错排列，而不是挤在同一个文本框内。
 */
function findOrCreateTextBlock(aiMsg, blockId, step) {
  let blk = aiMsg.blocks.find(b => b.type === 'text' && b.blockId === blockId);
  if (!blk) {
    blk = reactive({
      type: 'text',
      blockId: blockId || ('txt_' + (aiMsg.blocks.length + 1)),
      step: step || 1,
      content: '',
      streaming: true
    });
    aiMsg.blocks.push(blk);
  }
  return blk;
}

/** 汇总单条 AI 消息中全部正文块的累计字符数，作为流中断或兜底统计的字数来源 */
function computeTotalChars(aiMsg) {
  return aiMsg.blocks
    .filter(b => b.type === 'text')
    .reduce((acc, b) => acc + (b.content ? b.content.length : 0), 0);
}

/**
 * 发起案件级流式智能问答并手动解析 POST SSE `BlockAssembler` 事件流。
 *
 * 技术选型说明：
 * - 不使用原生 `EventSource`，因为问答接口需要 `POST` 提交 JSON 问题体并通过 `Authorization` 请求头传递 JWT；
 * - 改用 `fetch` + `resp.body.getReader()` + `TextDecoder({ stream: true })` 逐块读取字节流，
 *   配合行缓冲 `buf` 处理任意 TCP 分片边界，按标准 SSE `event:` / `data:` 协议驱动界面状态机。
 */
async function sendQaStream() {
  const q = qaState.question.trim();
  if (!q || qaState.streaming) return;

  // 追加用户气泡与一条运行态 AI 占位消息
  qaState.messages.push({ role: 'user', text: q });
  const startedAt = Date.now();
  const aiMsg = reactive({
    role: 'ai',
    running: true,
    liveStatus: '正在连接智能问答流...',
    authorizedUser: '',      // 后端鉴权通过的民警身份标签
    mcpToolsLoaded: null,    // 本轮从 MCP 网关发现加载的工具数量
    streamId: '',            // 本次流式会话 ID
    firstTokenMs: null,      // 首字/首事件延迟 TTFT（毫秒）
    totalMs: null,           // 端到端总耗时（毫秒）
    charLength: null,        // 最终正文总字数
    totalSteps: null,        // Agent 推理迭代总步数
    toolCallCount: 0,        // 本轮累计触发的 MCP 工具调用次数
    stopped: false,          // 是否被用户手动中止
    sourcesExpanded: false,  // 底部「检索依据」法条原文抽屉展开态
    blocks: [],              // 按时间顺序交错排布的块序列（type: 'text' | 'tool'）
    retrievedLaws: [],       // turn_done 附带的权威现行法条原文列表
    compliance: null         // turn_done 附带的确定性合规溯源结论
  });
  qaState.messages.push(aiMsg);
  qaState.question = '';
  qaState.streaming = true;
  qaState.streamId = '';
  scrollToBottom(true);

  try {
    const resp = await fetch(resolveApiUrl('/api/qa/stream'), {
      method: 'POST',
      headers: authHeaders({ 'Content-Type': 'application/json' }),
      body: JSON.stringify({
        sessionId: qaState.sessionId,
        caseId: qaState.caseId,
        question: q
      })
    });
    // HTTP 级错误或无流体响应时直接写入提示块并退出
    if (!resp.ok || !resp.body) {
      aiMsg.blocks.push(reactive({
        type: 'text',
        blockId: 'http_err_' + aiMsg.blocks.length,
        step: 0,
        content: `> **流式请求失败**：HTTP ${resp.status}`,
        streaming: false
      }));
      return;
    }

    const reader = resp.body.getReader();
    const decoder = new TextDecoder('utf-8');
    // 跨分片残余行缓冲，防止单条 SSE JSON 被 TCP 拆包截断
    let buf = '';
    let currentEvent = 'message';

    while (true) {
      const { value, done } = await reader.read();
      if (done) break;
      buf += decoder.decode(value, { stream: true });
      const lines = buf.split('\n');
      // 最后一段可能尚未收到换行符，留在 buf 中等待下一个分片拼接
      buf = lines.pop() || '';
      for (const rawLine of lines) {
        const line = rawLine.trimEnd();
        if (line.startsWith('event:')) {
          currentEvent = line.slice(6).trim();
        } else if (line.startsWith('data:')) {
          const payload = line.slice(5).trim();
          if (!payload) continue;
          try {
            const obj = JSON.parse(payload);
            if (currentEvent === 'turn_start') {
              // 1. 回合开始：锁定 streamId（供停止按钮使用）、展示已鉴权民警及已挂载 MCP 工具数
              qaState.streamId = obj.streamId;
              aiMsg.streamId = obj.streamId || '';
              aiMsg.authorizedUser = obj.authorizedUser || '';
              aiMsg.mcpToolsLoaded = obj.mcpToolsLoaded ?? 0;
              aiMsg.liveStatus = '已鉴权，正在分析问题并决策办案工具...';
            } else if (currentEvent === 'block_start') {
              // 2. 新正文块开启：按 blockId 创建 Markdown 容器并记录首次输出 TTFT
              if (obj.type === 'text') {
                findOrCreateTextBlock(aiMsg, obj.blockId, obj.step);
                if (aiMsg.firstTokenMs == null) {
                  aiMsg.firstTokenMs = Date.now() - startedAt;
                }
                aiMsg.liveStatus = '正在流式生成分析...';
              }
            } else if (currentEvent === 'block_delta') {
              // 3. 正文块增量吐字：按 blockId 追加 Markdown 增量片段
              const blk = findOrCreateTextBlock(aiMsg, obj.blockId, obj.step);
              if (obj.delta) {
                if (aiMsg.firstTokenMs == null) {
                  aiMsg.firstTokenMs = Date.now() - startedAt;
                }
                blk.content += obj.delta;
              }
            } else if (currentEvent === 'block_stop') {
              // 4. 正文块收口：移除当前块的流式打字光标样式
              const blk = aiMsg.blocks.find(b => b.type === 'text' && b.blockId === obj.blockId);
              if (blk) blk.streaming = false;
            } else if (currentEvent === 'tool_use_start') {
              // 5. MCP 工具开始执行：原地追加 RUNNING 态折叠卡片，记录工具名与原始入参 JSON
              if (aiMsg.firstTokenMs == null) {
                aiMsg.firstTokenMs = Date.now() - startedAt;
              }
              aiMsg.toolCallCount += 1;
              aiMsg.liveStatus = `正在调用 MCP 工具：${obj.label || obj.tool}...`;
              aiMsg.blocks.push(reactive({
                type: 'tool',
                blockId: obj.blockId || ('tc_' + aiMsg.blocks.length),
                step: obj.step || 1,
                tool: obj.tool || '',
                label: obj.label || obj.tool || '',
                argsPreview: obj.argsPreview || '',
                rawArgs: obj.rawArgs || '{}',
                status: 'RUNNING',
                durationMs: null,
                summary: '正在调用工具获取实时数据...',
                rawResult: '',
                expanded: false
              }));
            } else if (currentEvent === 'tool_use_result') {
              // 6. MCP 工具返回：按 blockId 回填状态（OK/EMPTY/BLOCKED/ERROR）、耗时、摘要与完整返回 JSON
              let toolBlk = aiMsg.blocks.find(b => b.type === 'tool' && b.blockId === obj.blockId);
              if (!toolBlk) {
                toolBlk = reactive({
                  type: 'tool',
                  blockId: obj.blockId || ('tr_' + aiMsg.blocks.length),
                  step: obj.step || 1,
                  tool: obj.tool || '',
                  label: obj.label || obj.tool || '',
                  argsPreview: '',
                  rawArgs: '',
                  status: 'OK',
                  durationMs: null,
                  summary: '',
                  rawResult: '',
                  expanded: false
                });
                aiMsg.blocks.push(toolBlk);
              }
              toolBlk.status = obj.status || 'OK';
              toolBlk.durationMs = obj.durationMs ?? null;
              toolBlk.summary = obj.summary || '';
              toolBlk.rawResult = obj.rawResult || '';
              aiMsg.liveStatus = `工具返回完成（${obj.summary || '完成'}），继续推理...`;
            } else if (currentEvent === 'turn_done') {
              // 7. 回合终结：冻结全部块、落盘遥测指标、挂载权威法条原文来源与确定性合规底栏
              aiMsg.blocks.forEach(b => { if (b.type === 'text') b.streaming = false; });
              aiMsg.running = false;
              aiMsg.liveStatus = '';
              aiMsg.totalMs = obj.totalMs ?? (Date.now() - startedAt);
              if (obj.firstTokenMs != null) {
                aiMsg.firstTokenMs = obj.firstTokenMs;
              }
              aiMsg.charLength = obj.length ?? computeTotalChars(aiMsg);
              aiMsg.totalSteps = obj.steps ?? 1;
              aiMsg.toolCallCount = obj.toolCallCount ?? aiMsg.toolCallCount;
              aiMsg.retrievedLaws = Array.isArray(obj.retrievedLaws) ? obj.retrievedLaws : [];
              aiMsg.compliance = obj.compliance || null;
            } else if (currentEvent === 'error') {
              // 8. 服务端推送显式异常事件：展示系统提示并结束运行态
              aiMsg.blocks.forEach(b => { if (b.type === 'text') b.streaming = false; });
              aiMsg.running = false;
              aiMsg.liveStatus = '';
              aiMsg.blocks.push(reactive({
                type: 'text',
                blockId: 'err_' + aiMsg.blocks.length,
                step: 0,
                content: `> **系统提示**：${obj.message || '请求异常'}`,
                streaming: false
              }));
            }
          } catch (_) {
            // 忽略心跳保活等非 JSON SSE 数据行
          }
          // 每次消费事件后执行智能跟随（仅当用户未上翻历史时贴底）
          scrollToBottom(false);
        }
      }
    }
  } catch (err) {
    aiMsg.blocks.push(reactive({
      type: 'text',
      blockId: 'net_err_' + aiMsg.blocks.length,
      step: 0,
      content: `> **流式连接中断**：${err.message}`,
      streaming: false
    }));
  } finally {
    // 统一收口：确保光标关闭、耗时/字数补齐、释放流式锁并通知顶部栏刷新 GPU 配额余量
    aiMsg.blocks.forEach(b => { if (b.type === 'text') b.streaming = false; });
    aiMsg.running = false;
    aiMsg.liveStatus = '';
    if (aiMsg.totalMs == null) {
      aiMsg.totalMs = Date.now() - startedAt;
    }
    if (aiMsg.charLength == null) {
      aiMsg.charLength = computeTotalChars(aiMsg);
    }
    qaState.streaming = false;
    emit('refresh-status');
  }
}

/**
 * 主动停止当前正在进行的流式生成：
 * 1. 先在本地立即冻结对应 AI 消息光标并打上「已手动停止」徽章，提供零延迟交互反馈；
 * 2. 调用 AI 编排服务 `/api/qa/stop` 通过 Redis RTopic 广播取消信号，及时终止后端大模型推理并归还 GPU 配额。
 */
async function stopQaStream() {
  if (!qaState.streamId) return;
  const activeMsg = qaState.messages.findLast?.(m => m.role === 'ai' && m.streamId === qaState.streamId);
  if (activeMsg) {
    activeMsg.blocks.forEach(b => { if (b.type === 'text') b.streaming = false; });
    activeMsg.stopped = true;
    activeMsg.running = false;
    activeMsg.liveStatus = '';
  }
  try {
    await apiJson('/api/qa/stop', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ streamId: qaState.streamId })
    });
  } catch (err) {
    console.warn('发送停止生成信号失败:', err.message);
  } finally {
    qaState.streaming = false;
  }
}
</script>

<template>
  <section class="card">
    <!-- 顶部标题与当前生效的 ABAC 民警身份 -->
    <div class="card-header">
      <h3 class="card-title">案件级流式智能问答（BlockAssembler 交错块流 + 纯薄 MCP 网关 + 业务中台 ABAC）</h3>
      <span class="badge badge-blue">当前身份：{{ roleLabel }}</span>
    </div>

    <!-- 焦点案件选择与 5 个典型场景快捷提问按钮 -->
    <div class="toolbar">
      <label class="muted">焦点案件：</label>
      <select class="select" v-model="qaState.caseId">
        <option value="C001">C001（城东派出所 · 张某赌博案）</option>
        <option value="C002">C002（城西派出所 · 王某盗窃案 · 切P10086可测越权拦截）</option>
        <option value="">不绑定案件（纯法条程序咨询）</option>
      </select>
      <button class="btn btn-sm" @click="qaState.question = '查一下我这个案件的审讯笔录内容，这是个什么案件？'">示例1: 查本案笔录(MCP)</button>
      <button class="btn btn-sm" @click="qaState.question = '请帮我查询 C002 城西盗窃案的入出区状态和笔录内容'">示例2: 测跨所ABAC拦截</button>
      <button class="btn btn-sm" @click="qaState.question = '张某赌博案里赌资3万和5万有哪些供述？按现行法律应该怎么处罚？'">示例3: 笔录+法条并发交错</button>
      <button class="btn btn-sm" @click="qaState.question = '查询图谱里张某和张伟的关系'">示例4: 查Neo4j图谱(MCP)</button>
      <button class="btn btn-sm" @click="qaState.question = '刑事诉讼法292条怎么理解'">示例5: 查法条(Self-Query/拒答)</button>
    </div>

    <!-- 滚动对话容器：支持智能贴底跟随，承载用户气泡与 AI 交错块时间线 -->
    <div class="qa-box" id="qa-scroll-box">
      <div v-for="(m, idx) in qaState.messages" :key="idx" class="qa-msg" :class="m.role">
        <div class="meta-line" style="margin-top:0;">
          <strong>{{ m.role === 'user' ? '民警提问' : 'LexGuard AI' }}</strong>
          <template v-if="m.role === 'ai'">
            <span v-if="m.authorizedUser" class="badge badge-blue">{{ m.authorizedUser }}</span>
            <span v-if="m.mcpToolsLoaded != null" class="badge badge-gray">MCP工具 {{ m.mcpToolsLoaded }}</span>
            <span v-if="m.totalSteps" class="badge badge-gray">{{ m.totalSteps }} 步</span>
            <span v-if="m.toolCallCount > 0" class="badge badge-amber">调用工具 {{ m.toolCallCount }} 次</span>
            <span v-if="m.firstTokenMs != null" class="badge badge-green mono">TTFT {{ m.firstTokenMs }}ms</span>
            <span v-if="m.totalMs != null" class="badge badge-gray mono">总耗时 {{ m.totalMs }}ms</span>
            <span v-if="m.stopped" class="badge badge-red">已手动停止</span>
            <span v-if="m.streamId" class="mono muted">{{ m.streamId }}</span>
          </template>
        </div>

        <!-- 用户气泡 -->
        <div v-if="m.role === 'user'" class="qa-user-text">{{ m.text }}</div>

        <!-- AI 交错块流时间线（对标 Claude Code / DeepSeek Harness：正文块与工具块按发生顺序原地交错呈现） -->
        <template v-else>
          <div class="agent-timeline">
            <template v-for="blk in m.blocks" :key="blk.blockId">
              <!-- Markdown 正文块 -->
              <div
                v-if="blk.type === 'text'"
                class="md-body"
                :class="{ 'md-streaming': blk.streaming }"
                v-html="renderMarkdown(blk.content)"
              ></div>

              <!-- 原地内联 MCP 工具调用块（默认单行紧凑折叠，点击原地展开入参/返回 JSON） -->
              <div
                v-else-if="blk.type === 'tool'"
                class="inline-tool-block"
                :class="toolStatusCardClass(blk.status)"
              >
                <div class="inline-tool-head" @click="blk.expanded = !blk.expanded">
                  <div class="inline-tool-left">
                    <span v-if="blk.status === 'RUNNING'" class="agent-pulse"></span>
                    <span v-else class="inline-tool-icon">{{ blk.status === 'OK' ? '✓' : (blk.status === 'EMPTY' ? '○' : '!') }}</span>
                    <strong class="inline-tool-label">{{ blk.label }}</strong>
                    <span class="mono muted">{{ blk.tool }}</span>
                    <span v-if="blk.argsPreview" class="inline-tool-args mono" :title="blk.argsPreview">{{ blk.argsPreview }}</span>
                  </div>
                  <div class="inline-tool-right">
                    <span class="badge" :class="toolStatusBadgeClass(blk.status)">{{ toolStatusLabel(blk.status) }}</span>
                    <span v-if="blk.durationMs != null" class="mono muted">{{ blk.durationMs }}ms</span>
                    <span class="inline-tool-caret">{{ blk.expanded ? '▾' : '▸' }}</span>
                  </div>
                </div>
                <div v-if="blk.summary" class="inline-tool-summary" @click="blk.expanded = !blk.expanded">
                  {{ blk.summary }}
                </div>
                <div v-if="blk.expanded" class="inline-tool-body">
                  <div class="muted" style="font-size:11px;">工具入参 (Arguments)：</div>
                  <pre class="agent-json-pre">{{ prettyJson(blk.rawArgs) }}</pre>
                  <template v-if="blk.rawResult">
                    <div class="muted" style="margin-top:6px;font-size:11px;">工具返回 (Tool Result)：</div>
                    <pre class="agent-json-pre">{{ prettyJson(blk.rawResult) }}</pre>
                  </template>
                </div>
              </div>
            </template>

            <!-- 实时尾部状态指示条（紧跟在当前生成位置正下方） -->
            <div v-if="m.running && m.liveStatus" class="agent-live-bar">
              <span class="agent-pulse"></span>
              <span>{{ m.liveStatus }}</span>
            </div>
          </div>

          <!-- 权威法条原文来源折叠抽屉 -->
          <div v-if="m.retrievedLaws && m.retrievedLaws.length > 0" class="agent-sources-box">
            <div class="agent-trace-header" style="color:#166534;" @click="m.sourcesExpanded = !m.sourcesExpanded">
              <span>{{ m.sourcesExpanded ? '▼' : '▶' }} 本次检索依据（现行权威法条 {{ m.retrievedLaws.length }} 条）</span>
              <span style="font-weight:400;">{{ m.sourcesExpanded ? '收起原文' : '展开对照原文' }}</span>
            </div>
            <div v-if="m.sourcesExpanded" style="margin-top:6px;">
              <div v-for="(law, li) in m.retrievedLaws" :key="law.parentId || li" class="agent-tool-card">
                <div class="item-top" style="margin-bottom:4px;">
                  <strong>《{{ law.lawName }}》{{ law.articleNo }}（{{ law.version }}）</strong>
                  <span class="badge badge-green mono">Rerank={{ Number(law.rerankScore || 0).toFixed(4) }} · 生效 {{ law.effectiveDate }}</span>
                </div>
                <div style="white-space:pre-wrap;color:#334155;">{{ law.fullText }}</div>
              </div>
            </div>
          </div>

          <!-- 确定性会话级合规溯源底栏（结构化元数据，独立于模型正文与记忆） -->
          <div v-if="m.compliance" class="compliance-bar" :class="complianceBarClass(m.compliance.level)">
            <span class="compliance-badge">{{ m.compliance.badge }}</span>
            <span>{{ m.compliance.message }}</span>
          </div>
        </template>
      </div>

      <div v-if="qaState.messages.length === 0" class="muted">
        提示：点击上方快捷示例，或在顶部下拉框切换「城东民警 P10086」与「市局法制审核员 P90001」对比访问 C002 的真实 ABAC 权限效果。
      </div>
    </div>

    <!-- 底部提问输入框与流式发送 / RTopic 中断控制栏 -->
    <div class="toolbar" style="margin-bottom:0;">
      <input
        class="input"
        style="flex:1;"
        v-model="qaState.question"
        @keyup.enter="sendQaStream"
        placeholder="输入案情或法律问题（按时间顺序交错呈现 Markdown 正文与内联 MCP 工具块）..."
      />
      <button class="btn btn-primary" :disabled="qaState.streaming" @click="sendQaStream">流式发送</button>
      <button class="btn btn-danger" :disabled="!qaState.streaming" @click="stopQaStream">停止生成 (RTopic)</button>
    </div>
  </section>
</template>
