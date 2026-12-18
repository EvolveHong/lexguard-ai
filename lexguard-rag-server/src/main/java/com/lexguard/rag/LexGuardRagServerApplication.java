package com.lexguard.rag;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * LexGuard AI 法律检索服务（{@code lexguard-rag-server}）启动类。
 * <p>职责范围：
 * <ul>
 *   <li>法律文档多格式全异步解析、AI 智能文档类型路由与父子切片管理；</li>
 *   <li>法规版本零空窗发布（articleHash 增量 Diff 向量复用）与过期定时翻转（{@link EnableScheduling}）；</li>
 *   <li>混合检索（意图分流改写 + Self-Query + BM25/kNN 双路召回 + RRF + Rerank）、引用反查校验与全平台统一向量化。</li>
 * </ul>
 * 额外扫描 {@code com.lexguard.common.prompt} 以装载 Nacos 动态 Prompt 模板提供器。
 */
@EnableScheduling
@SpringBootApplication(scanBasePackages = {"com.lexguard.rag", "com.lexguard.common.prompt"})
@MapperScan("com.lexguard.rag.mapper")
public class LexGuardRagServerApplication {

    /**
     * 启动法律垂直 RAG 微服务。
     *
     * @param args 命令行启动参数
     */
    public static void main(String[] args) {
        SpringApplication.run(LexGuardRagServerApplication.class, args);
    }
}
