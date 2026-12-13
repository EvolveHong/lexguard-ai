package com.lexguard.server.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lexguard.common.api.BizException;
import com.lexguard.common.model.LexGuardConstants;
import com.lexguard.server.config.LexGuardServerProperties;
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

/**
 * Redisson 分布式 GPU 配额隔离 + 30s 租约续期 + 单笔录 RLock + Lua CAS 防抖合并槽：
 * 1) 3 池隔离：lg:limit:gpu:global(15) / lg:limit:gpu:manual(5) / lg:limit:gpu:qa(5)；
 * 2) 集群幂等初始化/扩缩：加短锁 lg:lock:quota:resize 对比 Redis 持久化 cap，防多节点重复 addPermits；
 * 3) 防抖合并槽 lg:pending:{docId}：Lua 比较 newTs >= oldTs 防网络乱序倒覆写；finally 锁内弹+解锁+锁外 Double-Check 弹防 Lost Wakeup。
 */
@Slf4j
@Service
public class GpuQuotaDebounceService {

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

    private static final String LUA_POP_PENDING = """
            local payload = redis.call('HGET', KEYS[1], 'payload')
            if payload then
                redis.call('DEL', KEYS[1])
            end
            return payload
            """;

    private final RedissonClient redissonClient;
    private final LexGuardServerProperties props;
    private final ObjectMapper objectMapper;
    private final ExecutorService pipelineExecutor;

    public GpuQuotaDebounceService(RedissonClient redissonClient,
                                   LexGuardServerProperties props,
                                   ObjectMapper objectMapper,
                                   @Qualifier("pipelineExecutor") ExecutorService pipelineExecutor) {
        this.redissonClient = redissonClient;
        this.props = props;
        this.objectMapper = objectMapper;
        this.pipelineExecutor = pipelineExecutor;
    }

    private final ScheduledExecutorService leaseRenewer = Executors.newScheduledThreadPool(2, r -> {
        Thread t = new Thread(r, "lg-quota-renewer");
        t.setDaemon(true);
        return t;
    });

    public record QuotaLease(String globalPermitId, String manualPermitId, ScheduledFuture<?> renewTask) {
    }

    @PostConstruct
    public void initPools() {
        syncPoolCapacity("global", LexGuardConstants.REDIS_QUOTA_GLOBAL, props.getQuota().getGlobal());
        syncPoolCapacity("manual", LexGuardConstants.REDIS_QUOTA_MANUAL, props.getQuota().getManual());
        syncPoolCapacity("qa", LexGuardConstants.REDIS_QUOTA_QA, props.getQuota().getQa());
    }

    /**
     * 监听 Spring Cloud Alibaba Nacos 配置热刷新事件：
     * 运维在 Nacos 控制台修改 lexguard-server.yaml 中的 lexguard.quota.* 后，自动触发集群幂等热扩缩 Redisson 信号量。
     */
    @EventListener(EnvironmentChangeEvent.class)
    public void onNacosConfigRefreshed(EnvironmentChangeEvent event) {
        boolean quotaChanged = event.getKeys().stream().anyMatch(k -> k.startsWith("lexguard.quota."));
        if (quotaChanged) {
            log.info("Detected Nacos quota change {}, syncing Redisson semaphore pools...", event.getKeys());
            initPools();
        }
    }

    @PreDestroy
    public void shutdown() {
        leaseRenewer.shutdownNow();
    }

    /**
     * 集群幂等配额同步（启动初始化 & Nacos 热更新共用，保证仅单节点执行一次 delta 变更）。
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
                sem.trySetPermits(targetCap);
                capBucket.set(String.valueOf(targetCap));
                log.info("Initialized Redisson semaphore {} with {} permits.", semKey, targetCap);
            } else {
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
     * 单笔录单飞 + 合并槽防抖 + GPU 信号量调度入口。
     */
    public <T> void submitWithDebounce(String docId,
                                       boolean manualTrigger,
                                       long requestTs,
                                       T payload,
                                       Class<T> payloadType,
                                       Consumer<T> taskRunner,
                                       Consumer<String> onBusyMessage) {
        RLock docLock = redissonClient.getLock(LexGuardConstants.REDIS_RUNNING_PREFIX + docId);
        if (!docLock.tryLock()) {
            // 当前笔录正在分析：Lua CAS 按时间戳覆盖合并槽，仅保留最新一份稿件
            writePendingSlot(docId, requestTs, payload);
            if (onBusyMessage != null) {
                onBusyMessage.accept("当前笔录正在分析中，已将最新内容合入防抖槽，当前轮跑完后立即自动续跑");
            }
            return;
        }

        QuotaLease lease = null;
        T nextPending;
        try {
            lease = acquireAnalysisQuota(manualTrigger);
            if (lease == null) {
                throw new BizException(429, manualTrigger
                        ? "当前审讯分析手动并发已达上限，请稍后重试"
                        : "当前全区 GPU 审讯分析配额已满（15/15），系统已自动限流保护");
            }
            taskRunner.accept(payload);
        } finally {
            releaseAnalysisQuota(lease);
            // 锁内弹出合并槽 -> 释放锁 -> 锁外 Double-Check 弹出（彻底消除 Lost Wakeup）
            nextPending = popPendingSlot(docId, payloadType);
            if (docLock.isHeldByCurrentThread()) {
                docLock.unlock();
            }
            if (nextPending == null) {
                nextPending = popPendingSlot(docId, payloadType);
            }
            if (nextPending != null) {
                final T replayPayload = nextPending;
                log.info("Auto-replaying latest merged pending payload for docId={}", docId);
                try {
                    pipelineExecutor.execute(() -> submitWithDebounce(
                            docId, manualTrigger, System.currentTimeMillis(),
                            replayPayload, payloadType, taskRunner, null));
                } catch (Exception ex) {
                    log.warn("Failed to schedule pending replay for docId={}: {}", docId, ex.getMessage());
                }
            }
        }
    }

    public QuotaLease acquireAnalysisQuota(boolean manualTrigger) {
        int leaseSec = props.getQuota().getLeaseSeconds();
        RPermitExpirableSemaphore globalSem = redissonClient.getPermitExpirableSemaphore(LexGuardConstants.REDIS_QUOTA_GLOBAL);
        RPermitExpirableSemaphore manualSem = redissonClient.getPermitExpirableSemaphore(LexGuardConstants.REDIS_QUOTA_MANUAL);

        String manualPermit = null;
        try {
            if (manualTrigger) {
                manualPermit = manualSem.tryAcquire(0, leaseSec, TimeUnit.SECONDS);
                if (manualPermit == null) {
                    return null;
                }
            }
            String globalPermit = globalSem.tryAcquire(0, leaseSec, TimeUnit.SECONDS);
            if (globalPermit == null) {
                if (manualPermit != null) {
                    manualSem.tryRelease(manualPermit);
                }
                return null;
            }
            ScheduledFuture<?> renewTask = startRenewer(globalSem, globalPermit, manualSem, manualPermit);
            return new QuotaLease(globalPermit, manualPermit, renewTask);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (manualPermit != null) {
                manualSem.tryRelease(manualPermit);
            }
            return null;
        }
    }

    public void releaseAnalysisQuota(QuotaLease lease) {
        if (lease == null) {
            return;
        }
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

    public String tryAcquireQaPermit() {
        try {
            return redissonClient.getPermitExpirableSemaphore(LexGuardConstants.REDIS_QUOTA_QA)
                    .tryAcquire(2, props.getQuota().getLeaseSeconds(), TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    public void releaseQaPermit(String permitId) {
        if (permitId != null) {
            redissonClient.getPermitExpirableSemaphore(LexGuardConstants.REDIS_QUOTA_QA).tryRelease(permitId);
        }
    }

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

    private ScheduledFuture<?> startRenewer(RPermitExpirableSemaphore globalSem, String globalPermit,
                                            RPermitExpirableSemaphore manualSem, String manualPermit) {
        long startMs = System.currentTimeMillis();
        long maxMs = props.getQuota().getMaxLeaseSeconds() * 1000L;
        int leaseSec = props.getQuota().getLeaseSeconds();
        int intervalSec = props.getQuota().getRenewIntervalSeconds();

        return leaseRenewer.scheduleAtFixedRate(() -> {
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
