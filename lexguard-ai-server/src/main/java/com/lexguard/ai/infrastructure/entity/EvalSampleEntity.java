package com.lexguard.ai.infrastructure.entity;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("lg_eval_sample")
public class EvalSampleEntity {
    @TableId
    private String sampleId;
    private String title;
    private String caseType;
    private String caseReason;
    private String recordType;
    private String noteSegmentsJson;
    private String expectedConflictsJson;
    private String expectedTyposJson;
    private String sourceType;
    private Integer enabledFlg;
    private LocalDateTime createTime;
}
