package com.lexguard.rag.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 法律知识库文档版本主表实体（映射 MySQL {@code lg_law_doc}）。
 * <p>每条记录代表某部法律法规/司法解释/执法指引/案例的一个独立版本，
 * 维护其从异步上传解析到上线生效、再到归档废止的完整生命周期状态与切片质量审计指标。
 */
@Data
@TableName("lg_law_doc")
public class LawDocEntity {
    /** 自增主键 ID */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 法规统一业务编码（同一部法的不同修订版本共用同一个 lawCode，如 {@code CPL}、{@code CL}） */
    private String lawCode;
    /** 法规正式名称（用于前端展示与 Self-Query 法名边界对齐，如《中华人民共和国刑事诉讼法》） */
    private String lawName;
    /** 版本标识（与 lawCode 组合唯一标识一次上传/发布版本，如 {@code 2018}、{@code v2024}） */
    private String version;
    /**
     * 文档切片策略类型：
     * {@code AUTO}（上传占位初始态，解析完成后写回实际路由结果）、
     * {@code STATUTE}（成文法典/行政法规，按条号严格切分）、
     * {@code INTERPRETATION}（两高司法解释/批复）、
     * {@code GUIDELINE}（执法指引/红头通知/裁量基准，按层级标题或滑窗切分）、
     * {@code CASE}（裁判文书/指导案例，按文书结构锚点切分）。
     */
    private String docType;
    /**
     * 版本生命周期状态枚举：
     * <ul>
     *   <li>{@code PARSING}：已异步受理，正在后台线程池执行解析、路由与父子切片；</li>
     *   <li>{@code DRAFT}：解析切分完成，处于草稿审校态（尚未写入 ES，支持在线编辑/补录条文）；</li>
     *   <li>{@code ACTIVE}：已发布生效并同步入 ES，参与现行有效法规检索；</li>
     *   <li>{@code DEPRECATED}：已被新版本替代或自然到期，软标记废止不再进入现行检索；</li>
     *   <li>{@code PARSE_FAILED}：后台解析异常、正文为空、队列拒收或服务重启中断导致失败。</li>
     * </ul>
     */
    private String status;
    /** 法规生效日期（检索三重 Filter 条件之一：{@code effective_date <= today}） */
    private LocalDate effectiveDate;
    /** 法规失效日期（未定长期有效默认 {@code 9999-12-31}；被新版取代时自动置为新版生效前一日） */
    private LocalDate expireDate;
    /** 切分产出的父条文（或父逻辑块）总数量 */
    private Integer articleCount;
    /**
     * 切片/解析质量审计摘要：
     * 正常草稿态记录成文法跳号/漏条清单及视觉解析降级页提示；
     * 若处于 {@code PARSE_FAILED} 态则记录具体失败原因（截断至 480 字符内）。
     */
    private String auditMissingNos;
    /** 切片字符损耗率百分比（衡量切分后父块总有效字数相对清洗后原文的保留度，理想接近 0） */
    private BigDecimal charLossRate;
    /** 记录创建时间（文档上传受理时间） */
    private LocalDateTime createTime;
    /** 正式发布上线时间（进入 {@code ACTIVE} 态时回填） */
    private LocalDateTime publishTime;
}
