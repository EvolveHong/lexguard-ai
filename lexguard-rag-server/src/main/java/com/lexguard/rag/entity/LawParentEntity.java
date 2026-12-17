package com.lexguard.rag.entity;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 法律条文父块持久化实体（映射 MySQL {@code lg_law_parent}）。
 * <p>MySQL 中持久保存每部法规各版本的完整父级条文/逻辑块，作为草稿审校编辑、
 * 发布时 {@code articleHash} 增量 Diff（复用未变更条文向量）以及全库对账的权威主存。
 */
@Data
@TableName("lg_law_parent")
public class LawParentEntity {
    /** 父块全局唯一主键（格式如 {@code {lawCode}_{version}_ART{seq}}，同时作为 ES {@code lg_law_parent} 文档 _id） */
    @TableId
    private String parentId;
    /** 所属法规业务编码 */
    private String lawCode;
    /** 所属法规名称 */
    private String lawName;
    /** 所属法规版本号 */
    private String version;
    /** 所属编标题（如“第一编 总则”，无编级结构时为空串） */
    private String partTitle;
    /** 所属章/节/公文层级标题（如“第二章 管辖”，切分子块时作为上下文前缀注入） */
    private String chapterTitle;
    /** 展示用条号或段落锚点标签（如“第一百二十条之一”、“第1段”、“本院认为”） */
    private String articleNo;
    /** 排序与漏条审计用数值序号（主条号为整数，“之X”条以小数偏移表示，如第120条之一记为 {@code 120.01}） */
    private Double articleSeq;
    /** 条文正文 MD5 指纹，用于新版本发布时与旧 ACTIVE 版本按条号比对，哈希一致则直接复用旧子块向量 */
    private String articleHash;
    /** 父条文生命周期状态（随主表流转：{@code DRAFT} / {@code ACTIVE} / {@code DEPRECATED}） */
    private String status;
    /** 条文生效日期 */
    private LocalDate effectiveDate;
    /** 条文失效日期 */
    private LocalDate expireDate;
    /** 完整未截断的父级条文原文（含所有款、项及展平后的表格/图表语义内容） */
    private String fullText;
    /** 记录创建时间 */
    private LocalDateTime createTime;
}
