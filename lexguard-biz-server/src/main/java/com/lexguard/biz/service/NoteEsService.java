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
 * 审讯笔录正文 ES CQRS 投影与强 ABAC 全文检索领域服务（归属 {@code lexguard-biz-server} 独占 {@code lg_note_qa} 索引）。
 *
 * <p>上下游调用方：
 * <ul>
 *   <li><b>{@code BizEsIndexInitializer}</b>：应用启动就绪时触发空库补齐或映射热升级后的存量全量回刷；</li>
 *   <li><b>业务中台笔录保存主流程（{@code InquestBizService}）</b>：MySQL 事务提交后本地调用 {@link #projectNoteAndComputeDelta}
 *       完成 CQRS 投影并计算权威增量字数 {@code deltaChars}，彻底消除旧版由 ai-server 反向回推投影的职责倒挂；</li>
 *   <li><b>MCP 网关（透传民警 JWT）</b>：经 {@code /internal/biz/notes/search} 执行带 ABAC 强控的笔录正文检索。</li>
 * </ul>
 *
 * <p>核心架构不变式：
 * <ol>
 *   <li><b>双分支安全检索模型</b>：显式指定 {@code caseId}（点查）直查 MySQL {@code lg_case_info} 做实时 ABAC 拦截并触发 Read-Repair；
 *       未指定 {@code caseId}（全局搜索）严格依赖 ES Pre-filter 静默过滤权限切片，贯彻防存在性探测（Anti-Existence-Leakage）；</li>
 *   <li><b>双子字段高精度检索</b>：{@code plain_text}（IK）管中文语义分词召回，{@code plain_text.cjk}（standard {@code match_phrase}）
 *       管倒排级 O(1) 精确字序列与数词量词匹配，彻底解决 IK 切词边界漏召回；</li>
 *   <li><b>CQRS 兜底不漏查</b>：通过“启动幂等同步 + 映射升级回刷 + 点查 Read-Repair”三道防线确保 MySQL 与 ES 最终一致。</li>
 * </ol>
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
     * 启动期 CQRS 幂等同步：扫描 MySQL 全量审讯主表，仅对在 ES {@code lg_note_qa} 中尚无有效投影（{@code valid_flg=1}）
     * 的笔录执行补齐投影，确保冷库启动或从未跑过 ai-server 分析的存量笔录均可被立即检索。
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
     * 索引映射无停机热升级（例如在线补齐 {@code plain_text.cjk} 子字段）后的存量全量幂等回刷：
     * 将 MySQL 中的全部审讯笔录重新写入 ES，使历史文档也能立即构建 {@code plain_text.cjk} 倒排索引。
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

    /**
     * 执行笔录问答行的 CQRS 投影写入并计算增量变化字数（供 AI 编排服务判断是否触发增量 LLM 重分析）：
     * <ol>
     *   <li>先统计该文书上一次有效投影的总字数 {@code prevTotalChars}，与本次总字数求绝对差值 {@code deltaChars}；</li>
     *   <li>通过 {@code updateByQuery} 将同一 {@code document_id} 下的旧问答行批量软删除（{@code valid_flg = 0}）；</li>
     *   <li>按确定性主键 {@code md5(documentId|qaId|seqNo)} 批量 {@code Bulk} 写入新版本，同时冗余写入 ABAC 权限字段
     *       （{@code org_id}/{@code org_path}/{@code handler_ids}）并指定 {@code Refresh.True} 保证写入立即可检；</li>
     *   <li>首次投影（旧字数为 0 且差值为 0）时以当前全文字数作为 {@code effectiveDelta} 返回。</li>
     * </ol>
     */
    public BizContractDtos.NoteProjectResponse projectNoteAndComputeDelta(InquestContext ctx, List<NoteQaVo> lines) {
        int prevTotalChars = loadPreviousNoteCharCount(ctx.getDocumentId());
        int currTotalChars = lines == null ? 0 : lines.stream().mapToInt(l -> l.getPlainText().length()).sum();
        int deltaChars = Math.abs(currTotalChars - prevTotalChars);

        if (lines != null && !lines.isEmpty()) {
            try {
                // 先将本文书历史有效问答行逻辑失效（valid_flg=0），避免旧版已被删除的段落继续残留在检索结果中
                esClient.updateByQuery(u -> u
                        .index(LexGuardConstants.ES_IDX_NOTE_QA)
                        .query(q -> q.term(t -> t.field("document_id").value(ctx.getDocumentId())))
                        .script(s -> s.source("ctx._source.valid_flg = 0"))
                        .refresh(false));

                // 整篇笔录指纹：用于识别笔录整体内容版本变化
                String contentHash = PiiMaskUtil.md5Hex(lines.stream().map(NoteQaVo::getPlainHash).reduce("", String::concat));
                // Refresh.True 确保 Bulk 完成后立刻对紧随其后的笔录检索可见（避免近实时 1s 刷新延迟导致刚写完查不到）
                BulkRequest.Builder br = new BulkRequest.Builder().refresh(Refresh.True);
                String nowIso = Instant.now().toString();
                for (NoteQaVo line : lines) {
                    // 确定性文档 ID，保证同一问答行重复回刷时幂等覆盖不产生重复脏文档
                    String docId = PiiMaskUtil.md5Hex(ctx.getDocumentId() + "|" + line.getQaId() + "|" + line.getSeqNo());
                    Map<String, Object> doc = new LinkedHashMap<>();
                    doc.put("case_id", ctx.getCaseId());
                    doc.put("document_id", ctx.getDocumentId());
                    doc.put("qa_id", line.getQaId());
                    doc.put("seq_no", line.getSeqNo());
                    doc.put("qa_role", line.getQaRole());
                    doc.put("person_name", ctx.getPersonName());
                    // 冗余写入 ABAC 权限标签，使无 caseId 全局搜索可在 ES filter 层零回表完成权限切片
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

    /**
     * 供 MCP 网关透传 JWT 调用的涉密笔录 ABAC 检索接口（双安全分支 + 双子字段精确召回）：
     * <ul>
     *   <li><b>分支 A（显式指定 {@code caseId} 点查）</b>：直查 MySQL {@code lg_case_info} 做实时权威 ABAC 校验，
     *       越权显式返回 {@code authorized=false}（与办案区状态查询权限语义对齐）；鉴权通过后执行 Read-Repair 自动补齐缺失 ES 投影；</li>
     *   <li><b>分支 B（未指定 {@code caseId} 全局关键词搜索）</b>：严格通过 ES {@code filter} 做 Pre-filter 静默权限切片，
     *       无权案件不暴露任何存在性信号（Anti-Existence-Leakage）；</li>
     *   <li><b>双子字段查询机制</b>：对关键词及其拆分词项同时查询 {@code plain_text}（IK 语义分词）、
     *       {@code plain_text.cjk}（standard {@code match_phrase} 倒排精确字符/数词量词序列匹配）及 {@code person_name} 精确词项；
     *       当仅指定 {@code caseId} 且关键词为空时，按 {@code document_id + seq_no} 升序返回笔录完整正文片段。</li>
     * </ul>
     */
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
            // 构造 ES Pre-filter 强制过滤条件（不计入 BM25 打分且走 Filter Cache，兼顾安全与性能）
            List<Query> filters = new ArrayList<>();
            // 仅命中当前有效版本（排除历史软删段落）
            filters.add(Query.of(q -> q.term(t -> t.field("valid_flg").value(1))));
            if (!cleanCaseId.isEmpty()) {
                filters.add(Query.of(q -> q.term(t -> t.field("case_id").value(cleanCaseId))));
            }
            if (principal.isCityAuditor()) {
                // 市局法制审核员：按行政层级 org_path 前缀（如 3301/）跨所审查
                filters.add(Query.of(q -> q.prefix(p -> p.field("org_path").value(principal.auditOrgPrefix()))));
            } else {
                // 基层办案民警：强控“同办案单位 AND 本人在主办/协办列表中”双重交集
                filters.add(Query.of(q -> q.term(t -> t.field("org_id").value(principal.orgId()))));
                filters.add(Query.of(q -> q.term(t -> t.field("handler_ids").value(principal.userId()))));
            }

            // 按 caseId 全文浏览最多取 30 段问答；带关键词检索按相关度取前 15 段
            int limit = cleanKeyword.isEmpty() ? 30 : 15;
            SearchResponse<JsonNode> resp = esClient.search(s -> {
                s.index(LexGuardConstants.ES_IDX_NOTE_QA)
                        .size(limit)
                        .query(q -> q.bool(b -> {
                            if (!cleanKeyword.isEmpty()) {
                                List<String> tokens = splitSearchTokens(cleanKeyword);
                                // 通道 1：整串关键词走 IK 主字段做语义分词匹配
                                b.should(sh -> sh.match(mt -> mt.field("plain_text").query(cleanKeyword)));
                                for (String tok : tokens) {
                                    if (tok.length() >= 2) {
                                        // 通道 2：拆分后的独立词项走 IK 主字段召回
                                        b.should(sh -> sh.match(mt -> mt.field("plain_text").query(tok)));
                                        // 通道 3：standard 子字段 match_phrase：O(1) 倒排精确字符/数词量词序列匹配（解决 IK 将“3万余元”切开导致搜“3万”漏召回）
                                        b.should(sh -> sh.matchPhrase(mp -> mp.field("plain_text.cjk").query(tok)));
                                    }
                                    // 通道 4：支持直接按涉案人实名精确命中其名下笔录段落
                                    b.should(sh -> sh.term(t -> t.field("person_name").value(tok)));
                                }
                                b.minimumShouldMatch("1");
                            }
                            b.filter(filters);
                            return b;
                        }));
                if (cleanKeyword.isEmpty()) {
                    // 无关键词点查案件时按文书编号与问答序号升序还原真实笔录阅读顺序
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

    /**
     * CQRS Read-Repair 兜底：对已获授权点查的指定案件，逐笔录检查 ES 投影是否缺失并即时从 MySQL 补刷入 ES。
     */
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

    /**
     * 检查指定笔录文书在 ES {@code lg_note_qa} 中是否缺少有效投影（{@code valid_flg=1} 文档数为 0）。
     */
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

    /**
     * 将单条 MySQL {@link InquestInfoEntity} 装配为 {@link InquestContext} + 结构化问答行并投影到 ES。
     *
     * @return 实际完成投影返回 {@code true}；原始正文为空或缺少关联案件/涉案人时返回 {@code false}
     */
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

    /**
     * 将多关键词检索串按空白、中英文逗号、顿号及分号拆分为有序去重词项列表，
     * 供 ES {@code plain_text} / {@code plain_text.cjk} / {@code person_name} 多通道召回使用。
     */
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

    /**
     * 安全反序列化 JSON 字符串数组（用于解析 {@code handlerIds} 与 {@code rawHtmlJson}），异常时降级返回空列表。
     */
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

    /**
     * 统计指定笔录文书在 ES 中当前有效版本（{@code valid_flg=1}）的总字符数，用于计算本次投影的增量字数变化。
     */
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
