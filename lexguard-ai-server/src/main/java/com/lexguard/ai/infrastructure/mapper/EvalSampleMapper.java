package com.lexguard.ai.infrastructure.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.lexguard.ai.infrastructure.entity.EvalSampleEntity;
import org.apache.ibatis.annotations.Mapper;

/**
 * 离线评测样本表 {@code lg_eval_sample} 的 MyBatis-Plus 持久层 Mapper。
 * <p>
 * 供 {@code OfflineEvalService} 读取启用评测集，以及 {@code NoteAnalyzeController} 落库线上误报回流样本。
 */
@Mapper
public interface EvalSampleMapper extends BaseMapper<EvalSampleEntity> {
}
