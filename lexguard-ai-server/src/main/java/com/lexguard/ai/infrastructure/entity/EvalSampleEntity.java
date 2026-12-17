package com.lexguard.ai.infrastructure.entity;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 离线评测样本实体（映射表 {@code lg_eval_sample}）。
 * <p>
 * 既存储预置的黄金回归测试样本，也承接线上民警在质检卡片点击「误报回流」写入的待审样本。
 */
@Data
@TableName("lg_eval_sample")
public class EvalSampleEntity {
    /** 样本唯一主键（内置样本如 {@code EVAL_001}，线上回流自动生成 {@code FB_<8位随机串>}） */
    @TableId
    private String sampleId;
    /** 样本标题与测试场景说明 */
    private String title;
    /** 案件类型（如 {@code 行政案件}、{@code 刑事案件}） */
    private String caseType;
    /** 案由（如 {@code 赌博}、{@code 盗窃}） */
    private String caseReason;
    /** 笔录类型（如 {@code 讯问笔录}、{@code 询问笔录}） */
    private String recordType;
    /** 笔录分段问答原文 JSON 数组字符串 */
    private String noteSegmentsJson;
    /** 预期检出的矛盾冲突真值列表（JSON 数组），用于核算冲突精确率/召回率 */
    private String expectedConflictsJson;
    /** 预期检出的错别字/口语问题真值列表（JSON 数组），用于核算基础质检指标 */
    private String expectedTyposJson;
    /** 样本来源类型：{@code BUILTIN}=内置黄金样本，{@code ONLINE_FEEDBACK}=线上误报回流 */
    private String sourceType;
    /** 启用标志：{@code 1}=已启用（参与 {@code /api/eval/run} 评测），{@code 0}=未启用（线上回流默认 0，审核标注后启用） */
    private Integer enabledFlg;
    /** 样本入库时间 */
    private LocalDateTime createTime;
}
