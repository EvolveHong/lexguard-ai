<script setup>
/**
 * 模块 5：红线词表热更新 & 离线 Eval 回归门禁视图
 *
 * 模块职责：
 * - 左栏：维护 L0 AC 自动机红线硬错词（STRICT）与按需注入 Prompt 的语境词（CONTEXTUAL），增删后经 Redis RTopic 毫秒级热更新 AI 服务词典；
 * - 右栏：查看离线黄金评测样本（含 Tab 1 人工误报回流沉淀的数据），一键执行回归评测并校核 Precision/Recall/F1 与 Schema 合法率发布门禁。
 *
 * 对接微服务：
 * - lexguard-biz-server (:8083)：`GET/POST/DELETE /api/dict/typo` 红线/语境词表维护与 RTopic 广播；
 * - lexguard-ai-server  (:8081)：`GET /api/eval/samples`、`POST /api/eval/run` 评测编排（后端协同 8084 RAG 计算语义相似度）。
 */
import { ref, reactive, onMounted, onActivated } from 'vue';
import { apiJson } from '../api/client';

// ==================== 词表维护与离线评测状态 ====================
/** 当前生效的 AC 自动机红线/语境词条列表 */
const typoList = ref([]);
/** 新增词条表单状态（matchMode 支持 STRICT 硬错词 / CONTEXTUAL 语境词；conditionExpr 控制笔录类型等生效条件） */
const typoForm = reactive({ triggerWord: '', suggestWord: '', matchMode: 'STRICT', conditionExpr: '', ruleDesc: '' });
/** 离线黄金评测集样本列表（含人工误报回流样例） */
const evalSamples = ref([]);
/** 离线回归评测是否正在执行（防止重复触发） */
const evalRunning = ref(false);
/** 最近一次回归评测报告（gatePassed、precision、recall、f1、jsonValidRate、tp/fp/fn、costMs） */
const evalReport = ref(null);

/** 从 biz-server(:8083) 加载红线/语境词表 */
async function loadTypoList() {
  try {
    typoList.value = await apiJson('/api/dict/typo');
  } catch (err) {
    console.warn('加载红线词表(8083)失败:', err.message);
  }
}

/** 从 ai-server(:8081) 加载离线 Eval 黄金评测样本 */
async function loadEvalSamples() {
  try {
    evalSamples.value = await apiJson('/api/eval/samples');
  } catch (err) {
    console.warn('加载评测样本(8081)失败:', err.message);
  }
}

/** 并行加载双侧数据，使用 allSettled 确保任一微服务异常不阻断另一栏正常渲染 */
async function loadAll() {
  await Promise.allSettled([loadTypoList(), loadEvalSamples()]);
}

/** 新增词条并持久化至 8083（后端落库后立即通过 Redis RTopic 通知 8081 热重建 AC 自动机） */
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

/** 删除指定词条并触发 8081 词典热刷新 */
async function deleteTypoRule(id) {
  await apiJson('/api/dict/typo/' + id, { method: 'DELETE' });
  await loadTypoList();
}

/** 触发 8081 一键跑全量黄金样本回归评测，验证当前 Prompt 是否满足发布门禁 */
async function runEvalSuite() {
  evalRunning.value = true;
  try {
    evalReport.value = await apiJson('/api/eval/run', { method: 'POST' });
  } finally {
    evalRunning.value = false;
  }
}

onMounted(loadAll);
// 配合 KeepAlive：从 Tab 1 点击「误报回流Eval」后切回本页时自动拉取最新回流样本
onActivated(loadAll);
</script>

<template>
  <section class="grid-equal">
    <!-- 左栏：AC 自动机红线/语境词表在线热维护 -->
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

    <!-- 右栏：离线 Eval 黄金评测集回归门禁与样本明细 -->
    <div class="card">
      <div class="card-header">
        <h3 class="card-title">离线 Eval 黄金评测集回归门禁（8081 编排 + 8084 向量打分）</h3>
        <button class="btn btn-primary btn-sm" :disabled="evalRunning" @click="runEvalSuite">
          {{ evalRunning ? '评测运行中...' : '一键跑 Eval 回归' }}
        </button>
      </div>

      <!-- 评测门禁结论与核心指标徽章（Precision / Recall / F1 / JSON Schema 合法率） -->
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
