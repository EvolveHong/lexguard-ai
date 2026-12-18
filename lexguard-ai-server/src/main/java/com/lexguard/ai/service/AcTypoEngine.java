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
 * L0 级 AC 自动机双轨规则引擎（单篇扫描 &lt;10ms、零 GPU 消耗、无锁热切换）。
 *
 * <p>核心架构设计：
 * <ol>
 *   <li><b>双轨词表设计（直出 + 粗筛保 Prefix Cache）</b>：
 *       <ul>
 *         <li>{@code STRICT}（红线硬错字轨）：100% 确定性错别字/禁写词，AC 命中且通过上下文条件表达式后直接输出 {@link StrictHit}
 *             毫秒级推送前端标红，完全不消耗大模型 Token；</li>
 *         <li>{@code CONTEXTUAL}（语境敏感规则轨）：一词多义需结合上下文判定的规则，先由 AC 自动机零成本粗筛，
 *             去重后<b>仅将本篇实际命中的少数几条</b>拼接到 L1-W1 的 {@code user} prompt 末尾交轻模型复核——
 *             绝不将全量词表塞入共享 {@code system} prompt，既控 Token 又 100% 保护 Prefix Cache 命中率。</li>
 *       </ul>
 *   </li>
 *   <li><b>{@code volatile} 不可变快照无锁并发读</b>：将 {@link Trie} 与规则映射表打包为不可变 {@link AcSnapshot}，
 *       重载时在后台新构完成后通过 {@code volatile} 原子替换引用；扫描路径全程零锁且永不出现 Trie 与 ruleMap 撕裂。</li>
 *   <li><b>推拉双保险集群热加载</b>：词表由 {@code biz-server} 独占管理；启动时订阅 Redisson {@code RTopic} 实现秒级广播热更新，
 *       同时配合 30s 定时轮询 Redis 版本号 {@code lg:dict:typo:version} 作为 Pub/Sub 断线丢消息的兜底保障。</li>
 * </ol>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AcTypoEngine {

    private final BizInternalClient bizClient;
    private final RedissonClient redissonClient;

    /** 当前生效的不可变 AC 自动机快照；通过 volatile 引用实现读写零锁安全切换 */
    private volatile AcSnapshot snapshot = AcSnapshot.empty();
    /** 本地已加载的集群词表版本号，用于与 Redis 广播/轮询版本号比对去重 */
    private volatile String loadedVersion = "";

    /**
     * STRICT 轨道命中结果（确定性红线错字，可直接推送前端高亮与打印前强阻断）。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class StrictHit {
        /** 命中的笔录问答行 ID */
        private String qaId;
        /** 原文起始字符下标（闭区间） */
        private int startOffset;
        /** 原文结束字符下标（开区间，与 Java substring 约定一致） */
        private int endOffset;
        /** 命中的错误文本 */
        private String wrongText;
        /** 建议规范替换文本 */
        private String suggestText;
        /** 规则说明/纠错理由 */
        private String reason;
    }

    /**
     * CONTEXTUAL 轨道粗筛命中的语境规则（去重后仅拼接至 L1-W1 user prompt 末尾供轻模型二次判定）。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ContextualRuleHit {
        private String triggerWord;
        private String suggestWord;
        private String ruleDesc;
    }

    /**
     * L0 AC 自动机单篇扫描汇总结果：分离确定性直出项与待 W1 复核的语境规则。
     */
    public record ScanResult(List<StrictHit> strictHits, List<ContextualRuleHit> contextualRules) {
    }

    /**
     * 不可变引擎快照：将 Aho-Corasick Trie 树与「触发词 -> 规则列表」绑定在一起，避免热重载时出现半更新状态。
     */
    private record AcSnapshot(Trie trie, Map<String, List<BizContractDtos.TypoDictDto>> ruleMap) {
        static AcSnapshot empty() {
            return new AcSnapshot(Trie.builder().build(), Map.of());
        }
    }

    /**
     * 服务启动初始化：先尝试首次全量拉取词表，再注册 Redisson Pub/Sub 监听实现集群秒级热重载。
     */
    @PostConstruct
    public void init() {
        try {
            reloadFromBiz();
        } catch (Exception e) {
            // 容忍 biz-server 尚未就绪的冷启动时序，后续由 30s 轮询或首次 scan 懒加载兜底补齐
            log.warn("Initial AC dict fetch from biz-server deferred (biz-server may still be starting): {}", e.getMessage());
        }
        try {
            // 订阅 biz-server 发布词表时推送的版本号主题，实现多节点毫秒/秒级实时热切换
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

    /**
     * 30 秒周期兜底轮询 Redis 词表版本号：
     * 防止 Redis Pub/Sub 瞬断丢消息或冷启动初始拉取失败导致本地词表长期陈旧/为空。
     */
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

    /**
     * 从 {@code biz-server} 拉取全部启用态词条，串行重建 Trie 树与规则表并原子替换 {@code volatile snapshot}。
     *
     * <p>写路径使用 {@code synchronized} 避免并发重复重建；读路径 {@link #scan} 完全不加锁，无任何停顿。
     */
    public synchronized void reloadFromBiz() {
        List<BizContractDtos.TypoDictDto> list = bizClient.listActiveTypos();
        Trie.TrieBuilder builder = Trie.builder();
        Map<String, List<BizContractDtos.TypoDictDto>> map = new HashMap<>();
        for (BizContractDtos.TypoDictDto entity : list) {
            if (entity.getTriggerWord() == null || entity.getTriggerWord().isBlank()) {
                continue;
            }
            builder.addKeyword(entity.getTriggerWord());
            // 同一触发词可能对应多条不同条件表达式的规则（例如区分行政/刑事笔录）
            map.computeIfAbsent(entity.getTriggerWord(), k -> new ArrayList<>()).add(entity);
        }
        // 整包构建完成后再一次性赋值给 volatile 引用，保证对外发布原子可见
        this.snapshot = new AcSnapshot(builder.build(), map);
        log.info("AcTypoEngine loaded {} enabled rules from biz-server.", list.size());
    }

    /**
     * 对整篇笔录问答行执行 L0 AC 自动机双轨扫描。
     *
     * @param lines 已解析纯文本的笔录问答行列表
     * @param ctx   审讯权威上下文（用于规则 {@code conditionExpr} 条件裁剪）
     * @return 分轨扫描结果：{@code strictHits}（确定性直出）与 {@code contextualRules}（待 W1 复核）
     */
    public ScanResult scan(List<NoteQaVo> lines, InquestContext ctx) {
        // 冷启动防御：若此时快照仍为空，主动尝试一次懒加载
        if (this.snapshot.ruleMap().isEmpty()) {
            try {
                reloadFromBiz();
            } catch (Exception ignored) {
            }
        }
        // 仅读取一次 volatile 引用到本地栈变量，保证本轮全篇扫描始终使用同一代 Trie 与 ruleMap
        AcSnapshot snap = this.snapshot;
        List<StrictHit> strictHits = new ArrayList<>();
        // LinkedHashMap 按触发词去重并保持首次出现顺序，避免同词反复出现导致 W1 prompt 冗余
        Map<String, ContextualRuleHit> contextualMap = new LinkedHashMap<>();

        if (lines == null || snap.ruleMap().isEmpty()) {
            return new ScanResult(strictHits, List.of());
        }

        for (NoteQaVo line : lines) {
            String text = line.getPlainText();
            if (text == null || text.isEmpty()) {
                continue;
            }
            // Aho-Corasick 线性 O(N) 一次扫出本行所有命中的关键词位置
            Collection<Emit> emits = snap.trie().parseText(text);
            for (Emit emit : emits) {
                List<BizContractDtos.TypoDictDto> rules = snap.ruleMap().get(emit.getKeyword());
                if (rules == null) {
                    continue;
                }
                for (BizContractDtos.TypoDictDto rule : rules) {
                    // 按笔录类型/案件性质/涉未成年人等业务条件过滤不适用规则
                    if (!matchCondition(rule.getConditionExpr(), ctx)) {
                        continue;
                    }
                    if ("STRICT".equalsIgnoreCase(rule.getMatchMode())) {
                        // Emit.getEnd() 为闭区间下标，+1 转为系统统一的左闭右开 [startOffset, endOffset)
                        strictHits.add(StrictHit.builder()
                                .qaId(line.getQaId())
                                .startOffset(emit.getStart())
                                .endOffset(emit.getEnd() + 1)
                                .wrongText(rule.getTriggerWord())
                                .suggestText(rule.getSuggestWord())
                                .reason(rule.getRuleDesc())
                                .build());
                    } else if ("CONTEXTUAL".equalsIgnoreCase(rule.getMatchMode())) {
                        // 仅收集去重后的语境规则条目，交由 W1 拼到 user prompt 末尾复核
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

    /**
     * 校验词表规则的轻量条件表达式是否匹配当前审讯上下文。
     * 支持：{@code recordType=...}（笔录类型）、{@code caseType=...}（案件性质）、{@code isMinor=true}（涉未成年人）；
     * 空表达式或未知条件默认放行。
     */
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
