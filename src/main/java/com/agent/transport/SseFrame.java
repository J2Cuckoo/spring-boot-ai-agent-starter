package com.agent.transport;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;

/**
 * 单个流式事件帧：SSE 携带 event 名（可能为 null），NDJSON 的 event 恒为 null。
 * 持有 data 的 ByteBuf 切片，消费方用完须 {@link #release()}。
 */
public record SseFrame(String event, ByteBuf data) {

    /** 内部保活帧标记（SSE 注释心跳如 {@code : keep-alive}），复用全局 EMPTY_BUFFER 零分配。 */
    private static final String HEARTBEAT_MARKER = "\u0000__sse_heartbeat__";
    private static final SseFrame HEARTBEAT = new SseFrame(HEARTBEAT_MARKER, Unpooled.EMPTY_BUFFER);

    public static SseFrame heartbeat() {
        return HEARTBEAT;
    }

    public boolean isHeartbeat() {
        return HEARTBEAT_MARKER.equals(event);
    }

    public String dataAsText() {
        return data.toString(java.nio.charset.StandardCharsets.UTF_8);
    }

    public void release() {
        if (data != null && data != Unpooled.EMPTY_BUFFER && data.refCnt() > 0) {
            data.release();
        }
    }
}
