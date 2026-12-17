package com.lexguard.biz.infrastructure.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 笔录打印拦截与强制放行审计留痕实体，对应业务中台独占的 MySQL 表 {@code lg_print_audit}。
 *
 * <p>核心职责：持久化记录民警触发笔录打印前质检拦截或选择“带风险强制打印”的完整操作留痕，
 * 由 8081 Workflow 引擎在打印门禁决策后通过内部 RPC 写入本表，支撑事后执法监督溯源。
 */
@Data
@TableName("lg_print_audit")
public class PrintAuditEntity {
    /** 数据库自增审计流水号主键 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 被打印/拦截的笔录文书编号 */
    private String documentId;
    /** 所属案件 ID */
    private String caseId;
    /** 执行打印或强制放行操作的民警警号（缺失时记为 {@code UNKNOWN}） */
    private String operatorId;
    /** 触发打印拦截的原因摘要（如缺失必备要素、存在高危法条冲突等） */
    private String blockReason;
    /** 强制放行标志：{@code 1}=民警确认风险后强制放行打印，{@code 0}=常规拦截记录未放行 */
    private Integer forceFlag;
    /** 民警强制放行时填写的书面情况说明/审批备注 */
    private String forceRemark;
    /** 审计记录创建时间 */
    private LocalDateTime createTime;
}
