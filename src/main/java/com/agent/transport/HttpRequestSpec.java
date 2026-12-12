package com.agent.transport;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 传输层请求：方法、完整 URI、头与请求体。
 */
public final class HttpRequestSpec {

    private final String method;
    private final String uri;
    private final Map<String, String> headers;
    private final byte[] body;
    /** 单次非流式首响应超时（毫秒）：null 沿用全局 transport.requestTimeoutMs，<= 0 关闭。 */
    private final Long firstResponseTimeoutMs;
    /** 单次流式读空闲超时（毫秒）：null 沿用全局 transport.idleTimeoutSec，<= 0 关闭。 */
    private final Long idleTimeoutMs;

    private HttpRequestSpec(Builder b) {
        this.method = b.method;
        this.uri = b.uri;
        this.headers = Map.copyOf(b.headers);
        this.body = b.body == null ? new byte[0] : b.body;
        this.firstResponseTimeoutMs = b.firstResponseTimeoutMs;
        this.idleTimeoutMs = b.idleTimeoutMs;
    }

    private HttpRequestSpec(HttpRequestSpec base, Long firstResponseTimeoutMs, Long idleTimeoutMs) {
        this.method = base.method;
        this.uri = base.uri;
        this.headers = base.headers;
        this.body = base.body;
        this.firstResponseTimeoutMs = firstResponseTimeoutMs;
        this.idleTimeoutMs = idleTimeoutMs;
    }

    public static Builder builder() {
        return new Builder();
    }

    public String method() {
        return method;
    }

    public String uri() {
        return uri;
    }

    public Map<String, String> headers() {
        return headers;
    }

    public byte[] body() {
        return body;
    }

    public Long firstResponseTimeoutMs() {
        return firstResponseTimeoutMs;
    }

    public Long idleTimeoutMs() {
        return idleTimeoutMs;
    }

    /** 派生携带单次传输超时覆盖的新请求说明（均为空且原无覆盖时直接返回自身）。 */
    public HttpRequestSpec withTimeouts(Long firstResponseTimeoutMs, Long idleTimeoutMs) {
        if (firstResponseTimeoutMs == null && idleTimeoutMs == null
                && this.firstResponseTimeoutMs == null && this.idleTimeoutMs == null) {
            return this;
        }
        return new HttpRequestSpec(this, firstResponseTimeoutMs, idleTimeoutMs);
    }

    public static final class Builder {

        private String method = "POST";
        private String uri;
        private final Map<String, String> headers = new LinkedHashMap<>();
        private byte[] body;
        private Long firstResponseTimeoutMs;
        private Long idleTimeoutMs;

        public Builder method(String method) {
            this.method = method;
            return this;
        }

        public Builder uri(String uri) {
            this.uri = uri;
            return this;
        }

        public Builder header(String name, String value) {
            headers.put(name, value);
            return this;
        }

        public Builder body(String json) {
            this.body = json == null ? null : json.getBytes(StandardCharsets.UTF_8);
            return this;
        }

        public Builder body(byte[] body) {
            this.body = body;
            return this;
        }

        public Builder firstResponseTimeoutMs(Long ms) {
            this.firstResponseTimeoutMs = ms;
            return this;
        }

        public Builder firstResponseTimeoutMs(long ms) {
            this.firstResponseTimeoutMs = Long.valueOf(ms);
            return this;
        }

        public Builder idleTimeoutMs(Long ms) {
            this.idleTimeoutMs = ms;
            return this;
        }

        public Builder idleTimeoutMs(long ms) {
            this.idleTimeoutMs = Long.valueOf(ms);
            return this;
        }

        public HttpRequestSpec build() {
            if (uri == null || uri.isBlank()) {
                throw new IllegalArgumentException("uri 不能为空");
            }
            return new HttpRequestSpec(this);
        }
    }
}
