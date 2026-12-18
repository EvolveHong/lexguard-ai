package com.lexguard.mcp;

import com.lexguard.common.dto.RagContractDtos;
import com.lexguard.common.security.PoliceContextHolder;
import com.lexguard.common.security.PolicePrincipal;
import com.lexguard.mcp.client.McpDownstreamClient;
import com.lexguard.mcp.tool.PoliceMcpTools;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code lexguard-mcp-server} 网关核心安全与数据裁剪契约单元测试。
 * <p>
 * 通过 Mock {@link McpDownstreamClient} 在无外部 {@code biz-server}/{@code rag-server} 服务依赖下验证纯薄网关的关键不变式：
 * 涉密工具的 JWT 强校验与原样透传、法条检索响应的 Token 字段裁剪与 Self-Query 缺库提示透传。
 */
class McpGatewayTest {

    /**
     * 每个用例结束后强制清空线程安全上下文，避免测试线程复用导致前序用例的身份状态串入后续用例。
     */
    @AfterEach
    void tearDown() {
        PoliceContextHolder.clear();
    }

    /**
     * 场景：涉密业务工具的身份守卫与下游 JWT 透传（以 {@code queryPersonZoneStatus} 为例）。
     * 核心断言：
     * 1) 未写入 PoliceContextHolder 时直接抛出 {@link SecurityException} 拒绝访问，不触发任何下游调用；
     * 2) 写入合法民警主体与原始 JWT 后，工具将原始令牌原样透传给下游 {@code biz-server} 客户端，并完整返回业务中台的 ABAC 拦截响应。
     */
    @Test
    void businessToolsShouldRejectMissingJwtAndForwardValidJwt() {
        McpDownstreamClient downstream = Mockito.mock(McpDownstreamClient.class);
        PoliceMcpTools tools = new PoliceMcpTools(downstream);

        // 1. 无身份上下文调用涉密工具必须立刻抛出 SecurityException
        assertThrows(SecurityException.class, () -> tools.queryPersonZoneStatus("C002"));

        // 2. 注入已验签民警身份与原始 JWT，验证原样透传给 biz-server 且正确回传 ABAC 拦截结果
        PolicePrincipal principal = new PolicePrincipal(
                "P10086", "张警官", "ORG_CHENGDONG", "城东派出所", "3301/330102",
                List.of(PolicePrincipal.ROLE_HANDLER), null
        );
        PoliceContextHolder.set(principal, "jwt-token-xyz");
        when(downstream.queryPersonZoneStatus("jwt-token-xyz", "C002"))
                .thenReturn(Map.of("authorized", false, "message", "ABAC拦截"));

        Map<String, Object> res = tools.queryPersonZoneStatus("C002");
        assertEquals(Boolean.FALSE, res.get("authorized"));
        verify(downstream).queryPersonZoneStatus("jwt-token-xyz", "C002");
    }

    /**
     * 场景：现行法条检索工具（{@code searchActiveLaws}）面向 LLM 的输出裁剪与 Self-Query 精确查条透传。
     * 核心断言：
     * 1) 案情检索返回结果保留权威条文核心字段（如 articleNo），严格剔除 bm25Rank / rrfScore 等调试排序字段以节省 Token；
     * 2) 明确指定法名与条号（ARTICLE_LOOKUP）时，参数精准透传至 {@code rag-server}，且将法律检索服务返回的 queryType 与 filterNote（缺库说明）透传给 {@code ai-server} 大模型防止幻觉。
     */
    @Test
    @SuppressWarnings("unchecked")
    void searchActiveLawsShouldTrimDebugRankFieldsForLlm() {
        McpDownstreamClient downstream = Mockito.mock(McpDownstreamClient.class);
        RagContractDtos.LawSearchHitDto hit = RagContractDtos.LawSearchHitDto.builder()
                .parentId("LAW_ART82")
                .lawName("中华人民共和国治安管理处罚法")
                .version("2026_v1")
                .articleNo("第八十二条")
                .effectiveDate("2026-01-01")
                .fullText("以营利为目的，为赌博提供条件的...")
                .bm25Rank(2)
                .knnRank(1)
                .rrfScore(0.032)
                .rerankScore(0.71)
                .build();
        when(downstream.searchActiveLaws("为赌博提供条件", 5, null, null)).thenReturn(
                RagContractDtos.LawSearchTraceDto.builder()
                        .rawQuery("为赌博提供条件")
                        .queryType("BYPASSED")
                        .rewrittenQuery("为赌博提供条件")
                        .results(List.of(hit))
                        .build()
        );

        // 1. 验证普通案情检索：保留权威条号，且 bm25Rank / rrfScore 调试字段已被裁剪
        PoliceMcpTools tools = new PoliceMcpTools(downstream);
        Map<String, Object> res = tools.searchActiveLaws("为赌博提供条件", null, null);
        List<Map<String, Object>> laws = (List<Map<String, Object>>) res.get("laws");
        assertEquals(1, laws.size());
        assertEquals("第八十二条", laws.getFirst().get("articleNo"));
        assertFalse(laws.getFirst().containsKey("bm25Rank"));
        assertFalse(laws.getFirst().containsKey("rrfScore"));

        // 2. 验证 ARTICLE_LOOKUP 场景下 lawName / articleNo 透传给 rag-server Self-Query，并将 filterNote 明确返回给 ai-server 大模型
        when(downstream.searchActiveLaws("刑事诉讼法第二百九十二条", 5, "刑事诉讼法", "第二百九十二条")).thenReturn(
                RagContractDtos.LawSearchTraceDto.builder()
                        .rawQuery("刑事诉讼法第二百九十二条")
                        .queryType("ARTICLE_LOOKUP")
                        .targetLawName("刑事诉讼法")
                        .targetArticleNo("第二百九十二条")
                        .filterNote("知识库暂未收录《刑事诉讼法》现行有效条文")
                        .rewrittenQuery("刑事诉讼法第二百九十二条")
                        .results(List.of())
                        .build()
        );
        Map<String, Object> lookupRes = tools.searchActiveLaws("刑事诉讼法第二百九十二条", "刑事诉讼法", "第二百九十二条");
        assertEquals(0, lookupRes.get("totalHits"));
        assertEquals("ARTICLE_LOOKUP", lookupRes.get("queryType"));
        assertEquals("知识库暂未收录《刑事诉讼法》现行有效条文", lookupRes.get("filterNote"));
        verify(downstream).searchActiveLaws("刑事诉讼法第二百九十二条", 5, "刑事诉讼法", "第二百九十二条");
    }
}
