package com.lexguard.ai.client;

import com.lexguard.common.api.ApiResponse;
import com.lexguard.common.api.BizException;
import com.lexguard.common.dto.BizContractDtos;
import com.lexguard.common.model.InquestContext;
import com.lexguard.common.model.NoteQaVo;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.List;

/**
 * 【平面一：微服务内部 RPC 客户端】供 8081 Workflow 编排引擎确定性调用 {@code biz-server (8083)} 内部接口。
 * <p>
 * 架构边界说明：
 * <ul>
 *     <li>本客户端仅用于<b>平面一（四层质检分析管线）</b>的后端确定性数据同步——拉取审讯权威上下文、要件/错别字字典、
 *         回写笔录投影、触发 Neo4j 图谱重建与记录打印审计。</li>
 *     <li><b>平面二（智能问答 Agent）</b>严禁绕过本客户端直读涉密案情，所有问答查询必须经 {@code mcp-server (8082)}
 *         携带民警 JWT 执行实时 ABAC 权限校验。</li>
 * </ul>
 */
@Slf4j
@Component
public class BizInternalClient {

    private final RestClient bizRestClient;

    public BizInternalClient(@Qualifier("bizRestClient") RestClient bizRestClient) {
        this.bizRestClient = bizRestClient;
    }

    /**
     * 拉取指定审讯场次的权威上下文（案件信息、被讯问人、案由、办案机构及历史笔录元数据）。
     * <p>
     * 属于管线强依赖入口：下游异常或未查到记录时直接抛出 {@link BizException} 阻断分析，防止基于缺失基线误判。
     */
    public BizContractDtos.InquestContextResponse getInquestContext(String inquestId) {
        ApiResponse<BizContractDtos.InquestContextResponse> resp = bizRestClient.get()
                .uri("/internal/biz/inquests/{inquestId}/context", inquestId)
                .retrieve()
                .body(new ParameterizedTypeReference<>() {
                });
        if (resp == null || resp.code() != 200 || resp.data() == null) {
            throw new BizException(resp != null ? resp.code() : 500,
                    resp != null && resp.message() != null ? resp.message() : "拉取审讯权威上下文失败");
        }
        return resp.data();
    }

    /**
     * 按笔录类型与案由拉取「法定要件核查字典」（供 L2 要件覆盖度检查使用）。
     * <p>
     * 弱依赖容错：下游不可用时仅告警并返回空列表，不中断其余质检层级。
     */
    public List<BizContractDtos.ElementDictDto> listElements(String recordType, String caseReason) {
        try {
            ApiResponse<List<BizContractDtos.ElementDictDto>> resp = bizRestClient.get()
                    .uri(uriBuilder -> uriBuilder.path("/internal/biz/dict/elements")
                            .queryParam("recordType", recordType == null ? "" : recordType)
                            .queryParam("caseReason", caseReason == null ? "" : caseReason)
                            .build())
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {
                    });
            return (resp != null && resp.data() != null) ? resp.data() : List.of();
        } catch (Exception e) {
            log.warn("Failed to fetch elements from biz-server: {}", e.getMessage());
            return List.of();
        }
    }

    /**
     * 拉取当前启用的错别字/口语纠偏业务词典（供 L1 规则引擎执行零模型成本的确定性初筛）。
     */
    public List<BizContractDtos.TypoDictDto> listActiveTypos() {
        ApiResponse<List<BizContractDtos.TypoDictDto>> resp = bizRestClient.get()
                .uri("/internal/biz/dict/typo/active")
                .retrieve()
                .body(new ParameterizedTypeReference<>() {
                });
        return (resp != null && resp.data() != null) ? resp.data() : List.of();
    }

    /**
     * 将结构化切分后的笔录问答行回写投影至 {@code biz-server}（同步落库/ES 并计算相对上一轮的增量字数 {@code deltaChars}）。
     * <p>
     * 下游调用异常时降级在本地按全部字符数构造兜底响应，确保分析主流程继续推进。
     */
    public BizContractDtos.NoteProjectResponse projectNote(InquestContext ctx, List<NoteQaVo> lines) {
        try {
            ApiResponse<BizContractDtos.NoteProjectResponse> resp = bizRestClient.post()
                    .uri("/internal/biz/notes/project")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(BizContractDtos.NoteProjectRequest.builder().context(ctx).lines(lines).build())
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {
                    });
            if (resp != null && resp.data() != null) {
                return resp.data();
            }
        } catch (Exception e) {
            log.warn("Failed to project note via biz-server for docId={}: {}", ctx.getDocumentId(), e.getMessage());
        }
        int total = lines == null ? 0 : lines.stream().mapToInt(l -> l.getPlainText().length()).sum();
        return BizContractDtos.NoteProjectResponse.builder().totalChars(total).deltaChars(total).build();
    }

    /**
     * 在 L3 事实卡实体/关系抽取完成后，通知 {@code biz-server} 异步刷新该案的 Neo4j 涉案人员关系图谱。
     * 属于旁路增强操作，失败仅记告警，不回滚质检结果。
     */
    public void triggerGraphRebuild(BizContractDtos.GraphRebuildRequest req) {
        try {
            bizRestClient.post()
                    .uri("/internal/biz/graph/rebuild")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(req)
                    .retrieve()
                    .toBodilessEntity();
        } catch (Exception e) {
            log.warn("Failed to trigger Neo4j graph rebuild via biz-server: {}", e.getMessage());
        }
    }

    /**
     * 记录笔录打印前合规门禁检查（正常放行或民警强制打印）的留痕审计日志，失败仅记告警。
     */
    public void recordPrintAudit(BizContractDtos.PrintAuditRequest req) {
        try {
            bizRestClient.post()
                    .uri("/internal/biz/print-audit")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(req)
                    .retrieve()
                    .toBodilessEntity();
        } catch (Exception e) {
            log.warn("Failed to record print audit via biz-server: {}", e.getMessage());
        }
    }
}
