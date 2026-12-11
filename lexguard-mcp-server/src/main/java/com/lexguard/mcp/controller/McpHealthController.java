package com.lexguard.mcp.controller;

import com.lexguard.common.api.ApiResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/mcp")
public class McpHealthController {

    @GetMapping("/health")
    public ApiResponse<Map<String, Object>> health() {
        return ApiResponse.ok(Map.of(
                "service", "lexguard-mcp-server",
                "protocol", "STREAMABLE_HTTP",
                "endpoint", "/mcp",
                "tools", List.of("searchCaseNotes", "queryPersonGraph", "searchActiveLaws", "queryPersonZoneStatus")
        ));
    }
}
