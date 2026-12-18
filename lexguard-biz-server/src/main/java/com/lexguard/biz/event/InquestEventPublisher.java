package com.lexguard.biz.event;

import com.lexguard.common.event.InquestSavedEvent;

/**
 * 审讯笔录领域事件发布 SPI（依赖倒置接口，解耦业务中台与具体 MQ 中间件实现）。
 *
 * <p>设计原则：
 * <ul>
 *   <li><b>彻底零循环依赖</b>：{@code biz-server} 仅面向本接口发布“笔录已权威保存”业务事实，
 *       对下游 {@code ai-server} 及其他潜在消费者（归档/督察/统计）完全零感知；</li>
 *   <li><b>双档部署平滑切换</b>：单办案中心私有化部署默认走 {@link RedisStreamInquestEventPublisher}（零新增中间件），
 *       市级多节点集群部署可通过配置切换为 RocketMQ 5.x 实现，上游业务代码零改动。</li>
 * </ul>
 */
public interface InquestEventPublisher {

    /**
     * 投递审讯笔录已保存领域事件（须在 MySQL 事务提交之后调用，绝不向外抛出异常回滚核心写业务）。
     *
     * <p>下游消费端：
     * 默认实现 {@link RedisStreamInquestEventPublisher} 写入 Redis Stream {@code lg:stream:inquest:saved}，
     * 由 {@code lexguard-ai-server} → {@code com.lexguard.ai.event.InquestSavedEventConsumer#pollLoop / dispatchMessage}
     * 消费并交由 {@code FourLayerOrchestrator#handleInquestSavedEvent} 触发 4 层 AI 分析。
     *
     * @param event 笔录已保存领域事件（含权威字数增量、触发模式与时间戳）
     * @return {@code true} 表示成功写入持久事件通道；{@code false} 表示通道暂不可用（已降级记录告警，不影响笔录保存）
     */
    boolean publishInquestSaved(InquestSavedEvent event);
}
