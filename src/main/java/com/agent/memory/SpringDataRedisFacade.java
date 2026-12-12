package com.agent.memory;

import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 基于 StringRedisTemplate 的门面实现：复用宿主 Redis 连接。
 */
final class SpringDataRedisFacade implements RedisFacade {

    /** 条件写入（Lua 原子）：期望值匹配或允许覆盖时才 SET EX。 */
    private static final RedisScript<Long> SET_IF_MATCH = RedisScript.of("""
            local cur = redis.call('GET', KEYS[1])
            local expected = ARGV[1]
            if expected == '' then expected = false end
            if (cur == expected) or (cur == false and expected == false) or ARGV[2] == '1' then
                redis.call('SET', KEYS[1], ARGV[3], 'EX', tonumber(ARGV[4]))
                return 1
            end
            return 0
            """, Long.class);

    private final StringRedisTemplate template;

    SpringDataRedisFacade(StringRedisTemplate template) {
        this.template = template;
    }

    @Override
    public void setex(String key, String value, Duration ttl) {
        template.opsForValue().set(key, value, ttl);
    }

    @Override
    public void set(String key, String value) {
        template.opsForValue().set(key, value);
    }

    @Override
    public String get(String key) {
        return template.opsForValue().get(key);
    }

    @Override
    public boolean del(String key) {
        return Boolean.TRUE.equals(template.delete(key));
    }

    @Override
    public long incr(String key) {
        Long v = template.opsForValue().increment(key);
        return v == null ? 0L : v.longValue();
    }

    @Override
    public Set<String> scan(String pattern) {
        Set<String> keys = new HashSet<>();
        try (Cursor<String> cursor = template.scan(ScanOptions.scanOptions()
                .match(pattern).count(500).build())) {
            cursor.forEachRemaining(keys::add);
        }
        return keys;
    }

    @Override
    public boolean setexIfMatch(String key, String expectedExisting, String value,
                                Duration ttl, boolean overwriteOnMismatch) {
        Long r = template.execute(SET_IF_MATCH, List.of(key),
                expectedExisting == null ? "" : expectedExisting,
                overwriteOnMismatch ? "1" : "0",
                value,
                String.valueOf(Math.max(1, ttl.toSeconds())));
        return r != null && r.longValue() == 1L;
    }
}
