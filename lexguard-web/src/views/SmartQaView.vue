<script setup>
import { reactive, nextTick } from 'vue';
import { apiJson, authHeaders, resolveApiUrl } from '../api/client';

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

async function sendQaStream() {
  const q = qaState.question.trim();
  if (!q || qaState.streaming) return;
  qaState.messages.push({ role: 'user', text: q });
  const aiMsg = reactive({ role: 'ai', text: '', meta: '' });
  qaState.messages.push(aiMsg);
  qaState.question = '';
  qaState.streaming = true;
  qaState.streamId = '';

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
            if (currentEvent === 'start') {
              qaState.streamId = obj.streamId;
              aiMsg.meta = `[身份: ${obj.authorizedUser} · MCP工具数: ${obj.mcpToolsLoaded}]`;
            } else if (currentEvent === 'delta') {
              aiMsg.text += obj.text || '';
            } else if (currentEvent === 'error') {
              aiMsg.text += '\n[错误] ' + (obj.message || '');
            }
          } catch (_) {
            // ignore non-json SSE keepalive lines
          }
          nextTick(() => {
            const box = document.getElementById('qa-scroll-box');
            if (box) box.scrollTop = box.scrollHeight;
          });
        }
      }
    }
  } catch (err) {
    aiMsg.text += '\n[流式连接中断] ' + err.message;
  } finally {
    qaState.streaming = false;
    emit('refresh-status');
  }
}

async function stopQaStream() {
  if (!qaState.streamId) return;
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
      <h3 class="card-title">案件级流式智能问答（Spring AI 1.1 StreamAdvisor + 8082 纯薄 MCP 网关 + 8083 ABAC）</h3>
      <span class="badge badge-blue">当前身份：{{ roleLabel }}</span>
    </div>

    <div class="toolbar">
      <label class="muted">焦点案件：</label>
      <select class="select" v-model="qaState.caseId">
        <option value="C001">C001（城东派出所 · 张某赌博案）</option>
        <option value="C002">C002（城西派出所 · 王某盗窃案 · 切P10086可测越权拦截）</option>
        <option value="">不绑定案件（纯法条程序咨询）</option>
      </select>
      <button class="btn btn-sm" @click="qaState.question = '核查 C001 案件所有涉案人员的办案区入出区状态'">示例1: 查入出区(MCP)</button>
      <button class="btn btn-sm" @click="qaState.question = '请帮我查询 C002 城西盗窃案的入出区状态和笔录内容'">示例2: 测跨所ABAC拦截</button>
      <button class="btn btn-sm" @click="qaState.question = '张某赌博案里赌资3万和5万有哪些供述？按现行治安管理处罚法怎么处罚？'">示例3: 查笔录+现行法条+免责</button>
      <button class="btn btn-sm" @click="qaState.question = '查询图谱里张某和张伟的关系'">示例4: 查Neo4j图谱(MCP)</button>
    </div>

    <div class="qa-box" id="qa-scroll-box">
      <div v-for="(m, idx) in qaState.messages" :key="idx" class="qa-msg" :class="m.role">
        <div class="muted" style="margin-bottom:4px;">{{ m.role === 'user' ? '民警提问' : ('LexGuard AI ' + (m.meta || '')) }}</div>
        <div>{{ m.text }}</div>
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
        placeholder="输入案情或法律问题（模型将 100% 通过 8082 MCP 协议网关调用业务与法条工具并自动追加免责声明）..."
      />
      <button class="btn btn-primary" :disabled="qaState.streaming" @click="sendQaStream">流式发送</button>
      <button class="btn btn-danger" :disabled="!qaState.streaming" @click="stopQaStream">停止生成 (RTopic)</button>
    </div>
  </section>
</template>
