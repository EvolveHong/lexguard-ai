package com.lexguard.biz.infrastructure.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.lexguard.biz.infrastructure.entity.PersonInfoEntity;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface PersonInfoMapper extends BaseMapper<PersonInfoEntity> {
}
