package com.lexguard.biz.infrastructure.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 警务笔录错别字与语境规范用语词典实体，对应业务中台独占的 MySQL 表 {@code lg_typo_dict}。
 *
 * <p>核心职责：维护笔录文本质检所需的错别字/不规范表述替换规则；每次增删改写库后，
 * 由 {@code TypoDictService} 同步刷新 Redis 版本号并发布订阅事件，触发 ai-server 节点集群的 AC 自动机毫秒级热重载。
 */
@Data
@TableName("lg_typo_dict")
public class TypoDictEntity {
    /** 数据库自增规则主键 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 触发命中的疑似错别字或不规范词汇（AC 自动机模式串，如“赌咨”“讯问”） */
    private String triggerWord;
    /** 建议替换的规范警务用语（如“赌资”“询问”） */
    private String suggestWord;
    /**
     * 匹配模式：
     * <ul>
     *   <li>{@code STRICT}：严格确定性错字，命中即直接给出纠错建议；</li>
     *   <li>{@code CONTEXTUAL}：语境依赖型规范用语，需结合 {@code conditionExpr} 或案件上下文判定是否误用。</li>
     * </ul>
     */
    private String matchMode;
    /** 语境判定条件表达式（仅在 {@code CONTEXTUAL} 模式下生效，如限定笔录类型、案件性质或人员角色） */
    private String conditionExpr;
    /** 规则说明与法制依据描述，供民警质检提示卡片展示 */
    private String ruleDesc;
    /** 规则启用状态：{@code 1}=启用（同步下发给 ai-server AC 自动机），{@code 0}=停用 */
    private Integer enabledFlg;
    /** 规则最后更新时间 */
    private LocalDateTime updateTime;
}
