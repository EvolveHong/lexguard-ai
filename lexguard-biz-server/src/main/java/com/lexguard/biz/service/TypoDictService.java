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
 * 错别字/语境规范词典维护服务（写 MySQL 并更新 Redis 版本号，触发 8081 AC 自动机集群热重载）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TypoDictService {

    private final TypoDictMapper typoDictMapper;
    private final RedissonClient redissonClient;

    public List<TypoDictEntity> listAll() {
        return typoDictMapper.selectList(new LambdaQueryWrapper<TypoDictEntity>()
                .orderByAsc(TypoDictEntity::getId));
    }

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

    public TypoDictEntity add(TypoDictEntity entity) {
        if (entity.getEnabledFlg() == null) {
            entity.setEnabledFlg(1);
        }
        typoDictMapper.insert(entity);
        bumpRedisDictVersion();
        return entity;
    }

    public void delete(Long id) {
        typoDictMapper.deleteById(id);
        bumpRedisDictVersion();
    }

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
