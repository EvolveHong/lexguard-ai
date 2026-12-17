package com.lexguard.biz.infrastructure.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.lexguard.biz.infrastructure.entity.CaseInfoEntity;
import org.apache.ibatis.annotations.Mapper;

/**
 * 案件基础信息表（{@code lg_case_info}）MyBatis-Plus 数据访问接口。
 *
 * <p>归属 {@code lexguard-biz-server} 独占数据库边界，由 {@code InquestBizService} 和 {@code NoteEsService}
 * 调用，用于读取案件主数据及执行实时 ABAC 权限校验。
 */
@Mapper
public interface CaseInfoMapper extends BaseMapper<CaseInfoEntity> {
}
