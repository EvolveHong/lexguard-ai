package com.lexguard.mcp.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.lexguard.common.entity.CaseInfoEntity;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface McpCaseMapper extends BaseMapper<CaseInfoEntity> {
}
