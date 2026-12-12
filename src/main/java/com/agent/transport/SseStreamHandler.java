package com.agent.transport;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * SSE 事件解析：把一个事件帧原始 ByteBuf 解析为 {@link SseFrame}。
 * 解析 {@code event:}/{@code data:} 字段，多个 data 行按规范以换行合并；
 * 大帧直接 retainedSlice 零拷贝，大缓冲中的小帧拷贝为紧凑堆缓冲并立即归还池化直接内存，
 * 防止海量并发长连接下小帧钉死大块 DirectByteBuf 引发堆外 OOM。无 data 字段的帧返回 null（已释放）。
 */
public final class SseStreamHandler {

    /** 父缓冲超过该容量且单帧不超过 COMPACT_SLICE_MAX 时剥离拷贝，立即归还池化 DirectByteBuf。 */
    private static final int LARGE_BUFFER_THRESHOLD = 4096;
    private static final int COMPACT_SLICE_MAX = 1024;

    public static SseFrame extract(ByteBuf raw, FrameMode mode) {
        if (mode == FrameMode.NDJSON) {
            int len = raw.readableBytes();
            if (raw.capacity() > LARGE_BUFFER_THRESHOLD && len <= COMPACT_SLICE_MAX) {
                byte[] copy = new byte[len];
                raw.getBytes(raw.readerIndex(), copy);
                raw.release();
                return new SseFrame(null, Unpooled.wrappedBuffer(copy));
            }
            return new SseFrame(null, raw);
        }
        String event = null;
        List<int[]> dataRanges = new ArrayList<>(2);
        int reader = raw.readerIndex();
        int writer = raw.writerIndex();
        int lineStart = reader;
        for (int i = reader; i <= writer; i++) {
            if (i != writer && raw.getByte(i) != '\n') {
                continue;
            }
            int end = i;
            if (end > lineStart && raw.getByte(end - 1) == '\r') {
                end--;
            }
            if (end > lineStart) {
                byte b0 = raw.getByte(lineStart);
                if (b0 == ':') {
                    // 注释行，忽略
                } else if (matchPrefix(raw, lineStart, end, "data:")) {
                    int s = lineStart + 5;
                    if (s < end && raw.getByte(s) == ' ') {
                        s++;
                    }
                    dataRanges.add(new int[]{s, end});
                } else if (matchPrefix(raw, lineStart, end, "event:")) {
                    int s = lineStart + 6;
                    if (s < end && raw.getByte(s) == ' ') {
                        s++;
                    }
                    byte[] tmp = new byte[end - s];
                    raw.getBytes(s, tmp);
                    event = new String(tmp, StandardCharsets.UTF_8);
                }
            }
            lineStart = i + 1;
        }
        if (dataRanges.isEmpty()) {
            raw.release();
            return null;
        }
        if (dataRanges.size() == 1) {
            int[] r = dataRanges.get(0);
            int len = r[1] - r[0];
            if (raw.capacity() > LARGE_BUFFER_THRESHOLD && len <= COMPACT_SLICE_MAX) {
                byte[] copy = new byte[len];
                raw.getBytes(r[0], copy);
                raw.release();
                return new SseFrame(event, Unpooled.wrappedBuffer(copy));
            }
            ByteBuf slice = raw.retainedSlice(r[0], len);
            // retainedSlice 额外加一引用；raw 的原始引用须在此释放，否则每帧泄漏一个引用计数
            raw.release();
            return new SseFrame(event, slice);
        }
        int total = 0;
        for (int[] r : dataRanges) {
            total += r[1] - r[0] + 1;
        }
        total--;
        ByteBuf out = raw.alloc().buffer(total);
        for (int i = 0; i < dataRanges.size(); i++) {
            int[] r = dataRanges.get(i);
            if (i > 0) {
                out.writeByte('\n');
            }
            out.writeBytes(raw, r[0], r[1] - r[0]);
        }
        raw.release();
        return new SseFrame(event, out);
    }

    private static boolean matchPrefix(ByteBuf buf, int start, int end, String prefix) {
        if (end - start < prefix.length()) {
            return false;
        }
        for (int i = 0; i < prefix.length(); i++) {
            if (buf.getByte(start + i) != prefix.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    private SseStreamHandler() {
    }
}
