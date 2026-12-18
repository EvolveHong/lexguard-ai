package com.lexguard.mcp.config;

import com.lexguard.common.security.JwtTokenProvider;
import com.lexguard.mcp.tool.PoliceMcpTools;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.time.Duration;

/**
 * MCP 纯薄协议网关基础设施装配配置类。
 * <p>
 * 统一装配网关运转所需的 4 类核心组件：
 * <ul>
 *   <li>与 {@code ai-server}/{@code biz-server} 共享密钥的 {@link JwtTokenProvider}（网关仅用于入口验签，不签发新令牌）；</li>
 *   <li>分别指向业务中台（{@code biz-server}）与法律检索服务（{@code rag-server}）的独立超时 {@link RestClient}；</li>
 *   <li>将 {@link PoliceMcpTools} 中的 {@code @Tool} 方法暴露给 Spring AI MCP Server 协议层的 {@link ToolCallbackProvider}。</li>
 * </ul>
 */
@Configuration
public class McpInfraConfig {

    /**
     * 装配跨服务共享密钥的 JWT 验签器（MCP 网关仅执行验签解析，密钥须与 AI 编排服务签发方及业务中台保持一致）。
     *
     * @param secret 共享 HMAC-SHA256 签名密钥
     */
    @Bean
    public JwtTokenProvider jwtTokenProvider(@Value("${lexguard.jwt.secret}") String secret) {
        return new JwtTokenProvider(secret, 86400L);
    }

    /**
     * 面向业务中台（{@code lexguard-biz-server}）的专用 HTTP 客户端。
     * <p>
     * 地址配置：基础 URL 通过 {@code lexguard.downstream.biz-url} 从配置文件或配置中心注入，不在代码中硬编码服务地址与端口。
     * <p>
     * 超时策略：3 秒建连超时 + 12 秒读超时，适配常规 MySQL / ES / Neo4j 业务查询，发生故障时快速失败避免阻塞上游 Agent 对话链路。
     *
     * @param bizUrl 从配置文件/配置中心注入的业务中台基础访问地址
     */
    @Bean(name = "bizRestClient")
    public RestClient bizRestClient(@Value("${lexguard.downstream.biz-url}") String bizUrl) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));
        factory.setReadTimeout(Duration.ofSeconds(12));
        return RestClient.builder().baseUrl(bizUrl).requestFactory(factory).build();
    }

    /**
     * 面向法律检索服务（{@code lexguard-rag-server}）的专用 HTTP 客户端。
     * <p>
     * 地址配置：基础 URL 通过 {@code lexguard.downstream.rag-url} 从配置文件或配置中心注入，不在代码中硬编码服务地址与端口。
     * <p>
     * 超时策略：3 秒建连超时 + 20 秒读超时；相比业务中台放宽至 20 秒，是因为法条检索需经历文本向量化、ES 混合召回与 Cross-Encoder 精排，耗时更长。
     *
     * @param ragUrl 从配置文件/配置中心注入的法律检索服务基础访问地址
     */
    @Bean(name = "ragRestClient")
    public RestClient ragRestClient(@Value("${lexguard.downstream.rag-url}") String ragUrl) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));
        factory.setReadTimeout(Duration.ofSeconds(20));
        return RestClient.builder().baseUrl(ragUrl).requestFactory(factory).build();
    }

    /**
     * 将 {@link PoliceMcpTools} 中声明了 {@code @Tool} 注解的方法注册为 MCP 工具回调提供者，
     * 供 Spring AI MCP Server 自动生成 JSON Schema 并响应 {@code tools/list} 与 {@code tools/call} 请求。
     */
    @Bean
    public ToolCallbackProvider policeToolCallbackProvider(PoliceMcpTools policeMcpTools) {
        return MethodToolCallbackProvider.builder()
                .toolObjects(policeMcpTools)
                .build();
    }
}
