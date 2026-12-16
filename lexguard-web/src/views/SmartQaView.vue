<script setup>
import { reactive, nextTick } from 'vue';
import { apiJson, authHeaders, resolveApiUrl } from '../api/client';
import { renderMarkdown } from '../utils/markdown';

defineProps({
  roleLabel: { type: String, default: '' }
});
const emit = defineEmits(['refresh-status']);

const qaState = reactive({
  sessionId: 'SES_' + Math.random().toString(36).slice(2, 10),
  caseId: 'C001',
  question: '',
  streaming: false,
  streamId: '',
  messages: []
});

function isNearBottom() {
  const box = document.getElementById('qa-scroll-box');
  if (!box) return true;
  return box.scrollHeight - box.scrollTop - box.clientHeight < 96;
}

function scrollToBottom(force = false) {
  const shouldScroll = force || isNearBottom();
  if (!shouldScroll) return;
  nextTick(() => {
    const box = document.getElementById('qa-scroll-box');
    if (box) box.scrollTop = box.scrollHeight;
  });
}

function toolStatusBadgeClass(status) {
  if (status === 'RUNNING') return 'badge-blue';
  if (status === 'OK') return 'badge-green';
  if (status === 'EMPTY') return 'badge-amber';
  if (status === 'BLOCKED' || status === 'ERROR') return 'badge-red';
  return 'badge-gray';
}

function toolStatusCardClass(status) {
  if (status === 'RUNNING') return 'status-running';
  if (status === 'OK') return 'status-ok';
  if (status === 'EMPTY') return 'status-empty';
  if (status === 'BLOCKED' || status === 'ERROR') return 'status-blocked';
  return '';
}

function toolStatusLabel(status) {
  if (status === 'RUNNING') return '执行中...';
  if (status === 'OK') return '命中返回';
  if (status === 'EMPTY') return '0 条/未收录';
  if (status === 'BLOCKED') return 'ABAC 拦截';
  if (status === 'ERROR') return '调用异常';
  return status || '';
}

function complianceBarClass(level) {
  if (level === 'VERIFIED_LAW') return 'level-verified';
  if (level === 'LAW_UNINDEXED') return 'level-unindexed';
  if (level === 'UNVERIFIED_CITATION') return 'level-alert';
  return 'level-general';
}

function prettyJson(str) {
  if (!str) return '';
  try {
    return JSON.stringify(JSON.parse(str), null, 2);
  } catch (_) {
    return str;
  }
}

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

function computeTotalChars(aiMsg) {
  return aiMsg.blocks
    .filter(b => b.type === 'text')
    .reduce((acc, b) => acc + (b.content ? b.content.length : 0), 0);
}

async function sendQaStream() {
  const q = qaState.question.trim();
  if (!q || qaState.streaming) return;
  qaState.messages.push({ role: 'user', text: q });
  const startedAt = Date.now();
  const aiMsg = reactive({
    role: 'ai',
    running: true,
    liveStatus: '正在连接智能问答流...',
    authorizedUser: '',
    mcpToolsLoaded: null,
    streamId: '',
    firstTokenMs: null,
    totalMs: null,
    charLength: null,
    totalSteps: null,
    toolCallCount: 0,
    stopped: false,
    sourcesExpanded: false,
    blocks: [],
    retrievedLaws: [],
    compliance: null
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
    let buf = '';
    let currentEvent = 'message';

    while (true) {
      const { value, done } = await reader.read();
      if (done) break;
      buf += decoder.decode(value, { stream: true });
      const lines = buf.split('\n');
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
              qaState.streamId = obj.streamId;
              aiMsg.streamId = obj.streamId || '';
              aiMsg.authorizedUser = obj.authorizedUser || '';
              aiMsg.mcpToolsLoaded = obj.mcpToolsLoaded ?? 0;
              aiMsg.liveStatus = '已鉴权，正在分析问题并决策办案工具...';
            } else if (currentEvent === 'block_start') {
              if (obj.type === 'text') {
                findOrCreateTextBlock(aiMsg, obj.blockId, obj.step);
                if (aiMsg.firstTokenMs == null) {
                  aiMsg.firstTokenMs = Date.now() - startedAt;
                }
                aiMsg.liveStatus = '正在流式生成分析...';
              }
            } else if (currentEvent === 'block_delta') {
              const blk = findOrCreateTextBlock(aiMsg, obj.blockId, obj.step);
              if (obj.delta) {
                if (aiMsg.firstTokenMs == null) {
                  aiMsg.firstTokenMs = Date.now() - startedAt;
                }
                blk.content += obj.delta;
              }
            } else if (currentEvent === 'block_stop') {
              const blk = aiMsg.blocks.find(b => b.type === 'text' && b.blockId === obj.blockId);
              if (blk) blk.streaming = false;
            } else if (currentEvent === 'tool_use_start') {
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
            // ignore non-json SSE keepalive lines
          }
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

async function stopQaStream() {
  if (!qaState.streamId) return;
  const activeMsg = qaState.messages.findLast?.(m => m.role === 'ai' && m.streamId === qaState.streamId);
  if (activeMsg) {
    activeMsg.blocks.forEach(b => { if (b.type === 'text') b.streaming = false; });
    activeMsg.stopped = true;
    activeMsg.running = false;
    activeMsg.liveStatus = '';
  }
  await apiJson('/api/qa/stop', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ streamId: qaState.streamId })
  });
  qaState.streaming = false;
}
</script>

<template>
  <section class="card">
    <div class="card-header">
      <h3 class="card-title">案件级流式智能问答（BlockAssembler 交错块流 + 8082 纯薄 MCP 网关 + 8083 ABAC）</h3>
      <span class="badge badge-blue">当前身份：{{ roleLabel }}</span>
    </div>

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
