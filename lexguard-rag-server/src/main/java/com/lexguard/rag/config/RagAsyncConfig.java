package com.lexguard.rag.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.ThreadPoolExecutor;

/**
 * 法律知识库全异步解析双隔离线程池配置（舱壁隔离，彻底杜绝线程池饥饿死锁）：
 * <ul>
 *   <li>{@code lawParseExecutor}：文档级后台解析任务池（负责单份文档的文本抽取、分类路由、父子切分与落库）；</li>
 *   <li>{@code visualPageExecutor}：单页视觉解析并发池（负责 VLM / 内网 OCR Sidecar 的网络并发调用）。</li>
 * </ul>
 *
 * <p><b>为什么必须拆成两个独立线程池？</b>
 * 若外层文档任务与内层单页视觉 {@code CompletableFuture} 共用同一个线程池，当多个大 PDF 占满全部核心线程并阻塞等待
 * {@code allOf().join()} 时，内层单页视觉任务永远排在队列里拿不到线程，必然触发“线程池饥饿死锁（Thread Starvation Deadlock）”。
 */
@Configuration
public class RagAsyncConfig {

    /** 文档级后台解析任务线程池 Bean 名称 */
    public static final String LAW_PARSE_EXECUTOR = "lawParseExecutor";
    /** 单页视觉（VLM / Sidecar）并发解析线程池 Bean 名称 */
    public static final String VISUAL_PAGE_EXECUTOR = "visualPageExecutor";

    /**
     * 构建文档级解析线程池：核心 2 线程、最大 4 线程、有界队列 32。
     * 队列满时使用 {@link ThreadPoolExecutor.AbortPolicy} 快速拒绝并由业务层将记录标为 PARSE_FAILED，
     * 防止大量上传文件字节长期驻留堆内存导致 OOM；停机时最多等待 30 秒让在途任务平滑收尾。
     */
    @Bean(name = LAW_PARSE_EXECUTOR)
    public ThreadPoolTaskExecutor lawParseExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(4);
        executor.setQueueCapacity(32);
        executor.setThreadNamePrefix("rag-doc-parse-");
        // 有界队列满时快速拒绝，避免无限堆积字节数组引发 OOM
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(30);
        executor.initialize();
        return executor;
    }

    /**
     * 构建单页视觉解析并发池：线程数由 {@code lexguard.llm.visual-concurrency} 控制并钳位在 [1, 8]。
     * 与 {@code lawParseExecutor} 物理隔离避免饥饿死锁；队列满时回退为 {@link ThreadPoolExecutor.CallerRunsPolicy}
     * 施加自然背压，确保整份文档绝不静默丢页。
     */
    @Bean(name = VISUAL_PAGE_EXECUTOR)
    public ThreadPoolTaskExecutor visualPageExecutor(LexGuardLlmProperties props) {
        int concurrency = Math.clamp(props.getVisualConcurrency(), 1, 8);
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(concurrency);
        executor.setMaxPoolSize(concurrency);
        executor.setQueueCapacity(128);
        executor.setThreadNamePrefix("rag-visual-page-");
        // 单页视觉池满时由提交方（文档解析线程）回退同步执行形成自然背压，绝不丢弃任何一页
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(30);
        executor.initialize();
        return executor;
    }
}
