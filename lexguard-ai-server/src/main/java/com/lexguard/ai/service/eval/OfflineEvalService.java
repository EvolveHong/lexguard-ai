package com.lexguard.ai.service.eval;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lexguard.ai.client.RagInternalClient;
import com.lexguard.ai.infrastructure.entity.EvalSampleEntity;
import com.lexguard.ai.infrastructure.mapper.EvalSampleMapper;
import com.lexguard.ai.model.AnalysisModels;
import com.lexguard.ai.service.FourLayerOrchestrator;
import com.lexguard.common.model.InquestContext;
import com.lexguard.common.util.VectorMathUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 离线评测套件执行引擎（用于 Prompt/模型迭代回归验证与上线质量门禁判定）。
 *
 * <p>核心评测机制：
 * <ol>
 *   <li><b>隔离回放</b>：从数据库加载黄金评测样本（{@code enabledFlg=1}），构造 {@code EVAL_*} 隔离上下文同步直调
 *       {@link FourLayerOrchestrator#runPipelineSyncForEval}，不污染生产 ES/Redis、不占锁与 SSE；</li>
 *   <li><b>双模一对一匹配打分</b>：
 *       <ul>
 *         <li>错别字维度（L0 红线 + W1 语境，{@code checkType ∈ {0, 1}}）：按 {@code wrongText->suggestText} 做字面包含/精确匹配；</li>
 *         <li>矛盾发现维度（L2-A）：采用语义匹配——先快判双向子串包含，未命中则调用 {@code rag-server} 的 {@code embedBatch} 计算向量余弦相似度 &gt;= {@value #SEMANTIC_MATCH_THRESHOLD} 即判命中，避免因措辞差异误杀真阳性；</li>
 *       </ul>
 *   </li>
 *   <li><b>发布质量门禁</b>：汇总全套样本的 {@code Precision / Recall / F1} 与结构化 JSON 稳定率 {@code jsonValidRate}，
 *       严格要求 {@code recall >= 0.80 && jsonValidRate >= 0.99} 方可判定 {@code gatePassed=true}。</li>
 * </ol>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OfflineEvalService {

    /** 矛盾摘要语义匹配的余弦相似度及格线 */
    private static final double SEMANTIC_MATCH_THRESHOLD = 0.80;

    private final EvalSampleMapper evalSampleMapper;
    private final FourLayerOrchestrator orchestrator;
    private final RagInternalClient ragClient;
    private final ObjectMapper objectMapper;

    /**
     * 按样本 ID 升序查询全量离线评测样本（供管理台预览与维护基准集）。
     */
    public List<EvalSampleEntity> listSamples() {
        return evalSampleMapper.selectList(new LambdaQueryWrapper<EvalSampleEntity>()
                .orderByAsc(EvalSampleEntity::getSampleId));
    }

    /**
     * 运行全量启用态黄金评测集，计算错别字与矛盾发现的综合 Precision / Recall / F1、JSON 有效率及上线门禁结果。
     *
     * @return 包含汇总指标、{@code gatePassed} 门禁结论、耗时与逐条样本对比明细的评测报告
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> runEvalSuite() {
        long start = System.currentTimeMillis();
        List<EvalSampleEntity> samples = evalSampleMapper.selectList(new LambdaQueryWrapper<EvalSampleEntity>()
                .eq(EvalSampleEntity::getEnabledFlg, 1)
                .orderByAsc(EvalSampleEntity::getSampleId));

        int tp = 0, fp = 0, fn = 0;
        // 成功跑通完整流水线且 JSON 结构化输出无异常的样本计数（用于评估模型 Schema 遵循稳定度）
        int validSchemaCount = 0;
        List<Map<String, Object>> details = new ArrayList<>();

        for (EvalSampleEntity sample : samples) {
            try {
                List<String> segments = objectMapper.readValue(sample.getNoteSegmentsJson(), new TypeReference<>() {
                });
                List<String> expectedConflicts = objectMapper.readValue(sample.getExpectedConflictsJson(), new TypeReference<>() {
                });
                List<String> expectedTypos = objectMapper.readValue(sample.getExpectedTyposJson(), new TypeReference<>() {
                });

                // 构造完全隔离的虚拟上下文（EVAL_ 前缀），避免与任何真实案件数据产生关联
                InquestContext fakeCtx = InquestContext.builder()
                        .inquestId("EVAL_" + sample.getSampleId())
                        .documentId("EVAL_DOC_" + sample.getSampleId())
                        .caseId("EVAL_CASE_" + sample.getSampleId())
                        .caseType(sample.getCaseType())
                        .caseReason(sample.getCaseReason())
                        .recordType(sample.getRecordType())
                        .personId("EVAL_PER")
                        .personName("评测嫌疑人")
                        .personRole("嫌疑人")
                        .build();

                // 同步执行 L0 + L1(W1/W2) + L2(矛盾) 推理；若中途抛出 Schema/JSON 解析异常则不计入 validSchemaCount
                Map<String, Object> out = orchestrator.runPipelineSyncForEval(fakeCtx, segments);
                validSchemaCount++;

                List<AnalysisModels.QcItem> actualQc = (List<AnalysisModels.QcItem>) out.get("qcItems");
                List<AnalysisModels.ConflictItem> actualConflicts = (List<AnalysisModels.ConflictItem>) out.get("conflicts");

                // 1. 错别字维度打分（checkType 0=L0红线错字, 1=W1语境错词，采用精确/包含非语义匹配）
                List<String> actualTypoLabels = actualQc.stream()
                        .filter(q -> q.getCheckType() == 0 || q.getCheckType() == 1)
                        .map(q -> q.getWrongText() + "->" + q.getSuggestText())
                        .distinct()
                        .toList();
                int[] typoScore = scoreMatches(expectedTypos, actualTypoLabels, false);

                // 2. 供述矛盾维度打分（开启 semantic=true，容忍大模型合理改写表述）
                List<String> actualConflictSummaries = actualConflicts.stream()
                        .map(AnalysisModels.ConflictItem::getSummary)
                        .toList();
                int[] conflictScore = scoreMatches(expectedConflicts, actualConflictSummaries, true);

                int sTp = typoScore[0] + conflictScore[0];
                int sFp = typoScore[1] + conflictScore[1];
                int sFn = typoScore[2] + conflictScore[2];
                tp += sTp;
                fp += sFp;
                fn += sFn;

                Map<String, Object> row = new LinkedHashMap<>();
                row.put("sampleId", sample.getSampleId());
                row.put("title", sample.getTitle());
                row.put("expectedTypos", expectedTypos);
                row.put("actualTypos", actualTypoLabels);
                row.put("expectedConflicts", expectedConflicts);
                row.put("actualConflicts", actualConflictSummaries);
                row.put("tp", sTp);
                row.put("fp", sFp);
                row.put("fn", sFn);
                details.add(row);
            } catch (Exception e) {
                // 单条样本失败不中断整套评测，记录失败原因并直接拉低 jsonValidRate
                log.warn("Eval sample {} failed: {}", sample.getSampleId(), e.getMessage());
                details.add(Map.of("sampleId", sample.getSampleId(), "error", e.getMessage()));
            }
        }

        // 汇总精确率、召回率、F1 与 JSON 合法率（零分母场景做安全兜底防止 NaN）
        double precision = (tp + fp) == 0 ? 1.0 : (double) tp / (tp + fp);
        double recall = (tp + fn) == 0 ? 1.0 : (double) tp / (tp + fn);
        double f1 = (precision + recall) == 0 ? 0.0 : 2 * precision * recall / (precision + recall);
        double jsonValidRate = samples.isEmpty() ? 1.0 : (double) validSchemaCount / samples.size();
        // 硬性发布质量门禁：核心缺陷召回率 >= 80% 且结构化输出稳定率 >= 99%
        boolean gatePassed = recall >= 0.80 && jsonValidRate >= 0.99;

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("sampleCount", samples.size());
        report.put("tp", tp);
        report.put("fp", fp);
        report.put("fn", fn);
        report.put("precision", round4(precision));
        report.put("recall", round4(recall));
        report.put("f1", round4(f1));
        report.put("jsonValidRate", round4(jsonValidRate));
        report.put("gatePassed", gatePassed);
        report.put("costMs", System.currentTimeMillis() - start);
        report.put("details", details);
        return report;
    }

    /**
     * 一对一贪心匹配统计 {@code [TP, FP, FN]}：
     * 通过 {@code matchedActual[]} 标记位确保每个模型输出最多命中一条期望真值，防止多条标准答案重复消费同一个输出虚高召回率。
     *
     * @param expected 人工标注的期望结果列表
     * @param actual   模型实际检出结果列表
     * @param semantic 是否开启基于 {@code rag-server} Embedding 的语义相似度兜底匹配
     * @return 长度为 3 的数组 {@code [tp, fp, fn]}
     */
    private int[] scoreMatches(List<String> expected, List<String> actual, boolean semantic) {
        int tp = 0;
        boolean[] matchedActual = new boolean[actual.size()];
        for (String exp : expected) {
            boolean hit = false;
            for (int i = 0; i < actual.size(); i++) {
                if (matchedActual[i]) continue;
                if (isMatch(exp, actual.get(i), semantic)) {
                    matchedActual[i] = true;
                    hit = true;
                    break;
                }
            }
            if (hit) tp++;
        }
        int fn = expected.size() - tp;
        int fp = actual.size() - tp;
        return new int[]{tp, fp, fn};
    }

    /**
     * 单对「期望 vs 实际」匹配判定：
     * <ol>
     *   <li>优先低成本双向子串包含快判；</li>
     *   <li>非语义模式（错别字）再做忽略大小写精确比对；</li>
     *   <li>语义模式（矛盾摘要）调用 {@code rag-server} 的 {@code embedBatch} 编码并计算余弦相似度，达到 {@value #SEMANTIC_MATCH_THRESHOLD} 即判命中。</li>
     * </ol>
     */
    private boolean isMatch(String expected, String actual, boolean semantic) {
        if (expected == null || actual == null) return false;
        if (actual.contains(expected) || expected.contains(actual)) {
            return true;
        }
        if (!semantic) {
            return expected.equalsIgnoreCase(actual);
        }
        try {
            List<List<Float>> vecs = ragClient.embedBatch(List.of(expected, actual));
            if (vecs.size() == 2) {
                return VectorMathUtil.cosineSimilarity(vecs.get(0), vecs.get(1)) >= SEMANTIC_MATCH_THRESHOLD;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    /** 评测指标统一四舍五入保留 4 位小数 */
    private double round4(double v) {
        return BigDecimal.valueOf(v).setScale(4, RoundingMode.HALF_UP).doubleValue();
    }
}
