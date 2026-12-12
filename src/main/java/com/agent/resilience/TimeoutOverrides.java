package com.agent.resilience;

import java.time.Duration;

/**
 * 单次调用的超时覆盖：字段为 {@code null} 时沿用全局 {@link ResilienceConfig}；
 * 为 {@link Duration#ZERO} 或负值时关闭本次该项超时。
 */
public record TimeoutOverrides(Duration requestTimeout,
                               Duration firstTokenTimeout,
                               Duration interEventIdle) {

    /** 在 {@link com.agent.pipeline.InterceptorContext} 中传递单次超时覆盖的键。 */
    public static final String CTX_KEY = "resilience.timeoutOverrides";

    public static final TimeoutOverrides NONE = new TimeoutOverrides(null, null, null);

    public boolean isEmpty() {
        return requestTimeout == null && firstTokenTimeout == null && interEventIdle == null;
    }

    public TimeoutOverrides withRequestTimeout(Duration requestTimeout) {
        return new TimeoutOverrides(requestTimeout, firstTokenTimeout, interEventIdle);
    }

    public TimeoutOverrides withFirstTokenTimeout(Duration firstTokenTimeout) {
        return new TimeoutOverrides(requestTimeout, firstTokenTimeout, interEventIdle);
    }

    public TimeoutOverrides withInterEventIdle(Duration interEventIdle) {
        return new TimeoutOverrides(requestTimeout, firstTokenTimeout, interEventIdle);
    }
}
