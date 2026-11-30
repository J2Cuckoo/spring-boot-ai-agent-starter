package com.agent.memory;

import java.time.Duration;
import java.util.Set;

/**
 * Redis 最小操作门面（内部接口）：隔离 spring-data-redis 依赖，便于测试替换。
 */
interface RedisFacade {

    void setex(String key, String value, Duration ttl);

    void set(String key, String value);

    String get(String key);

    boolean del(String key);

    long incr(String key);

    /** 游标遍历匹配 key（SCAN，不阻塞 Redis 主线程）。 */
    Set<String> scan(String pattern);

    /**
     * 原子条件写入：仅当当前值与 expectedExisting 一致（null 表示 key 不存在）、
     * 或 overwriteOnMismatch 为 true 时写入；返回是否写入。
     */
    boolean setexIfMatch(String key, String expectedExisting, String value,
                         Duration ttl, boolean overwriteOnMismatch);
}
