package com.lexguard.rag.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.lexguard.rag.entity.LawParentEntity;
import org.apache.ibatis.annotations.Mapper;

/**
 * 法规父条文表（{@code lg_law_parent}）MyBatis-Plus 数据访问接口。
 * <p>支撑草稿态父条文落库与在线增删改、发布期旧版 ACTIVE 条文拉取（增量 Diff 比对）以及版本上下线状态批量翻转。
 */
@Mapper
public interface LawParentMapper extends BaseMapper<LawParentEntity> {
}
