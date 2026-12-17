package com.lexguard.ai.controller;

import com.lexguard.ai.infrastructure.entity.EvalSampleEntity;
import com.lexguard.ai.service.eval.OfflineEvalService;
import com.lexguard.common.api.ApiResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 离线评测集与回归评测触发接入层（{@code /api/eval}）。
 * <p>
 * 用于在调整 Prompt 模板、模型路由或质检规则后，基于黄金样本集量化回归质检召回率、精确率与法条零幻觉率。
 */
@RestController
@RequestMapping("/api/eval")
@RequiredArgsConstructor
public class EvalController {

    private final OfflineEvalService offlineEvalService;

    /**
     * {@code GET /api/eval/samples} — 获取全部离线评测样本列表。
     * <p>
     * 触发时机：前端打开「评测管理」页面加载表格时调用；返回 {@code lg_eval_sample} 表中的内置黄金样本与线上误报回流样本。
     */
    @GetMapping("/samples")
    public ApiResponse<List<EvalSampleEntity>> listEvalSamples() {
        return ApiResponse.ok(offlineEvalService.listSamples());
    }

    /**
     * {@code POST /api/eval/run} — 执行离线回归评测套件。
     * <p>
     * 触发时机：前端点击「运行评测」按钮时调用；对所有启用样本执行端到端评测并返回汇总得分与逐样本明细。
     */
    @PostMapping("/run")
    public ApiResponse<Map<String, Object>> runEval() {
        return ApiResponse.ok(offlineEvalService.runEvalSuite());
    }
}
