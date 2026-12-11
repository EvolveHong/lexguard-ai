package com.lexguard.common.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 经后端唯一规则归一化清洗后的笔录问答行。
 * 所有 startOffset / endOffset 均以 plainText 字符下标为唯一基准。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class NoteQaVo {
    private String qaId;
    private int seqNo;
    private String qaRole;
    private String plainText;
    private String plainHash;
    private String dataTime;
}
