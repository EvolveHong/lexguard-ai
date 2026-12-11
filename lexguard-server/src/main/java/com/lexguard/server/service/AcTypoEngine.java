package com.lexguard.server.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.lexguard.common.entity.TypoDictEntity;
import com.lexguard.common.model.InquestContext;
import com.lexguard.common.model.LexGuardConstants;
import com.lexguard.common.model.NoteQaVo;
import com.lexguard.server.mapper.TypoDictMapper;
import jakarta.annotation.PostConstruct;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.ahocorasick.trie.Emit;
import org.ahocorasick.trie.Trie;
import org.redisson.api.RBucket;
import org.redisson.api.RedissonClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * L0 级 AC 自动机双模引擎（<10ms，零锁热切换）：
 * - STRICT 红线硬错词：直接输出精确 [startOffset, endOffset]；
 * - CONTEXTUAL 语境规范词：结合 conditionExpr 粗筛，仅将命中词条规则按需拼入 W1 user 末尾（零 Prefix Cache 破坏）。
 * 配合 Redis 版本号 lg:dict:typo:version 实现 30s 集群热加载。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AcTypoEngine {

    private final TypoDictMapper typoDictMapper;
    private final RedissonClient redissonClient;

    private volatile AcSnapshot snapshot = AcSnapshot.empty();
    private volatile String loadedVersion = "";

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class StrictHit {
        private String qaId;
        private int startOffset;
        private int endOffset;
        private String wrongText;
        private String suggestText;
        private String reason;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ContextualRuleHit {
        private String triggerWord;
        private String suggestWord;
        private String ruleDesc;
    }

    public record ScanResult(List<StrictHit> strictHits, List<ContextualRuleHit> contextualRules) {
    }

    private record AcSnapshot(Trie trie, Map<String, List<TypoDictEntity>> ruleMap) {
        static AcSnapshot empty() {
            return new AcSnapshot(Trie.builder().build(), Map.of());
        }
    }

    @PostConstruct
    public void init() {
        reloadFromDb();
    }

    @Scheduled(fixedDelay = 30_000L)
    public void pollClusterVersion() {
        try {
            RBucket<String> bucket = redissonClient.getBucket(LexGuardConstants.REDIS_DICT_TYPO_VERSION);
            String remoteVer = bucket.get();
            if (remoteVer != null && !remoteVer.equals(loadedVersion)) {
                reloadFromDb();
                loadedVersion = remoteVer;
            }
        } catch (Exception e) {
            log.debug("AC version poll skipped: {}", e.getMessage());
        }
    }

    public void bumpVersionAndReload() {
        reloadFromDb();
        String newVer = String.valueOf(System.currentTimeMillis());
        try {
            redissonClient.getBucket(LexGuardConstants.REDIS_DICT_TYPO_VERSION).set(newVer);
            loadedVersion = newVer;
        } catch (Exception e) {
            log.warn("Failed to bump Redis AC dict version: {}", e.getMessage());
        }
    }

    public synchronized void reloadFromDb() {
        List<TypoDictEntity> list = typoDictMapper.selectList(new LambdaQueryWrapper<TypoDictEntity>()
                .eq(TypoDictEntity::getEnabledFlg, 1));
        Trie.TrieBuilder builder = Trie.builder();
        Map<String, List<TypoDictEntity>> map = new HashMap<>();
        for (TypoDictEntity entity : list) {
            if (entity.getTriggerWord() == null || entity.getTriggerWord().isBlank()) {
                continue;
            }
            builder.addKeyword(entity.getTriggerWord());
            map.computeIfAbsent(entity.getTriggerWord(), k -> new ArrayList<>()).add(entity);
        }
        this.snapshot = new AcSnapshot(builder.build(), map);
        log.info("AcTypoEngine loaded {} enabled rules into immutable Trie snapshot.", list.size());
    }

    public ScanResult scan(List<NoteQaVo> lines, InquestContext ctx) {
        AcSnapshot snap = this.snapshot;
        List<StrictHit> strictHits = new ArrayList<>();
        Map<String, ContextualRuleHit> contextualMap = new LinkedHashMap<>();

        if (lines == null || snap.ruleMap().isEmpty()) {
            return new ScanResult(strictHits, List.of());
        }

        for (NoteQaVo line : lines) {
            String text = line.getPlainText();
            if (text == null || text.isEmpty()) {
                continue;
            }
            Collection<Emit> emits = snap.trie().parseText(text);
            for (Emit emit : emits) {
                List<TypoDictEntity> rules = snap.ruleMap().get(emit.getKeyword());
                if (rules == null) {
                    continue;
                }
                for (TypoDictEntity rule : rules) {
                    if (!matchCondition(rule.getConditionExpr(), ctx)) {
                        continue;
                    }
                    if ("STRICT".equalsIgnoreCase(rule.getMatchMode())) {
                        strictHits.add(StrictHit.builder()
                                .qaId(line.getQaId())
                                .startOffset(emit.getStart())
                                .endOffset(emit.getEnd() + 1)
                                .wrongText(rule.getTriggerWord())
                                .suggestText(rule.getSuggestWord())
                                .reason(rule.getRuleDesc())
                                .build());
                    } else if ("CONTEXTUAL".equalsIgnoreCase(rule.getMatchMode())) {
                        contextualMap.putIfAbsent(rule.getTriggerWord(), ContextualRuleHit.builder()
                                .triggerWord(rule.getTriggerWord())
                                .suggestWord(rule.getSuggestWord())
                                .ruleDesc(rule.getRuleDesc())
                                .build());
                    }
                }
            }
        }
        return new ScanResult(strictHits, new ArrayList<>(contextualMap.values()));
    }

    private boolean matchCondition(String expr, InquestContext ctx) {
        if (expr == null || expr.isBlank() || ctx == null) {
            return true;
        }
        String trimmed = expr.trim();
        if (trimmed.startsWith("recordType=")) {
            return trimmed.substring("recordType=".length()).equals(ctx.getRecordType());
        }
        if (trimmed.startsWith("caseType=")) {
            return trimmed.substring("caseType=".length()).equals(ctx.getCaseType());
        }
        if ("isMinor=true".equalsIgnoreCase(trimmed)) {
            return ctx.isMinor();
        }
        return true;
    }
}
