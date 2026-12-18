package com.lexguard.biz.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.lexguard.biz.infrastructure.entity.TypoDictEntity;
import com.lexguard.biz.infrastructure.mapper.TypoDictMapper;
import com.lexguard.common.dto.BizContractDtos;
import com.lexguard.common.model.LexGuardConstants;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 警务笔录错别字与语境规范词典维护领域服务（归属 {@code lexguard-biz-server} 独占 {@code lg_typo_dict} 表）。
 *
 * <p>上下游调用方与热更新联动机制：
 * <ul>
 *   <li><b>前端词典管理页（{@code DictController}）</b>：负责词条的查询、新增与删除；</li>
 *   <li><b>AI 编排服务（{@code BizInternalController}）</b>：拉取启用态词条并在本地构建 AC 自动机；</li>
 *   <li><b>毫秒级集群热加载</b>：每次词表发生增/删写库后，通过 {@link #bumpRedisDictVersion()} 更新 Redis 持久版本号并发布
 *       {@code RTopic} 广播消息，驱动所有 ai-server 节点在毫秒内回调拉取最新词表、原子切换 AC 自动机实例。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TypoDictService {

    private final TypoDictMapper typoDictMapper;
    private final RedissonClient redissonClient;

    /**
     * 查询全部词典条目（含停用项，按主键升序），供前端词典管理列表展示。
     */
    public List<TypoDictEntity> listAll() {
        return typoDictMapper.selectList(new LambdaQueryWrapper<TypoDictEntity>()
                .orderByAsc(TypoDictEntity::getId));
    }

    /**
     * 查询全部启用态（{@code enabledFlg=1}）词条并转换为契约 DTO，供 AI 编排服务重建 AC 自动机。
     */
    public List<BizContractDtos.TypoDictDto> listActiveDtos() {
        return typoDictMapper.selectList(new LambdaQueryWrapper<TypoDictEntity>()
                        .eq(TypoDictEntity::getEnabledFlg, 1)
                        .orderByAsc(TypoDictEntity::getId))
                .stream()
                .map(e -> BizContractDtos.TypoDictDto.builder()
                        .id(e.getId())
                        .triggerWord(e.getTriggerWord())
                        .suggestWord(e.getSuggestWord())
                        .matchMode(e.getMatchMode())
                        .conditionExpr(e.getConditionExpr())
                        .ruleDesc(e.getRuleDesc())
                        .enabledFlg(e.getEnabledFlg())
                        .build())
                .toList();
    }

    /**
     * 新增词典规则（未指定启用状态时默认启用 {@code enabledFlg=1}），落库后立刻刷新 Redis 版本号并广播热重载通知。
     */
    public TypoDictEntity add(TypoDictEntity entity) {
        if (entity.getEnabledFlg() == null) {
            entity.setEnabledFlg(1);
        }
        typoDictMapper.insert(entity);
        bumpRedisDictVersion();
        return entity;
    }

    /**
     * 按主键删除词典规则，落库后立刻刷新 Redis 版本号并广播热重载通知。
     */
    public void delete(Long id) {
        typoDictMapper.deleteById(id);
        bumpRedisDictVersion();
    }

    /**
     * 递增词典版本号（以当前毫秒时间戳作为单调递增版本标识）并双向通知 ai-server 集群：
     * <ul>
     *   <li>{@code RBucket.set}：持久化最新版本号，供新上线或断线重连的 ai-server 节点主动比对补拉；</li>
     *   <li>{@code RTopic.publish}：通过 Redis Pub/Sub 实时推送至全部在线 ai-server 实例，触发 AC 自动机毫秒级热重载。</li>
     * </ul>
     */
    private void bumpRedisDictVersion() {
        try {
            String newVer = String.valueOf(System.currentTimeMillis());
            redissonClient.getBucket(LexGuardConstants.REDIS_DICT_TYPO_VERSION, StringCodec.INSTANCE).set(newVer);
            redissonClient.getTopic(LexGuardConstants.REDIS_DICT_TYPO_VERSION, StringCodec.INSTANCE).publish(newVer);
        } catch (Exception e) {
            log.warn("Failed to bump Redis AC dict version: {}", e.getMessage());
        }
    }
}
