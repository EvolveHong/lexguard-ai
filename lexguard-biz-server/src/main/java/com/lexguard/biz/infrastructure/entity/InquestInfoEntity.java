package com.lexguard.biz.infrastructure.entity;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 审讯/询问笔录主记录实体，对应业务中台独占的 MySQL 表 {@code lg_inquest_info}。
 *
 * <p>核心职责：关联案件（{@code caseId}）与被讯问/询问人员（{@code personId}），保存笔录文书元信息及原始分段 HTML 正文，
 * 是前端笔录工作台展示、8081 Workflow 权威上下文加载以及 ES {@code lg_note_qa} CQRS 投影回刷的权威数据源。
 */
@Data
@TableName("lg_inquest_info")
public class InquestInfoEntity {
    /** 审讯场次主键 ID（如 {@code INQ_001}） */
    @TableId
    private String inquestId;
    /** 笔录文书唯一编号，同时作为 ES {@code lg_note_qa} 投影与打印审计关联键 */
    private String documentId;
    /** 所属案件 ID，关联 {@code lg_case_info.case_id} */
    private String caseId;
    /** 被讯问/询问人员 ID，关联 {@code lg_person_info.person_id} */
    private String personId;
    /** 笔录类型（如“讯问笔录”“询问笔录”），决定适用的六要素字典与审查规则 */
    private String recordType;
    /** 针对该涉案人的第几次审讯/询问（从 1 开始计数） */
    private Integer inquestNum;
    /** 审讯/询问开始时间 */
    private LocalDateTime startTime;
    /** 审讯/询问结束时间 */
    private LocalDateTime endTime;
    /** 笔录原始分段 HTML 的 JSON 字符串数组（经 {@code NoteHtmlParser} 解析为结构化问答行） */
    private String rawHtmlJson;
    /** 笔录记录最后更新时间 */
    private LocalDateTime updateTime;
}
