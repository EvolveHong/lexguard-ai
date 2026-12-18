package com.lexguard.ai.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lexguard.ai.infrastructure.config.AiServerProperties;
import com.lexguard.common.api.BizException;
import com.lexguard.common.model.LexGuardConstants;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RBucket;
import org.redisson.api.RLock;
import org.redisson.api.RPermitExpirableSemaphore;
import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.cloud.context.environment.EnvironmentChangeEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * GPU 并发配额治理与文档级合并槽防抖服务（基于 Redisson 分布式信号量 + Lua 原子脚本）。
 *
 * <p>核心解决四大生产级高并发难题：
 * <ol>
 *   <li><b>三池信号量物理隔离防饿死</b>：
 *       <ul>
 *         <li>{@code global}：全区审讯分析总配额池，兜底保护 GPU 推理服务不过载；</li>
 *         <li>{@code manual}：手动分析/结束审讯独立子池，限制重型分析突发并发（需同时占用 manual 与 global，任一失败立即回滚已得许可防泄露）；</li>
 *         <li>{@code qa}：前台智能问答专属独立池，与分析流水线完全解耦，彻底避免后台批量分析把前台交互饿死。</li>
 *       </ul>
 *   </li>
 *   <li><b>自研定时续租（30s 间隔 + 300s 硬封顶）</b>：Redisson 的 {@link RPermitExpirableSemaphore} <b>没有</b>内置 Watchdog，
 *       长耗时 L2/L3 推理若超初始租约会被 Redis 提前收回导致并发超发；因此由守护线程池定期调用 {@code updateLeaseTime} 续期，
 *       并以 {@code maxLeaseSeconds}（默认 300s）硬封顶，防止僵尸任务永久霸占 GPU 配额。</li>
 *   <li><b>Nacos 热扩缩容分布式防重</b>：监听 {@link EnvironmentChangeEvent} 实时调配许可数；通过池级短锁 + Redis {@code cap} 持久化基线计算差值 {@code delta}，
 *       确保集群多节点同时感知配置变更时仅扩缩一次，杜绝重复加减。</li>
 *   <li><b>合并槽防抖 + 五步收尾消除 Lost Wakeup</b>：同笔录正在分析时，新请求按时间戳 CAS 覆盖写入 Redis 合并槽（防乱序覆盖）；
 *       当前轮 {@code finally} 严格按「停续租 → 放许可 → 锁内弹 pending → 解锁 → 锁外 Double-Check 弹 pending」收尾，消除唤醒丢失竞态。</li>
 * </ol>
 */
@Slf4j
@Service
public class GpuQuotaDebounceService {

    /**
     * CAS 写入防抖合并槽的 Lua 脚本：
     * 仅当新请求时间戳 {@code ARGV[1] >= oldTs} 时才覆盖 {@code payload} 并刷新 TTL（600s），
     * 防止网络乱序到达的旧草稿覆盖已保存的新草稿。
     */
    private static final String LUA_CAS_UPSERT_PENDING = """
            local oldTs = tonumber(redis.call('HGET', KEYS[1], 'ts') or '0')
            local newTs = tonumber(ARGV[1])
            if newTs >= oldTs then
                redis.call('HSET', KEYS[1], 'ts', ARGV[1], 'payload', ARGV[2])
                redis.call('EXPIRE', KEYS[1], tonumber(ARGV[3]))
                return 1
            end
            return 0
            """;

    /**
     * 原子弹出并清空合并槽的 Lua 脚本（GET + DEL 合二为一），
     * 保证同一份积压的最新草稿在多线程/多节点 Double-Check 场景下最多只被消费续跑一次。
     */
    private static final String LUA_POP_PENDING = """
            local payload = redis.call('HGET', KEYS[1], 'payload')
            if payload then
                redis.call('DEL', KEYS[1])
            end
            return payload
            """;

    private final RedissonClient redissonClient;
    private final AiServerProperties props;
    private final ObjectMapper objectMapper;
    private final ExecutorService pipelineExecutor;

    public GpuQuotaDebounceService(RedissonClient redissonClient,
                                   AiServerProperties props,
                                   ObjectMapper objectMapper,
                                   @Qualifier("pipelineExecutor") ExecutorService pipelineExecutor) {
        this.redissonClient = redissonClient;
        this.props = props;
        this.objectMapper = objectMapper;
        this.pipelineExecutor = pipelineExecutor;
    }

    /** 专用于 Redisson 可过期信号量定时续租的守护线程池（JVM 退出时不阻塞） */
    private final ScheduledExecutorService leaseRenewer = Executors.newScheduledThreadPool(2, r -> {
        Thread t = new Thread(r, "lg-quota-renewer");
        t.setDaemon(true);
        return t;
    });

    /**
     * 一次分析任务持有的 GPU 配额租约句柄。
     *
     * @param globalPermitId 全局分析池许可 ID（必有）
     * @param manualPermitId 手动子池许可 ID（仅手动/完结触发时非空，自动保存为 {@code null}）
     * @param renewTask      对应的 30s 定时续租任务句柄，释放许可前必须先取消
     */
    public record QuotaLease(String globalPermitId, String manualPermitId, ScheduledFuture<?> renewTask) {
    }

    /**
     * 启动时初始化/对齐 global、manual、qa 三个分布式信号量池的容量。
     */
    @PostConstruct
    public void initPools() {
        syncPoolCapacity("global", LexGuardConstants.REDIS_QUOTA_GLOBAL, props.getQuota().getGlobal());
        syncPoolCapacity("manual", LexGuardConstants.REDIS_QUOTA_MANUAL, props.getQuota().getManual());
        syncPoolCapacity("qa", LexGuardConstants.REDIS_QUOTA_QA, props.getQuota().getQa());
    }

    /**
     * 监听 Spring Cloud / Nacos 动态配置刷新事件：
     * 只要 {@code lexguard.quota.*} 发生变更，立即触发三池热扩缩容，无需重启服务。
     */
    @EventListener(EnvironmentChangeEvent.class)
    public void onNacosConfigRefreshed(EnvironmentChangeEvent event) {
        boolean quotaChanged = event.getKeys().stream().anyMatch(k -> k.startsWith("lexguard.quota."));
        if (quotaChanged) {
            log.info("Detected Nacos quota change {}, syncing Redisson semaphore pools...", event.getKeys());
            initPools();
        }
    }

    /** 容器停机时立即中止续租线程，剩余许可由 Redis TTL 自动回收 */
    @PreDestroy
    public void shutdown() {
        leaseRenewer.shutdownNow();
    }

    /**
     * 幂等同步单个 Redisson 信号量池的容量（支持首次初始化与运行期 Nacos 热扩缩容）。
     *
     * <p>并发防重原理：在集群多副本同时收到 Nacos 刷新推送时，通过池级短锁（等待 5s，持有 10s）串行化，
     * 并借助 Redis 持久化的容量基线键 {@code lg:quota:cap:{poolName}} 计算 {@code delta = targetCap - oldCap}：
     * 首个抢到锁的节点执行 {@code addPermits(delta)} 并更新基线；其余节点后续进锁算得 {@code delta == 0} 直接跳过，彻底避免多节点重复扩缩。
     *
     * @param poolName  逻辑池名（global / manual / qa）
     * @param semKey    Redisson 信号量 Key
     * @param targetCap 目标总许可数
     */
    public void syncPoolCapacity(String poolName, String semKey, int targetCap) {
        RLock resizeLock = redissonClient.getLock(LexGuardConstants.REDIS_LOCK_QUOTA_RESIZE + ":" + poolName);
        boolean locked = false;
        try {
            locked = resizeLock.tryLock(5, 10, TimeUnit.SECONDS);
            if (!locked) {
                return;
            }
            RPermitExpirableSemaphore sem = redissonClient.getPermitExpirableSemaphore(semKey);
            RBucket<String> capBucket = redissonClient.getBucket(LexGuardConstants.REDIS_QUOTA_CAP_PREFIX + poolName, StringCodec.INSTANCE);
            String oldCapStr = capBucket.get();
            if (oldCapStr == null) {
                // 集群首次建池：设置初始许可数并持久化容量基线
                sem.trySetPermits(targetCap);
                capBucket.set(String.valueOf(targetCap));
                log.info("Initialized Redisson semaphore {} with {} permits.", semKey, targetCap);
            } else {
                // 运行期热扩缩容：仅按差值增减许可（addPermits 支持负数缩容）
                int oldCap = Integer.parseInt(oldCapStr);
                int delta = targetCap - oldCap;
                if (delta != 0) {
                    sem.addPermits(delta);
                    capBucket.set(String.valueOf(targetCap));
                    log.info("Resized Redisson semaphore {} from {} to {} (delta={}).", semKey, oldCap, targetCap, delta);
                }
            }
        } catch (Exception e) {
            log.warn("Failed to sync quota pool {}: {}", poolName, e.getMessage());
        } finally {
            if (locked && resizeLock.isHeldByCurrentThread()) {
                resizeLock.unlock();
            }
        }
    }

    /**
     * 在「文档级互斥锁 + 防抖合并槽 + GPU 信号量配额」三重保护下执行分析任务。
     *
     * <p>若同一份笔录已有任务在跑，则新请求不阻塞等待、不重复占 GPU，而是 CAS 覆盖进合并槽并立即返回；
     * 待在跑任务结束时自动将最新合并草稿重新投递续跑。
     *
     * @param docId          笔录文档 ID（文档级锁与合并槽的隔离键）
     * @param manualResolver 从当前或续跑载荷中动态判定是否属于手动/结束审讯触发（避免自动保存后续跑手动触发时沿用旧池）
     * @param requestTs      请求时间戳（供合并槽 Lua 脚本做防乱序 CAS）
     * @param payload        待分析请求载荷
     * @param payloadType    载荷反序列化类型
     * @param taskRunner     实际执行分析流水线的回调
     * @param onBusyMessage  抢锁失败落入合并槽时的前台提示回调（续跑时为 {@code null}）
     */
    public <T> void submitWithDebounce(String docId,
                                       Predicate<T> manualResolver,
                                       long requestTs,
                                       T payload,
                                       Class<T> payloadType,
                                       Consumer<T> taskRunner,
                                       Consumer<String> onBusyMessage) {
        boolean manualTrigger = manualResolver != null && manualResolver.test(payload);
        // 1. 抢占文档级分布式互斥锁（Redisson RLock 自带 Watchdog 续期，保证同一笔录绝不并发双跑）
        RLock docLock = redissonClient.getLock(LexGuardConstants.REDIS_RUNNING_PREFIX + docId);
        if (!docLock.tryLock()) {
            // 同笔录正在分析中：将最新内容原子合入防抖槽，立即告知前台并退出，零 GPU 浪费
            writePendingSlot(docId, requestTs, payload);
            if (onBusyMessage != null) {
                onBusyMessage.accept("当前笔录正在分析中，已将最新内容合入防抖槽，当前轮跑完后立即自动续跑");
            }
            return;
        }

        QuotaLease lease = null;
        T nextPending;
        try {
            // 2. 抢占 GPU 信号量配额并启动 30s 定时续租
            lease = acquireAnalysisQuota(manualTrigger);
            if (lease == null) {
                throw new BizException(429, manualTrigger
                        ? "当前审讯分析手动并发已达上限，请稍后重试"
                        : "当前全区 GPU 审讯分析配额已满，系统已自动限流保护");
            }
            // 3. 执行真正的 4 层 DAG 分析流水线
            taskRunner.accept(payload);
        } finally {
            // ========== 严格五步收尾顺序，彻底消除并发 Lost Wakeup（唤醒丢失） ==========
            // 第 1~2 步：先停续租定时任务，再归还 GPU 信号量许可（顺序不可逆，防释放后又被续租）
            releaseAnalysisQuota(lease);
            // 第 3 步：【锁内】尝试原子弹出运行期间合入的最新草稿
            nextPending = popPendingSlot(docId, payloadType);
            // 第 4 步：释放文档级分布式锁
            if (docLock.isHeldByCurrentThread()) {
                docLock.unlock();
            }
            // 第 5 步：【锁外 Double-Check】若锁内未弹出，解锁后再原子弹一次！
            // 消除「本线程刚执行完锁内 pop(空) -> 还没 unlock -> 并发线程 tryLock 失败并写入 pending -> 本线程 unlock 退出」
            // 导致新写入草稿永远无人唤醒续跑的经典 Lost Wakeup 竞态窗口
            if (nextPending == null) {
                nextPending = popPendingSlot(docId, payloadType);
            }
            // 若任一次弹出非空，异步投递续跑最新合并载荷（因 LUA_POP_PENDING 原子 GET+DEL，不会重复消费）
            if (nextPending != null) {
                final T replayPayload = nextPending;
                log.info("Auto-replaying latest merged pending payload for docId={}", docId);
                try {
                    pipelineExecutor.execute(() -> {
                        try {
                            submitWithDebounce(
                                    docId, manualResolver, System.currentTimeMillis(),
                                    replayPayload, payloadType, taskRunner, null);
                        } catch (Exception replayEx) {
                            log.warn("Pending replay execution failed for docId={}: {}", docId, replayEx.getMessage());
                        }
                    });
                } catch (Exception ex) {
                    log.warn("Failed to schedule pending replay for docId={}: {}", docId, ex.getMessage());
                }
            }
        }
    }

    /**
     * 非阻塞抢占审讯分析 GPU 配额（{@code waitTime=0}，抢不到立刻快速失败限流），并启动定时续租。
     *
     * <p>双池原子性保障：手动触发需同时取得 {@code manual} 与 {@code global} 两枚许可；
     * 若先拿到 {@code manualPermit} 后抢占 {@code globalSem} 失败或线程被中断，必须立即 {@code tryRelease} 回滚 {@code manualPermit}，
     * 严禁半持有造成配额泄露。
     *
     * @param manualTrigger 是否手动/完结触发
     * @return 成功返回租约对象（含许可 ID 与续租任务句柄）；配额不足返回 {@code null}
     */
    public QuotaLease acquireAnalysisQuota(boolean manualTrigger) {
        int leaseSec = props.getQuota().getLeaseSeconds();
        RPermitExpirableSemaphore globalSem = redissonClient.getPermitExpirableSemaphore(LexGuardConstants.REDIS_QUOTA_GLOBAL);
        RPermitExpirableSemaphore manualSem = redissonClient.getPermitExpirableSemaphore(LexGuardConstants.REDIS_QUOTA_MANUAL);

        String manualPermit = null;
        try {
            if (manualTrigger) {
                // 手动/完结触发先过 manual 独立子池，限制重型分析并发上限
                manualPermit = manualSem.tryAcquire(0, leaseSec, TimeUnit.SECONDS);
                if (manualPermit == null) {
                    return null;
                }
            }
            // 所有审讯分析均需抢占全区 global 总配额池
            String globalPermit = globalSem.tryAcquire(0, leaseSec, TimeUnit.SECONDS);
            if (globalPermit == null) {
                // 全局池已满时立即回滚已占用的 manual 许可，确保两池抢占全成功或全回滚
                if (manualPermit != null) {
                    manualSem.tryRelease(manualPermit);
                }
                return null;
            }
            // 抢占成功后立即挂载定时续租任务，弥补 RPermitExpirableSemaphore 无 Watchdog 的缺陷
            ScheduledFuture<?> renewTask = startRenewer(globalSem, globalPermit, manualSem, manualPermit);
            return new QuotaLease(globalPermit, manualPermit, renewTask);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            // 线程被中断同样回滚已拿到的 manual 许可
            if (manualPermit != null) {
                manualSem.tryRelease(manualPermit);
            }
            return null;
        }
    }

    /**
     * 释放分析配额租约：严格先取消续租定时任务，再依次释放 manual 许可与 global 许可。
     */
    public void releaseAnalysisQuota(QuotaLease lease) {
        if (lease == null) {
            return;
        }
        // 先停续租线程，避免许可刚释放或待释放瞬间又被后台定时续期
        if (lease.renewTask() != null) {
            lease.renewTask().cancel(false);
        }
        if (lease.manualPermitId() != null) {
            redissonClient.getPermitExpirableSemaphore(LexGuardConstants.REDIS_QUOTA_MANUAL)
                    .tryRelease(lease.manualPermitId());
        }
        if (lease.globalPermitId() != null) {
            redissonClient.getPermitExpirableSemaphore(LexGuardConstants.REDIS_QUOTA_GLOBAL)
                    .tryRelease(lease.globalPermitId());
        }
    }

    /**
     * 为前台智能问答抢占独立 {@code qa} 信号量池许可（与 {@code global} 物理隔离防饿死，最多短暂等待 2s）。
     *
     * @return 成功返回许可 ID；超时或中断返回 {@code null}
     */
    public String tryAcquireQaPermit() {
        try {
            return redissonClient.getPermitExpirableSemaphore(LexGuardConstants.REDIS_QUOTA_QA)
                    .tryAcquire(2, props.getQuota().getLeaseSeconds(), TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /**
     * 归还前台智能问答独立 {@code qa} 池许可。
     */
    public void releaseQaPermit(String permitId) {
        if (permitId != null) {
            redissonClient.getPermitExpirableSemaphore(LexGuardConstants.REDIS_QUOTA_QA).tryRelease(permitId);
        }
    }

    /**
     * 查询三池当前可用许可数与最大上限快照（供运维监控面板与压测观测）。
     */
    public Map<String, Object> quotaSnapshot() {
        return Map.of(
                "globalAvailable", redissonClient.getPermitExpirableSemaphore(LexGuardConstants.REDIS_QUOTA_GLOBAL).availablePermits(),
                "globalMax", props.getQuota().getGlobal(),
                "manualAvailable", redissonClient.getPermitExpirableSemaphore(LexGuardConstants.REDIS_QUOTA_MANUAL).availablePermits(),
                "manualMax", props.getQuota().getManual(),
                "qaAvailable", redissonClient.getPermitExpirableSemaphore(LexGuardConstants.REDIS_QUOTA_QA).availablePermits(),
                "qaMax", props.getQuota().getQa()
        );
    }

    /**
     * 启动信号量许可后台定时续租任务（默认每 30s 续期一次，最长 300s 封顶防泄露）。
     *
     * <p>因为 Redisson {@code RPermitExpirableSemaphore} 没有 {@code RLock} 那样的 Watchdog 自动续期，
     * 这里手动定期调用 {@code updateLeaseTime} 延长租约；一旦持续运行超过 {@code maxLeaseSeconds}（300s）
     * 则主动停续并告警，交由 Redis TTL 强制回收，兜底防止死锁/僵尸任务造成永久性配额泄露。
     */
    private ScheduledFuture<?> startRenewer(RPermitExpirableSemaphore globalSem, String globalPermit,
                                            RPermitExpirableSemaphore manualSem, String manualPermit) {
        long startMs = System.currentTimeMillis();
        long maxMs = props.getQuota().getMaxLeaseSeconds() * 1000L;
        int leaseSec = props.getQuota().getLeaseSeconds();
        int intervalSec = props.getQuota().getRenewIntervalSeconds();

        return leaseRenewer.scheduleAtFixedRate(() -> {
            // 达到最大续租封顶（默认 300s）后停止续期，防止异常卡死线程无限期霸占 GPU 许可
            if (System.currentTimeMillis() - startMs >= maxMs) {
                log.warn("Quota lease hit max cap {}s, stopping renewal for {}", props.getQuota().getMaxLeaseSeconds(), globalPermit);
                return;
            }
            try {
                if (globalPermit != null) {
                    globalSem.updateLeaseTime(globalPermit, leaseSec, TimeUnit.SECONDS);
                }
                if (manualPermit != null) {
                    manualSem.updateLeaseTime(manualPermit, leaseSec, TimeUnit.SECONDS);
                }
            } catch (Exception e) {
                log.debug("Permit lease renewal skipped: {}", e.getMessage());
            }
        }, intervalSec, intervalSec, TimeUnit.SECONDS);
    }

    /**
     * 通过 Lua CAS 脚本将最新请求载荷写入文档防抖合并槽（仅 {@code ts >= oldTs} 时更新，TTL=600s）。
     */
    private <T> void writePendingSlot(String docId, long ts, T payload) {
        try {
            String json = objectMapper.writeValueAsString(payload);
            redissonClient.getScript(StringCodec.INSTANCE).eval(
                    RScript.Mode.READ_WRITE,
                    LUA_CAS_UPSERT_PENDING,
                    RScript.ReturnType.INTEGER,
                    List.of(LexGuardConstants.REDIS_PENDING_PREFIX + docId),
                    String.valueOf(ts), json, "600"
            );
        } catch (Exception e) {
            log.warn("Failed to write pending slot for docId={}: {}", docId, e.getMessage());
        }
    }

    /**
     * 通过 Lua 原子脚本（HGET + DEL）弹出并清空文档防抖合并槽中的最新载荷。
     */
    private <T> T popPendingSlot(String docId, Class<T> payloadType) {
        try {
            String json = redissonClient.getScript(StringCodec.INSTANCE).eval(
                    RScript.Mode.READ_WRITE,
                    LUA_POP_PENDING,
                    RScript.ReturnType.VALUE,
                    List.of(LexGuardConstants.REDIS_PENDING_PREFIX + docId)
            );
            if (json == null || json.isBlank()) {
                return null;
            }
            return objectMapper.readValue(json, payloadType);
        } catch (Exception e) {
            log.warn("Failed to pop pending slot for docId={}: {}", docId, e.getMessage());
            return null;
        }
    }
}
