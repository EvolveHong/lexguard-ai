package com.lexguard.biz.controller;

import com.lexguard.biz.service.CaseGraphService;
import com.lexguard.common.api.ApiResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 案件关系图谱可视化查询控制器（面向前端图谱展示面板直连）。
 *
 * <p>核心职责：向前端暴露指定案件的实体节点（已脱敏证件号）与关系边（含证据引文、问答定位与疑似同一人标识），
 * 底层数据由 {@code lexguard-biz-server} 独占的 Neo4j 图库提供。
 */
@RestController
@RequestMapping("/api/graph")
@RequiredArgsConstructor
public class GraphController {

    private final CaseGraphService caseGraphService;

    /**
     * 按案件 ID 获取单案关系图谱数据（{@code caseId}、{@code nodes}、{@code edges}）。
     *
     * <p>调用方：前端案件关系图谱可视化组件直连。
     */
    @GetMapping("/{caseId}")
    public ApiResponse<Map<String, Object>> getCaseGraph(@PathVariable String caseId) {
        return ApiResponse.ok(caseGraphService.queryCaseGraph(caseId));
    }
}
