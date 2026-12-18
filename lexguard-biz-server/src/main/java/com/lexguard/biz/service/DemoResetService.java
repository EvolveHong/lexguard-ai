package com.lexguard.biz.service;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lexguard.biz.infrastructure.entity.InquestInfoEntity;
import com.lexguard.biz.infrastructure.mapper.InquestInfoMapper;
import com.lexguard.biz.infrastructure.mapper.PrintAuditMapper;
import com.lexguard.common.api.BizException;
import com.lexguard.common.model.LexGuardConstants;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.neo4j.driver.Driver;
import org.neo4j.driver.Session;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 演示环境「一键恢复初始数据」服务（仅重置笔录与分析衍生数据，法律知识库与词表不动）。
 *
 * <p>重置范围（与 {@code sql/init_schema.sql} 种子数据保持一致）：
 * <ul>
 *   <li><b>MySQL</b>：三份审讯笔录正文与结束时间恢复为种子版（读取 classpath {@code seed/inquest-seed.json}）、
 *       清空打印审计表、删除线上误报回流评测样本（保留专家标注黄金样本）；</li>
 *   <li><b>Elasticsearch</b>：清空分析结果、事实卡、笔录投影三个索引的全部文档，并按种子笔录重新投影；</li>
 *   <li><b>Redis</b>：清空忽略指纹集、案件事实卡缓存与防抖挂起槽；</li>
 *   <li><b>Neo4j</b>：清空全部案件关系图谱节点与边。</li>
 * </ul>
 * 各存储相互独立，单个存储失败不阻断其余步骤，结果逐项汇总返回，便于定位。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DemoResetService {

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final JdbcTemplate jdbcTemplate;
    private final InquestInfoMapper inquestMapper;
    private final PrintAuditMapper printAuditMapper;
    private final ElasticsearchClient esClient;
    private final RedissonClient redissonClient;
    private final Driver neo4jDriver;
    private final NoteEsService noteEsService;
    private final ObjectMapper objectMapper;

    /** 安全开关：生产环境应在配置中显式关闭，避免误触清库 */
    @Value("${lexguard.admin.reset-enabled:true}")
    private boolean resetEnabled;

    /**
     * 执行全量重置并返回逐步骤结果（{@code ok=true} 表示该步骤成功）。
     */
    public Map<String, Object> resetToSeed() {
        if (!resetEnabled) {
            throw new BizException(403, "当前环境已禁用演示数据重置（lexguard.admin.reset-enabled=false）");
        }
        Map<String, Object> steps = new LinkedHashMap<>();
        steps.put("mysql", run(this::resetMysql));
        steps.put("elasticsearch", run(this::resetElasticsearch));
        steps.put("redis", run(this::resetRedis));
        steps.put("neo4j", run(this::resetNeo4j));
        // 笔录正文恢复后，需按种子版重新投影 ES 笔录索引（须在 MySQL 与 ES 清理之后）
        steps.put("noteProjection", run(this::reprojectNotes));
        boolean allOk = steps.values().stream().allMatch(v -> v instanceof Map<?, ?> m && Boolean.TRUE.equals(m.get("ok")));
        log.warn("[DEMO_RESET] finished allOk={} detail={}", allOk, steps);
        return Map.of("allOk", allOk, "steps", steps);
    }

    private Map<String, Object> run(Step step) {
        Map<String, Object> r = new LinkedHashMap<>();
        try {
            r.put("detail", step.exec());
            r.put("ok", true);
        } catch (Exception e) {
            log.error("[DEMO_RESET] step failed: {}", e.getMessage(), e);
            r.put("ok", false);
            r.put("detail", e.getMessage());
        }
        return r;
    }

    @FunctionalInterface
    private interface Step {
        String exec() throws Exception;
    }

    /** 笔录恢复种子正文；清空打印审计；删除线上误报回流样本 */
    private String resetMysql() throws Exception {
        List<Map<String, Object>> seeds;
        try (InputStream in = new ClassPathResource("seed/inquest-seed.json").getInputStream()) {
            seeds = objectMapper.readValue(in, new TypeReference<>() {
            });
        }
        int restored = 0;
        LocalDateTime now = LocalDateTime.now();
        for (Map<String, Object> seed : seeds) {
            String json = objectMapper.writeValueAsString(seed.get("segments"));
            Object endTime = seed.get("endTime");
            LocalDateTime parsedEndTime = endTime == null ? null : LocalDateTime.parse(String.valueOf(endTime), TS);
            restored += inquestMapper.update(null, new LambdaUpdateWrapper<InquestInfoEntity>()
                    .set(InquestInfoEntity::getRawHtmlJson, json)
                    .set(InquestInfoEntity::getEndTime, parsedEndTime)
                    .set(InquestInfoEntity::getUpdateTime, now)
                    .eq(InquestInfoEntity::getInquestId, String.valueOf(seed.get("inquestId"))));
        }
        int audits = printAuditMapper.delete(Wrappers.emptyWrapper());
        int samples = deleteOnlineFeedbackEvalSamples();
        return "笔录恢复 " + restored + " 份，清空打印审计 " + audits + " 条，删除回流样本 " + samples + " 条";
    }

    /** 清理 ai-server 归属的线上误报回流评测样本（保留专家标注黄金样本） */
    @SuppressWarnings({"SqlNoDataSourceInspection", "SqlResolve"})
    private int deleteOnlineFeedbackEvalSamples() {
        return jdbcTemplate.update("DELETE FROM lg_eval_sample WHERE source_type = 'ONLINE_FEEDBACK'");
    }

    /** 清空分析衍生与笔录投影索引内全部文档（保留索引与映射） */
    private String resetElasticsearch() throws Exception {
        var resp = esClient.deleteByQuery(d -> d
                .index(List.of(LexGuardConstants.ES_IDX_ANALYSIS_RESULT,
                        LexGuardConstants.ES_IDX_FACT_CARD,
                        LexGuardConstants.ES_IDX_NOTE_QA))
                .allowNoIndices(true)
                .ignoreUnavailable(true)
                .conflicts(co.elastic.clients.elasticsearch._types.Conflicts.Proceed)
                .refresh(true)
                .query(q -> q.matchAll(m -> m)));
        return "删除 ES 文档 " + resp.deleted() + " 条";
    }

    /** 清空忽略指纹集、案件事实卡缓存与防抖挂起槽 */
    private String resetRedis() {
        long n = 0;
        for (String pattern : new String[]{
                LexGuardConstants.REDIS_IGN_PREFIX + "*",
                "lg:case:ctx:*",
                LexGuardConstants.REDIS_PENDING_PREFIX + "*"}) {
            n += redissonClient.getKeys().deleteByPattern(pattern);
        }
        return "删除 Redis 键 " + n + " 个";
    }

    /** 清空 Neo4j 全部案件关系图谱 */
    private String resetNeo4j() {
        try (Session session = neo4jDriver.session()) {
            session.run("MATCH (n:Entity) DETACH DELETE n").consume();
        }
        return "已清空图谱实体与关系";
    }

    /** 按恢复后的种子笔录重新投影 ES 笔录索引 */
    private String reprojectNotes() {
        noteEsService.reprojectAllInquests();
        return "已按种子笔录重新投影 lg_note_qa";
    }
}
