package com.agent.transport;

import java.util.concurrent.atomic.AtomicLong;

/**
 * 背压需求计数（package-private）：request(n) 累加，每发出一帧消耗一个。
 */
final class DemandCounter {

    private final AtomicLong demand = new AtomicLong();

    void add(long n) {
        if (n <= 0) {
            return;
        }
        // 饱和加法：防止 Long.MAX_VALUE 叠加溢出成负数导致流永久停读
        for (; ; ) {
            long cur = demand.get();
            if (cur == Long.MAX_VALUE) {
                return;
            }
            long next = cur + n;
            if (next < 0) {
                next = Long.MAX_VALUE;
            }
            if (demand.compareAndSet(cur, next)) {
                return;
            }
        }
    }

    boolean hasDemand() {
        return demand.get() > 0;
    }

    void consume() {
        for (; ; ) {
            long v = demand.get();
            if (v <= 0 || v == Long.MAX_VALUE) {
                return;
            }
            if (demand.compareAndSet(v, v - 1)) {
                return;
            }
        }
    }
}
