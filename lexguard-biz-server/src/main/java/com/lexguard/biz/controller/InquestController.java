package com.lexguard.biz.controller;

import com.lexguard.biz.service.InquestBizService;
import com.lexguard.common.api.ApiResponse;
import com.lexguard.common.dto.BizContractDtos;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 审讯笔录读写与详情查询控制器（面向前端笔录工作台直连）。
 *
 * <p>核心职责：提供审讯场次目录列表、单场审讯完整详情查询，以及带实时 ABAC 鉴权的笔录权威保存入口
 * （落盘 MySQL → 本地投影 ES → 投递 {@code InquestSavedEvent} 领域事件异步驱动 AI 分析）。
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

    /**
     * 权威保存审讯笔录正文（自动保存 / 全量分析 / 结束审讯 / 采纳静默落盘均走本接口）。
     *
     * <p>处理流程：实时 ABAC 鉴权 → 短事务写 MySQL → 本地投影 ES → 需要分析时把「笔录已保存」事件写入 Redis Stream，
     * 由 {@code lexguard-ai-server} 的 {@code InquestSavedEventConsumer} 消费并触发 AI 分析。
     */
    @PutMapping("/{inquestId}")
    public ApiResponse<BizContractDtos.InquestSaveResponse> saveInquest(
            @PathVariable String inquestId,
            @RequestBody BizContractDtos.InquestSaveRequest req) {
        return ApiResponse.ok(inquestBizService.saveInquestNote(inquestId, req));
    }
}
