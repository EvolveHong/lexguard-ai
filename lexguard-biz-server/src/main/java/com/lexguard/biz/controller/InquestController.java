package com.lexguard.biz.controller;

import com.lexguard.biz.service.InquestBizService;
import com.lexguard.common.api.ApiResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 审讯笔录列表与详情查询控制器（面向前端笔录工作台直连）。
 *
 * <p>核心职责：提供审讯场次目录列表以及单场审讯的完整案件、涉案人与结构化问答笔录详情，
 * 供前端左侧案件/笔录切换器与主编辑器渲染使用。
 */
@RestController
@RequestMapping("/api/inquest")
@RequiredArgsConstructor
public class InquestController {

    private final InquestBizService inquestBizService;

    /**
     * 获取全部审讯笔录摘要列表（聚合案名、案由、办案单位、笔录类型与涉案人基本信息）。
     *
     * <p>调用方：前端笔录工作台列表侧栏直连。
     */
    @GetMapping("/list")
    public ApiResponse<List<Map<String, Object>>> listInquests() {
        return ApiResponse.ok(inquestBizService.listInquests());
    }

    /**
     * 获取单场审讯笔录完整详情（含案件信息、涉案人信息、原始 HTML 分段及解析后的问答行列表）。
     *
     * <p>调用方：前端笔录编辑器与质检面板直连。
     */
    @GetMapping("/{inquestId}")
    public ApiResponse<Map<String, Object>> getInquest(@PathVariable String inquestId) {
        return ApiResponse.ok(inquestBizService.getInquestDetail(inquestId));
    }
}
