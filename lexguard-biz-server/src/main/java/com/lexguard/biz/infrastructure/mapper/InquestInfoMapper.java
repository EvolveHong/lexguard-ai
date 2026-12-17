package com.lexguard.biz.infrastructure.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.lexguard.biz.infrastructure.entity.InquestInfoEntity;
import org.apache.ibatis.annotations.Mapper;

/**
 * 审讯/询问笔录主表（{@code lg_inquest_info}）MyBatis-Plus 数据访问接口。
 *
 * <p>归属 {@code lexguard-biz-server} 独占数据库边界，由 {@code InquestBizService}（列表、详情、权威上下文装配）
 * 与 {@code NoteEsService}（启动 CQRS 投影同步、映射升级回刷及 Read-Repair 兜底）共同访问。
 */
@Mapper
public interface InquestInfoMapper extends BaseMapper<InquestInfoEntity> {
}
