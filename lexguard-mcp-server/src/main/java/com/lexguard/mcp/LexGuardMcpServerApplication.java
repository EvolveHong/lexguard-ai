package com.lexguard.mcp;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * {@code lexguard-mcp-server}（MCP 网关）Spring Boot 启动入口。
 * <p>
 * 架构定位与核心设计不变式（纯薄 MCP 协议网关，严格遵守“四个零”）：
 * <ul>
 *   <li><b>0 数据库、0 Elasticsearch、0 Neo4j、0 AI 模型推理</b>：本服务不持有任何业务持久化存储，也不直接调用大模型；</li>
 *   <li><b>上游调用方</b>：AI 编排服务（{@code lexguard-ai-server}）智能问答 Agent 及兼容 Streamable HTTP ({@code /mcp}) 的外部 MCP 客户端；</li>
 *   <li><b>下游转发目标</b>：通过 {@link com.lexguard.mcp.client.McpDownstreamClient} 单向转发至业务中台（{@code lexguard-biz-server}，
 *       原样透传民警 JWT 由 {@code biz-server} 唯一收口 ABAC 权限与脱敏）及法律检索服务（{@code lexguard-rag-server}，现行权威法条混合检索）。</li>
 * </ul>
 */
@SpringBootApplication
public class LexGuardMcpServerApplication {

    public static void main(String[] args) {
        SpringApplication.run(LexGuardMcpServerApplication.class, args);
    }
}
