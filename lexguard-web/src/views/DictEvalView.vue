<script setup>
/**
 * 模块 5：红线词表热更新 & 离线 Eval 回归门禁视图
 *
 * 模块职责：
 * - 左栏：维护 L0 AC 自动机红线硬错词（STRICT）与按需注入 Prompt 的语境词（CONTEXTUAL），增删后经 Redis RTopic 毫秒级热更新 AI 服务词典；
 * - 右栏：查看离线黄金评测样本（含 Tab 1 人工误报回流沉淀的数据），一键执行回归评测并校核 Precision/Recall/F1 与 Schema 合法率发布门禁。
 *
 * 对接微服务：
 * - lexguard-biz-server（业务中台）：`GET/POST/DELETE /api/dict/typo` 红线/语境词表维护与 RTopic 广播；
 * - lexguard-ai-server（AI 编排服务）：`GET /api/eval/samples`、`POST /api/eval/run` 评测编排（后端协同法律检索服务计算语义相似度）。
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
/** 最近一次回归评测报告（gatePassed、precision、recall、f1、jsonValidRate、tp/fp/fn、costMs、details） */
const evalReport = ref(null);
/** 词表维护操作反馈横幅 */
const dictBanner = reactive({ type: 'info', text: '' });
/** 离线 Eval 操作/错误反馈横幅 */
const evalBanner = reactive({ type: 'info', text: '' });

/** 从 biz-server（业务中台）加载红线/语境词表 */
async function loadTypoList() {
  try {
    typoList.value = await apiJson('/api/dict/typo');
  } catch (err) {
    console.warn('加载红线词表（业务中台）失败:', err.message);
  }
}

/** 从 ai-server（AI 编排服务）加载离线 Eval 黄金评测样本 */
async function loadEvalSamples() {
  try {
    evalSamples.value = await apiJson('/api/eval/samples');
  } catch (err) {
    console.warn('加载评测样本（AI 编排服务）失败:', err.message);
  }
}

/** 并行加载双侧数据，使用 allSettled 确保任一微服务异常不阻断另一栏正常渲染 */
async function loadAll() {
  await Promise.allSettled([loadTypoList(), loadEvalSamples()]);
}

/** 新增词条并持久化至业务中台（后端落库后立即通过 Redis RTopic 通知 AI 编排服务热重建 AC 自动机） */
async function addTypoRule() {
  const trigger = typoForm.triggerWord.trim();
  const suggest = typoForm.suggestWord.trim();
  if (!trigger || !suggest) {
    dictBanner.type = 'warn';
    dictBanner.text = '触发词与规范词均不能为空。';
    return;
  }
  dictBanner.text = '';
  try {
    await apiJson('/api/dict/typo', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        triggerWord: trigger,
        suggestWord: suggest,
        matchMode: typoForm.matchMode,
        conditionExpr: typoForm.conditionExpr.trim(),
        ruleDesc: typoForm.ruleDesc.trim()
      })
    });
    typoForm.triggerWord = '';
    typoForm.suggestWord = '';
    typoForm.conditionExpr = '';
    typoForm.ruleDesc = '';
    dictBanner.type = 'ok';
    dictBanner.text = `已新增规则「${trigger} → ${suggest}」，并经 Redis RTopic 广播至 AI 编排服务热加载 AC 自动机。`;
    await loadTypoList();
  } catch (err) {
    dictBanner.type = 'danger';
    dictBanner.text = '新增词条失败：' + err.message;
  }
}

/** 删除指定词条并触发 AI 编排服务词典热刷新 */
async function deleteTypoRule(id) {
  dictBanner.text = '';
  try {
    await apiJson('/api/dict/typo/' + id, { method: 'DELETE' });
    dictBanner.type = 'ok';
    dictBanner.text = `已删除规则 #${id} 并触发 AC 自动机热重载。`;
    await loadTypoList();
  } catch (err) {
    dictBanner.type = 'danger';
    dictBanner.text = '删除词条失败：' + err.message;
  }
}

/** 触发 AI 编排服务一键跑全量黄金样本回归评测，验证当前 Prompt 是否满足发布门禁 */
async function runEvalSuite() {
  evalRunning.value = true;
  evalBanner.text = '';
  try {
    evalReport.value = await apiJson('/api/eval/run', { method: 'POST' });
  } catch (err) {
    evalBanner.type = 'danger';
    evalBanner.text = '执行离线回归评测失败：' + err.message;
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
        <h3 class="card-title">AC 自动机红线/语境词表（业务中台维护 → RTopic 毫秒级广播 AI 服务热加载）</h3>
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
      <div v-if="dictBanner.text" class="status-banner" :class="dictBanner.type"><span>{{ dictBanner.text }}</span></div>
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
        <h3 class="card-title">离线 Eval 黄金评测集回归门禁（AI 编排服务 + 法律检索服务向量打分）</h3>
        <button class="btn btn-primary btn-sm" :disabled="evalRunning" @click="runEvalSuite">
          {{ evalRunning ? '评测运行中...' : '一键跑 Eval 回归' }}
        </button>
      </div>

      <div v-if="evalBanner.text" class="status-banner" :class="evalBanner.type"><span>{{ evalBanner.text }}</span></div>

      <!-- 评测门禁结论与核心指标徽章（Precision / Recall / F1 / JSON Schema 合法率） + 逐样本对比明细 -->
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
        <table v-if="evalReport.details && evalReport.details.length" class="table" style="margin-top:8px;">
          <thead><tr><th>样本</th><th>期望 vs 实际错字</th><th>期望 vs 实际矛盾</th><th>打分</th></tr></thead>
          <tbody>
            <tr v-for="d in evalReport.details" :key="d.sampleId">
              <td class="mono">{{ d.sampleId }}<div class="muted">{{ d.title || '' }}</div></td>
              <td class="mono" style="font-size:11px;">
                <template v-if="d.error"><span style="color:#b91c1c;">异常: {{ d.error }}</span></template>
                <template v-else>
                  期望: {{ (d.expectedTypos || []).join('、') || '无' }}<br />
                  实际: {{ (d.actualTypos || []).join('、') || '无' }}
                </template>
              </td>
              <td class="mono" style="font-size:11px;">
                <template v-if="!d.error">
                  期望: {{ (d.expectedConflicts || []).join('；') || '无' }}<br />
                  实际: {{ (d.actualConflicts || []).join('；') || '无' }}
                </template>
              </td>
              <td class="mono" style="white-space:nowrap;">
                <span v-if="!d.error" class="badge badge-gray">TP={{ d.tp }} FP={{ d.fp }} FN={{ d.fn }}</span>
              </td>
            </tr>
          </tbody>
        </table>
      </div>

      <table class="table">
        <thead><tr><th>ID</th><th>样例标题</th><th>来源 / 状态</th><th>预期标注</th></tr></thead>
        <tbody>
          <tr v-for="s in evalSamples" :key="s.sampleId">
            <td class="mono">{{ s.sampleId }}</td>
            <td>{{ s.title }}<div class="muted">{{ s.caseType }}·{{ s.caseReason }}·{{ s.recordType }}</div></td>
            <td>
              <span class="badge badge-gray">{{ s.sourceType }}</span>
              <div style="margin-top:3px;">
                <span class="badge" :class="s.enabledFlg === 1 ? 'badge-green' : 'badge-amber'">
                  {{ s.enabledFlg === 1 ? '已启用评测' : '待标注(未启用)' }}
                </span>
              </div>
            </td>
            <td class="mono">错字: {{ s.expectedTyposJson }}<br />矛盾: {{ s.expectedConflictsJson }}</td>
          </tr>
        </tbody>
      </table>
    </div>
  </section>
</template>
