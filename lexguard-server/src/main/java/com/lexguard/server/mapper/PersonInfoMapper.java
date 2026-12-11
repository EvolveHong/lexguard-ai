package com.lexguard.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.lexguard.common.entity.PersonInfoEntity;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface PersonInfoMapper extends BaseMapper<PersonInfoEntity> {
}
