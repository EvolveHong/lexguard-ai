package com.lexguard.server.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.lexguard.common.entity.PersonInfoEntity;
import com.lexguard.common.model.InquestContext;
import com.lexguard.common.model.LexGuardConstants;
import com.lexguard.common.util.PiiMaskUtil;
import com.lexguard.common.util.TextNormalizeUtil;
import com.lexguard.server.mapper.PersonInfoMapper;
import com.lexguard.server.model.AnalysisModels;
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
 * Neo4j 案件关系图谱服务（三层实体对齐 + 案件级 RLock + 按 entityKey 字典序防死锁 + 单事务原子重建）：
 * - L1 实名跨案唯一：有身份证号 -> entityKey = "ID_" + md5(idNo)，脱敏存储 masked_id_no；
 * - L2 无证案间隔离：无证件号实体（如笔录提及的同伙“张伟”）-> entityKey = "CASE_" + caseId + "_" + md5(name + "_" + type)，杜绝跨案假团伙；
 * - L3 本案疑似对齐：同案不同实名节点拼音相同（如“李明” vs “李铭”）或 Jaro-Winkler >= 0.90 -> 标记 SUSPECT_SAME 虚线边供民警核验。
 */
@Slf4j
@Service
public class CaseGraphService {

    private static final Set<String> ALLOWED_SUBLABELS = Set.of("Person", "Org", "Place", "Item");

    private final Driver neo4jDriver;
    private final RedissonClient redissonClient;
    private final NoteProjectionAndResultStore resultStore;
    private final PersonInfoMapper personInfoMapper;
    private final ExecutorService graphExecutor;

    public CaseGraphService(Driver neo4jDriver,
                            RedissonClient redissonClient,
                            NoteProjectionAndResultStore resultStore,
                            PersonInfoMapper personInfoMapper,
                            @Qualifier("graphExecutor") ExecutorService graphExecutor) {
        this.neo4jDriver = neo4jDriver;
        this.redissonClient = redissonClient;
        this.resultStore = resultStore;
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

    public void rebuildCaseGraphAsync(InquestContext ctx) {
        graphExecutor.execute(() -> rebuildCaseGraphSync(ctx));
    }

    public void rebuildCaseGraphSync(InquestContext ctx) {
        String caseId = ctx.getCaseId();
        RLock caseLock = redissonClient.getLock(LexGuardConstants.REDIS_GRAPH_LOCK_PREFIX + caseId);
        boolean locked = false;
        try {
            locked = caseLock.tryLock(3, TimeUnit.SECONDS);
            if (!locked) {
                log.debug("Skip concurrent graph rebuild for caseId={}", caseId);
                return;
            }
            List<AnalysisModels.FactCard> factCards = resultStore.loadCaseFactCards(caseId);
            if (factCards.isEmpty()) {
                return;
            }
            List<PersonInfoEntity> dbPersons = personInfoMapper.selectList(new LambdaQueryWrapper<PersonInfoEntity>()
                    .eq(PersonInfoEntity::getCaseId, caseId));
            Map<String, PersonInfoEntity> realPersonByName = new HashMap<>();
            for (PersonInfoEntity p : dbPersons) {
                realPersonByName.put(p.getPersonName(), p);
            }

            // 1. 聚合本案全部实体并做三层对齐
            Map<String, AlignedNode> nodesByKey = new LinkedHashMap<>();
            Map<String, String> nameToKeyInCase = new HashMap<>();

            // 先注入 MySQL 实名核录人员（L1 强对齐）
            for (PersonInfoEntity p : dbPersons) {
                String key = buildEntityKey(caseId, p.getPersonName(), "PERSON", p.getIdNo());
                nodesByKey.put(key, new AlignedNode(
                        key, p.getPersonName(), "PERSON", "Person",
                        PiiMaskUtil.maskIdNo(p.getIdNo()), p.getPersonRole()
                ));
                nameToKeyInCase.put(p.getPersonName(), key);
            }

            List<AlignedEdge> edges = new ArrayList<>();
            for (AnalysisModels.FactCard fc : factCards) {
                if (fc.getEntities() != null) {
                    for (AnalysisModels.ExtractedEntity ent : fc.getEntities()) {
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
                    for (AnalysisModels.ExtractedRelation rel : fc.getRelations()) {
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

            // 2. L3 本案同音/形近人物疑似同一人对齐（如“李明” vs “李铭”）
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

            // 3. 按 entityKey 字典序排序（防多案并发 MERGE 锁序死锁），在单事务内原子删旧边 + 写新节点/边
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
            log.info("Rebuilt Neo4j case graph for caseId={}: nodes={}, edges={}",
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
