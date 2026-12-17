package com.lexguard.biz.infrastructure.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.lexguard.biz.infrastructure.entity.PrintAuditEntity;
import org.apache.ibatis.annotations.Mapper;

/**
 * 笔录打印拦截与强制放行审计表（{@code lg_print_audit}）MyBatis-Plus 数据访问接口。
 *
 * <p>归属 {@code lexguard-biz-server} 独占数据库边界，由 {@code InquestBizService#recordPrintAudit} 调用，
 * 将 8081 Workflow 引擎上报的打印门禁决策与强制放行说明落库留痕。
 */
@Mapper
public interface PrintAuditMapper extends BaseMapper<PrintAuditEntity> {
}
