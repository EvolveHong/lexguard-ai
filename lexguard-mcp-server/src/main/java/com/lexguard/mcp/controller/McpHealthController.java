package com.lexguard.mcp.controller;

import com.lexguard.common.api.ApiResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * MCP 协议网关轻量健康探针与协议自检端点。
 * <p>
 * 定位：供运维监控、容器探活及联调脚本无鉴权快速确认 {@code lexguard-mcp-server} 存活状态与 MCP 接入协议元信息
 * （实际全量工具 Schema 以 MCP 协议端点 {@code /mcp} 的 {@code tools/list} 返回及 {@link com.lexguard.mcp.tool.PoliceMcpTools} 为准）。
 */
@RestController
@RequestMapping("/api/mcp")
public class McpHealthController {

    /**
     * 返回网关服务名、Streamable HTTP 传输协议类型、MCP 接入路径及核心工具摘要信息。
     */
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
