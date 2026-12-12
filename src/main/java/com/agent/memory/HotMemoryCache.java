package com.agent.memory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;

/**
 * 热记忆内存缓存：TTL 30 分钟、LRU、容量按字符串估算字节数（×2 近似 UTF-16）。
 * 超限时先逐出再写入（写回回调在锁外执行，不阻塞其他读写）；
 * 访问计数达到阈值才晋升入缓存（计数有界，超限整体重置——计数只是晋升启发式）。
 */
public final class HotMemoryCache {

    /** 达到该访问次数的临时记忆晋升为热记忆。 */
    static final int PROMOTE_THRESHOLD = 5;

    /** 访问计数条目上限：超过即整体重置（防止一次性 key 缓慢无界堆积）。 */
    private static final int MAX_TRACKED_KEYS = 10_000;

    private static final class Entry {
        final String json;
        final long expireAt;

        Entry(String json, long ttlMs) {
            this.json = json;
            this.expireAt = System.currentTimeMillis() + ttlMs;
        }

        long bytes() {
            return json.length() * 2L;
        }
    }

    private final long ttlMs;
    private final long maxBytes;
    private final LinkedHashMap<String, Entry> lru = new LinkedHashMap<>(16, 0.75f, true);
    /** 访问计数走无锁 CHM：高频路径（每次 Redis 未命中）不抢 LRU 结构锁。 */
    private final ConcurrentHashMap<String, Integer> accessCounts = new ConcurrentHashMap<>();
    /** 已用字节（key + value），put/evict 增量维护，取代全表扫描。 */
    private long bytes;
    private BiConsumer<String, String> writeBack = (k, v) -> {
    };

    public HotMemoryCache(java.time.Duration ttl, long maxBytes) {
        this.ttlMs = ttl.toMillis();
        this.maxBytes = Math.max(16, maxBytes);
    }

    public void setWriteBack(BiConsumer<String, String> writeBack) {
        this.writeBack = writeBack;
    }

    /** 命中返回 JSON，过期则逐出并返回 null（写回在锁外执行）。 */
    public String get(String key) {
        Entry expired = null;
        String json;
        synchronized (this) {
            Entry e = lru.get(key);
            if (e == null) {
                return null;
            }
            if (System.currentTimeMillis() >= e.expireAt) {
                removeEntry(key, e);
                expired = e;
                json = null;
            } else {
                json = e.json;
            }
        }
        if (expired != null) {
            writeBack.accept(key, expired.json);   // Redis 写回在锁外
        }
        return json;
    }

    /** 记录一次访问；达到晋升阈值返回 true（调用方以数据源当前值执行 put），未达返回 false。 */
    public boolean recordAccess(String key) {
        if (accessCounts.size() >= MAX_TRACKED_KEYS) {
            accessCounts.clear();   // 有界：重置后重新计数，不影响已缓存条目
        }
        Integer n = accessCounts.merge(key, Integer.valueOf(1), Integer::sum);
        if (n.intValue() < PROMOTE_THRESHOLD) {
            return false;
        }
        accessCounts.remove(key);
        return !cached(key);
    }

    /** 放入缓存；超限先逐出最久未使用（写回在锁外执行）。 */
    public void put(String key, String json) {
        if (json == null) {
            return;
        }
        long size = key.length() * 2L + json.length() * 2L;
        if (size > maxBytes) {
            return;
        }
        List<Map.Entry<String, Entry>> victims = new java.util.ArrayList<>(2);
        synchronized (this) {
            Entry old = lru.remove(key);
            if (old != null) {
                bytes -= key.length() * 2L + old.bytes();
                victims.add(Map.entry(key, old));
            }
            while (bytes + size > maxBytes && !lru.isEmpty()) {
                Map.Entry<String, Entry> eldest = lru.entrySet().iterator().next();
                removeEntry(eldest.getKey(), eldest.getValue());
                victims.add(eldest);
            }
            lru.put(key, new Entry(json, ttlMs));
            bytes += size;
        }
        for (Map.Entry<String, Entry> v : victims) {
            writeBack.accept(v.getKey(), v.getValue().json);   // Redis 写回在锁外
        }
    }

    /** 逐出指定 key（写回在锁外执行）。 */
    public void evict(String key) {
        Entry e;
        synchronized (this) {
            e = lru.remove(key);
            if (e != null) {
                bytes -= key.length() * 2L + e.bytes();
            }
        }
        if (e != null) {
            writeBack.accept(key, e.json);
        }
    }

    private synchronized boolean cached(String key) {
        return lru.containsKey(key);
    }

    /** 锁内移除并扣减字节（不触发写回）。 */
    private void removeEntry(String key, Entry e) {
        lru.remove(key);
        bytes -= key.length() * 2L + e.bytes();
    }

    public synchronized int size() {
        return lru.size();
    }
}
