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
 * 【平面一：微服务内部 RPC 客户端】供 8081 Workflow 引擎确定性调用 biz-server (8083) 内部接口。
 */
@Slf4j
@Component
public class BizInternalClient {

    private final RestClient bizRestClient;

    public BizInternalClient(@Qualifier("bizRestClient") RestClient bizRestClient) {
        this.bizRestClient = bizRestClient;
    }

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

    public List<BizContractDtos.TypoDictDto> listActiveTypos() {
        ApiResponse<List<BizContractDtos.TypoDictDto>> resp = bizRestClient.get()
                .uri("/internal/biz/dict/typo/active")
                .retrieve()
                .body(new ParameterizedTypeReference<>() {
                });
        return (resp != null && resp.data() != null) ? resp.data() : List.of();
    }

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
