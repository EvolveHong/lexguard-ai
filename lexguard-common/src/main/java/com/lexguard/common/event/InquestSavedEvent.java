package com.lexguard.common.event;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 审讯笔录已权威保存领域事件（事件驱动解耦核心契约）。
 *
 * <p><b>生产端与消费端</b>：
 * <ul>
 *   <li><b>生产端（{@code lexguard-biz-server}）</b>：{@code InquestController#saveInquest}
 *       → {@code InquestBizService#saveInquestNote}（MySQL 短事务提交 + 本地 ES 投影之后）
 *       → {@code RedisStreamInquestEventPublisher#publishInquestSaved}（写入 {@code lg:stream:inquest:saved}）；</li>
 *   <li><b>消费端（{@code lexguard-ai-server}）</b>：{@code InquestSavedEventConsumer#pollLoop / dispatchMessage}
 *       （消费者组 {@code lg-ai-pipeline} 竞争消费）→ {@code FourLayerOrchestrator#handleInquestSavedEvent}
 *       → {@code executePipelineInternal}（4 层分析 + 完成后手动 {@code XACK}）。</li>
 * </ul>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class InquestSavedEvent {
    /** 全局唯一事件编号（如 {@code EVT_a1b2c3d4}），用于幂等日志追踪与前端状态展示 */
    private String eventId;
    /** 审讯场次主键 ID（如 {@code INQ_9001}），同时作为前端常驻 SSE 频道键 */
    private String inquestId;
    /** 笔录文书唯一编号（如 {@code D001}），作为 ai-server 分布式锁与防抖合并槽键 */
    private String documentId;
    /** 所属案件 ID（如 {@code C001}） */
    private String caseId;
    /** 触发模式：1=自动保存增量触发（受 50 字门控），2=手动保存全量分析，3=审讯结束保存（含量裁与 8 章报告） */
    private int triggerType;
    /** 本次保存清洗后的笔录纯文本总字数（由 biz-server 一次性权威计算） */
    private int totalChars;
    /** 本次保存较上次 ES 投影的字数净变化量（避免 ai-server 重复投影导致 delta 归零误杀 50 字门控） */
    private int deltaChars;
    /** biz-server 权威落盘时间戳（毫秒），供 ai-server 防抖合并槽按时间序 CAS 只留最新版 */
    private long saveTimestamp;
    /** 本次保存操作的办案民警警号 */
    private String operatorId;
    /** 可选显式 SSE 会话 ID（为空时 ai-server 自动推往常驻笔录频道 {@code INQ:{inquestId}}） */
    private String clientId;
}
