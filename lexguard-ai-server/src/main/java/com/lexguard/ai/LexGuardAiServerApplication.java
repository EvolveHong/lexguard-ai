package com.lexguard.ai;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * LexGuard AI 核心编排与推理服务启动入口（默认端口 8081）。
 * <p>
 * 整体采用双平面架构：
 * <ul>
 *     <li><b>平面一（Workflow 确定性编排）</b>：四层笔录质检与深度研判管线，通过内部 RPC 客户端确定性调用
 *         {@code biz-server (8083)} 与 {@code rag-server (8084)}，配合百炼模型分级路由产出结构化质检与冲突报告。</li>
 *     <li><b>平面二（Agent 智能问答）</b>：基于 Spring AI + MCP 的单循环非阻塞交错块流 Agent Harness，
 *         通过 {@code mcp-server (8082)} 携带民警 JWT 实时按需查证案情、图谱、办案区状态与现行法条。</li>
 * </ul>
 * <p>
 * 关键装配说明：
 * <ul>
 *     <li>{@code @EnableScheduling}：启用后台定时调度（如配额租约续期、SSE 心跳保活等任务）。</li>
 *     <li>{@code scanBasePackages}：显式纳入公共模块 {@code com.lexguard.common.prompt}，自动装配 Prompt 模板管理与热加载组件。</li>
 *     <li>{@code @MapperScan}：扫描 AI 服务自有持久层接口（离线评测样本表 {@code lg_eval_sample}）。</li>
 * </ul>
 */
@EnableScheduling
@SpringBootApplication(scanBasePackages = {"com.lexguard.ai", "com.lexguard.common.prompt"})
@MapperScan("com.lexguard.ai.infrastructure.mapper")
public class LexGuardAiServerApplication {

    public static void main(String[] args) {
        SpringApplication.run(LexGuardAiServerApplication.class, args);
    }
}
