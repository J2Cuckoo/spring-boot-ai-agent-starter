package com.agent.resilience;

import com.agent.contract.AgentException;
import com.agent.contract.ErrorCodes;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 容错管理器：按模型维度组合熔断 + 重试 + 总超时 + 首字节/事件间保活。
 * 策略对象（RetryPolicy/UserTimeoutGuard/HeartbeatKeepAlive）在构造期构建一次，
 * guard() 调用零额外分配；pipeline 的 RateLimit/Retry/Timeout 拦截器即本内核在拦截链上的装配形态。
 */
public final class ResilienceManager {

    /** 熔断器与限流桶的最大 key 上限：防止动态无界模型名造成 Map 内存泄漏。 */
    private static final int MAX_TRACKED_KEYS = 4096;

    private final ResilienceConfig config;
    private final ConcurrentMap<String, CircuitBreaker> breakers = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, TokenBucket> buckets = new ConcurrentHashMap<>();
    private final RetryPolicy retryPolicy;
    private final UserTimeoutGuard timeoutGuard;
    private final HeartbeatKeepAlive heartbeat;

    public ResilienceManager() {
        this(ResilienceConfig.defaults());
    }

    public ResilienceManager(ResilienceConfig config) {
        this.config = config;
        this.retryPolicy = new RetryPolicy(config.retryMaxAttempts(), config.retryBackoff());
        this.timeoutGuard = new UserTimeoutGuard(config.requestTimeout());
        this.heartbeat = new HeartbeatKeepAlive(config.firstTokenTimeout(), config.interEventIdle());
    }

    public ResilienceConfig config() {
        return config;
    }

    public RetryPolicy retryPolicy() {
        return retryPolicy;
    }

    public UserTimeoutGuard timeoutGuard() {
        return timeoutGuard;
    }

    public HeartbeatKeepAlive heartbeat() {
        return heartbeat;
    }

    /** 限流令牌（供 RateLimitInterceptor 使用），未配置限流时恒放行。 */
    public boolean tryAcquirePermit(String key) {
        if (config.rateLimitPermitsPerSecond() <= 0) {
            return true;
        }
        TokenBucket bucket = buckets.get(key);
        if (bucket == null) {
            if (buckets.size() >= MAX_TRACKED_KEYS) {
                buckets.clear();
            }
            bucket = buckets.computeIfAbsent(key,
                    k -> new TokenBucket(config.rateLimitPermitsPerSecond(), config.rateLimitBurst()));
        }
        return bucket.tryAcquire();
    }

    /** 包裹冷流：外层为含全部重试在内的总超时，内层按尝试应用熔断 + 首字节/事件间保活，单次超时可触发重试。 */
    public <T> Flux<T> guard(String key, Flux<T> source) {
        return guard(key, source, null);
    }

    /**
     * 包裹冷流（支持单次超时覆盖）：{@code overrides} 中非空字段优先于全局 {@link ResilienceConfig}，
     * 为空则回落全局配置；{@link Duration#ZERO} 或负值表示本次关闭该项超时。
     */
    public <T> Flux<T> guard(String key, Flux<T> source, TimeoutOverrides overrides) {
        if (!config.enabled()) {
            if (overrides == null || overrides.isEmpty()) {
                return source;
            }
            Flux<T> guarded = source;
            if (overrides.firstTokenTimeout() != null || overrides.interEventIdle() != null) {
                guarded = new HeartbeatKeepAlive(overrides.firstTokenTimeout(), overrides.interEventIdle())
                        .apply(guarded);
            }
            if (overrides.requestTimeout() != null) {
                guarded = new UserTimeoutGuard(overrides.requestTimeout()).guard(guarded);
            }
            return guarded;
        }
        UserTimeoutGuard effectiveTimeout = resolveTimeoutGuard(overrides);
        HeartbeatKeepAlive effectiveHeartbeat = resolveHeartbeat(overrides);
        Flux<T> retried = Flux.defer(() -> {
            if (config.breakerEnabled()) {
                CircuitBreaker cb = breakers.get(key);
                if (cb == null) {
                    if (breakers.size() >= MAX_TRACKED_KEYS) {
                        breakers.clear();
                    }
                    cb = breakers.computeIfAbsent(key, k -> new CircuitBreaker(
                            config.breakerWindowSize(),
                            config.breakerFailureRateThreshold(),
                            config.breakerWaitDuration().toMillis()));
                }
                if (!cb.tryAcquire()) {
                    return Flux.error(new AgentException(ErrorCodes.CIRCUIT_OPEN,
                            "熔断开启: " + key, true));
                }
                CircuitBreaker activeBreaker = cb;
                return effectiveHeartbeat.apply(source)
                        .doOnComplete(activeBreaker::recordSuccess)
                        .doOnError(e -> activeBreaker.recordFailure());
            }
            return effectiveHeartbeat.apply(source);
        }).retryWhen(retryPolicy.toReactor());
        return effectiveTimeout.guard(retried);
    }

    private UserTimeoutGuard resolveTimeoutGuard(TimeoutOverrides overrides) {
        if (overrides == null || overrides.requestTimeout() == null) {
            return this.timeoutGuard;
        }
        return new UserTimeoutGuard(overrides.requestTimeout());
    }

    private HeartbeatKeepAlive resolveHeartbeat(TimeoutOverrides overrides) {
        if (overrides == null
                || (overrides.firstTokenTimeout() == null && overrides.interEventIdle() == null)) {
            return this.heartbeat;
        }
        Duration first = overrides.firstTokenTimeout() != null
                ? overrides.firstTokenTimeout() : config.firstTokenTimeout();
        Duration idle = overrides.interEventIdle() != null
                ? overrides.interEventIdle() : config.interEventIdle();
        return new HeartbeatKeepAlive(first, idle);
    }
}
