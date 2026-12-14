package com.lexguard.ai.service;

import com.lexguard.ai.client.BizInternalClient;
import com.lexguard.common.dto.BizContractDtos;
import com.lexguard.common.model.InquestContext;
import com.lexguard.common.model.LexGuardConstants;
import com.lexguard.common.model.NoteQaVo;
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
import org.redisson.client.codec.StringCodec;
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
 * 词表由 biz-server (8083) 独占管理，通过内部 HTTP 拉取 + Redis 版本号 lg:dict:typo:version 实现 30s 集群热加载。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AcTypoEngine {

    private final BizInternalClient bizClient;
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

    private record AcSnapshot(Trie trie, Map<String, List<BizContractDtos.TypoDictDto>> ruleMap) {
        static AcSnapshot empty() {
            return new AcSnapshot(Trie.builder().build(), Map.of());
        }
    }

    @PostConstruct
    public void init() {
        try {
            reloadFromBiz();
        } catch (Exception e) {
            log.warn("Initial AC dict fetch from biz-server deferred (biz-server may still be starting): {}", e.getMessage());
        }
        try {
            redissonClient.getTopic(LexGuardConstants.REDIS_DICT_TYPO_VERSION, StringCodec.INSTANCE)
                    .addListener(String.class, (channel, newVer) -> {
                        if (newVer != null && !newVer.equals(loadedVersion)) {
                            try {
                                reloadFromBiz();
                                loadedVersion = newVer;
                            } catch (Exception ex) {
                                log.warn("Real-time AC dict reload failed: {}", ex.getMessage());
                            }
                        }
                    });
        } catch (Exception e) {
            log.warn("Failed to subscribe AC dict reload topic (30s polling fallback remains active): {}", e.getMessage());
        }
    }

    @Scheduled(fixedDelay = 30_000L)
    public void pollClusterVersion() {
        try {
            RBucket<String> bucket = redissonClient.getBucket(LexGuardConstants.REDIS_DICT_TYPO_VERSION, StringCodec.INSTANCE);
            String remoteVer = bucket.get();
            if (snapshot.ruleMap().isEmpty() || (remoteVer != null && !remoteVer.equals(loadedVersion))) {
                reloadFromBiz();
                if (remoteVer != null) {
                    loadedVersion = remoteVer;
                }
            }
        } catch (Exception e) {
            log.debug("AC version poll skipped: {}", e.getMessage());
        }
    }

    public synchronized void reloadFromBiz() {
        List<BizContractDtos.TypoDictDto> list = bizClient.listActiveTypos();
        Trie.TrieBuilder builder = Trie.builder();
        Map<String, List<BizContractDtos.TypoDictDto>> map = new HashMap<>();
        for (BizContractDtos.TypoDictDto entity : list) {
            if (entity.getTriggerWord() == null || entity.getTriggerWord().isBlank()) {
                continue;
            }
            builder.addKeyword(entity.getTriggerWord());
            map.computeIfAbsent(entity.getTriggerWord(), k -> new ArrayList<>()).add(entity);
        }
        this.snapshot = new AcSnapshot(builder.build(), map);
        log.info("AcTypoEngine loaded {} enabled rules from biz-server.", list.size());
    }

    public ScanResult scan(List<NoteQaVo> lines, InquestContext ctx) {
        if (this.snapshot.ruleMap().isEmpty()) {
            try {
                reloadFromBiz();
            } catch (Exception ignored) {
            }
        }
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
                List<BizContractDtos.TypoDictDto> rules = snap.ruleMap().get(emit.getKeyword());
                if (rules == null) {
                    continue;
                }
                for (BizContractDtos.TypoDictDto rule : rules) {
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
