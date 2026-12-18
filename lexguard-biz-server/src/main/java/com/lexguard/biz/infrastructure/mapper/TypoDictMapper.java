package com.lexguard.biz.infrastructure.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.lexguard.biz.infrastructure.entity.TypoDictEntity;
import org.apache.ibatis.annotations.Mapper;

/**
 * 错别字与语境规范用语词典表（{@code lg_typo_dict}）MyBatis-Plus 数据访问接口。
 *
 * <p>归属 {@code lexguard-biz-server} 独占数据库边界，由 {@code TypoDictService} 调用，
 * 承担前端词典管理页的 CRUD 以及向 ai-server AC 自动机提供启用态词条的底层读写。
 */
@Mapper
public interface TypoDictMapper extends BaseMapper<TypoDictEntity> {
}
