const { createApp, ref, reactive, computed, onMounted, nextTick } = Vue;

createApp({
  setup() {
    const activeTab = ref('analyze');
    const selectedRole = ref('P10086');
    const jwtToken = ref('');
    const sysStatus = reactive({ quotas: null, promptVersions: {}, currentUser: null });

    const roleLabels = {
      P10086: 'P10086 张警官（城东派出所）',
      P20001: 'P20001 李警官（城西派出所）',
      P90001: 'P90001 王审核员（市局法制）'
    };
    const currentRoleLabel = computed(() => roleLabels[selectedRole.value] || selectedRole.value);
    const promptCount = computed(() => Object.keys(sysStatus.promptVersions || {}).length);

    // 四服务领域直连映射（生产环境由 Nginx / API Gateway 统一路由；本地开发直连各微服务端口）
    const host = window.location.hostname || '127.0.0.1';
    const SERVICE_ORIGINS = {
      AI: '',
      BIZ: `http://${host}:8083`,
      RAG: `http://${host}:8084`
    };

    function resolveServiceUrl(url) {
      if (!url || /^https?:\/\//i.test(url)) return url;
      if (url.startsWith('/api/law') || url.startsWith('/api/rag')) {
        return SERVICE_ORIGINS.RAG + url;
      }
      if (url.startsWith('/api/auth') || url.startsWith('/api/inquest')
          || url.startsWith('/api/dict') || url.startsWith('/api/graph') || url.startsWith('/api/biz')) {
        return SERVICE_ORIGINS.BIZ + url;
      }
      return SERVICE_ORIGINS.AI + url;
    }

    function authHeaders(extra = {}) {
      const h = { ...extra };
      if (jwtToken.value) h['Authorization'] = 'Bearer ' + jwtToken.value;
      return h;
    }

    async function apiJson(url, opts = {}) {
      const resp = await fetch(resolveServiceUrl(url), {
        ...opts,
        headers: authHeaders(opts.headers || {})
      });
      const json = await resp.json();
      if (json.code !== 200) throw new Error(json.message || '请求失败');
      return json.data;
    }

    async function switchRole() {
      const data = await apiJson('/api/auth/mock-login', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ roleKey: selectedRole.value })
      });
      jwtToken.value = data.token;
      await refreshSystemStatus();
    }

    async function refreshSystemStatus() {
      const data = await apiJson('/api/system/status');
      sysStatus.quotas = data.quotas;
      sysStatus.promptVersions = data.promptVersions || {};
      sysStatus.currentUser = data.currentUser;
    }

    // ==================== Tab 1: 4层审讯分析 ====================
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
      inquestList.value = await apiJson('/api/inquest/list');
      if (inquestList.value.length > 0 && !selectedInquestId.value) {
        selectedInquestId.value = inquestList.value[0].inquestId;
        await loadInquestDetail();
      }
    }

    async function loadInquestDetail() {
      if (!selectedInquestId.value) return;
      currentInquest.value = await apiJson('/api/inquest/' + selectedInquestId.value);
      editableSegmentsText.value = (currentInquest.value.noteSegments || []).join('\n');
      resetAnalyzeState();
    }

    function resetAnalyzeState() {
      if (currentSse) { currentSse.close(); currentSse = null; }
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
        const sseUrl = `/api/analyze/sse/${encodeURIComponent(res.clientId)}?token=${encodeURIComponent(jwtToken.value)}`;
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
          refreshSystemStatus();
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

      // 按起点排序并避免重叠，精确切片高亮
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

    // ==================== Tab 2: 流式智能问答 (POST SSE) ====================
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
        const resp = await fetch('/api/qa/stream', {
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
              } catch (_) {}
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
        refreshSystemStatus();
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

    // ==================== Tab 3: 法律知识库 & 混合检索 ====================
    const lawDocs = ref([]);
    const lawStats = ref(null);
    const chunkInspect = ref(null);
    const chunkFilter = ref('');
    const lawBusy = ref(false);
    const lawUploadMsg = ref('');
    const lawFileInput = ref(null);
    const lawForm = reactive({
      lawCode: 'LAW_ZAGL_CF',
      lawName: '中华人民共和国治安管理处罚法',
      version: '2026_v3',
      effectiveDate: '2026-07-01'
    });
    const lawSearch = reactive({ query: '帮别人提供场地打牌抽水怎么罚？', rewrite: true, loading: false, trace: null });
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
        (p.chapterTitle || '').includes(kw) ||
        (p.fullText || '').includes(kw) ||
        (p.parentId || '').includes(kw)
      );
    });

    async function loadLawDocs() {
      const [docs, stats] = await Promise.all([
        apiJson('/api/law/list'),
        apiJson('/api/law/stats')
      ]);
      lawDocs.value = docs;
      lawStats.value = stats;
      if (docs.length > 0 && !chunkInspect.value) {
        await inspectLawChunks(docs[0].id);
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
        const updated = await apiJson(`/api/law/${docId}/parents/${encodeURIComponent(parentId)}`, {
          method: 'DELETE'
        });
        chunkInspect.value = updated;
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
      if (!file) { alert('请先选择 .txt / .docx / .pdf 法律文件'); return; }
      lawBusy.value = true;
      lawUploadMsg.value = '';
      try {
        const fd = new FormData();
        fd.append('lawCode', lawForm.lawCode);
        fd.append('lawName', lawForm.lawName);
        fd.append('version', lawForm.version);
        fd.append('effectiveDate', lawForm.effectiveDate);
        fd.append('file', file);
        const data = await apiJson('/api/law/upload', { method: 'POST', body: fd });
        lawUploadMsg.value = `切片落 DRAFT 成功：docId=${data.docId}，切出 ${data.articleCount} 条父块 / ${data.childCount} 个子块，失真率 ${data.charLossRate}%`;
        await loadLawDocs();
        await inspectLawChunks(data.docId);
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
      const isDraft = doc.status === 'DRAFT';
      const tip = isDraft
        ? `确认删除草稿版本「${doc.lawName}（${doc.lawCode}@${doc.version}）」吗？`
        : `⚠️ 版本「${doc.lawName}（${doc.lawCode}@${doc.version}）」当前处于 ${doc.status} 状态！\n强制删除将同步清理 MySQL 与 ES 中的全部父子切片和 1024 维向量，确认彻底删除吗？`;
      if (!confirm(tip)) return;
      lawBusy.value = true;
      try {
        const res = await apiJson(`/api/law/${doc.id}?force=${!isDraft}`, { method: 'DELETE' });
        if (chunkInspect.value && chunkInspect.value.doc.id === doc.id) {
          chunkInspect.value = null;
        }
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
        lawSearch.trace = await apiJson(`/api/law/search?query=${encodeURIComponent(lawSearch.query)}&topK=5&rewrite=${lawSearch.rewrite}`);
      } finally {
        lawSearch.loading = false;
      }
    }

    // ==================== Tab 4: Neo4j 案件关系图谱 ====================
    const graphState = reactive({ caseId: 'C001', nodes: [], edges: [] });

    async function openGraphTab() {
      activeTab.value = 'graph';
      await loadCaseGraph();
    }

    async function loadCaseGraph() {
      const data = await apiJson('/api/graph/' + graphState.caseId);
      graphState.nodes = data.nodes || [];
      graphState.edges = data.edges || [];
    }

    const svgGraph = computed(() => {
      const nodes = graphState.nodes;
      const cx = 320, cy = 200, r = Math.min(145, 70 + nodes.length * 12);
      const posMap = {};
      const layoutNodes = nodes.map((n, i) => {
        const angle = (2 * Math.PI * i) / Math.max(1, nodes.length) - Math.PI / 2;
        const x = nodes.length === 1 ? cx : cx + r * Math.cos(angle);
        const y = nodes.length === 1 ? cy : cy + r * Math.sin(angle);
        posMap[n.id] = { x, y };
        return { ...n, x, y };
      });
      const layoutEdges = graphState.edges
        .filter(e => posMap[e.source] && posMap[e.target])
        .map(e => ({
          ...e,
          x1: posMap[e.source].x,
          y1: posMap[e.source].y,
          x2: posMap[e.target].x,
          y2: posMap[e.target].y
        }));
      return { nodes: layoutNodes, edges: layoutEdges };
    });

    function nodeColor(type) {
      return { PERSON: '#2563eb', PLACE: '#059669', ORG: '#7c3aed', ITEM: '#d97706' }[type] || '#475569';
    }
    function nodeNameById(id) {
      return graphState.nodes.find(n => n.id === id)?.name || id;
    }

    // ==================== Tab 5: 红线词表 & 离线 Eval ====================
    const typoList = ref([]);
    const typoForm = reactive({ triggerWord: '', suggestWord: '', matchMode: 'STRICT', conditionExpr: '', ruleDesc: '' });
    const evalSamples = ref([]);
    const evalRunning = ref(false);
    const evalReport = ref(null);

    async function openDictEvalTab() {
      activeTab.value = 'eval';
      await Promise.all([loadTypoList(), loadEvalSamples()]);
    }
    async function loadTypoList() { typoList.value = await apiJson('/api/dict/typo'); }
    async function loadEvalSamples() { evalSamples.value = await apiJson('/api/eval/samples'); }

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

    onMounted(async () => {
      try {
        await switchRole();
      } catch (e) {
        console.warn('初始化登录(8083)失败，请确认 biz-server 已启动:', e.message);
      }
      await Promise.allSettled([loadInquests(), loadLawDocs()]);
    });

    return {
      activeTab, selectedRole, currentRoleLabel, sysStatus, promptCount, switchRole, refreshSystemStatus,
      inquestList, selectedInquestId, currentInquest, editRawMode, editableSegmentsText, analyzing, analyzeSubTab,
      analyzeBanner, analyzeState, displayLines, focusedHighlight, loadInquestDetail, triggerAnalysis,
      renderHighlightedLine, focusRange, qcTypeLabel, qcBadgeClass, disposeItem, printModal, runPrintCheck,
      qaState, sendQaStream, stopQaStream,
      lawDocs, lawStats, chunkInspect, chunkFilter, filteredInspectParents, inspectLawChunks,
      draftEditModal, openDraftParentModal, saveDraftParent, deleteDraftParent,
      lawBusy, lawUploadMsg, lawFileInput, lawForm, lawSearch, loadLawDocs, uploadLawFile, publishLaw, deleteLawDoc, runLawSearch,
      graphState, svgGraph, openGraphTab, loadCaseGraph, nodeColor, nodeNameById,
      typoList, typoForm, evalSamples, evalRunning, evalReport, openDictEvalTab, addTypoRule, deleteTypoRule, runEvalSuite
    };
  }
}).mount('#app');
