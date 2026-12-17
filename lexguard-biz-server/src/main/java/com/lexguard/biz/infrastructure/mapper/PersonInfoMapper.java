package com.lexguard.biz.infrastructure.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.lexguard.biz.infrastructure.entity.PersonInfoEntity;
import org.apache.ibatis.annotations.Mapper;

/**
 * 涉案人员及办案区状态表（{@code lg_person_info}）MyBatis-Plus 数据访问接口。
 *
 * <p>归属 {@code lexguard-biz-server} 独占数据库边界，供 {@code InquestBizService}（办案区在区状态核查、
 * 权威上下文加载）、{@code NoteEsService}（ES 投影补充涉案人姓名）与 {@code CaseGraphService}（L1 实名身份证号对齐）使用。
 */
@Mapper
public interface PersonInfoMapper extends BaseMapper<PersonInfoEntity> {
}
