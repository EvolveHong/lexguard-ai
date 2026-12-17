package com.lexguard.common.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 经后端唯一权威解析器（{@link com.lexguard.common.util.NoteHtmlParser}）归一化清洗后的笔录单条问答行。
 * <p>
 * 核心定位不变式：全链路所有错别字、执法隐患与事实引用的 {@code startOffset} / {@code endOffset}
 * 均严格以 {@link #plainText} 的字符下标（0-based，左闭右开）为唯一基准，确保后端重定位与前端高亮完全对齐。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class NoteQaVo {
    /** 问答段落唯一标识（优先取 HTML 的 segment_id，缺失依次兜底 p_id、id、SEG_{seqNo}） */
    private String qaId;
    /** 笔录内有效问答行的顺序号（从 0 开始连续递增，纯空白段落会被跳过） */
    private int seqNo;
    /** 发言角色编码：{@code Q}=审讯民警提问，{@code A}=被讯问/询问人回答，{@code U}=未识别角色或程序性旁白 */
    private String qaRole;
    /** 去除 HTML 标签、解码实体并规整空白后的完整纯文本（保留“问：/答：”前缀，全链路偏移定位唯一基准） */
    private String plainText;
    /** {@link #plainText} 的 UTF-8 MD5 十六进制摘要（用于笔录局部编辑差异比对与告警忽略绑定） */
    private String plainHash;
    /** 段落录制/采集时间戳（取自 HTML 容器的 data-time 属性，如 {@code 2026-07-16 10:01:00}，缺失为空串） */
    private String dataTime;
}
