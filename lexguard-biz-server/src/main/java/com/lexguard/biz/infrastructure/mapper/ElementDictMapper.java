package com.lexguard.biz.infrastructure.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.lexguard.biz.infrastructure.entity.ElementDictEntity;
import org.apache.ibatis.annotations.Mapper;

/**
 * 笔录六要素规范字典表（{@code lg_element_dict}）MyBatis-Plus 数据访问接口。
 *
 * <p>归属 {@code lexguard-biz-server} 独占数据库边界，由 {@code InquestBizService} 调用，
 * 按笔录类型与案由筛选适用要素后下发给 8081 Workflow 引擎做要素完备性检查。
 */
@Mapper
public interface ElementDictMapper extends BaseMapper<ElementDictEntity> {
}
