package com.lexguard.server.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lexguard.common.entity.EvalSampleEntity;
import com.lexguard.common.model.InquestContext;
import com.lexguard.rag.client.BailianEmbeddingClient;
import com.lexguard.server.mapper.EvalSampleMapper;
import com.lexguard.server.model.AnalysisModels;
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
 * 离线 Eval 黄金评测集回归门禁服务：
 * 跑当前 Nacos 生效 Prompt -> 统计 Schema 合法率 + 语义匹配（cosine >= 0.80 或关键词命中）TP/FP/FN ->
 * 输出 Precision / Recall / F1 / JsonValidRate 与门禁通过状态（Recall >= 80% && JsonValidRate >= 99%）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OfflineEvalService {

    private static final double SEMANTIC_MATCH_THRESHOLD = 0.80;

    private final EvalSampleMapper evalSampleMapper;
    private final FourLayerOrchestrator orchestrator;
    private final BailianEmbeddingClient embeddingClient;
    private final ObjectMapper objectMapper;

    public List<EvalSampleEntity> listSamples() {
        return evalSampleMapper.selectList(new LambdaQueryWrapper<EvalSampleEntity>()
                .orderByAsc(EvalSampleEntity::getSampleId));
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> runEvalSuite() {
        long start = System.currentTimeMillis();
        List<EvalSampleEntity> samples = evalSampleMapper.selectList(new LambdaQueryWrapper<EvalSampleEntity>()
                .eq(EvalSampleEntity::getEnabledFlg, 1)
                .orderByAsc(EvalSampleEntity::getSampleId));

        int tp = 0, fp = 0, fn = 0;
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

                Map<String, Object> out = orchestrator.runPipelineSyncForEval(fakeCtx, segments);
                validSchemaCount++;

                List<AnalysisModels.QcItem> actualQc = (List<AnalysisModels.QcItem>) out.get("qcItems");
                List<AnalysisModels.ConflictItem> actualConflicts = (List<AnalysisModels.ConflictItem>) out.get("conflicts");

                // 统计错字 TP/FP/FN
                List<String> actualTypoLabels = actualQc.stream()
                        .filter(q -> q.getCheckType() == 0 || q.getCheckType() == 1)
                        .map(q -> q.getWrongText() + "->" + q.getSuggestText())
                        .distinct()
                        .toList();
                int[] typoScore = scoreMatches(expectedTypos, actualTypoLabels, false);

                // 统计矛盾 TP/FP/FN（用 text-embedding-v4 语义相似度 >= 0.80）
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
                log.warn("Eval sample {} failed: {}", sample.getSampleId(), e.getMessage());
                details.add(Map.of("sampleId", sample.getSampleId(), "error", e.getMessage()));
            }
        }

        double precision = (tp + fp) == 0 ? 1.0 : (double) tp / (tp + fp);
        double recall = (tp + fn) == 0 ? 1.0 : (double) tp / (tp + fn);
        double f1 = (precision + recall) == 0 ? 0.0 : 2 * precision * recall / (precision + recall);
        double jsonValidRate = samples.isEmpty() ? 1.0 : (double) validSchemaCount / samples.size();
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

    private boolean isMatch(String expected, String actual, boolean semantic) {
        if (expected == null || actual == null) return false;
        if (actual.contains(expected) || expected.contains(actual)) {
            return true;
        }
        if (!semantic) {
            return expected.equalsIgnoreCase(actual);
        }
        try {
            List<List<Float>> vecs = embeddingClient.embedBatch(List.of(expected, actual));
            if (vecs.size() == 2) {
                return BailianEmbeddingClient.cosineSimilarity(vecs.get(0), vecs.get(1)) >= SEMANTIC_MATCH_THRESHOLD;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private double round4(double v) {
        return BigDecimal.valueOf(v).setScale(4, RoundingMode.HALF_UP).doubleValue();
    }
}
