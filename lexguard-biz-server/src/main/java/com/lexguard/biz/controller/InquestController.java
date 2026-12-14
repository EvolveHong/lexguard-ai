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

@RestController
@RequestMapping("/api/inquest")
@RequiredArgsConstructor
public class InquestController {

    private final InquestBizService inquestBizService;

    @GetMapping("/list")
    public ApiResponse<List<Map<String, Object>>> listInquests() {
        return ApiResponse.ok(inquestBizService.listInquests());
    }

    @GetMapping("/{inquestId}")
    public ApiResponse<Map<String, Object>> getInquest(@PathVariable String inquestId) {
        return ApiResponse.ok(inquestBizService.getInquestDetail(inquestId));
    }
}
