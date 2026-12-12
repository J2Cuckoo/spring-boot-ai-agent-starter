package com.agent.transport;

import com.agent.contract.AgentException;
import com.agent.contract.ErrorCodes;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.CompositeByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.LastHttpContent;

/**
 * 帧解码器：消费 HttpContent，在累积缓冲上原地扫描帧边界，
 * 以 {@code readRetainedSlice} 零拷贝切帧下发。SSE 按 {@code \n\n} 事件帧切，
 * NDJSON 按单行切。收到 LastHttpContent 时先补发尾帧，再以 STREAM_END 事件通知下游。
 */
public final class SseFrameDecoder extends ChannelInboundHandlerAdapter {

    /** 默认单帧最大累积字节（16MB），防止无边界畸形流撑爆堆外内存。 */
    public static final int DEFAULT_MAX_FRAME_BYTES = 16 * 1024 * 1024;

    /** 流结束信号（用户事件）。 */
    public enum StreamEnd { INSTANCE }

    private final FrameMode mode;
    private final int maxFrameBytes;
    private ByteBuf cumulation;
    /** 自 readerIndex 起已扫描过且未命中边界的字节数：下轮只续扫尾部重叠区，避免大帧 O(n²) 重扫。 */
    private int scanned;

    public SseFrameDecoder(FrameMode mode) {
        this(mode, DEFAULT_MAX_FRAME_BYTES);
    }

    public SseFrameDecoder(FrameMode mode, int maxFrameBytes) {
        this.mode = mode;
        this.maxFrameBytes = maxFrameBytes;
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        if (!(msg instanceof HttpContent content)) {
            ctx.fireChannelRead(msg);
            return;
        }
        try {
            ByteBuf in = content.content();
            if (in.isReadable()) {
                cumulate(ctx, in);
                if (maxFrameBytes > 0 && cumulation != null && cumulation.readableBytes() > maxFrameBytes) {
                    int size = cumulation.readableBytes();
                    release();
                    throw new AgentException(ErrorCodes.MODEL_ERROR,
                            "流式单帧超过最大允许长度（" + size + " > " + maxFrameBytes + " bytes）", false);
                }
            }
            fireCompleteFrames(ctx);
            if (content instanceof LastHttpContent) {
                emitTrailing(ctx);
                ctx.fireUserEventTriggered(StreamEnd.INSTANCE);
                // 解码器生命周期 = 单次流式响应：自摘除，避免随 keep-alive 连接回池残留，
                // 吞掉复用请求的 HttpContent（非流式挂起 / 流式双解析）
                ctx.pipeline().remove(this);
            }
        } finally {
            content.release();
        }
    }

    private void cumulate(ChannelHandlerContext ctx, ByteBuf in) {
        if (cumulation == null) {
            cumulation = in.retain();
            return;
        }
        if (cumulation instanceof CompositeByteBuf cb && cb.numComponents() < 64) {
            cb.addComponent(true, in.retain());
        } else {
            CompositeByteBuf merged = ctx.alloc().compositeBuffer(8);
            merged.addComponent(true, cumulation);
            merged.addComponent(true, in.retain());
            cumulation = merged;
        }
    }

    private void fireCompleteFrames(ChannelHandlerContext ctx) {
        boolean emitted = false;
        while (cumulation != null && cumulation.isReadable()) {
            // 帧边界最长 4 字节（\r\n\r\n）：从上次扫描终点回退 4 字节续扫，其余部分不重扫
            int resume = emitted ? 0 : Math.max(0, scanned - 4);
            int[] end = mode == FrameMode.NDJSON
                    ? ByteBufUtils.findNewlineFrame(cumulation, resume)
                    : ByteBufUtils.findSseFrameEnd(cumulation, resume);
            if (end == null) {
                scanned = cumulation.writerIndex() - cumulation.readerIndex();
                break;
            }
            int len = end[0] - cumulation.readerIndex();
            if (len > 0) {
                ctx.fireChannelRead(cumulation.readRetainedSlice(len));
                emitted = true;
            }
            cumulation.skipBytes(end[1]);
            scanned = 0;
        }
        if (cumulation == null) {
            return;
        }
        if (!cumulation.isReadable()) {
            cumulation.release();
            cumulation = null;
            scanned = 0;
        } else if (emitted) {
            // 已发出的切片与累积缓冲共享内存，压缩会破坏切片内容：
            // 把残余复制到新缓冲后再释放旧缓冲
            ByteBuf tail = cumulation.copy();
            cumulation.release();
            cumulation = tail;
        } else {
            cumulation.discardSomeReadBytes();
        }
    }

    /** 发出不足一个完整帧的尾部内容（NDJSON 最后一行可能无换行）。 */
    private void emitTrailing(ChannelHandlerContext ctx) {
        if (cumulation == null) {
            return;
        }
        try {
            if (cumulation.isReadable()) {
                ctx.fireChannelRead(cumulation.readRetainedSlice(cumulation.readableBytes()));
            }
        } finally {
            cumulation.release();
            cumulation = null;
        }
    }

    /** 丢弃未完成帧（中止/失败路径），不下发。 */
    public void release() {
        ByteBufUtils.releaseQuietly(cumulation);
        cumulation = null;
        scanned = 0;
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        release();
        super.channelInactive(ctx);
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext ctx) throws Exception {
        release();
        super.handlerRemoved(ctx);
    }
}
