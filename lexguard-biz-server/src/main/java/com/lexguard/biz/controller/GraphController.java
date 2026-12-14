package com.lexguard.biz.controller;

import com.lexguard.biz.service.CaseGraphService;
import com.lexguard.common.api.ApiResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/graph")
@RequiredArgsConstructor
public class GraphController {

    private final CaseGraphService caseGraphService;

    @GetMapping("/{caseId}")
    public ApiResponse<Map<String, Object>> getCaseGraph(@PathVariable String caseId) {
        return ApiResponse.ok(caseGraphService.queryCaseGraph(caseId));
    }
}
