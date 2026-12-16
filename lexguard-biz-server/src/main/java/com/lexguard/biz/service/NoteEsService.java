package com.lexguard.biz.service;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.Refresh;
import co.elastic.clients.elasticsearch._types.SortOrder;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch.core.BulkRequest;
import co.elastic.clients.elasticsearch.core.CountResponse;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.Hit;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lexguard.biz.infrastructure.entity.CaseInfoEntity;
import com.lexguard.biz.infrastructure.entity.InquestInfoEntity;
import com.lexguard.biz.infrastructure.entity.PersonInfoEntity;
import com.lexguard.biz.infrastructure.mapper.CaseInfoMapper;
import com.lexguard.biz.infrastructure.mapper.InquestInfoMapper;
import com.lexguard.biz.infrastructure.mapper.PersonInfoMapper;
import com.lexguard.common.dto.BizContractDtos;
import com.lexguard.common.model.InquestContext;
import com.lexguard.common.model.LexGuardConstants;
import com.lexguard.common.model.NoteQaVo;
import com.lexguard.common.security.PoliceContextHolder;
import com.lexguard.common.security.PolicePrincipal;
import com.lexguard.common.util.NoteHtmlParser;
import com.lexguard.common.util.PiiMaskUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 审讯笔录正文 ES 投影与带 ABAC 强制过滤的全文检索服务（独占 lg_note_qa 索引）：
 * - 显式指定 caseId（Point Lookup）：直查 MySQL lg_case_info 做实时 ABAC 鉴权，无权显式返回 authorized=false，与办案区查询完全对齐；
 * - 未指定 caseId（Global Keyword Search）：仅在 ES Pre-filter 权限切片内检索，严格贯彻防存在性探测（Anti-Existence-Leakage）；
 * - 内置 CQRS 初始投影与 Read-Repair 兜底，防止冷库或未分析笔录出现漏查。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class NoteEsService {

    private final ElasticsearchClient esClient;
    private final CaseInfoMapper caseMapper;
    private final InquestInfoMapper inquestMapper;
    private final PersonInfoMapper personMapper;
    private final ObjectMapper objectMapper;

    /**
     * 启动 CQRS 幂等补齐：将 MySQL 中尚未投影到 ES lg_note_qa 的审讯笔录同步入库，确保冷库或部分分析场景均不漏查。
     */
    public void ensureInitialProjectionIfEmpty() {
        try {
            List<InquestInfoEntity> allInquests = inquestMapper.selectList(
                    new LambdaQueryWrapper<InquestInfoEntity>().orderByAsc(InquestInfoEntity::getInquestId));
            int projectedDocs = 0;
            for (InquestInfoEntity inq : allInquests) {
                if (isMissingEsProjection(inq.getDocumentId()) && projectInquestEntity(inq)) {
                    projectedDocs++;
                }
            }
            if (projectedDocs > 0) {
                log.info("BizServer CQRS startup sync projected {} missing inquest notes into {}",
                        projectedDocs, LexGuardConstants.ES_IDX_NOTE_QA);
            }
        } catch (Exception e) {
            log.warn("CQRS initial projection skipped for {}: {}", LexGuardConstants.ES_IDX_NOTE_QA, e.getMessage());
        }
    }

    /**
     * 映射无停机升级（如新增 plain_text.cjk 子字段）后幂等回刷存量笔录，使新子字段立刻生效。
     */
    public void reprojectAllInquests() {
        try {
            List<InquestInfoEntity> allInquests = inquestMapper.selectList(
                    new LambdaQueryWrapper<InquestInfoEntity>().orderByAsc(InquestInfoEntity::getInquestId));
            int projectedDocs = 0;
            for (InquestInfoEntity inq : allInquests) {
                if (projectInquestEntity(inq)) {
                    projectedDocs++;
                }
            }
            if (projectedDocs > 0) {
                log.info("BizServer CQRS mapping backfill re-projected {} inquest notes into {}",
                        projectedDocs, LexGuardConstants.ES_IDX_NOTE_QA);
            }
        } catch (Exception e) {
            log.warn("CQRS mapping backfill skipped for {}: {}", LexGuardConstants.ES_IDX_NOTE_QA, e.getMessage());
        }
    }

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
        String cleanKeyword = keyword == null ? "" : keyword.trim();
        String cleanCaseId = caseId == null ? "" : caseId.trim();
        String userLabel = principal.userName() + "(" + principal.orgName() + ")";
        log.info("[BIZ:searchCaseNotes] user={} org={} keyword={} caseId={}",
                principal.userId(), principal.orgId(), cleanKeyword, cleanCaseId);

        if (cleanKeyword.isEmpty() && cleanCaseId.isEmpty()) {
            return Map.of(
                    "authorizedUser", userLabel,
                    "totalHits", 0,
                    "notes", List.of(),
                    "message", "请提供案情检索关键词或明确案件编号（caseId）"
            );
        }

        // 分支 A：显式指定 caseId（Point Lookup）→ 直查 MySQL 做实时 ABAC 校验，与 queryPersonZoneStatus 权限语义完全对齐
        CaseInfoEntity explicitCase = null;
        if (!cleanCaseId.isEmpty()) {
            explicitCase = caseMapper.selectById(cleanCaseId);
            if (explicitCase == null) {
                return Map.of(
                        "found", false,
                        "authorizedUser", userLabel,
                        "totalHits", 0,
                        "notes", List.of(),
                        "message", "未找到案件 " + cleanCaseId
                );
            }
            List<String> handlers = parseJsonList(explicitCase.getHandlerIds());
            if (!principal.canAccessCase(explicitCase.getOrgId(), explicitCase.getOrgPath(), handlers)) {
                log.warn("[ABAC_DENIED] user={} tried to search notes of case={} owned by {}",
                        principal.userId(), cleanCaseId, explicitCase.getOrgId());
                return Map.of(
                        "authorized", false,
                        "authorizedUser", userLabel,
                        "totalHits", 0,
                        "notes", List.of(),
                        "message", "无权访问案件 " + cleanCaseId + "（ABAC 权限拦截：非本办案单位主办/协办民警或上级审核员）"
                );
            }
            // Read-Repair：已获授权的指定案件，补齐 MySQL 中尚未投影到 ES 的笔录文书
            repairMissingCaseProjection(cleanCaseId);
        }

        try {
            List<Query> filters = new ArrayList<>();
            filters.add(Query.of(q -> q.term(t -> t.field("valid_flg").value(1))));
            if (!cleanCaseId.isEmpty()) {
                filters.add(Query.of(q -> q.term(t -> t.field("case_id").value(cleanCaseId))));
            }
            if (principal.isCityAuditor()) {
                filters.add(Query.of(q -> q.prefix(p -> p.field("org_path").value(principal.auditOrgPrefix()))));
            } else {
                filters.add(Query.of(q -> q.term(t -> t.field("org_id").value(principal.orgId()))));
                filters.add(Query.of(q -> q.term(t -> t.field("handler_ids").value(principal.userId()))));
            }

            int limit = cleanKeyword.isEmpty() ? 30 : 15;
            SearchResponse<JsonNode> resp = esClient.search(s -> {
                s.index(LexGuardConstants.ES_IDX_NOTE_QA)
                        .size(limit)
                        .query(q -> q.bool(b -> {
                            if (!cleanKeyword.isEmpty()) {
                                List<String> tokens = splitSearchTokens(cleanKeyword);
                                b.should(sh -> sh.match(mt -> mt.field("plain_text").query(cleanKeyword)));
                                for (String tok : tokens) {
                                    if (tok.length() >= 2) {
                                        b.should(sh -> sh.match(mt -> mt.field("plain_text").query(tok)));
                                        // standard 子字段 match_phrase：O(1) 倒排精确字符/数词量词序列匹配（解决 IK 将“3万余元”切开导致搜“3万”漏召回）
                                        b.should(sh -> sh.matchPhrase(mp -> mp.field("plain_text.cjk").query(tok)));
                                    }
                                    b.should(sh -> sh.term(t -> t.field("person_name").value(tok)));
                                }
                                b.minimumShouldMatch("1");
                            }
                            b.filter(filters);
                            return b;
                        }));
                if (cleanKeyword.isEmpty()) {
                    s.sort(so -> so.field(f -> f.field("document_id").order(SortOrder.Asc)))
                            .sort(so -> so.field(f -> f.field("seq_no").order(SortOrder.Asc)));
                }
                return s;
            }, JsonNode.class);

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

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("authorizedUser", userLabel);
            if (explicitCase != null) {
                out.put("authorized", true);
                out.put("caseId", explicitCase.getCaseId());
                out.put("caseName", explicitCase.getCaseName());
                out.put("caseType", explicitCase.getCaseType());
                out.put("caseReason", explicitCase.getCaseReason());
                out.put("orgName", explicitCase.getOrgName());
            } else {
                // 分支 B：自由关键词全局检索 → 坚持 Pre-filter 静默过滤（防存在性探测），并明确标注权限范围
                out.put("scopeNote", "已按当前民警 ABAC 权限范围过滤（" + principal.orgName() + "）");
            }
            out.put("totalHits", items.size());
            out.put("notes", items);
            return out;
        } catch (Exception e) {
            log.error("[BIZ:searchCaseNotes] failed: {}", e.getMessage());
            return Map.of("error", "笔录检索失败: " + e.getMessage(), "notes", List.of());
        }
    }

    private void repairMissingCaseProjection(String caseId) {
        try {
            List<InquestInfoEntity> inquests = inquestMapper.selectList(
                    new LambdaQueryWrapper<InquestInfoEntity>()
                            .eq(InquestInfoEntity::getCaseId, caseId)
                            .orderByAsc(InquestInfoEntity::getInquestId));
            for (InquestInfoEntity inq : inquests) {
                if (isMissingEsProjection(inq.getDocumentId())) {
                    projectInquestEntity(inq);
                }
            }
        } catch (Exception e) {
            log.debug("CQRS read-repair skipped for case={}: {}", caseId, e.getMessage());
        }
    }

    private boolean isMissingEsProjection(String documentId) {
        if (documentId == null || documentId.isBlank()) {
            return false;
        }
        try {
            CountResponse resp = esClient.count(c -> c
                    .index(LexGuardConstants.ES_IDX_NOTE_QA)
                    .query(q -> q.bool(b -> b
                            .filter(f -> f.term(t -> t.field("document_id").value(documentId)))
                            .filter(f -> f.term(t -> t.field("valid_flg").value(1)))
                    )));
            return resp.count() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean projectInquestEntity(InquestInfoEntity inq) {
        if (inq == null || inq.getRawHtmlJson() == null || inq.getRawHtmlJson().isBlank()) {
            return false;
        }
        CaseInfoEntity ci = caseMapper.selectById(inq.getCaseId());
        PersonInfoEntity pi = personMapper.selectById(inq.getPersonId());
        if (ci == null || pi == null) {
            return false;
        }
        List<NoteQaVo> lines = NoteHtmlParser.parseSegments(parseJsonList(inq.getRawHtmlJson()));
        if (lines.isEmpty()) {
            return false;
        }
        InquestContext ctx = InquestContext.builder()
                .inquestId(inq.getInquestId())
                .documentId(inq.getDocumentId())
                .caseId(ci.getCaseId())
                .caseName(ci.getCaseName())
                .caseType(ci.getCaseType())
                .caseReason(ci.getCaseReason())
                .recordType(inq.getRecordType())
                .personId(pi.getPersonId())
                .personName(pi.getPersonName())
                .personRole(pi.getPersonRole())
                .orgId(ci.getOrgId())
                .orgName(ci.getOrgName())
                .orgPath(ci.getOrgPath())
                .handlerIds(parseJsonList(ci.getHandlerIds()))
                .build();
        projectNoteAndComputeDelta(ctx, lines);
        return true;
    }

    static List<String> splitSearchTokens(String keyword) {
        if (keyword == null || keyword.isBlank()) {
            return List.of();
        }
        Set<String> out = new LinkedHashSet<>();
        for (String part : keyword.trim().split("[\\s,，、;；]+")) {
            String t = part.trim();
            if (!t.isEmpty()) {
                out.add(t);
            }
        }
        return new ArrayList<>(out);
    }

    private List<String> parseJsonList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<>() {
            });
        } catch (Exception e) {
            return List.of();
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
