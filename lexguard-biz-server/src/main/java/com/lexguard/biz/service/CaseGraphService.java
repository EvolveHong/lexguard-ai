package com.lexguard.biz.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lexguard.biz.infrastructure.entity.CaseInfoEntity;
import com.lexguard.biz.infrastructure.entity.PersonInfoEntity;
import com.lexguard.biz.infrastructure.mapper.CaseInfoMapper;
import com.lexguard.biz.infrastructure.mapper.PersonInfoMapper;
import com.lexguard.common.api.BizException;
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
 * Neo4j 案件关系图谱核心领域服务（归属 {@code lexguard-biz-server} 独占 Neo4j 图库边界）。
 *
 * <p>上下游调用方：
 * <ul>
 *   <li><b>AI 编排服务</b>：经 {@code /internal/biz/graph/rebuild} 异步触发单案图谱重建；</li>
 *   <li><b>前端图谱面板</b>：经 {@code /api/graph/{caseId}} 查询单案可视化节点与关系边；</li>
 *   <li><b>MCP 网关（透传民警 JWT）</b>：经 {@code /internal/biz/graph/person} 执行带实时 ABAC 下推的人员关系检索。</li>
 * </ul>
 *
 * <p>核心架构不变式：
 * <ol>
 *   <li><b>三层实体对齐</b>：L1 实名身份证跨案唯一（串并案底座，主键仅存哈希不漏明文）；L2 无证口供人员按 {@code caseId} 案间隔离
 *       （杜绝跨案“同名张伟”误连成假团伙）；L3 本案内部通过拼音同音或 Jaro-Winkler ≥ 0.90 挂接 {@code SUSPECT_SAME} 提示边而非强行合并；</li>
 *   <li><b>防并发冲突与死锁</b>：案件级 Redisson {@code RLock} 串联同案重建，节点按 {@code entityKey} 字典序排序后逐个 {@code MERGE}
 *       避免跨案共享节点加锁环路；</li>
 *   <li><b>单事务原子切换</b>：在同一个写事务内完成“删本案旧边 → 有序 MERGE 节点 → 建本案新边”，防止并发读到半截空图；</li>
 *   <li><b>边级 ABAC 属性冗余</b>：将 {@code org_id}/{@code org_path}/{@code handler_ids} 写入每条 {@code :REL} 边，
 *       人员跨案查图时直接下推到 Cypher {@code WHERE} 过滤。</li>
 * </ol>
 */
@Slf4j
@Service
public class CaseGraphService {

    /** Neo4j 动态追加子标签的白名单集合，严防外部实体类型拼接 Cypher 引发注入风险 */
    private static final Set<String> ALLOWED_SUBLABELS = Set.of("Person", "Org", "Place", "Item");

    private final Driver neo4jDriver;
    private final RedissonClient redissonClient;
    private final CaseInfoMapper caseInfoMapper;
    private final PersonInfoMapper personInfoMapper;
    private final ObjectMapper objectMapper;
    private final ExecutorService graphExecutor;

    public CaseGraphService(Driver neo4jDriver,
                            RedissonClient redissonClient,
                            CaseInfoMapper caseInfoMapper,
                            PersonInfoMapper personInfoMapper,
                            ObjectMapper objectMapper,
                            @Qualifier("graphExecutor") ExecutorService graphExecutor) {
        this.neo4jDriver = neo4jDriver;
        this.redissonClient = redissonClient;
        this.caseInfoMapper = caseInfoMapper;
        this.personInfoMapper = personInfoMapper;
        this.objectMapper = objectMapper;
        this.graphExecutor = graphExecutor;
    }

    /**
     * 对齐后的图谱实体节点快照（用于排序去重与批量 MERGE）。
     *
     * @param entityKey  三层对齐生成的全局/案级唯一键（{@code ID_<md5>} 或 {@code CASE_<caseId>_<md5>}）
     * @param name       实体展示名称
     * @param entityType 归一化实体类型（{@code PERSON/ORG/PLACE/ITEM}）
     * @param subLabel   Neo4j 辅助子标签（受 {@link #ALLOWED_SUBLABELS} 白名单约束）
     * @param maskedIdNo 脱敏身份证号（无证或非人员时为空串）
     * @param role       实体涉案角色（如“嫌疑人”“证人”）
     */
    public record AlignedNode(String entityKey, String name, String entityType, String subLabel,
                              String maskedIdNo, String role) {
    }

    /**
     * 对齐后的图谱有向关系边快照（承载证据引文与 ABAC 权限标签）。
     *
     * @param fromKey     起点实体 {@code entityKey}
     * @param toKey       终点实体 {@code entityKey}
     * @param relType     关系类型（如 {@code ACCOMPLICE}、{@code SUSPECT_SAME}、默认 {@code RELATED_TO}）
     * @param caseId      所属案件 ID（用于单案重写清理与来源溯源）
     * @param recordId    来源笔录文书 ID
     * @param qaId        来源问答段落 ID
     * @param quote       笔录原文证据引文（严禁无据成边）
     * @param confidence  关系抽取置信度（默认 0.85，疑似同人边固定 0.92）
     * @param suspectSame 是否为 L3 规则生成的“同案疑似同一人”提示边
     * @param orgId       案件主办单位编码（供基层民警 ABAC 过滤）
     * @param orgPath     案件行政层级路径前缀（供市局法制审核员 ABAC 前缀过滤）
     * @param handlerIds  案件主办/协办警号列表（供基层民警 ABAC 归属过滤）
     */
    public record AlignedEdge(String fromKey, String toKey, String relType, String caseId,
                              String recordId, String qaId, String quote, double confidence,
                              boolean suspectSame, String orgId, String orgPath, List<String> handlerIds) {
    }

    /**
     * 异步投递单案图谱重建任务至独立守护线程池 {@code graphExecutor}，避免阻塞 ai-server 主分析链路。
     */
    public void rebuildCaseGraphAsync(BizContractDtos.GraphRebuildRequest req) {
        graphExecutor.execute(() -> rebuildCaseGraphSync(req));
    }

    /**
     * 同步执行单案 Neo4j 关系图谱全量原子重建：
     * 加案件级分布式锁 → 加载实名底座 → 三层实体对齐与构边 → 按 {@code entityKey} 字典序防死锁排序 → 单写事务删旧建新。
     */
    public void rebuildCaseGraphSync(BizContractDtos.GraphRebuildRequest req) {
        if (req == null || req.getContext() == null || req.getFactCards() == null || req.getFactCards().isEmpty()) {
            return;
        }
        InquestContext ctx = req.getContext();
        String caseId = ctx.getCaseId();
        // Step 1：按 caseId 获取案件级 Redisson 分布式锁，防止同一案件并发触发重建互相覆盖
        RLock caseLock = redissonClient.getLock(LexGuardConstants.REDIS_GRAPH_LOCK_PREFIX + caseId);
        boolean locked = false;
        try {
            locked = caseLock.tryLock(3, TimeUnit.SECONDS);
            if (!locked) {
                log.debug("Skip concurrent graph rebuild for caseId={}", caseId);
                return;
            }
            // Step 2：加载本案 MySQL 权威实名人员表作为 L1 对齐底座（姓名 -> 实名档案）
            List<PersonInfoEntity> dbPersons = personInfoMapper.selectList(new LambdaQueryWrapper<PersonInfoEntity>()
                    .eq(PersonInfoEntity::getCaseId, caseId));
            Map<String, PersonInfoEntity> realPersonByName = new HashMap<>();
            for (PersonInfoEntity p : dbPersons) {
                realPersonByName.put(p.getPersonName(), p);
            }

            Map<String, AlignedNode> nodesByKey = new LinkedHashMap<>();
            Map<String, String> nameToKeyInCase = new HashMap<>();

            // 将本案已登记实名人员预先注册到节点表，优先确立 L1（身份证 MD5）跨案唯一键
            for (PersonInfoEntity p : dbPersons) {
                String key = buildEntityKey(caseId, p.getPersonName(), "PERSON", p.getIdNo());
                nodesByKey.put(key, new AlignedNode(
                        key, p.getPersonName(), "PERSON", "Person",
                        PiiMaskUtil.maskIdNo(p.getIdNo()), p.getPersonRole()
                ));
                nameToKeyInCase.put(p.getPersonName(), key);
            }

            // Step 3：遍历事实卡片中的实体与关系，完成 L1（有证跨案唯一）/ L2（无证案间隔离）实体对齐
            List<AlignedEdge> edges = new ArrayList<>();
            for (BizContractDtos.GraphFactCardDto fc : req.getFactCards()) {
                if (fc.getEntities() != null) {
                    for (BizContractDtos.GraphEntityDto ent : fc.getEntities()) {
                        if (ent.getName() == null || ent.getName().isBlank()) {
                            continue;
                        }
                        // 证件号优先取事实卡片提取值，缺失时回查本案实名表补齐，避免同一实名嫌疑人退化为无证孤点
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
                        // 严格遵循“无引文不构边”原则，过滤缺少端点或证据原话的幻觉关系
                        if (rel.getFrom() == null || rel.getTo() == null
                                || rel.getFrom().isBlank() || rel.getTo().isBlank()
                                || rel.getQuote() == null || rel.getQuote().isBlank()) {
                            continue;
                        }
                        String fromKey = resolveOrCreateEntityKey(caseId, rel.getFrom().trim(), "PERSON",
                                realPersonByName, nodesByKey, nameToKeyInCase);
                        String toKey = resolveOrCreateEntityKey(caseId, rel.getTo().trim(), inferTargetType(rel.getRelType()),
                                realPersonByName, nodesByKey, nameToKeyInCase);
                        // 过滤自环边，避免图谱出现节点指向自身的冗余连线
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

            // Step 4：L3 本案疑似同一人探测（仅限同案 PERSON 节点两两比对，严禁跨案无证合并）
            // 命中全拼音相同（如同音笔录错字）或 Jaro-Winkler >= 0.90 时，不自动合并节点，
            // 而是生成 suspect_same=true 的 SUSPECT_SAME 虚线提示边，由办案民警人工复核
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

            // Step 5：按 entityKey 字典序全局排序所有待 MERGE 节点
            // 关键防死锁设计：当两个不同案件并发重建且共享多个跨案 L1 实名人物时，
            // 统一按固定字典序获取 Neo4j 节点写锁，彻底消除交叉加锁环路死锁
            List<AlignedNode> sortedNodes = nodesByKey.values().stream()
                    .sorted(Comparator.comparing(AlignedNode::entityKey))
                    .toList();

            // Step 6：在单个 Neo4j 写事务中原子切换本案图谱（删旧边 -> MERGE 节点 -> 建新边），杜绝读到“删空态”
            try (Session session = neo4jDriver.session()) {
                session.executeWrite(tx -> {
                    // 仅删除当前 case_id 归属的关系边，保留跨案共享节点与其他案件的边不受影响
                    tx.run("MATCH ()-[r:REL {case_id: $caseId}]-() DELETE r",
                            Values.parameters("caseId", caseId)).consume();

                    for (AlignedNode n : sortedNodes) {
                        // 白名单兜底，防止非法子标签拼接进 Cypher 语句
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

                    // 写入带证据引文及 ABAC 权限标签（org_id/org_path/handler_ids）的新关系边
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
            // 仅在当前线程确实持有锁时释放，防止锁超时自动续期/释放后的非法解锁异常
            if (locked && caseLock.isHeldByCurrentThread()) {
                caseLock.unlock();
            }
        }
    }

    /**
     * 查询指定案件的全案关系图谱（供前端图谱可视化组件展示），按 {@code case_id} 聚合去重节点与有向边列表。
     * <p>强制执行与 MCP/业务保存一致的实时 ABAC 权限校验，防止跨所民警通过前端图谱页越权查看他案涉密关系网。
     */
    public Map<String, Object> queryCaseGraph(String caseId) {
        PolicePrincipal principal = PoliceContextHolder.getPrincipal();
        if (principal == null) {
            throw new SecurityException("未携带有效民警 JWT 身份凭证，拒绝访问案件关系图谱");
        }
        CaseInfoEntity ci = caseInfoMapper.selectById(caseId);
        if (ci == null) {
            throw new BizException(404, "未找到案件 " + caseId);
        }
        List<String> handlers = parseHandlerIds(ci.getHandlerIds());
        if (!principal.canAccessCase(ci.getOrgId(), ci.getOrgPath(), handlers)) {
            log.warn("[ABAC_DENIED] user={} tried to query case graph caseId={} owned by {}",
                    principal.userId(), caseId, ci.getOrgId());
            throw new BizException(403, "无权查看案件 " + caseId + "（" + ci.getCaseName() + "）的关系图谱（ABAC 权限拦截：非本案承办民警或上级审核员）");
        }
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

    /**
     * 供 MCP 网关透传 JWT 调用的涉案人员关系图谱查询（ABAC 过滤直接下推至 Cypher 边属性）。
     *
     * <p>权限隔离规则：
     * <ul>
     *   <li><b>市局法制审核员</b>：执行 {@code r.org_path STARTS WITH $auditPrefix}，支持跨派出所审查辖区内关系网络；</li>
     *   <li><b>基层办案民警</b>：强制叠加 {@code r.org_id = $orgId AND $userId IN r.handler_ids}，仅可见本人主办/协办案件的关系边，
     *       即使存在跨案 L1 实名节点，也绝不泄露他所案件的关系边。</li>
     * </ul>
     */
    public Map<String, Object> queryPersonGraphWithAbac(String personName) {
        PolicePrincipal principal = PoliceContextHolder.getPrincipal();
        if (principal == null) {
            throw new SecurityException("未携带有效民警 JWT 身份凭证，拒绝访问涉密关系图谱");
        }
        log.info("[BIZ:queryPersonGraph] user={} org={} personName={}",
                principal.userId(), principal.orgId(), personName);

        // 按民警角色在 Cypher WHERE 子句直接下推 ABAC 条件，由 Neo4j 引擎层截断无权访问的边（单次最多返回 25 条）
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

    /**
     * 生成三层对齐中的 L1/L2 实体唯一键（{@code entity_key}）：
     * <ul>
     *   <li><b>L1（实名有证）</b>：{@code ID_<md5(idNo)>}，跨案全局唯一以支持真实串并案，同时通过 MD5 避免主键暴露身份证明文；</li>
     *   <li><b>L2（无证/口供提及）</b>：{@code CASE_<caseId>_<md5(name_type)>}，强制绑定 {@code caseId} 实现案间隔离，
     *       彻底防止不同案件中同名无证人物（如多个“张伟”）在图谱中被误连成虚假团伙。</li>
     * </ul>
     */
    public static String buildEntityKey(String caseId, String name, String type, String idNo) {
        if (idNo != null && !idNo.isBlank()) {
            return "ID_" + PiiMaskUtil.md5Hex(idNo.trim());
        }
        return "CASE_" + caseId + "_" + PiiMaskUtil.md5Hex(name + "_" + type);
    }

    /**
     * 解析关系端点的 {@code entityKey}：若本案已登记该名称则直接复用其对齐键；
     * 否则自动回查本案实名表补全证件号并按 L1/L2 规则创建补充节点，确保所有关系边的两端节点必存在。
     */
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

    /**
     * 将大模型抽取的自由实体类型字符串归一化为标准四类（{@code PERSON/ORG/PLACE/ITEM}）。
     */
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

    /**
     * 将归一化实体类型映射为受白名单约束的 Neo4j 辅助节点标签（{@code Person/Org/Place/Item}）。
     */
    private String toSubLabel(String type) {
        return switch (type) {
            case "PERSON" -> "Person";
            case "ORG" -> "Org";
            case "PLACE" -> "Place";
            default -> "Item";
        };
    }

    /**
     * 当关系的终点未显式出现在实体列表中时，根据关系类型关键词启发式推断终点实体类别。
     */
    private String inferTargetType(String relType) {
        if (relType == null) return "ITEM";
        String u = relType.toUpperCase(Locale.ROOT);
        if (u.contains("LOC") || u.contains("AT") || u.contains("PLACE")) return "PLACE";
        if (u.contains("ORG") || u.contains("WORK")) return "ORG";
        if (u.contains("ACCOMPLICE") || u.contains("KNOW") || u.contains("PAY")) return "PERSON";
        return "ITEM";
    }

    /** 将案件主数据中的办案人警号 JSON 数组安全解析为字符串列表 */
    private List<String> parseHandlerIds(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(rawJson, new TypeReference<>() {
            });
        } catch (Exception e) {
            return List.of();
        }
    }
}
