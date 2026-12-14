package com.lexguard.biz.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.lexguard.biz.infrastructure.entity.PersonInfoEntity;
import com.lexguard.biz.infrastructure.mapper.PersonInfoMapper;
import com.lexguard.common.dto.BizContractDtos;
import com.lexguard.common.model.InquestContext;
import com.lexguard.common.model.LexGuardConstants;
import com.lexguard.common.security.PoliceContextHolder;
import com.lexguard.common.security.PolicePrincipal;
import com.lexguard.common.util.PiiMaskUtil;
import com.lexguard.common.util.TextNormalizeUtil;
import lombok.extern.slf4j.Slf4j;
import org.neo4j.driver.Driver;
import org.neo4j.driver.Record;
import org.neo4j.driver.Session;
import org.neo4j.driver.Values;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Neo4j 案件关系图谱服务（归属 biz-server 独占 Neo4j）：
 * - 三层实体对齐：L1 实名跨案唯一 / L2 无证案间隔离 / L3 本案拼音或 JW>=0.90 标 SUSPECT_SAME；
 * - 案件级 Redisson RLock + 按 entityKey 字典序单事务原子重建；
 * - 对外提供前端全案图谱查询 + 给 MCP 转发调用的 ABAC 强过滤人员图谱查询。
 */
@Slf4j
@Service
public class CaseGraphService {

    private static final Set<String> ALLOWED_SUBLABELS = Set.of("Person", "Org", "Place", "Item");

    private final Driver neo4jDriver;
    private final RedissonClient redissonClient;
    private final PersonInfoMapper personInfoMapper;
    private final ExecutorService graphExecutor;

    public CaseGraphService(Driver neo4jDriver,
                            RedissonClient redissonClient,
                            PersonInfoMapper personInfoMapper,
                            @Qualifier("graphExecutor") ExecutorService graphExecutor) {
        this.neo4jDriver = neo4jDriver;
        this.redissonClient = redissonClient;
        this.personInfoMapper = personInfoMapper;
        this.graphExecutor = graphExecutor;
    }

    public record AlignedNode(String entityKey, String name, String entityType, String subLabel,
                              String maskedIdNo, String role) {
    }

    public record AlignedEdge(String fromKey, String toKey, String relType, String caseId,
                              String recordId, String qaId, String quote, double confidence,
                              boolean suspectSame, String orgId, String orgPath, List<String> handlerIds) {
    }

    public void rebuildCaseGraphAsync(BizContractDtos.GraphRebuildRequest req) {
        graphExecutor.execute(() -> rebuildCaseGraphSync(req));
    }

    public void rebuildCaseGraphSync(BizContractDtos.GraphRebuildRequest req) {
        if (req == null || req.getContext() == null || req.getFactCards() == null || req.getFactCards().isEmpty()) {
            return;
        }
        InquestContext ctx = req.getContext();
        String caseId = ctx.getCaseId();
        RLock caseLock = redissonClient.getLock(LexGuardConstants.REDIS_GRAPH_LOCK_PREFIX + caseId);
        boolean locked = false;
        try {
            locked = caseLock.tryLock(3, TimeUnit.SECONDS);
            if (!locked) {
                log.debug("Skip concurrent graph rebuild for caseId={}", caseId);
                return;
            }
            List<PersonInfoEntity> dbPersons = personInfoMapper.selectList(new LambdaQueryWrapper<PersonInfoEntity>()
                    .eq(PersonInfoEntity::getCaseId, caseId));
            Map<String, PersonInfoEntity> realPersonByName = new HashMap<>();
            for (PersonInfoEntity p : dbPersons) {
                realPersonByName.put(p.getPersonName(), p);
            }

            Map<String, AlignedNode> nodesByKey = new LinkedHashMap<>();
            Map<String, String> nameToKeyInCase = new HashMap<>();

            for (PersonInfoEntity p : dbPersons) {
                String key = buildEntityKey(caseId, p.getPersonName(), "PERSON", p.getIdNo());
                nodesByKey.put(key, new AlignedNode(
                        key, p.getPersonName(), "PERSON", "Person",
                        PiiMaskUtil.maskIdNo(p.getIdNo()), p.getPersonRole()
                ));
                nameToKeyInCase.put(p.getPersonName(), key);
            }

            List<AlignedEdge> edges = new ArrayList<>();
            for (BizContractDtos.GraphFactCardDto fc : req.getFactCards()) {
                if (fc.getEntities() != null) {
                    for (BizContractDtos.GraphEntityDto ent : fc.getEntities()) {
                        if (ent.getName() == null || ent.getName().isBlank()) {
                            continue;
                        }
                        String idNo = (ent.getIdNo() != null && !ent.getIdNo().isBlank())
                                ? ent.getIdNo()
                                : (realPersonByName.containsKey(ent.getName()) ? realPersonByName.get(ent.getName()).getIdNo() : "");
                        String normType = normalizeType(ent.getType());
                        String key = buildEntityKey(caseId, ent.getName().trim(), normType, idNo);
                        nodesByKey.putIfAbsent(key, new AlignedNode(
                                key, ent.getName().trim(), normType, toSubLabel(normType),
                                idNo.isBlank() ? "" : PiiMaskUtil.maskIdNo(idNo),
                                ent.getRole() == null ? "" : ent.getRole()
                        ));
                        nameToKeyInCase.putIfAbsent(ent.getName().trim(), key);
                    }
                }

                if (fc.getRelations() != null) {
                    for (BizContractDtos.GraphRelationDto rel : fc.getRelations()) {
                        if (rel.getFrom() == null || rel.getTo() == null
                                || rel.getFrom().isBlank() || rel.getTo().isBlank()
                                || rel.getQuote() == null || rel.getQuote().isBlank()) {
                            continue;
                        }
                        String fromKey = resolveOrCreateEntityKey(caseId, rel.getFrom().trim(), "PERSON",
                                realPersonByName, nodesByKey, nameToKeyInCase);
                        String toKey = resolveOrCreateEntityKey(caseId, rel.getTo().trim(), inferTargetType(rel.getRelType()),
                                realPersonByName, nodesByKey, nameToKeyInCase);
                        if (fromKey.equals(toKey)) {
                            continue;
                        }
                        edges.add(new AlignedEdge(
                                fromKey, toKey,
                                rel.getRelType() == null || rel.getRelType().isBlank() ? "RELATED_TO" : rel.getRelType(),
                                caseId, fc.getDocumentId(),
                                rel.getQaId() == null ? "" : rel.getQaId(),
                                rel.getQuote(), rel.getConfidence() <= 0 ? 0.85 : rel.getConfidence(),
                                false, ctx.getOrgId(), ctx.getOrgPath(),
                                ctx.getHandlerIds() == null ? List.of() : ctx.getHandlerIds()
                        ));
                    }
                }
            }

            List<AlignedNode> personNodes = nodesByKey.values().stream()
                    .filter(n -> "PERSON".equals(n.entityType()))
                    .toList();
            for (int i = 0; i < personNodes.size(); i++) {
                for (int j = i + 1; j < personNodes.size(); j++) {
                    AlignedNode a = personNodes.get(i);
                    AlignedNode b = personNodes.get(j);
                    if (a.name().equals(b.name())) {
                        continue;
                    }
                    boolean samePinyin = !TextNormalizeUtil.toPinyin(a.name()).isBlank()
                            && TextNormalizeUtil.toPinyin(a.name()).equals(TextNormalizeUtil.toPinyin(b.name()));
                    boolean highJw = TextNormalizeUtil.jaroWinkler(a.name(), b.name()) >= 0.90;
                    if (samePinyin || highJw) {
                        edges.add(new AlignedEdge(
                                a.entityKey(), b.entityKey(), "SUSPECT_SAME",
                                caseId, ctx.getDocumentId(), "",
                                "同案疑似同音/形近同一人（" + a.name() + " ↔ " + b.name() + "），请民警核实",
                                0.92, true, ctx.getOrgId(), ctx.getOrgPath(),
                                ctx.getHandlerIds() == null ? List.of() : ctx.getHandlerIds()
                        ));
                    }
                }
            }

            List<AlignedNode> sortedNodes = nodesByKey.values().stream()
                    .sorted(Comparator.comparing(AlignedNode::entityKey))
                    .toList();

            try (Session session = neo4jDriver.session()) {
                session.executeWrite(tx -> {
                    tx.run("MATCH ()-[r:REL {case_id: $caseId}]-() DELETE r",
                            Values.parameters("caseId", caseId)).consume();

                    for (AlignedNode n : sortedNodes) {
                        String safeLabel = ALLOWED_SUBLABELS.contains(n.subLabel()) ? n.subLabel() : "Item";
                        String mergeNode = "MERGE (e:Entity {entity_key: $key}) " +
                                "SET e:" + safeLabel + ", e.name = $name, e.entity_type = $type, " +
                                "e.masked_id_no = $maskedIdNo, e.role = $role";
                        tx.run(mergeNode, Values.parameters(
                                "key", n.entityKey(),
                                "name", n.name(),
                                "type", n.entityType(),
                                "maskedIdNo", n.maskedIdNo(),
                                "role", n.role()
                        )).consume();
                    }

                    for (AlignedEdge edge : edges) {
                        String mergeEdge = """
                                MATCH (a:Entity {entity_key: $fromKey}), (b:Entity {entity_key: $toKey})
                                CREATE (a)-[r:REL {
                                    case_id: $caseId,
                                    record_id: $recordId,
                                    qa_id: $qaId,
                                    rel_type: $relType,
                                    quote: $quote,
                                    confidence: $confidence,
                                    suspect_same: $suspectSame,
                                    org_id: $orgId,
                                    org_path: $orgPath,
                                    handler_ids: $handlerIds
                                }]->(b)
                                """;
                        tx.run(mergeEdge, Values.parameters(
                                "fromKey", edge.fromKey(),
                                "toKey", edge.toKey(),
                                "caseId", edge.caseId(),
                                "recordId", edge.recordId(),
                                "qaId", edge.qaId(),
                                "relType", edge.relType(),
                                "quote", edge.quote(),
                                "confidence", edge.confidence(),
                                "suspectSame", edge.suspectSame(),
                                "orgId", edge.orgId(),
                                "orgPath", edge.orgPath(),
                                "handlerIds", edge.handlerIds()
                        )).consume();
                    }
                    return null;
                });
            }
            log.info("BizServer rebuilt Neo4j case graph for caseId={}: nodes={}, edges={}",
                    caseId, sortedNodes.size(), edges.size());
        } catch (Exception e) {
            log.warn("Failed to rebuild Neo4j case graph for caseId={}: {}", caseId, e.getMessage());
        } finally {
            if (locked && caseLock.isHeldByCurrentThread()) {
                caseLock.unlock();
            }
        }
    }

    public Map<String, Object> queryCaseGraph(String caseId) {
        Map<String, Map<String, Object>> nodeMap = new LinkedHashMap<>();
        List<Map<String, Object>> edgeList = new ArrayList<>();
        try (Session session = neo4jDriver.session()) {
            String cypher = """
                    MATCH (a:Entity)-[r:REL {case_id: $caseId}]->(b:Entity)
                    RETURN a.entity_key AS fromKey, a.name AS fromName, a.entity_type AS fromType, a.masked_id_no AS fromIdNo,
                           b.entity_key AS toKey, b.name AS toName, b.entity_type AS toType, b.masked_id_no AS toIdNo,
                           r.rel_type AS relType, r.qa_id AS qaId, r.quote AS quote,
                           coalesce(r.suspect_same, false) AS suspectSame
                    """;
            for (Record rec : session.run(cypher, Values.parameters("caseId", caseId)).list()) {
                String fk = rec.get("fromKey").asString("");
                String tk = rec.get("toKey").asString("");
                nodeMap.putIfAbsent(fk, Map.of(
                        "id", fk,
                        "name", rec.get("fromName").asString(""),
                        "type", rec.get("fromType").asString(""),
                        "maskedIdNo", rec.get("fromIdNo").asString("")
                ));
                nodeMap.putIfAbsent(tk, Map.of(
                        "id", tk,
                        "name", rec.get("toName").asString(""),
                        "type", rec.get("toType").asString(""),
                        "maskedIdNo", rec.get("toIdNo").asString("")
                ));
                Map<String, Object> edge = new LinkedHashMap<>();
                edge.put("source", fk);
                edge.put("target", tk);
                edge.put("relType", rec.get("relType").asString(""));
                edge.put("qaId", rec.get("qaId").asString(""));
                edge.put("quote", rec.get("quote").asString(""));
                edge.put("suspectSame", rec.get("suspectSame").asBoolean(false));
                edgeList.add(edge);
            }
        } catch (Exception e) {
            log.warn("Failed to query Neo4j graph for caseId={}: {}", caseId, e.getMessage());
        }
        return Map.of(
                "caseId", caseId,
                "nodes", new ArrayList<>(nodeMap.values()),
                "edges", edgeList
        );
    }

    public Map<String, Object> queryPersonGraphWithAbac(String personName) {
        PolicePrincipal principal = PoliceContextHolder.getPrincipal();
        if (principal == null) {
            throw new SecurityException("未携带有效民警 JWT 身份凭证，拒绝访问涉密关系图谱");
        }
        log.info("[BIZ:queryPersonGraph] user={} org={} personName={}",
                principal.userId(), principal.orgId(), personName);

        String cypher = principal.isCityAuditor()
                ? """
                  MATCH (a:Entity)-[r:REL]-(b:Entity)
                  WHERE a.name CONTAINS $name
                    AND r.org_path STARTS WITH $auditPrefix
                  RETURN a.name AS fromName, a.entity_type AS fromType, a.masked_id_no AS fromIdNo,
                         r.rel_type AS relType, b.name AS toName, b.entity_type AS toType,
                         r.case_id AS caseId, r.qa_id AS qaId, r.quote AS quote,
                         coalesce(r.suspect_same, false) AS suspectSame
                  LIMIT 25
                  """
                : """
                  MATCH (a:Entity)-[r:REL]-(b:Entity)
                  WHERE a.name CONTAINS $name
                    AND r.org_id = $orgId
                    AND $userId IN r.handler_ids
                  RETURN a.name AS fromName, a.entity_type AS fromType, a.masked_id_no AS fromIdNo,
                         r.rel_type AS relType, b.name AS toName, b.entity_type AS toType,
                         r.case_id AS caseId, r.qa_id AS qaId, r.quote AS quote,
                         coalesce(r.suspect_same, false) AS suspectSame
                  LIMIT 25
                  """;

        try (Session session = neo4jDriver.session()) {
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("name", personName == null ? "" : personName.trim());
            params.put("orgId", principal.orgId());
            params.put("userId", principal.userId());
            params.put("auditPrefix", principal.auditOrgPrefix() == null ? "" : principal.auditOrgPrefix());

            List<Map<String, Object>> edges = new ArrayList<>();
            for (Record rec : session.run(cypher, Values.value(params)).list()) {
                Map<String, Object> edge = new LinkedHashMap<>();
                edge.put("fromName", rec.get("fromName").asString(""));
                edge.put("fromType", rec.get("fromType").asString(""));
                edge.put("fromMaskedIdNo", rec.get("fromIdNo").asString(""));
                edge.put("relType", rec.get("relType").asString(""));
                edge.put("toName", rec.get("toName").asString(""));
                edge.put("toType", rec.get("toType").asString(""));
                edge.put("caseId", rec.get("caseId").asString(""));
                edge.put("qaId", rec.get("qaId").asString(""));
                edge.put("quote", rec.get("quote").asString(""));
                edge.put("suspectSame", rec.get("suspectSame").asBoolean(false));
                edges.add(edge);
            }
            return Map.of(
                    "authorizedUser", principal.userName() + "(" + principal.orgName() + ")",
                    "relationCount", edges.size(),
                    "relations", edges
            );
        } catch (Exception e) {
            log.error("[BIZ:queryPersonGraph] failed: {}", e.getMessage());
            return Map.of("error", "关系图谱查询失败: " + e.getMessage(), "relations", List.of());
        }
    }

    public static String buildEntityKey(String caseId, String name, String type, String idNo) {
        if (idNo != null && !idNo.isBlank()) {
            return "ID_" + PiiMaskUtil.md5Hex(idNo.trim());
        }
        return "CASE_" + caseId + "_" + PiiMaskUtil.md5Hex(name + "_" + type);
    }

    private String resolveOrCreateEntityKey(String caseId, String name, String defaultType,
                                            Map<String, PersonInfoEntity> realPersons,
                                            Map<String, AlignedNode> nodesByKey,
                                            Map<String, String> nameToKey) {
        if (nameToKey.containsKey(name)) {
            return nameToKey.get(name);
        }
        String idNo = realPersons.containsKey(name) ? realPersons.get(name).getIdNo() : "";
        String key = buildEntityKey(caseId, name, defaultType, idNo);
        nodesByKey.putIfAbsent(key, new AlignedNode(
                key, name, defaultType, toSubLabel(defaultType),
                idNo.isBlank() ? "" : PiiMaskUtil.maskIdNo(idNo), ""
        ));
        nameToKey.put(name, key);
        return key;
    }

    private String normalizeType(String raw) {
        if (raw == null || raw.isBlank()) {
            return "ITEM";
        }
        String u = raw.trim().toUpperCase(Locale.ROOT);
        if (u.contains("PER")) return "PERSON";
        if (u.contains("ORG")) return "ORG";
        if (u.contains("PLA") || u.contains("LOC")) return "PLACE";
        return "ITEM";
    }

    private String toSubLabel(String type) {
        return switch (type) {
            case "PERSON" -> "Person";
            case "ORG" -> "Org";
            case "PLACE" -> "Place";
            default -> "Item";
        };
    }

    private String inferTargetType(String relType) {
        if (relType == null) return "ITEM";
        String u = relType.toUpperCase(Locale.ROOT);
        if (u.contains("LOC") || u.contains("AT") || u.contains("PLACE")) return "PLACE";
        if (u.contains("ORG") || u.contains("WORK")) return "ORG";
        if (u.contains("ACCOMPLICE") || u.contains("KNOW") || u.contains("PAY")) return "PERSON";
        return "ITEM";
    }
}
