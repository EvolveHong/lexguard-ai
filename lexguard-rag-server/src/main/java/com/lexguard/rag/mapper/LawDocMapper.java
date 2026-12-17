package com.lexguard.rag.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.lexguard.rag.entity.LawDocEntity;
import org.apache.ibatis.annotations.Mapper;

/**
 * 法规文档版本主表（{@code lg_law_doc}）MyBatis-Plus 数据访问接口。
 * <p>支撑法规版本 CRUD、Self-Query 现行生效目录查询、知识库状态统计以及启动期僵尸 {@code PARSING} 任务自愈。
 */
@Mapper
public interface LawDocMapper extends BaseMapper<LawDocEntity> {
}
