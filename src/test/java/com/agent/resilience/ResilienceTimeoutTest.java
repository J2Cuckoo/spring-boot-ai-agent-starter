package com.agent.resilience;

import com.agent.contract.AgentException;
import com.agent.contract.ErrorCodes;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 三段式超时：firstTokenTimeout / interEventIdle / requestTimeout 的虚拟时间验证。
 * 注意：流必须在 withVirtualTime 供应商内创建——Flux.interval 等操作符在装配期绑定调度器，
 * 供应商外创建会绑到真实调度器，虚拟时间推进时事件不流动。
 */
class ResilienceTimeoutTest {

    private static String code(Throwable e) {
        return e instanceof AgentException ae ? ae.code() : e.getClass().getSimpleName();
    }

    @Test
    void firstTokenTimeoutFiresOnPrefillSilence() {
        HeartbeatKeepAlive hb = new HeartbeatKeepAlive(Duration.ofMinutes(10), Duration.ofMinutes(2));
        StepVerifier.withVirtualTime(() -> hb.apply(Flux.<String>never()))
                .expectSubscription()
                .thenAwait(Duration.ofMinutes(11))
                .expectErrorMatches(e -> ErrorCodes.FIRST_TOKEN_TIMEOUT.equals(code(e)))
                .verify();
    }

    @Test
    void firstEventThenSilenceFiresIdleTimeout() {
        HeartbeatKeepAlive hb = new HeartbeatKeepAlive(Duration.ofMinutes(10), Duration.ofMinutes(2));
        StepVerifier.withVirtualTime(() -> hb.apply(Flux.just("a")
                        .delaySubscription(Duration.ofMinutes(1))
                        .concatWith(Flux.<String>never())))
                .expectSubscription()
                .thenAwait(Duration.ofMinutes(1))
                .expectNext("a")
                .thenAwait(Duration.ofMinutes(3))
                .expectErrorMatches(e -> ErrorCodes.IDLE_TIMEOUT.equals(code(e)))
                .verify();
    }

    @Test
    void steadyEventsCompleteWithoutIdleTimeout() {
        HeartbeatKeepAlive hb = new HeartbeatKeepAlive(Duration.ofMinutes(10), Duration.ofMinutes(2));
        StepVerifier.withVirtualTime(() -> hb.apply(
                        Flux.range(0, 5).delayElements(Duration.ofSeconds(30))))
                .expectSubscription()
                .thenAwait(Duration.ofMinutes(5))
                .expectNextCount(5)
                .verifyComplete();
    }

    @Test
    void disabledDurationsArePassthrough() {
        HeartbeatKeepAlive hb = new HeartbeatKeepAlive(Duration.ZERO, Duration.ZERO);
        Flux<Integer> source = Flux.just(Integer.valueOf(1), Integer.valueOf(2));
        assertThat(hb.apply(source)).isSameAs(source);

        UserTimeoutGuard guard = new UserTimeoutGuard(Duration.ZERO);
        assertThat(guard.guard(source)).isSameAs(source);
    }

    @Test
    void totalTimeoutFiresOnSilence() {
        UserTimeoutGuard guard = new UserTimeoutGuard(Duration.ofSeconds(30));
        StepVerifier.withVirtualTime(() -> guard.guard(Flux.<String>never()))
                .expectSubscription()
                .thenAwait(Duration.ofSeconds(31))
                .expectErrorMatches(e -> ErrorCodes.TIMEOUT.equals(code(e)))
                .verify();
    }

    @Test
    void totalTimeoutFiresWhileEventsKeepFlowing() {
        // 事件每秒一发永不停歇，总超时 9.5s 必须照样切断：这是总超时区别于事件间超时的关键语义
        UserTimeoutGuard guard = new UserTimeoutGuard(Duration.ofMillis(9500));
        StepVerifier.withVirtualTime(() -> guard.guard(Flux.interval(Duration.ofSeconds(1))))
                .expectSubscription()
                .thenAwait(Duration.ofSeconds(15))
                .expectNextCount(9)   // t=1s..9s 的 9 个事件，9.5s 处被切断
                .expectErrorMatches(e -> ErrorCodes.TIMEOUT.equals(code(e)))
                .verify();
    }

    @Test
    void managerDefaultsAllowMultiHourModelResponsesWithoutCuttingOff() {
        ResilienceManager manager = new ResilienceManager(ResilienceConfig.defaults());
        // 默认三段超时全关闭：无论大模型思考 2 小时还是中间停顿 1 小时，都不主动掐断，直到输出完毕
        StepVerifier.withVirtualTime(() -> manager.guard("k",
                        Flux.just("part1").delaySubscription(Duration.ofHours(2))
                                .concatWith(Flux.just("part2").delaySubscription(Duration.ofHours(1)))))
                .expectSubscription()
                .thenAwait(Duration.ofHours(3))
                .expectNext("part1", "part2")
                .verifyComplete();
    }

    @Test
    void totalTimeoutErrorIsNotRetryable() {
        UserTimeoutGuard guard = new UserTimeoutGuard(Duration.ofSeconds(5));
        StepVerifier.withVirtualTime(() -> guard.guard(Flux.<String>never()))
                .expectSubscription()
                .thenAwait(Duration.ofSeconds(6))
                .expectErrorSatisfies(e -> {
                    assertThat(e).isInstanceOf(AgentException.class);
                    AgentException ae = (AgentException) e;
                    assertThat(ae.code()).isEqualTo(ErrorCodes.TIMEOUT);
                    assertThat(ae.retryable()).isFalse();
                })
                .verify();
    }

    @Test
    void requestTimeoutCapsTotalDurationAcrossRetries() {
        ResilienceManager manager = new ResilienceManager(ResilienceConfig.builder()
                .enabled(true)
                .breakerEnabled(false)
                .retryMaxAttempts(5)
                .retryBackoff(Duration.ofSeconds(1))
                .firstTokenTimeout(Duration.ofSeconds(5))
                .interEventIdle(Duration.ofSeconds(10))
                .requestTimeout(Duration.ofSeconds(12))
                .build());
        AtomicInteger attempts = new AtomicInteger();

        // 单次 5s 首包超时触发重试，但外层 12s 总超时在全部 5 次重试完成前切断，且不再重试
        StepVerifier.withVirtualTime(() -> manager.guard("k",
                        Flux.defer(() -> {
                            attempts.incrementAndGet();
                            return Flux.<String>never();
                        })))
                .expectSubscription()
                .thenAwait(Duration.ofSeconds(13))
                .expectErrorSatisfies(e -> {
                    assertThat(e).isInstanceOf(AgentException.class);
                    AgentException ae = (AgentException) e;
                    assertThat(ae.code()).isEqualTo(ErrorCodes.TIMEOUT);
                    assertThat(ae.retryable()).isFalse();
                })
                .verify();

        // 5s(第1次) + ~1s退避 + 5s(第2次) + ~2s退避 -> 第12s截止，远小于 5 次全量重试
        assertThat(attempts.get()).isBetween(Integer.valueOf(2), Integer.valueOf(3));
    }

    @Test
    void firstTokenTimeoutStillRetriesWithinRequestTimeoutBudget() {
        ResilienceManager manager = new ResilienceManager(ResilienceConfig.builder()
                .enabled(true)
                .breakerEnabled(false)
                .retryMaxAttempts(3)
                .retryBackoff(Duration.ofSeconds(1))
                .firstTokenTimeout(Duration.ofSeconds(5))
                .interEventIdle(Duration.ofSeconds(10))
                .requestTimeout(Duration.ofSeconds(20))
                .build());
        AtomicInteger attempts = new AtomicInteger();

        StepVerifier.withVirtualTime(() -> manager.guard("k",
                        Flux.defer(() -> attempts.incrementAndGet() == 1
                                ? Flux.<String>never()
                                : Flux.just("ok").delaySubscription(Duration.ofSeconds(2)))))
                .expectSubscription()
                .thenAwait(Duration.ofSeconds(10))
                .expectNext("ok")
                .verifyComplete();

        assertThat(attempts.get()).isEqualTo(2);
    }

    @Test
    void perCallOverridesTakePrecedenceAndFallbackToGlobal() {
        ResilienceManager manager = new ResilienceManager(ResilienceConfig.builder()
                .enabled(true)
                .breakerEnabled(false)
                .retryMaxAttempts(1)
                .firstTokenTimeout(Duration.ofMinutes(10))
                .interEventIdle(Duration.ofMinutes(2))
                .requestTimeout(Duration.ofSeconds(10))
                .build());

        // 1) 单次缩短 firstTokenTimeout 优先生效
        StepVerifier.withVirtualTime(() -> manager.guard("k", Flux.<String>never(),
                        TimeoutOverrides.NONE.withFirstTokenTimeout(Duration.ofSeconds(3))))
                .expectSubscription()
                .thenAwait(Duration.ofSeconds(4))
                .expectErrorMatches(e -> ErrorCodes.FIRST_TOKEN_TIMEOUT.equals(code(e)))
                .verify();

        // 2) 单次将 requestTimeout 设为 ZERO 关闭总超时（覆盖全局 10s）
        StepVerifier.withVirtualTime(() -> manager.guard("k",
                        Flux.just("ok").delaySubscription(Duration.ofSeconds(15)),
                        TimeoutOverrides.NONE.withRequestTimeout(Duration.ZERO)))
                .expectSubscription()
                .thenAwait(Duration.ofSeconds(16))
                .expectNext("ok")
                .verifyComplete();

        // 3) 仅覆盖 interEventIdle 时，firstTokenTimeout 沿用全局 10m、requestTimeout 沿用全局（此处关闭以隔离验证）
        TimeoutOverrides idleOnly = new TimeoutOverrides(Duration.ZERO, null, Duration.ofSeconds(5));
        StepVerifier.withVirtualTime(() -> manager.guard("k",
                        Flux.just("a").delaySubscription(Duration.ofMinutes(1)).concatWith(Flux.<String>never()),
                        idleOnly))
                .expectSubscription()
                .thenAwait(Duration.ofMinutes(1))
                .expectNext("a")
                .thenAwait(Duration.ofSeconds(6))
                .expectErrorMatches(e -> ErrorCodes.IDLE_TIMEOUT.equals(code(e)))
                .verify();
    }

    @Test
    void perCallOverridesApplyEvenWhenGlobalResilienceDisabled() {
        ResilienceManager manager = new ResilienceManager(ResilienceConfig.builder()
                .enabled(false)
                .retryMaxAttempts(3)
                .requestTimeout(Duration.ofSeconds(30))
                .build());

        // 未传覆盖时直接透传
        Flux<String> raw = Flux.just("x");
        assertThat(manager.guard("k", raw)).isSameAs(raw);

        // 显式单次覆盖 requestTimeout 时生效且不触发全局重试
        StepVerifier.withVirtualTime(() -> manager.guard("k", Flux.<String>never(),
                        TimeoutOverrides.NONE.withRequestTimeout(Duration.ofSeconds(4))))
                .expectSubscription()
                .thenAwait(Duration.ofSeconds(5))
                .expectErrorMatches(e -> ErrorCodes.TIMEOUT.equals(code(e)))
                .verify();
    }
}
