package com.lexguard.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lexguard.ai.qa.AgentHarnessSupport;
import com.lexguard.ai.qa.BudgetAndDisclaimerAdvisor;
import com.lexguard.ai.service.EvidenceLocateService;
import com.lexguard.common.model.NoteQaVo;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class AiPipelineCoreTest {

    private final EvidenceLocateService locateService = new EvidenceLocateService();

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
}
