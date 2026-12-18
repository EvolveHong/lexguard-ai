package com.lexguard.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lexguard.ai.model.AnalysisModels;
import com.lexguard.ai.qa.AgentHarnessSupport;
import com.lexguard.ai.qa.BudgetAndDisclaimerAdvisor;
import com.lexguard.ai.service.AnalysisResultStore;
import com.lexguard.ai.service.EvidenceLocateService;
import com.lexguard.ai.service.FourLayerOrchestrator;
import com.lexguard.ai.service.GpuQuotaDebounceService;
import com.lexguard.ai.service.SseSessionManager;
import com.lexguard.common.api.BizException;
import com.lexguard.common.event.InquestSavedEvent;
import com.lexguard.common.model.NoteQaVo;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

/**
 * {@code lexguard-ai-server} 核心确定性算法与 Agent Harness 关键不变式单元测试。
 * <p>
 * 全程纯本地运行（无数据库/ES/Redis/真实 LLM 依赖），守护三大高风险基础能力不发生回归：
 * <ol>
 *     <li>三层笔录证据定位引擎（精确 / 归一化 / 跨行滑窗编辑距离容错）；</li>
 *     <li>问答 Agent Harness 工具解析、防幻觉 reminder、微压缩、Loop Guard 与原子单元预算裁剪；</li>
 *     <li>中文法条编号归一化与确定性会话级法条引用溯源审计（零误报 + 零偷渡）。</li>
 * </ol>
 */
class AiPipelineCoreTest {

    private final EvidenceLocateService locateService = new EvidenceLocateService();

    /**
     * 验证 {@link EvidenceLocateService} 三层降级证据定位的核心不变式：
     * <ul>
     *     <li>L1 精确匹配（{@code L1_EXACT}）：同句内原样命中，起止偏移量切片与原文严格一致；</li>
     *     <li>L1.5 归一化匹配（{@code L1_5_NORMALIZED}）：忽略空格/标点差异命中，且偏移量准确回映到含空格原句区间；</li>
     *     <li>L2 跨行滑窗编辑距离（{@code L2_SLIDING_EDIT}）：即使模型报废了 {@code qaId} 且引文存在个别错字，也能纠偏回真实行 {@code QA_02}。</li>
     * </ul>
     */
    @Test
    void evidenceLocateShouldCoverL1ExactL15NormalizedAndL2SlidingEdit() {
        List<NoteQaVo> lines = List.of(
                NoteQaVo.builder().qaId("QA_01").seqNo(0).qaRole("Q")
                        .plainText("问：2026年7月15日晚你在哪里？").build(),
                NoteQaVo.builder().qaId("QA_02").seqNo(1).qaRole("A")
                        .plainText("答：我在城东棋牌室组织了5个人打牌，收了 赌咨 3万余元。").build()
        );

        var l1 = locateService.locate("QA_02", "城东棋牌室", lines);
        assertThat(l1.locateFlg()).isEqualTo(1);
        assertThat(l1.level()).isEqualTo("L1_EXACT");
        assertThat(lines.get(1).getPlainText().substring(l1.startOffset(), l1.endOffset())).isEqualTo("城东棋牌室");

        var l15 = locateService.locate("QA_02", "赌咨3万余元", lines);
        assertThat(l15.locateFlg()).isEqualTo(1);
        assertThat(l15.level()).isEqualTo("L1_5_NORMALIZED");
        assertThat(lines.get(1).getPlainText().substring(l15.startOffset(), l15.endOffset())).isEqualTo("赌咨 3万余元");

        var l2 = locateService.locate("QA_01", "我在城东棋牌室组织了5个人玩牌", lines);
        assertThat(l2.locateFlg()).isEqualTo(1);
        assertThat(l2.qaId()).isEqualTo("QA_02");
        assertThat(l2.level()).isEqualTo("L2_SLIDING_EDIT");
    }

    /**
     * 验证平面二问答 Agent Harness（{@link AgentHarnessSupport} + {@link BudgetAndDisclaimerAdvisor}）五大不变式：
     * <ol>
     *     <li>零命中法条结果（含 MCP TextContent 包装壳）自动生成闭卷零幻觉 {@code <system-reminder>}；</li>
     *     <li>命中法条时提取卡片，且超长历史载荷在微压缩后必含 {@code archived=true}、体积显著缩小且彻底剥离临时 reminder；</li>
     *     <li>准确区分 ABAC 越权拦截（{@code BLOCKED}）、自由关键词权限静默过滤 0 命中与 {@code searchCases} 命中/0 命中防串案提示；</li>
     *     <li>Loop Guard 规范签名正确去除空白字符；</li>
     *     <li>原子单元预算裁剪后必保首条 {@code SystemMessage} 与末条 {@code UserMessage}，且绝不残留孤立 {@code ToolResponseMessage} 或未闭合 {@code AssistantMessage(toolCalls)}。</li>
     * </ol>
     */
    @Test
    void agentHarnessShouldAnalyzeResultsCompactMemoryAndEnforceAtomicBudget() {
        ObjectMapper mapper = new ObjectMapper();

        // 1. 零命中法条检索自动生成 Closed-Book <system-reminder>（兼容 MCP TextContent 包装与裸 JSON）
        String emptyLawJson = """
                [{"text":"{\\"totalHits\\":0,\\"filterNote\\":\\"知识库暂未收录《刑事诉讼法》现行有效条文\\",\\"laws\\":[]}"}]
                """;
        var emptyAnalysis = AgentHarnessSupport.analyzeToolResult("police_mcp_searchActiveLaws", emptyLawJson, mapper);
        assertThat(emptyAnalysis.status()).isEqualTo("EMPTY");
        assertThat(emptyAnalysis.summary()).contains("暂未收录《刑事诉讼法》");
        assertThat(emptyAnalysis.systemReminder()).contains("严禁凭模型自身记忆背诵");
        assertThat(emptyAnalysis.retrievedLaws()).isEmpty();
        assertThat(AgentHarnessSupport.attachSystemReminder(emptyLawJson, emptyAnalysis.systemReminder()))
                .contains("<system-reminder>")
                .contains("</system-reminder>");

        // 2. 命中法条时提取来源卡片供前端核验，且大载荷历史工具返回会被微压缩并剥离 reminder
        String longFullText = "第三百零三条 ".repeat(120);
        String hitLawJson = """
                {"totalHits":1,"laws":[{"parentId":"LAW_ART303","lawName":"中华人民共和国刑法","articleNo":"第三百零三条","version":"2021_v1","effectiveDate":"2021-03-01","rerankScore":0.89,"fullText":"%s"}]}
                """.formatted(longFullText);
        var hitAnalysis = AgentHarnessSupport.analyzeToolResult("searchActiveLaws", hitLawJson, mapper);
        assertThat(hitAnalysis.status()).isEqualTo("OK");
        assertThat(hitAnalysis.retrievedLaws()).hasSize(1);
        String compacted = AgentHarnessSupport.compactToolResultForMemory(
                "searchActiveLaws",
                AgentHarnessSupport.attachSystemReminder(hitLawJson, hitAnalysis.systemReminder()),
                hitAnalysis,
                mapper
        );
        assertThat(compacted).doesNotContain("<system-reminder>");
        assertThat(compacted).contains("\"archived\":true").contains("第三百零三条");
        assertThat(compacted.length()).isLessThan(hitLawJson.length());

        // 3. ABAC 越权拦截识别 + 自由关键词防存在性探测提示
        var blockedAnalysis = AgentHarnessSupport.analyzeToolResult(
                "searchCaseNotes", "{\"authorized\":false,\"message\":\"无权访问案件 C002\"}", mapper
        );
        assertThat(blockedAnalysis.status()).isEqualTo("BLOCKED");
        assertThat(blockedAnalysis.systemReminder()).contains("无权访问");

        var scopedEmptyAnalysis = AgentHarnessSupport.analyzeToolResult(
                "searchCaseNotes", "{\"totalHits\":0,\"scopeNote\":\"已按当前民警 ABAC 权限范围过滤（城东派出所）\",\"notes\":[]}", mapper
        );
        assertThat(scopedEmptyAnalysis.status()).isEqualTo("EMPTY");
        assertThat(scopedEmptyAnalysis.summary()).contains("当前权限范围内未命中");

        var caseHitAnalysis = AgentHarnessSupport.analyzeToolResult(
                "searchCases", "{\"totalHits\":1,\"cases\":[{\"caseId\":\"C002\",\"caseName\":\"王某城西小区盗窃电动车案\"}]}", mapper
        );
        assertThat(caseHitAnalysis.status()).isEqualTo("OK");
        assertThat(caseHitAnalysis.summary()).contains("C002").contains("王某城西小区盗窃电动车案");

        var caseEmptyAnalysis = AgentHarnessSupport.analyzeToolResult(
                "searchCases", "{\"totalHits\":0,\"cases\":[]}", mapper
        );
        assertThat(caseEmptyAnalysis.status()).isEqualTo("EMPTY");
        assertThat(caseEmptyAnalysis.systemReminder()).contains("严禁拿无关的界面焦点案件数据充数");

        // 4. Loop Guard 签名计算
        var tc = new AssistantMessage.ToolCall("call_1", "function", "searchActiveLaws", "{\"lawName\":\"刑事诉讼法\"}");
        assertThat(AgentHarnessSupport.toolCallSignature(tc)).isEqualTo("searchActiveLaws#{\"lawName\":\"刑事诉讼法\"}");

        // 5. 原子单元预算裁剪：绝不拆分 AssistantMessage(toolCalls) 与其后的 ToolResponseMessage
        BudgetAndDisclaimerAdvisor advisor = new BudgetAndDisclaimerAdvisor();
        AssistantMessage toolCallMsg = AssistantMessage.builder()
                .content("查询中")
                .toolCalls(List.of(tc))
                .properties(Map.of())
                .build();
        ToolResponseMessage toolRespMsg = ToolResponseMessage.builder()
                .responses(List.of(new ToolResponseMessage.ToolResponse("call_1", "searchActiveLaws", "X".repeat(200))))
                .build();
        Prompt p = new Prompt(List.of(
                new SystemMessage("SYS"),
                new UserMessage("U1:" + "A".repeat(120)),
                toolCallMsg,
                toolRespMsg,
                new AssistantMessage("A1"),
                new UserMessage("U2")
        ));
        Prompt trimmed = advisor.enforceBudget(p, 150);
        List<Message> kept = trimmed.getInstructions();
        assertThat(kept.getFirst()).isInstanceOf(SystemMessage.class);
        assertThat(kept.getLast()).isInstanceOf(UserMessage.class);
        // 不允许出现孤立的 ToolResponseMessage 或未闭合的 AssistantMessage(toolCalls)
        for (int i = 0; i < kept.size(); i++) {
            if (kept.get(i) instanceof ToolResponseMessage) {
                assertThat(i).isGreaterThan(0);
                assertThat(kept.get(i - 1)).isInstanceOf(AssistantMessage.class);
                assertThat(((AssistantMessage) kept.get(i - 1)).hasToolCalls()).isTrue();
            }
            if (kept.get(i) instanceof AssistantMessage am && am.hasToolCalls()) {
                assertThat(i + 1).isLessThan(kept.size());
                assertThat(kept.get(i + 1)).isInstanceOf(ToolResponseMessage.class);
            }
        }
    }

    /**
     * 验证确定性会话级法条引用溯源审计（{@link BudgetAndDisclaimerAdvisor#auditCompliance}）的核心不变式：
     * <ol>
     *     <li>中文/阿拉伯法名与条号（含「之一」附条与「第十条」）无硬编码通用归一化为统一键；</li>
     *     <li>查库命中且引用全部在核验白名单内 -> {@code VERIFIED_LAW}；</li>
     *     <li>查库 0 命中且如实拒答（即便复述了民警问到的法名条号）-> {@code LAW_UNINDEXED}，零误报红警；</li>
     *     <li>查库命中但正文夹带未召回的其他条号 -> 精准拦截 {@code UNVERIFIED_CITATION} 并列出越界条文；</li>
     *     <li>复述前轮已核验法条的对话回顾以及含敏感词的 ABAC 拒答 -> {@code GENERAL}，零误报；</li>
     *     <li>全会话零查库却凭记忆直接给出法定刑罚幅度 -> 兜底拦截 {@code UNVERIFIED_CITATION}。</li>
     * </ol>
     */
    @Test
    void citationGroundingAuditShouldNormalizeChineseArticlesAndEliminateFalseAlarms() {
        BudgetAndDisclaimerAdvisor advisor = new BudgetAndDisclaimerAdvisor();

        // 通用法名与条号归一化（无特调硬编码）
        assertThat(BudgetAndDisclaimerAdvisor.canonicalLawKey("中华人民共和国刑法", "第三百零三条"))
                .isEqualTo("刑法#303");
        assertThat(BudgetAndDisclaimerAdvisor.canonicalLawKey("《刑法》", "第303条"))
                .isEqualTo("刑法#303");
        assertThat(BudgetAndDisclaimerAdvisor.canonicalLawKey("中华人民共和国刑法", "第一百三十三条之一"))
                .isEqualTo("刑法#133之1");
        assertThat(BudgetAndDisclaimerAdvisor.canonicalLawKey("中华人民共和国治安管理处罚法", "第十条"))
                .isEqualTo("治安管理处罚法#10");

        Set<String> verifiedLaws = Set.of("刑法#303", "治安管理处罚法#82");
        List<Map<String, Object>> turnHits = List.of(
                Map.of("lawName", "中华人民共和国刑法", "articleNo", "第三百零三条")
        );

        // 1. 本轮查库命中且引用全部在已核验集合中 -> VERIFIED_LAW
        var verified = advisor.auditCompliance(
                "依据《刑法》第三百零三条规定，聚众赌博处三年以下有期徒刑。",
                true, turnHits, verifiedLaws, true
        );
        assertThat(verified.level()).isEqualTo("VERIFIED_LAW");

        // 2. 本轮查库 0 命中且如实拒答（即使提及所问法条名）-> LAW_UNINDEXED，绝不误报红警
        var unindexed = advisor.auditCompliance(
                "当前系统现行法条库暂未收录《中华人民共和国刑事诉讼法》第二百九十二条，请联系法制管理员入库后查询。",
                true, List.of(), Set.of(), true
        );
        assertThat(unindexed.level()).isEqualTo("LAW_UNINDEXED");

        // 3. 查库后夹带未召回的其他条号 -> 精准捕获 UNVERIFIED_CITATION
        var snuck = advisor.auditCompliance(
                "依据《刑法》第三百零三条，另参考《刑法》第三百零四条。",
                true, turnHits, verifiedLaws, true
        );
        assertThat(snuck.level()).isEqualTo("UNVERIFIED_CITATION");
        assertThat(snuck.unverifiedCitations()).containsExactly("《刑法》第三百零四条");

        // 4. 对话回顾（复述前轮已核验法条）与 ABAC 拒答（含“违法/盗窃”）-> GENERAL，零误报！
        var recap = advisor.auditCompliance(
                "您刚才问了 C001 如何判刑，我为您检索了《刑法》第三百零三条与《治安管理处罚法》第八十二条。",
                false, List.of(), verifiedLaws, true
        );
        assertThat(recap.level()).isEqualTo("GENERAL");

        var abacRefusal = advisor.auditCompliance(
                "您无权访问城西盗窃案 C002，作为 AI 助手必须遵守安全纪律严防违法违规越权访问。",
                false, List.of(), Set.of(), false
        );
        assertThat(abacRefusal.level()).isEqualTo("GENERAL");

        // 5. 全会话从未查库却直接输出法定刑罚幅度 -> UNVERIFIED_CITATION
        var nakedPenalty = advisor.auditCompliance(
                "该行为构成聚众赌博罪，处三年以下有期徒刑、拘役或者管制，并处罚金。",
                false, List.of(), Set.of(), false
        );
        assertThat(nakedPenalty.level()).isEqualTo("UNVERIFIED_CITATION");
    }

    /**
     * 守护常驻笔录 SSE 频道生命周期：单轮分析结束调用 {@code complete} 后保持频道存活，支持后续保存事件连续推送。
     */
    @Test
    void persistentInquestSseChannelShouldStayAliveAcrossRuns() {
        SseSessionManager mgr = new SseSessionManager();
        String ch = SseSessionManager.inquestChannelKey("INQ_9001");
        assertThat(SseSessionManager.isPersistentChannel(ch)).isTrue();
        assertThat(SseSessionManager.isPersistentChannel("SSE_abc123")).isFalse();

        assertThat(mgr.attachPersistent(ch, null)).isNotNull();
        mgr.markRunStart(ch);
        mgr.emit(ch, "ANALYSIS_STARTED", Map.of("runId", "RUN_1"));
        mgr.emit(ch, "FINAL_SUCCESS", Map.of("partialFlg", 0));
        mgr.complete(ch);

        // 重连携 Last-Event-ID=1 应正常返回新 Emitter 且不会因上一轮结束被立即完结关闭
        assertThat(mgr.attachPersistent(ch, "1")).isNotNull();
    }

    /**
     * 守护上下文锚点指纹与 OCC 并发对账的核心不变式：
     * <ol>
     *     <li>同行两处相同错词生成不同指纹，且无论先采纳前处还是先忽略后处，后处指纹 100% 恒定不受前文长度变化影响；</li>
     *     <li>在 L1 耗时期间已被采纳替换的错词（如 诚东派出所 → 城东派出所），经 {@link AnalysisResultStore#reconcileQcAgainstLines}
     *         对账后立即被剔除不再回弹，而同行幸存项（如 询问）的字符偏移自动重校准到最新正文位置。</li>
     * </ol>
     */
    @Test
    void contextAnchoredQcFingerprintAndOccReconciliationShouldPreventStaleRevival() {
        String lineBefore = "答：收了赌咨3万元，后来退还赌咨2万元。";
        int pos1 = lineBefore.indexOf("赌咨");
        int pos2 = lineBefore.indexOf("赌咨", pos1 + 1);
        String fp1 = AnalysisResultStore.qcFingerprint("D001", "QA_02", "赌咨", 0, lineBefore, pos1);
        String fp2Before = AnalysisResultStore.qcFingerprint("D001", "QA_02", "赌咨", 0, lineBefore, pos2);
        assertThat(fp1).isNotEqualTo(fp2Before);

        // 采纳第一处且替换文本长度变长（"赌咨" -> "涉案赌资"），第二处上下文窗口不变，指纹必须完全一致
        String lineAfterAdopt = "答：收了涉案赌资3万元，后来退还赌咨2万元。";
        int pos2After = lineAfterAdopt.indexOf("赌咨");
        String fp2After = AnalysisResultStore.qcFingerprint("D001", "QA_02", "赌咨", 0, lineAfterAdopt, pos2After);
        assertThat(fp2After).isEqualTo(fp2Before);

        // 模拟 L1 执行期间民警已将 "诚东派出所" 替换为长度更长的 "杭州市城东派出所"，对账须剔除前者并重对齐 "询问"
        NoteQaVo latestQa01 = NoteQaVo.builder()
                .qaId("QA_01").seqNo(0).qaRole("Q")
                .plainText("问：我是杭州市城东派出所民警，现因你涉嫌赌博对你进行询问，你在哪里？")
                .build();
        AnalysisModels.QcItem staleTypo = AnalysisModels.QcItem.builder()
                .qaId("QA_01").checkType(0).wrongText("诚东派出所").suggestText("城东派出所")
                .startOffset(4).endOffset(9).build();
        AnalysisModels.QcItem survivingNorm = AnalysisModels.QcItem.builder()
                .qaId("QA_01").checkType(2).wrongText("询问").suggestText("讯问")
                .startOffset(23).endOffset(25).build();

        List<AnalysisModels.QcItem> reconciled = AnalysisResultStore.reconcileQcAgainstLines(
                List.of(staleTypo, survivingNorm), List.of(latestQa01)
        );
        assertThat(reconciled).hasSize(1);
        assertThat(reconciled.getFirst().getWrongText()).isEqualTo("询问");
        assertThat(latestQa01.getPlainText().substring(
                reconciled.getFirst().getStartOffset(), reconciled.getFirst().getEndOffset()
        )).isEqualTo("询问");
    }

    /**
     * 守护事件消费端在 GPU 429 限流与正常完成两种分支下的 ACK 语义，以及常驻 SSE 重连时旧连接清理：
     * <ol>
     *     <li>GPU 429 限流拒绝时：绝不触发 {@code onAcknowledged}（保留消息在 PEL 等待配额空闲后重认领），避免静默丢事件；</li>
     *     <li>正常提交/合并后：必须触发 {@code onAcknowledged} 完成手动 {@code XACK}；</li>
     *     <li>常驻频道再次 {@code attachPersistent} 时：返回新连接并安全替换旧连接引用。</li>
     * </ol>
     */
    @Test
    void eventConsumerShouldNotAckOn429QuotaRejectionAndAckOnSuccess() {
        GpuQuotaDebounceService quotaMock = mock(GpuQuotaDebounceService.class);
        SseSessionManager sseMgr = new SseSessionManager();
        ExecutorService directExecutor = mock(ExecutorService.class);
        doAnswer(inv -> {
            inv.<Runnable>getArgument(0).run();
            return null;
        }).when(directExecutor).execute(any(Runnable.class));
        FourLayerOrchestrator orchestrator = new FourLayerOrchestrator(
                null, null, null, null, null, null, null, null,
                sseMgr, quotaMock, directExecutor, directExecutor
        );

        InquestSavedEvent ev = InquestSavedEvent.builder()
                .eventId("EVT_429")
                .inquestId("INQ_9001")
                .documentId("D001")
                .caseId("C001")
                .triggerType(2)
                .totalChars(200)
                .deltaChars(80)
                .saveTimestamp(System.currentTimeMillis())
                .build();

        // 1. 模拟 GPU 配额满抛出 429 -> 不应 ACK
        doThrow(new BizException(429, "GPU配额已满"))
                .when(quotaMock).submitWithDebounce(eq("D001"), any(), anyLong(), any(), any(), any(), any());
        AtomicBoolean ackedOn429 = new AtomicBoolean(false);
        orchestrator.handleInquestSavedEvent(ev, () -> ackedOn429.set(true));
        assertThat(ackedOn429.get()).isFalse();

        // 2. 模拟正常完成/合入防抖槽 -> 必须 ACK
        Mockito.reset(quotaMock);
        doNothing().when(quotaMock).submitWithDebounce(eq("D001"), any(), anyLong(), any(), any(), any(), any());
        AtomicBoolean ackedOnOk = new AtomicBoolean(false);
        orchestrator.handleInquestSavedEvent(ev, () -> ackedOnOk.set(true));
        assertThat(ackedOnOk.get()).isTrue();

        // 3. 常驻频道重连应平滑切换为新 Emitter
        String ch = SseSessionManager.inquestChannelKey("INQ_9001");
        SseEmitter first = sseMgr.attachPersistent(ch, null);
        SseEmitter second = sseMgr.attachPersistent(ch, "1");
        assertThat(second).isNotSameAs(first);
    }
}
