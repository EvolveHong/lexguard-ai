<script setup>
import { ref, reactive, computed, onMounted, onUnmounted } from 'vue';
import { apiJson } from '../api/client';

const lawDocs = ref([]);
const lawStats = ref(null);
const chunkInspect = ref(null);
const chunkFilter = ref('');
const lawBusy = ref(false);
const lawUploadMsg = ref('');
const lawUploadMsgType = ref('ok');
const lawFileInput = ref(null);
const pendingInspectDocId = ref(null);
let parsingPollTimer = null;

const lawForm = reactive({
  lawCode: 'LAW_ZAGL_CF',
  lawName: '中华人民共和国治安管理处罚法',
  version: '2026_v3',
  docType: 'AUTO',
  effectiveDate: '2026-07-01'
});

const docTypeLabels = {
  AUTO: 'AI 自动识别中',
  STATUTE: '成文法',
  INTERPRETATION: '司法解释',
  GUIDELINE: '执法指引/红头通知',
  CASE: '判决书/指导案例'
};

const lawSearch = reactive({
  query: '帮别人提供场地打牌抽水怎么罚？',
  rewrite: true,
  topK: 5,
  loading: false,
  trace: null
});

const queryTypeBadgeClass = (qt) => {
  if (qt === 'ARTICLE_LOOKUP') return 'badge-amber';
  if (qt === 'FACT_SEARCH') return 'badge-blue';
  if (qt === 'FALLBACK') return 'badge-red';
  return 'badge-gray';
};

const queryTypeLabel = (qt) => {
  if (qt === 'ARTICLE_LOOKUP') return 'ARTICLE_LOOKUP (查法典/条号)';
  if (qt === 'FACT_SEARCH') return 'FACT_SEARCH (案情检索)';
  if (qt === 'FALLBACK') return 'FALLBACK (改写降级)';
  if (qt === 'BYPASSED') return 'BYPASSED (未开改写)';
  return qt || '';
};

const draftEditModal = reactive({
  visible: false,
  isNew: false,
  parentId: '',
  articleNo: '',
  chapterTitle: '',
  fullText: '',
  saving: false
});

const filteredInspectParents = computed(() => {
  if (!chunkInspect.value || !chunkInspect.value.parents) return [];
  const kw = chunkFilter.value.trim();
  if (!kw) return chunkInspect.value.parents;
  return chunkInspect.value.parents.filter(p =>
    (p.articleNo || '').includes(kw) ||
    (p.partTitle || '').includes(kw) ||
    (p.chapterTitle || '').includes(kw) ||
    (p.fullText || '').includes(kw) ||
    (p.parentId || '').includes(kw)
  );
});

function stopParsingPoll() {
  if (parsingPollTimer) {
    clearInterval(parsingPollTimer);
    parsingPollTimer = null;
  }
}

function syncParsingPolling(docs) {
  const hasParsing = docs.some(d => d.status === 'PARSING');
  if (hasParsing && !parsingPollTimer) {
    parsingPollTimer = setInterval(loadLawDocs, 2000);
  } else if (!hasParsing) {
    stopParsingPoll();
  }
}

async function loadLawDocs() {
  try {
    const [docs, stats] = await Promise.all([
      apiJson('/api/law/list'),
      apiJson('/api/law/stats')
    ]);
    lawDocs.value = docs;
    lawStats.value = stats;
    syncParsingPolling(docs);

    // 若刚异步提交的文档已解析完成，自动加载切片浏览器或提示失败原因
    if (pendingInspectDocId.value != null) {
      const target = docs.find(d => d.id === pendingInspectDocId.value);
      if (target && target.status === 'DRAFT') {
        pendingInspectDocId.value = null;
        const typeLabel = docTypeLabels[target.docType] || target.docType;
        lawUploadMsgType.value = 'ok';
        lawUploadMsg.value = `异步解析落 DRAFT 完成（docId=${target.id}）：策略【${typeLabel}】，切出 ${target.articleCount} 条父块，失真率 ${target.charLossRate}%${target.auditMissingNos ? '（存在审计提示，请查看下方横幅）' : ''}`;
        await inspectLawChunks(target.id);
      } else if (target && target.status === 'PARSE_FAILED') {
        pendingInspectDocId.value = null;
        lawUploadMsgType.value = 'danger';
        lawUploadMsg.value = `异步解析失败（docId=${target.id}）：${target.auditMissingNos || '请检查文档内容后重新上传'}`;
      }
    } else if (docs.length > 0 && !chunkInspect.value) {
      const firstReady = docs.find(d => d.status !== 'PARSING');
      if (firstReady) {
        await inspectLawChunks(firstReady.id);
      }
    }
  } catch (err) {
    console.warn('加载法律知识库(8084)失败:', err.message);
  }
}

async function inspectLawChunks(docId) {
  chunkInspect.value = await apiJson(`/api/law/${docId}/chunks`);
}

function openDraftParentModal(parent) {
  if (!chunkInspect.value || chunkInspect.value.doc.status !== 'DRAFT') {
    alert('仅 DRAFT 草稿状态允许编辑或补录条文，已发布版本不可变');
    return;
  }
  if (parent) {
    draftEditModal.isNew = false;
    draftEditModal.parentId = parent.parentId;
    draftEditModal.articleNo = parent.articleNo || '';
    draftEditModal.chapterTitle = parent.chapterTitle || '';
    draftEditModal.fullText = parent.fullText || '';
  } else {
    draftEditModal.isNew = true;
    draftEditModal.parentId = '';
    draftEditModal.articleNo = '';
    draftEditModal.chapterTitle = '';
    draftEditModal.fullText = '';
  }
  draftEditModal.visible = true;
}

async function saveDraftParent() {
  if (!chunkInspect.value) return;
  if (!draftEditModal.articleNo.trim() || !draftEditModal.fullText.trim()) {
    alert('条号和条文正文均不能为空');
    return;
  }
  draftEditModal.saving = true;
  try {
    const docId = chunkInspect.value.doc.id;
    const updated = await apiJson(`/api/law/${docId}/parents`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        parentId: draftEditModal.isNew ? null : draftEditModal.parentId,
        articleNo: draftEditModal.articleNo.trim(),
        chapterTitle: draftEditModal.chapterTitle.trim(),
        fullText: draftEditModal.fullText.trim()
      })
    });
    chunkInspect.value = updated;
    draftEditModal.visible = false;
    lawUploadMsgType.value = 'ok';
    lawUploadMsg.value = `草稿条文已保存（共 ${updated.parentCount} 条父块），MD5 指纹与连续性审计已同步刷新！`;
    await loadLawDocs();
  } catch (err) {
    alert(err.message);
  } finally {
    draftEditModal.saving = false;
  }
}

async function deleteDraftParent(parentId) {
  if (!chunkInspect.value || chunkInspect.value.doc.status !== 'DRAFT') return;
  if (!confirm(`确认从当前 DRAFT 草稿中删除父条文 ${parentId} 吗？`)) return;
  lawBusy.value = true;
  try {
    const docId = chunkInspect.value.doc.id;
    const updated = await apiJson(`/api/law/${docId}/parents/${encodeURIComponent(parentId)}`, { method: 'DELETE' });
    chunkInspect.value = updated;
    lawUploadMsgType.value = 'ok';
    lawUploadMsg.value = `已删除草稿父条文 ${parentId}（剩余 ${updated.parentCount} 条），连续性审计已刷新。`;
    await loadLawDocs();
  } catch (err) {
    alert(err.message);
  } finally {
    lawBusy.value = false;
  }
}

async function uploadLawFile() {
  const file = lawFileInput.value?.files?.[0];
  if (!file) {
    alert('请先选择 .txt / .docx / .pdf 法律文件');
    return;
  }
  lawBusy.value = true;
  lawUploadMsg.value = '';
  try {
    const fd = new FormData();
    fd.append('lawCode', lawForm.lawCode);
    fd.append('lawName', lawForm.lawName);
    fd.append('version', lawForm.version);
    fd.append('docType', lawForm.docType);
    fd.append('effectiveDate', lawForm.effectiveDate);
    fd.append('file', file);
    const data = await apiJson('/api/law/upload', { method: 'POST', body: fd });
    if (data.status === 'PARSING') {
      pendingInspectDocId.value = data.docId;
      lawUploadMsgType.value = 'info';
      lawUploadMsg.value = `已受理异步解析任务（docId=${data.docId}），后台双隔离线程池正在全量解析、智能路由与父子切片，页面每 2 秒自动刷新...`;
      await loadLawDocs();
    } else {
      const typeLabel = docTypeLabels[data.docType] || data.docType;
      lawUploadMsgType.value = 'ok';
      lawUploadMsg.value = `切片落 DRAFT 成功：docId=${data.docId}，策略【${typeLabel}】，切出 ${data.articleCount} 条父块 / ${data.childCount} 个子块，失真率 ${data.charLossRate}%`;
      await loadLawDocs();
      await inspectLawChunks(data.docId);
    }
  } catch (err) {
    alert(err.message);
  } finally {
    lawBusy.value = false;
  }
}

async function publishLaw(docId) {
  lawBusy.value = true;
  try {
    const res = await apiJson('/api/law/publish/' + docId, { method: 'POST' });
    lawUploadMsgType.value = 'ok';
    lawUploadMsg.value = `零空窗发布成功：复用未改条文 ${res.reusedArticleCount} 条，增量向量化 ${res.embeddedArticleCount} 条，软废止旧版 ${res.deprecatedArticleCount} 条 ES 文档！`;
    await loadLawDocs();
    await inspectLawChunks(docId);
  } catch (err) {
    alert(err.message);
  } finally {
    lawBusy.value = false;
  }
}

async function deleteLawDoc(doc) {
  const isNonIndexed = ['DRAFT', 'PARSING', 'PARSE_FAILED'].includes(doc.status);
  const tip = isNonIndexed
    ? `确认删除未发布版本「${doc.lawName}（${doc.lawCode}@${doc.version}，状态 ${doc.status}）」吗？`
    : `⚠️ 版本「${doc.lawName}（${doc.lawCode}@${doc.version}）」当前处于 ${doc.status} 状态！\n强制删除将同步清理 MySQL 与 ES 中的全部父子切片和 1024 维向量，确认彻底删除吗？`;
  if (!confirm(tip)) return;
  lawBusy.value = true;
  try {
    const res = await apiJson(`/api/law/${doc.id}?force=${!isNonIndexed}`, { method: 'DELETE' });
    if (pendingInspectDocId.value === doc.id) {
      pendingInspectDocId.value = null;
    }
    if (chunkInspect.value && chunkInspect.value.doc.id === doc.id) {
      chunkInspect.value = null;
    }
    lawUploadMsgType.value = 'ok';
    lawUploadMsg.value = `已删除法规版本 ${res.lawCode}@${res.version}（清理 MySQL 父条文 ${res.deletedMysqlParents} 条，ES 父子索引 ${res.deletedEsDocs} 条）。`;
    await loadLawDocs();
  } catch (err) {
    alert(err.message);
  } finally {
    lawBusy.value = false;
  }
}

async function runLawSearch() {
  if (!lawSearch.query.trim()) return;
  lawSearch.loading = true;
  try {
    lawSearch.trace = await apiJson(`/api/law/search?query=${encodeURIComponent(lawSearch.query)}&topK=${lawSearch.topK}&rewrite=${lawSearch.rewrite}`);
  } finally {
    lawSearch.loading = false;
  }
}

onMounted(loadLawDocs);
onUnmounted(stopParsingPoll);
</script>

<template>
  <section>
    <div class="kpi-strip" v-if="lawStats">
      <div class="kpi-card">
        <div class="kpi-label">MySQL 法规版本总数</div>
        <div class="kpi-value">{{ lawStats.mysqlDocTotal }}</div>
        <div class="kpi-sub">
          ACTIVE {{ lawStats.mysqlActiveDocs }} · DRAFT {{ lawStats.mysqlDraftDocs }} · DEPRECATED {{ lawStats.mysqlDeprecatedDocs }}
          <span v-if="lawStats.mysqlParsingDocs"> · PARSING {{ lawStats.mysqlParsingDocs }}</span>
          <span v-if="lawStats.mysqlFailedDocs"> · FAILED {{ lawStats.mysqlFailedDocs }}</span>
        </div>
      </div>
      <div class="kpi-card">
        <div class="kpi-label">ES 父块总数 (lg_law_parent)</div>
        <div class="kpi-value">{{ lawStats.esParentTotal }}</div>
        <div class="kpi-sub">现行生效 {{ lawStats.esParentActive }} · 已软废止 {{ lawStats.esParentDeprecated }}</div>
      </div>
      <div class="kpi-card">
        <div class="kpi-label">ES 向量子块总数 (lg_law_child)</div>
        <div class="kpi-value">{{ lawStats.esChildTotal }}</div>
        <div class="kpi-sub">现行生效 {{ lawStats.esChildActive }} · 维度 1024d (cosine)</div>
      </div>
      <div class="kpi-card">
        <div class="kpi-label">当前检视版本</div>
        <div class="kpi-value" style="font-size:16px;margin-top:6px;">{{ chunkInspect ? (chunkInspect.doc.lawCode + ' @ ' + chunkInspect.doc.version) : '未选择' }}</div>
        <div class="kpi-sub" v-if="chunkInspect">父块 {{ chunkInspect.parentCount }} · 子块 {{ chunkInspect.childCount }} · 已向量化 {{ chunkInspect.vectorizedChildCount }}</div>
      </div>
    </div>

    <div class="grid-equal">
      <div class="card">
        <div class="card-header">
          <h3 class="card-title">法律文档 4 步切片 &amp; 零空窗版本发布（8084 独立 RAG 微服务）</h3>
          <button class="btn btn-sm" @click="loadLawDocs">刷新全部统计与版本</button>
        </div>

        <div class="toolbar">
          <input class="input" v-model="lawForm.lawCode" placeholder="lawCode 如 LAW_ZAGL_CF" style="width:140px;" />
          <input class="input" v-model="lawForm.lawName" placeholder="法律名称" style="flex:1;" />
          <input class="input" v-model="lawForm.version" placeholder="版本如 2026_v3" style="width:105px;" />
          <input class="input" type="date" v-model="lawForm.effectiveDate" />
        </div>
        <div class="toolbar">
          <select class="select" v-model="lawForm.docType" style="width:190px;">
            <option value="AUTO">AI 自动识别（推荐）</option>
            <option value="STATUTE">成文法 (编/章/条/款)</option>
            <option value="INTERPRETATION">司法解释 (条款/公文)</option>
            <option value="GUIDELINE">执法指引/红头通知</option>
            <option value="CASE">判决书/指导案例</option>
          </select>
          <input type="file" ref="lawFileInput" accept=".txt,.md,.docx,.pdf" />
          <button class="btn btn-primary" :disabled="lawBusy" @click="uploadLawFile">上传切片落 DRAFT</button>
        </div>
        <div v-if="lawUploadMsg" class="status-banner" :class="lawUploadMsgType"><span>{{ lawUploadMsg }}</span></div>

        <table class="table">
          <thead>
            <tr><th>ID</th><th>编码 / 版本</th><th>状态</th><th>条数 / 失真率</th><th>操作</th></tr>
          </thead>
          <tbody>
            <tr
              v-for="d in lawDocs"
              :key="d.id"
              :class="{ 'row-selected': chunkInspect && chunkInspect.doc.id === d.id }"
              style="cursor:pointer;"
              @click="inspectLawChunks(d.id)"
            >
              <td>{{ d.id }}</td>
              <td>
                <strong>{{ d.lawName }}</strong>
                <span class="badge badge-blue" style="margin-left:6px;">{{ docTypeLabels[d.docType] || d.docType }}</span>
                <div class="mono muted">{{ d.lawCode }} · {{ d.version }} · {{ d.effectiveDate }} ~ {{ d.expireDate }}</div>
                <div class="mono muted" style="font-size:11px;">
                  {{ d.publishTime ? ('发布: ' + d.publishTime.replace('T', ' ')) : (d.createTime ? ('入库: ' + d.createTime.replace('T', ' ')) : '') }}
                </div>
              </td>
              <td>
                <span
                  class="badge"
                  :class="d.status === 'ACTIVE' ? 'badge-green' : (d.status === 'DRAFT' ? 'badge-amber' : (d.status === 'PARSING' ? 'badge-blue' : (d.status === 'PARSE_FAILED' ? 'badge-red' : 'badge-gray')))"
                >
                  {{ d.status === 'PARSING' ? 'PARSING 解析中...' : d.status }}
                </span>
                <div v-if="d.status === 'PARSE_FAILED' && d.auditMissingNos" class="muted" style="color:#b91c1c;font-size:12px;margin-top:3px;max-width:200px;">
                  {{ d.auditMissingNos }}
                </div>
              </td>
              <td class="mono">{{ d.status === 'PARSING' ? '解析中...' : (d.articleCount + ' 条 / ' + d.charLossRate + '%') }}</td>
              <td @click.stop>
                <div style="display:flex;gap:4px;flex-wrap:wrap;">
                  <button v-if="d.status !== 'PARSING' && d.status !== 'PARSE_FAILED'" class="btn btn-sm" @click="inspectLawChunks(d.id)">查看切片</button>
                  <button v-if="d.status === 'DRAFT'" class="btn btn-sm btn-primary" :disabled="lawBusy" @click="publishLaw(d.id)">发布(Diff)</button>
                  <button class="btn btn-sm btn-danger" :disabled="lawBusy" @click="deleteLawDoc(d)">删除</button>
                </div>
              </td>
            </tr>
          </tbody>
        </table>
      </div>

      <div class="card">
        <div class="card-header">
          <h3 class="card-title">混合检索精排实验室（Rewrite → BM25+kNN → RRF → qwen3-rerank）</h3>
        </div>
        <div class="toolbar">
          <input class="input" style="flex:1;" v-model="lawSearch.query" @keyup.enter="runLawSearch" placeholder="输入口语化问题或条号，如：刑事诉讼法292条怎么理解" />
          <select class="select" v-model.number="lawSearch.topK" style="width:86px;" title="返回条数 Top-K">
            <option :value="3">Top-3</option>
            <option :value="5">Top-5</option>
            <option :value="10">Top-10</option>
          </select>
          <label class="muted"><input type="checkbox" v-model="lawSearch.rewrite" /> Query Rewrite</label>
          <button class="btn btn-primary" :disabled="lawSearch.loading" @click="runLawSearch">执行检索</button>
        </div>
        <div v-if="lawSearch.trace">
          <div class="status-banner info">
            <div>
              <div v-if="lawSearch.trace.rawQuery && lawSearch.trace.rawQuery !== lawSearch.trace.rewrittenQuery" class="muted" style="font-size:12px;">
                原问句：{{ lawSearch.trace.rawQuery }}
              </div>
              <span>改写后：<strong>{{ lawSearch.trace.rewrittenQuery }}</strong></span>
            </div>
            <span class="mono"><strong>{{ lawSearch.trace.costMs }}ms</strong></span>
          </div>
          <div class="kw-strip">
            <span class="muted">BM25 关键词 (2.0x boost)：</span>
            <template v-if="lawSearch.trace.keywords && lawSearch.trace.keywords.length">
              <span v-for="(kw, i) in lawSearch.trace.keywords" :key="i" class="kw-pill">{{ kw }}</span>
            </template>
            <span v-else class="muted">无（未开启改写或已降级）</span>
          </div>
          <div class="toolbar">
            <span v-if="lawSearch.trace.queryType" class="badge" :class="queryTypeBadgeClass(lawSearch.trace.queryType)">意图: {{ queryTypeLabel(lawSearch.trace.queryType) }}</span>
            <span v-if="lawSearch.trace.targetLawName" class="badge badge-amber">目标法典: {{ lawSearch.trace.targetLawName }}</span>
            <span v-if="lawSearch.trace.targetArticleNo" class="badge badge-amber">目标条号: {{ lawSearch.trace.targetArticleNo }}</span>
            <span v-if="lawSearch.trace.queryType === 'ARTICLE_LOOKUP' || lawSearch.trace.exactArticleHitCount > 0" class="badge badge-green">精确直查命中: {{ lawSearch.trace.exactArticleHitCount || 0 }}</span>
            <span class="badge badge-blue">BM25 命中: {{ lawSearch.trace.bm25HitCount }}</span>
            <span class="badge badge-blue">kNN 1024维命中: {{ lawSearch.trace.knnHitCount }}</span>
            <span class="badge badge-amber">RRF 候选: {{ lawSearch.trace.rrfCandidateCount }}</span>
            <span class="badge" :class="lawSearch.trace.rerankUsed ? 'badge-green' : 'badge-amber'">qwen3-rerank: {{ lawSearch.trace.rerankUsed ? '已启用' : '降级(RRF)' }}</span>
          </div>
          <div v-if="lawSearch.trace.filterNote" class="status-banner" :class="lawSearch.trace.results?.length ? 'info' : 'warn'" style="margin-top:6px;">
            <span>{{ lawSearch.trace.filterNote }}</span>
          </div>
          <div v-if="!lawSearch.trace.results?.length && !lawSearch.trace.filterNote" class="status-banner warn" style="margin-top:6px;">
            <span>未命中现行有效法条</span>
          </div>
          <div v-for="(h, idx) in lawSearch.trace.results" :key="h.parentId" class="item-card">
            <div class="item-top">
              <strong>#{{ idx + 1 }} 《{{ h.lawName }}》{{ h.articleNo }}（{{ h.version }}）</strong>
              <div style="display:flex;gap:4px;flex-wrap:wrap;justify-content:flex-end;">
                <span v-if="lawSearch.trace.rerankUsed" class="badge badge-green mono">Rerank={{ Number(h.rerankScore || 0).toFixed(4) }}</span>
                <span class="badge badge-amber mono">RRF={{ Number(h.rrfScore || 0).toFixed(4) }}</span>
                <span class="badge badge-blue mono">BM25 {{ h.bm25Rank > 0 ? ('#' + h.bm25Rank) : '未进Top30' }}</span>
                <span class="badge badge-blue mono">kNN {{ h.knnRank > 0 ? ('#' + h.knnRank) : '未进Top30' }}</span>
              </div>
            </div>
            <div class="meta-line mono">
              <span>{{ h.parentId }}</span>
              <span>· {{ h.lawCode }}</span>
              <span v-if="h.chapterTitle && h.chapterTitle !== h.articleNo">· {{ h.chapterTitle }}</span>
              <span v-if="h.effectiveDate">· 生效 {{ h.effectiveDate }}</span>
            </div>
            <div class="quote-box" style="white-space:pre-wrap;">{{ h.fullText }}</div>
          </div>
        </div>
      </div>
    </div>

    <!-- 全宽：父子切片树 + 1024维向量可视化浏览器 -->
    <div class="card" style="margin-top:16px;" v-if="chunkInspect">
      <div class="card-header">
        <div>
          <h3 class="card-title">
            全量切片与向量数据浏览器：{{ chunkInspect.doc.lawName }}（{{ chunkInspect.doc.version }}）
            <span class="badge" style="margin-left:8px;" :class="chunkInspect.doc.status === 'ACTIVE' ? 'badge-green' : (chunkInspect.doc.status === 'DRAFT' ? 'badge-amber' : 'badge-gray')">
              {{ chunkInspect.doc.status }}
            </span>
          </h3>
          <div class="muted mono" style="margin-top:4px;">
            共 {{ chunkInspect.parentCount }} 个父块 (lg_law_parent) · {{ chunkInspect.childCount }} 个子块 (lg_law_child) · 已写入 ES 1024维向量 {{ chunkInspect.vectorizedChildCount }} 个 · 失真率 {{ chunkInspect.doc.charLossRate }}%
          </div>
        </div>
        <div style="display:flex;gap:8px;align-items:center;flex-wrap:wrap;">
          <input class="input" v-model="chunkFilter" placeholder="按条号、编章或正文筛选..." style="width:220px;" />
          <span v-if="chunkFilter.trim()" class="mono muted">命中 {{ filteredInspectParents.length }} / {{ chunkInspect.parentCount }} 条</span>
          <button v-if="chunkInspect.doc.status === 'DRAFT'" class="btn btn-primary btn-sm" @click="openDraftParentModal(null)">
            + 手动补录缺失条文
          </button>
        </div>
      </div>

      <div v-if="chunkInspect.doc.auditMissingNos" class="status-banner warn">
        <span>
          <strong>条号连续性审计告警：</strong>{{ chunkInspect.doc.auditMissingNos }}
          <span v-if="chunkInspect.doc.status === 'DRAFT'"> — 可点击右上角「+ 手动补录缺失条文」或下方「编辑本条」在线修补</span>
        </span>
      </div>

      <div v-for="p in filteredInspectParents" :key="p.parentId" class="parent-chunk-card">
        <div class="item-top">
          <div>
            <span class="badge badge-blue">父块 Parent</span>
            <strong style="margin-left:6px;">{{ p.articleNo }}</strong>
            <span v-if="p.partTitle" class="muted" style="margin-left:8px;">{{ p.partTitle }}</span>
            <span v-if="p.chapterTitle && p.chapterTitle !== p.articleNo" class="muted" style="margin-left:8px;">{{ p.chapterTitle }}</span>
          </div>
          <div style="display:flex;gap:6px;align-items:center;flex-wrap:wrap;">
            <span class="badge" :class="p.inEs ? 'badge-green' : 'badge-amber'">{{ p.inEs ? 'ES 已索引' : 'DRAFT 预览(未入ES)' }}</span>
            <span class="mono muted">{{ p.parentId }} · seq={{ p.articleSeq }} · {{ p.charLength }}字</span>
            <template v-if="chunkInspect.doc.status === 'DRAFT'">
              <button class="btn btn-sm" @click="openDraftParentModal(p)">编辑本条</button>
              <button class="btn btn-sm btn-danger" @click="deleteDraftParent(p.parentId)">删除本条</button>
            </template>
          </div>
        </div>
        <div class="mono muted" style="margin-bottom:6px;">
          articleHash(MD5增量Diff指纹): <strong>{{ p.articleHash }}</strong> · 有效期: {{ p.effectiveDate }} ~ {{ p.expireDate }}
        </div>
        <div class="quote-box" style="white-space:pre-wrap;">{{ p.fullText }}</div>

        <div class="child-tree">
          <div class="muted" style="margin-bottom:6px;font-weight:700;">
            └─ 对应子块 Child Chunks（共 {{ p.children.length }} 个，用于 BM25 + 1024维 kNN 双路召回）：
          </div>
          <div v-for="c in p.children" :key="c.childId" class="child-chunk-card">
            <div class="item-top" style="margin-bottom:4px;">
              <span class="mono"><strong>{{ c.childId }}</strong> · {{ c.charLength }}字</span>
              <span class="badge" :class="c.status === 'ACTIVE' ? 'badge-green' : (c.status === 'DRAFT' ? 'badge-amber' : 'badge-gray')">{{ c.status }}</span>
            </div>
            <div style="white-space:pre-wrap;font-size:13px;">{{ c.text }}</div>
            <div v-if="c.vectorDims > 0" class="vec-pill">
              ✅ ES 1024维向量已入库 ({{ c.vectorDims }}d) · 前6维预览: [{{ c.vectorPreview.map(v => Number(v).toFixed(4)).join(', ') }}, ...]
            </div>
            <div v-else class="badge badge-gray" style="margin-top:6px;">草稿预览态：点击上方「发布(Diff)」后自动计算/复用 1024 维向量入 ES</div>
          </div>
        </div>
      </div>
    </div>

    <!-- DRAFT 草稿条文在线编辑 / 手动补录弹窗 -->
    <div v-if="draftEditModal.visible" class="modal-mask" @click.self="draftEditModal.visible = false">
      <div class="modal-box">
        <h3 style="margin-top:0;">{{ draftEditModal.isNew ? '➕ 手动补录 DRAFT 缺失条文' : '✏️ 编辑 DRAFT 父条文（' + draftEditModal.parentId + '）' }}</h3>
        <p class="muted" style="margin-top:0;">
          仅允许修正 <strong>DRAFT</strong> 草稿态条文；保存后系统会自动重算 MD5 <code>articleHash</code>、刷新条号连续性审计告警并实时预览子块切分。
        </p>
        <div class="toolbar" style="margin-bottom:8px;">
          <input class="input" style="width:160px;" v-model="draftEditModal.articleNo" placeholder="条号，如 第71条 或 第七十一条" />
          <input class="input" style="flex:1;" v-model="draftEditModal.chapterTitle" placeholder="所属章节标题（可选，如 第三章 违反治安管理的行为和处罚）" />
        </div>
        <textarea class="textarea" rows="8" v-model="draftEditModal.fullText" placeholder="输入完整法条正文（建议以条号开头，如：第71条 有下列行为之一的，处……）"></textarea>
        <div class="toolbar" style="justify-content:flex-end;margin-top:12px;margin-bottom:0;">
          <button class="btn" :disabled="draftEditModal.saving" @click="draftEditModal.visible = false">取消</button>
          <button class="btn btn-primary" :disabled="draftEditModal.saving" @click="saveDraftParent">
            {{ draftEditModal.saving ? '保存重算中...' : '保存并刷新审计' }}
          </button>
        </div>
      </div>
    </div>
  </section>
</template>
