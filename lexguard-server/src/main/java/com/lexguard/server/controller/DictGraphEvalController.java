package com.lexguard.server.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.lexguard.common.api.ApiResponse;
import com.lexguard.common.entity.EvalSampleEntity;
import com.lexguard.common.entity.TypoDictEntity;
import com.lexguard.server.mapper.TypoDictMapper;
import com.lexguard.server.service.AcTypoEngine;
import com.lexguard.server.service.CaseGraphService;
import com.lexguard.server.service.OfflineEvalService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class DictGraphEvalController {

    private final TypoDictMapper typoDictMapper;
    private final AcTypoEngine acTypoEngine;
    private final CaseGraphService caseGraphService;
    private final OfflineEvalService offlineEvalService;

    @GetMapping("/dict/typo")
    public ApiResponse<List<TypoDictEntity>> listTypos() {
        return ApiResponse.ok(typoDictMapper.selectList(new LambdaQueryWrapper<TypoDictEntity>()
                .orderByAsc(TypoDictEntity::getId)));
    }

    @PostMapping("/dict/typo")
    public ApiResponse<TypoDictEntity> addTypo(@RequestBody TypoDictEntity entity) {
        if (entity.getEnabledFlg() == null) {
            entity.setEnabledFlg(1);
        }
        typoDictMapper.insert(entity);
        acTypoEngine.bumpVersionAndReload();
        return ApiResponse.ok(entity);
    }

    @DeleteMapping("/dict/typo/{id}")
    public ApiResponse<Void> deleteTypo(@PathVariable Long id) {
        typoDictMapper.deleteById(id);
        acTypoEngine.bumpVersionAndReload();
        return ApiResponse.ok();
    }

    @GetMapping("/graph/{caseId}")
    public ApiResponse<Map<String, Object>> getCaseGraph(@PathVariable String caseId) {
        return ApiResponse.ok(caseGraphService.queryCaseGraph(caseId));
    }

    @GetMapping("/eval/samples")
    public ApiResponse<List<EvalSampleEntity>> listEvalSamples() {
        return ApiResponse.ok(offlineEvalService.listSamples());
    }

    @PostMapping("/eval/run")
    public ApiResponse<Map<String, Object>> runEval() {
        return ApiResponse.ok(offlineEvalService.runEvalSuite());
    }
}
