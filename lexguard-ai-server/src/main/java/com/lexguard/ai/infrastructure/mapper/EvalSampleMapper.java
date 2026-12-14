package com.lexguard.ai.infrastructure.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.lexguard.ai.infrastructure.entity.EvalSampleEntity;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface EvalSampleMapper extends BaseMapper<EvalSampleEntity> {
}
