package com.lexguard.biz.infrastructure.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.lexguard.biz.infrastructure.entity.PrintAuditEntity;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface PrintAuditMapper extends BaseMapper<PrintAuditEntity> {
}
