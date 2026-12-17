package com.lexguard.biz;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * LexGuard AI 业务中台（lexguard-biz-server，默认端口 8080）启动入口。
 *
 * <p>架构定位与核心不变式：
 * <ul>
 *   <li><b>零 AI 依赖</b>：不引入任何大模型、向量检索或智能体 SDK，专注确定性警务业务与数据持久化；</li>
 *   <li><b>ABAC 权限唯一收口</b>：所有涉密案件、笔录检索、办案区状态与关系图谱查询均在此服务完成实时民警权限校验；</li>
 *   <li><b>数据存储独占边界</b>：独占 MySQL 6 张业务表、Elasticsearch {@code lg_note_qa} 笔录投影索引及 Neo4j 案件关系图谱，
 *       上游前端、8081 Workflow 引擎与 8082 MCP 网关均通过 HTTP/RPC 调用本服务，禁止直连底层存储。</li>
 * </ul>
 */
@SpringBootApplication(scanBasePackages = {"com.lexguard.biz"})
@MapperScan("com.lexguard.biz.infrastructure.mapper")
public class LexGuardBizServerApplication {

    /**
     * 启动业务中台 Spring Boot 应用。
     */
    public static void main(String[] args) {
        SpringApplication.run(LexGuardBizServerApplication.class, args);
    }
}
