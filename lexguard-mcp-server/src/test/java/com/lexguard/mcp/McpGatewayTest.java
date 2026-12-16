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

class McpGatewayTest {

    @AfterEach
    void tearDown() {
        PoliceContextHolder.clear();
    }

    @Test
    void businessToolsShouldRejectMissingJwtAndForwardValidJwt() {
        McpDownstreamClient downstream = Mockito.mock(McpDownstreamClient.class);
        PoliceMcpTools tools = new PoliceMcpTools(downstream);

        assertThrows(SecurityException.class, () -> tools.queryPersonZoneStatus("C002"));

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

        PoliceMcpTools tools = new PoliceMcpTools(downstream);
        Map<String, Object> res = tools.searchActiveLaws("为赌博提供条件", null, null);
        List<Map<String, Object>> laws = (List<Map<String, Object>>) res.get("laws");
        assertEquals(1, laws.size());
        assertEquals("第八十二条", laws.getFirst().get("articleNo"));
        assertFalse(laws.getFirst().containsKey("bm25Rank"));
        assertFalse(laws.getFirst().containsKey("rrfScore"));

        // 验证 ARTICLE_LOOKUP 场景下 lawName / articleNo 透传给 8084 Self-Query，并将 filterNote 明确返回给 8081 大模型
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
