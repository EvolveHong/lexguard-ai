package com.lexguard.biz.service;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.Refresh;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch.core.BulkRequest;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.Hit;
import com.fasterxml.jackson.databind.JsonNode;
import com.lexguard.common.dto.BizContractDtos;
import com.lexguard.common.model.InquestContext;
import com.lexguard.common.model.LexGuardConstants;
import com.lexguard.common.model.NoteQaVo;
import com.lexguard.common.security.PoliceContextHolder;
import com.lexguard.common.security.PolicePrincipal;
import com.lexguard.common.util.PiiMaskUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 审讯笔录正文 ES 投影与带 ABAC 强制过滤的全文检索服务（独占 lg_note_qa 索引）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class NoteEsService {

    private final ElasticsearchClient esClient;

    public BizContractDtos.NoteProjectResponse projectNoteAndComputeDelta(InquestContext ctx, List<NoteQaVo> lines) {
        int prevTotalChars = loadPreviousNoteCharCount(ctx.getDocumentId());
        int currTotalChars = lines == null ? 0 : lines.stream().mapToInt(l -> l.getPlainText().length()).sum();
        int deltaChars = Math.abs(currTotalChars - prevTotalChars);

        if (lines != null && !lines.isEmpty()) {
            try {
                esClient.updateByQuery(u -> u
                        .index(LexGuardConstants.ES_IDX_NOTE_QA)
                        .query(q -> q.term(t -> t.field("document_id").value(ctx.getDocumentId())))
                        .script(s -> s.source("ctx._source.valid_flg = 0"))
                        .refresh(false));

                String contentHash = PiiMaskUtil.md5Hex(lines.stream().map(NoteQaVo::getPlainHash).reduce("", String::concat));
                BulkRequest.Builder br = new BulkRequest.Builder().refresh(Refresh.True);
                String nowIso = Instant.now().toString();
                for (NoteQaVo line : lines) {
                    String docId = PiiMaskUtil.md5Hex(ctx.getDocumentId() + "|" + line.getQaId() + "|" + line.getSeqNo());
                    Map<String, Object> doc = new LinkedHashMap<>();
                    doc.put("case_id", ctx.getCaseId());
                    doc.put("document_id", ctx.getDocumentId());
                    doc.put("qa_id", line.getQaId());
                    doc.put("seq_no", line.getSeqNo());
                    doc.put("qa_role", line.getQaRole());
                    doc.put("person_name", ctx.getPersonName());
                    doc.put("org_id", ctx.getOrgId());
                    doc.put("org_path", ctx.getOrgPath());
                    doc.put("handler_ids", ctx.getHandlerIds());
                    doc.put("plain_text", line.getPlainText());
                    doc.put("plain_hash", line.getPlainHash());
                    doc.put("content_hash", contentHash);
                    doc.put("valid_flg", 1);
                    doc.put("update_time", nowIso);

                    br.operations(op -> op.index(i -> i
                            .index(LexGuardConstants.ES_IDX_NOTE_QA)
                            .id(docId)
                            .document(doc)));
                }
                esClient.bulk(br.build());
            } catch (Exception e) {
                log.warn("Failed to project lg_note_qa for docId={}: {}", ctx.getDocumentId(), e.getMessage());
            }
        }
        int effectiveDelta = (deltaChars == 0 && prevTotalChars == 0) ? currTotalChars : deltaChars;
        return BizContractDtos.NoteProjectResponse.builder()
                .totalChars(currTotalChars)
                .deltaChars(effectiveDelta)
                .build();
    }

    public Map<String, Object> searchCaseNotesWithAbac(String keyword, String caseId) {
        PolicePrincipal principal = PoliceContextHolder.getPrincipal();
        if (principal == null) {
            throw new SecurityException("未携带有效民警 JWT 身份凭证，拒绝检索涉密审讯笔录");
        }
        log.info("[BIZ:searchCaseNotes] user={} org={} keyword={} caseId={}",
                principal.userId(), principal.orgId(), keyword, caseId);

        try {
            List<Query> filters = new ArrayList<>();
            filters.add(Query.of(q -> q.term(t -> t.field("valid_flg").value(1))));
            if (caseId != null && !caseId.isBlank()) {
                filters.add(Query.of(q -> q.term(t -> t.field("case_id").value(caseId.trim()))));
            }
            if (principal.isCityAuditor()) {
                filters.add(Query.of(q -> q.prefix(p -> p.field("org_path").value(principal.auditOrgPrefix()))));
            } else {
                filters.add(Query.of(q -> q.term(t -> t.field("org_id").value(principal.orgId()))));
                filters.add(Query.of(q -> q.term(t -> t.field("handler_ids").value(principal.userId()))));
            }

            SearchResponse<JsonNode> resp = esClient.search(s -> s
                            .index(LexGuardConstants.ES_IDX_NOTE_QA)
                            .size(10)
                            .query(q -> q.bool(b -> {
                                if (keyword != null && !keyword.isBlank()) {
                                    b.must(m -> m.match(mt -> mt.field("plain_text").query(keyword.trim())));
                                }
                                b.filter(filters);
                                return b;
                            })),
                    JsonNode.class);

            List<Map<String, Object>> items = new ArrayList<>();
            for (Hit<JsonNode> hit : resp.hits().hits()) {
                JsonNode src = hit.source();
                if (src == null) {
                    continue;
                }
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("caseId", src.path("case_id").asText(""));
                row.put("documentId", src.path("document_id").asText(""));
                row.put("qaId", src.path("qa_id").asText(""));
                row.put("personName", src.path("person_name").asText(""));
                row.put("plainText", src.path("plain_text").asText(""));
                items.add(row);
            }
            return Map.of(
                    "authorizedUser", principal.userName() + "(" + principal.orgName() + ")",
                    "totalHits", items.size(),
                    "notes", items
            );
        } catch (Exception e) {
            log.error("[BIZ:searchCaseNotes] failed: {}", e.getMessage());
            return Map.of("error", "笔录检索失败: " + e.getMessage(), "notes", List.of());
        }
    }

    private int loadPreviousNoteCharCount(String documentId) {
        try {
            SearchResponse<JsonNode> resp = esClient.search(s -> s
                            .index(LexGuardConstants.ES_IDX_NOTE_QA)
                            .size(500)
                            .query(q -> q.bool(b -> b
                                    .filter(f -> f.term(t -> t.field("document_id").value(documentId)))
                                    .filter(f -> f.term(t -> t.field("valid_flg").value(1)))
                            )),
                    JsonNode.class);
            int total = 0;
            for (Hit<JsonNode> hit : resp.hits().hits()) {
                if (hit.source() != null) {
                    total += hit.source().path("plain_text").asText("").length();
                }
            }
            return total;
        } catch (Exception e) {
            return 0;
        }
    }
}
