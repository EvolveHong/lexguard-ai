<script setup>
import { ref, reactive, onMounted, onActivated } from 'vue';
import { apiJson } from '../api/client';

const typoList = ref([]);
const typoForm = reactive({ triggerWord: '', suggestWord: '', matchMode: 'STRICT', conditionExpr: '', ruleDesc: '' });
const evalSamples = ref([]);
const evalRunning = ref(false);
const evalReport = ref(null);

async function loadTypoList() {
  try {
    typoList.value = await apiJson('/api/dict/typo');
  } catch (err) {
    console.warn('加载红线词表(8083)失败:', err.message);
  }
}

async function loadEvalSamples() {
  try {
    evalSamples.value = await apiJson('/api/eval/samples');
  } catch (err) {
    console.warn('加载评测样本(8081)失败:', err.message);
  }
}

async function loadAll() {
  await Promise.allSettled([loadTypoList(), loadEvalSamples()]);
}

async function addTypoRule() {
  if (!typoForm.triggerWord || !typoForm.suggestWord) return;
  await apiJson('/api/dict/typo', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(typoForm)
  });
  typoForm.triggerWord = '';
  typoForm.suggestWord = '';
  typoForm.ruleDesc = '';
  await loadTypoList();
}

async function deleteTypoRule(id) {
  await apiJson('/api/dict/typo/' + id, { method: 'DELETE' });
  await loadTypoList();
}

async function runEvalSuite() {
  evalRunning.value = true;
  try {
    evalReport.value = await apiJson('/api/eval/run', { method: 'POST' });
  } finally {
    evalRunning.value = false;
  }
}

onMounted(loadAll);
onActivated(loadAll);
</script>

<template>
  <section class="grid-equal">
    <div class="card">
      <div class="card-header">
        <h3 class="card-title">AC 自动机红线/语境词表（8083 维护 → RTopic 毫秒级广播 8081 热加载）</h3>
      </div>
      <div class="toolbar">
        <input class="input" v-model="typoForm.triggerWord" placeholder="触发词" style="width:100px;" />
        <input class="input" v-model="typoForm.suggestWord" placeholder="规范词" style="width:100px;" />
        <select class="select" v-model="typoForm.matchMode">
          <option value="STRICT">STRICT (硬错词)</option>
          <option value="CONTEXTUAL">CONTEXTUAL (语境词)</option>
        </select>
        <input class="input" v-model="typoForm.conditionExpr" placeholder="条件如 recordType=讯问笔录" style="width:150px;" />
      </div>
      <div class="toolbar">
        <input class="input" v-model="typoForm.ruleDesc" placeholder="规则说明（CONTEXTUAL 命中时拼入 W1 user 末尾）" style="flex:1;" />
        <button class="btn btn-primary" @click="addTypoRule">新增并热加载</button>
      </div>
      <table class="table">
        <thead><tr><th>词条</th><th>模式 / 条件</th><th>说明</th><th>操作</th></tr></thead>
        <tbody>
          <tr v-for="t in typoList" :key="t.id">
            <td><strong>{{ t.triggerWord }}</strong> → {{ t.suggestWord }}</td>
            <td>
              <span class="badge" :class="t.matchMode === 'STRICT' ? 'badge-red' : 'badge-amber'">{{ t.matchMode }}</span>
              <div class="mono muted">{{ t.conditionExpr || '通用' }}</div>
            </td>
            <td>{{ t.ruleDesc }}</td>
            <td><button class="btn btn-sm" @click="deleteTypoRule(t.id)">删除</button></td>
          </tr>
        </tbody>
      </table>
    </div>

    <div class="card">
      <div class="card-header">
        <h3 class="card-title">离线 Eval 黄金评测集回归门禁（8081 编排 + 8084 向量打分）</h3>
        <button class="btn btn-primary btn-sm" :disabled="evalRunning" @click="runEvalSuite">
          {{ evalRunning ? '评测运行中...' : '一键跑 Eval 回归' }}
        </button>
      </div>

      <div v-if="evalReport" style="margin-bottom:12px;">
        <div class="status-banner" :class="evalReport.gatePassed ? 'ok' : 'danger'">
          <span><strong>门禁结论：{{ evalReport.gatePassed ? '通过 (Recall≥80% &amp; Schema≥99%)' : '未通过门禁，禁止发布 Prompt' }}</strong></span>
          <span class="mono">{{ evalReport.costMs }}ms</span>
        </div>
        <div class="toolbar">
          <span class="badge badge-blue">Precision: {{ (evalReport.precision * 100).toFixed(1) }}%</span>
          <span class="badge badge-blue">Recall: {{ (evalReport.recall * 100).toFixed(1) }}%</span>
          <span class="badge badge-green">F1: {{ (evalReport.f1 * 100).toFixed(1) }}%</span>
          <span class="badge badge-amber">Schema合法率: {{ (evalReport.jsonValidRate * 100).toFixed(1) }}%</span>
          <span class="badge badge-gray">TP={{ evalReport.tp }} FP={{ evalReport.fp }} FN={{ evalReport.fn }}</span>
        </div>
      </div>

      <table class="table">
        <thead><tr><th>ID</th><th>样例标题</th><th>来源</th><th>预期标注</th></tr></thead>
        <tbody>
          <tr v-for="s in evalSamples" :key="s.sampleId">
            <td class="mono">{{ s.sampleId }}</td>
            <td>{{ s.title }}<div class="muted">{{ s.caseType }}·{{ s.caseReason }}</div></td>
            <td><span class="badge badge-gray">{{ s.sourceType }}</span></td>
            <td class="mono">错字: {{ s.expectedTyposJson }}<br />矛盾: {{ s.expectedConflictsJson }}</td>
          </tr>
        </tbody>
      </table>
    </div>
  </section>
</template>
