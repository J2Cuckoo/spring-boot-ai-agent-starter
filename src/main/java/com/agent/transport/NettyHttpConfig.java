package com.agent.transport;

/**
 * Netty 传输配置：线程数、连接池、超时与单连接内存护栏。
 * requestTimeoutMs（非流式首响应超时）与 idleTimeoutSec（流式读空闲检测）默认 0 = 关闭，
 * 长连接由 TCP KeepAlive 维持并检测真实死链，避免主动误杀长耗时大模型响应；
 * maxPendingAcquires / maxResponseBytes / maxFrameBytes 为有界护栏，防止高并发或超大响应 OOM。
 */
public final class NettyHttpConfig {

    private final int workerThreads;
    private final int maxConnectionsPerEndpoint;
    private final int maxPendingAcquires;
    private final int acquireTimeoutMs;
    private final int connectTimeoutMs;
    private final int requestTimeoutMs;
    private final int idleTimeoutSec;
    private final int maxResponseBytes;
    private final int maxFrameBytes;

    private NettyHttpConfig(Builder b) {
        this.workerThreads = b.workerThreads;
        this.maxConnectionsPerEndpoint = b.maxConnectionsPerEndpoint;
        this.maxPendingAcquires = b.maxPendingAcquires;
        this.acquireTimeoutMs = b.acquireTimeoutMs;
        this.connectTimeoutMs = b.connectTimeoutMs;
        this.requestTimeoutMs = b.requestTimeoutMs;
        this.idleTimeoutSec = b.idleTimeoutSec;
        this.maxResponseBytes = b.maxResponseBytes;
        this.maxFrameBytes = b.maxFrameBytes;
    }

    public static NettyHttpConfig defaults() {
        return builder().build();
    }

    public static Builder builder() {
        int cores = Runtime.getRuntime().availableProcessors();
        return new Builder()
                .workerThreads(Math.max(2, cores * 2))
                .maxConnectionsPerEndpoint(Math.max(128, cores * 32))
                .maxPendingAcquires(1024)
                .acquireTimeoutMs(30_000)
                .connectTimeoutMs(10_000)
                .requestTimeoutMs(0)
                .idleTimeoutSec(0)
                .maxResponseBytes(64 * 1024 * 1024)
                .maxFrameBytes(SseFrameDecoder.DEFAULT_MAX_FRAME_BYTES);
    }

    public int workerThreads() {
        return workerThreads;
    }

    public int maxConnectionsPerEndpoint() {
        return maxConnectionsPerEndpoint;
    }

    public int maxPendingAcquires() {
        return maxPendingAcquires;
    }

    public int acquireTimeoutMs() {
        return acquireTimeoutMs;
    }

    public int connectTimeoutMs() {
        return connectTimeoutMs;
    }

    public int requestTimeoutMs() {
        return requestTimeoutMs;
    }

    public int idleTimeoutSec() {
        return idleTimeoutSec;
    }

    public int maxResponseBytes() {
        return maxResponseBytes;
    }

    public int maxFrameBytes() {
        return maxFrameBytes;
    }

    public static final class Builder {

        private int workerThreads;
        private int maxConnectionsPerEndpoint;
        private int maxPendingAcquires;
        private int acquireTimeoutMs;
        private int connectTimeoutMs;
        private int requestTimeoutMs;
        private int idleTimeoutSec;
        private int maxResponseBytes;
        private int maxFrameBytes;

        public Builder workerThreads(int v) {
            this.workerThreads = v;
            return this;
        }

        public Builder maxConnectionsPerEndpoint(int v) {
            this.maxConnectionsPerEndpoint = v;
            return this;
        }

        public Builder maxPendingAcquires(int v) {
            this.maxPendingAcquires = v;
            return this;
        }

        public Builder acquireTimeoutMs(int v) {
            this.acquireTimeoutMs = v;
            return this;
        }

        public Builder connectTimeoutMs(int v) {
            this.connectTimeoutMs = v;
            return this;
        }

        public Builder requestTimeoutMs(int v) {
            this.requestTimeoutMs = v;
            return this;
        }

        public Builder idleTimeoutSec(int v) {
            this.idleTimeoutSec = v;
            return this;
        }

        /** 非流式单响应最大允许字节数，0 = 不限（默认 64MB，防大响应 OOM）。 */
        public Builder maxResponseBytes(int v) {
            this.maxResponseBytes = v;
            return this;
        }

        /** 流式单帧最大累积字节数，0 = 不限（默认 16MB，防无边界畸形流 OOM）。 */
        public Builder maxFrameBytes(int v) {
            this.maxFrameBytes = v;
            return this;
        }

        public NettyHttpConfig build() {
            return new NettyHttpConfig(this);
        }
    }
}
