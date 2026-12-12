package com.agent.transport;

import com.agent.contract.AgentException;
import com.agent.contract.ErrorCodes;
import com.agent.util.ExceptionUtils;
import com.agent.util.ThreadFactoryBuilder;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.CompositeByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.pool.ChannelHealthChecker;
import io.netty.channel.pool.ChannelPool;
import io.netty.channel.pool.FixedChannelPool;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.resolver.dns.DnsAddressResolverGroup;
import io.netty.resolver.dns.DnsServerAddressStreamProviders;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.util.ReferenceCountUtil;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;
import reactor.core.publisher.Mono;
import reactor.core.publisher.MonoSink;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 自研 Netty HTTP 客户端：按端点分组 FixedChannelPool，非流式聚合响应，
 * 流式按 SSE/NDJSON 帧下发并做背压（autoRead=false，request(n) 驱动 read()）。
 * 超时门控：非流式首响应超时（requestTimeoutMs，0=关闭）；
 * 流式首字节前不判空闲（prefill 静默交 resilience 层），首字节后读空闲超 idleTimeoutSec 断流。
 */
public final class NettyHttpClient implements AutoCloseable {

    /** 单条流错误体累积上限（字符），防止异常服务端拖垮内存。 */
    private static final int MAX_ERR_BODY_CHARS = 4096;

    /** OS 级 TCP KeepAlive 精细探活参数（内核支持时自动启用）：60s 空闲探活、15s 间隔、4 次无响应确认死链。 */
    private static final int TCP_KEEP_IDLE_SEC = 60;
    private static final int TCP_KEEP_INTERVAL_SEC = 15;
    private static final int TCP_KEEP_COUNT = 4;
    private static final ChannelOption<Integer> OPT_TCP_KEEPIDLE = probeSocketOption("TCP_KEEPIDLE");
    private static final ChannelOption<Integer> OPT_TCP_KEEPINTERVAL = probeSocketOption("TCP_KEEPINTERVAL");
    private static final ChannelOption<Integer> OPT_TCP_KEEPCOUNT = probeSocketOption("TCP_KEEPCOUNT");

    @SuppressWarnings("unchecked")
    private static ChannelOption<Integer> probeSocketOption(String name) {
        try {
            java.net.SocketOption<Integer> opt = (java.net.SocketOption<Integer>)
                    Class.forName("jdk.net.ExtendedSocketOptions").getField(name).get(null);
            try (java.nio.channels.SocketChannel probe = java.nio.channels.SocketChannel.open()) {
                if (probe.supportedOptions().contains(opt)) {
                    return io.netty.channel.socket.nio.NioChannelOption.of(opt);
                }
            }
        } catch (Throwable ignored) {
            // 不支持扩展 TCP KeepAlive 选项的平台自动降级为标准 SO_KEEPALIVE
        }
        return null;
    }

    private final NettyHttpConfig config;
    private final EventLoopGroup group;
    private final ConcurrentMap<String, FixedChannelPool> pools = new ConcurrentHashMap<>();
    private final SslContext sslContext;
    /** 非阻塞 DNS 解析（带解析缓存）：避免 JDK 阻塞式解析卡死 EventLoop。 */
    private final DnsAddressResolverGroup dnsResolver;

    public NettyHttpClient() {
        this(NettyHttpConfig.defaults());
    }

    public NettyHttpClient(NettyHttpConfig config) {
        this.config = config;
        this.group = new NioEventLoopGroup(config.workerThreads(), ThreadFactoryBuilder.build("agent-netty"));
        this.dnsResolver = new DnsAddressResolverGroup(
                NioDatagramChannel.class, DnsServerAddressStreamProviders.platformDefault());
        try {
            this.sslContext = SslContextBuilder.forClient().build();
        } catch (Exception e) {
            dnsResolver.close();
            group.shutdownGracefully();
            throw new IllegalStateException("初始化 SSL 上下文失败", e);
        }
    }

    public NettyHttpConfig config() {
        return config;
    }

    /** 非流式：聚合完整响应体。 */
    public Mono<HttpResponse> execute(HttpRequestSpec spec) {
        return Mono.create(sink -> {
            URI uri = URI.create(spec.uri());
            // 订阅取消时中止在飞请求：关连接归还池，不再等待响应白占连接与 token
            java.util.concurrent.atomic.AtomicReference<BlockingBridge> bridgeRef =
                    new java.util.concurrent.atomic.AtomicReference<>();
            java.util.concurrent.atomic.AtomicBoolean cancelled =
                    new java.util.concurrent.atomic.AtomicBoolean();
            sink.onCancel(() -> {
                cancelled.set(true);
                BlockingBridge bridge = bridgeRef.get();
                if (bridge != null) {
                    bridge.abort();
                }
            });
            group.next().execute(() -> {
                if (!cancelled.get()) {
                    acquireBlocking(spec, uri, sink, bridgeRef, cancelled);
                }
            });
        });
    }

    /** 流式：按帧下发，背压由下游 request(n) 驱动。 */
    public Flux<SseFrame> executeStreaming(HttpRequestSpec spec, FrameMode mode) {
        return Flux.<SseFrame>create(sink -> {
            URI uri = URI.create(spec.uri());
            java.util.concurrent.atomic.AtomicReference<StreamBridge> bridgeRef =
                    new java.util.concurrent.atomic.AtomicReference<>();
            java.util.concurrent.atomic.AtomicBoolean cancelled =
                    new java.util.concurrent.atomic.AtomicBoolean();
            // 在 acquire 完成前即注册取消钩子：排队中取消不发请求、立即释放连接，防高并发取消泄漏
            sink.onCancel(() -> {
                cancelled.set(true);
                StreamBridge bridge = bridgeRef.get();
                if (bridge != null) {
                    bridge.abort();
                }
            });
            group.next().execute(() -> {
                if (!cancelled.get()) {
                    acquireStreaming(spec, uri, mode, sink, bridgeRef, cancelled);
                }
            });
        }, FluxSink.OverflowStrategy.BUFFER)
                // 下游取消时，FluxCreate 缓冲与晚到的帧由 discard 钩子释放，防止帧泄漏
                .doOnDiscard(SseFrame.class, SseFrame::release);
    }

    // ------------------------------------------------------------------ 内部

    private void acquireBlocking(HttpRequestSpec spec, URI uri, MonoSink<HttpResponse> sink,
                                 java.util.concurrent.atomic.AtomicReference<BlockingBridge> bridgeRef,
                                 java.util.concurrent.atomic.AtomicBoolean cancelled) {
        FixedChannelPool pool;
        try {
            pool = poolFor(uri);
        } catch (Throwable t) {
            sink.error(mapTransport(t));
            return;
        }
        pool.acquire().addListener((io.netty.util.concurrent.Future<Channel> f) -> {
            if (!f.isSuccess()) {
                if (!cancelled.get()) {
                    sink.error(new AgentException(ErrorCodes.TRANSPORT_ERROR,
                            "获取连接失败: " + ExceptionUtils.describe(f.cause()), true, f.cause()));
                }
                return;
            }
            Channel ch = f.getNow();
            if (cancelled.get()) {   // 排队期间已被取消：连接尚未写数据，干净归还
                releaseClean(pool, ch);
                return;
            }
            BlockingBridge bridge = new BlockingBridge(sink, pool, spec.firstResponseTimeoutMs());
            try {
                ch.pipeline().addLast(bridge);
                bridgeRef.set(bridge);
                if (cancelled.get()) {   // 双重检查：覆盖 onCancel 与 bridgeRef.set 间窗口
                    bridge.abort();
                    return;
                }
                ch.writeAndFlush(buildRequest(spec, uri, false)).addListener(wf -> {
                    if (!wf.isSuccess()) {
                        bridge.fail(wf.cause());
                    }
                });
            } catch (Throwable t) {
                // 置终止标志防 channelInactive 再触发 fail 二次 closeAndRelease（双重归还连接池）
                bridge.abandon();
                closeAndRelease(pool, ch);
                sink.error(mapTransport(t));
            }
        });
    }

    private void acquireStreaming(HttpRequestSpec spec, URI uri, FrameMode mode, FluxSink<SseFrame> sink,
                                  java.util.concurrent.atomic.AtomicReference<StreamBridge> bridgeRef,
                                  java.util.concurrent.atomic.AtomicBoolean cancelled) {
        FixedChannelPool pool;
        try {
            pool = poolFor(uri);
        } catch (Throwable t) {
            sink.error(mapTransport(t));
            return;
        }
        pool.acquire().addListener((io.netty.util.concurrent.Future<Channel> f) -> {
            if (!f.isSuccess()) {
                if (!cancelled.get() && !sink.isCancelled()) {
                    sink.error(new AgentException(ErrorCodes.TRANSPORT_ERROR,
                            "获取连接失败: " + ExceptionUtils.describe(f.cause()), true, f.cause()));
                }
                return;
            }
            Channel ch = f.getNow();
            if (cancelled.get() || sink.isCancelled()) {   // 排队期间已被取消：连接干净直接归还
                releaseClean(pool, ch);
                return;
            }
            SseFrameDecoder decoder = new SseFrameDecoder(mode, config.maxFrameBytes());
            StreamBridge bridge = new StreamBridge(sink, pool, decoder, mode, spec.idleTimeoutMs());
            try {
                ch.pipeline().addLast(decoder);
                ch.pipeline().addLast(bridge);
                ch.config().setAutoRead(false);
                bridgeRef.set(bridge);
                if (cancelled.get() || sink.isCancelled()) {
                    bridge.abort();
                    return;
                }
                sink.onRequest(bridge::onRequest);
                ch.writeAndFlush(buildRequest(spec, uri, true)).addListener(wf -> {
                    if (!wf.isSuccess()) {
                        bridge.fail(wf.cause());
                    } else {
                        bridge.written();
                    }
                });
            } catch (Throwable t) {
                // 置终止标志防 channelInactive 再触发 fail 二次 closeAndRelease（双重归还连接池）
                bridge.abandon();
                closeAndRelease(pool, ch);
                sink.error(mapTransport(t));
            }
        });
    }

    private FixedChannelPool poolFor(URI uri) {
        boolean tls = "https".equalsIgnoreCase(uri.getScheme());
        int port = uri.getPort() > 0 ? uri.getPort() : (tls ? 443 : 80);
        String key = (tls ? "https" : "http") + "://" + uri.getHost() + ":" + port;
        return pools.computeIfAbsent(key, k -> {
            Bootstrap bootstrap = new Bootstrap()
                    .group(group)
                    .channel(NioSocketChannel.class)
                    .resolver(dnsResolver)
                    .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, config.connectTimeoutMs())
                    .option(ChannelOption.SO_KEEPALIVE, true)
                    .option(ChannelOption.TCP_NODELAY, true)
                    .remoteAddress(uri.getHost(), port);
            if (OPT_TCP_KEEPIDLE != null) {
                bootstrap.option(OPT_TCP_KEEPIDLE, TCP_KEEP_IDLE_SEC);
            }
            if (OPT_TCP_KEEPINTERVAL != null) {
                bootstrap.option(OPT_TCP_KEEPINTERVAL, TCP_KEEP_INTERVAL_SEC);
            }
            if (OPT_TCP_KEEPCOUNT != null) {
                bootstrap.option(OPT_TCP_KEEPCOUNT, TCP_KEEP_COUNT);
            }
            NettyChannelPoolHandler handler =
                    new NettyChannelPoolHandler(tls, uri.getHost(), port, config, sslContext);
            return new FixedChannelPool(bootstrap, handler, ChannelHealthChecker.ACTIVE,
                    FixedChannelPool.AcquireTimeoutAction.FAIL, config.acquireTimeoutMs(),
                    config.maxConnectionsPerEndpoint(), config.maxPendingAcquires(), true, true);
        });
    }

    /** 构建 Netty 请求；URI 由调用方解析一次传入，避免每请求重复解析。 */
    private FullHttpRequest buildRequest(HttpRequestSpec spec, URI uri, boolean streaming) {
        boolean tls = "https".equalsIgnoreCase(uri.getScheme());
        String host = uri.getHost();
        int port = uri.getPort();
        StringBuilder path = new StringBuilder(
                uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath());
        if (uri.getRawQuery() != null) {
            path.append('?').append(uri.getRawQuery());
        }
        FullHttpRequest req = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1,
                io.netty.handler.codec.http.HttpMethod.valueOf(spec.method()),
                path.toString(), Unpooled.wrappedBuffer(spec.body()));
        HttpHeaders h = req.headers();
        boolean defaultPort = port == -1 || (tls && port == 443) || (!tls && port == 80);
        h.set(HttpHeaderNames.HOST, defaultPort ? host : host + ":" + port);
        h.set(HttpHeaderNames.CONTENT_TYPE, "application/json");
        h.set(HttpHeaderNames.CONTENT_LENGTH, spec.body().length);
        h.set(HttpHeaderNames.ACCEPT, streaming ? "text/event-stream" : "application/json");
        h.set(HttpHeaderNames.USER_AGENT, "spring-boot-ai-agent-starter");
        spec.headers().forEach(h::set);
        HttpUtil.setKeepAlive(req, true);
        return req;
    }

    private void closeAndRelease(ChannelPool pool, Channel ch) {
        ch.close().addListener(f -> pool.release(ch));
    }

    /** 尚未写入任何字节的干净连接：仍活跃则直接回池，否则关闭并归还。 */
    private void releaseClean(ChannelPool pool, Channel ch) {
        if (ch.isActive()) {
            ch.eventLoop().execute(() -> pool.release(ch));
        } else {
            closeAndRelease(pool, ch);
        }
    }

    /** 网络异常归一化为 AgentException（可重试）。 */
    public static AgentException mapTransport(Throwable t) {
        if (t instanceof AgentException ae) {
            return ae;
        }
        Throwable root = ExceptionUtils.root(t);
        boolean timeout = root instanceof java.util.concurrent.TimeoutException
                || root instanceof io.netty.channel.ConnectTimeoutException
                || root instanceof java.net.SocketTimeoutException;
        if (timeout) {
            return new AgentException(ErrorCodes.TIMEOUT, "请求超时: " + ExceptionUtils.describe(t), true, t);
        }
        if (root instanceof ConnectException ce) {
            return new AgentException(ErrorCodes.TRANSPORT_ERROR, "连接失败: " + ce.getMessage(), true, t);
        }
        if (root instanceof IOException io) {
            return new AgentException(ErrorCodes.TRANSPORT_ERROR, "网络 IO 异常: " + io.getMessage(), true, t);
        }
        return new AgentException(ErrorCodes.TRANSPORT_ERROR, ExceptionUtils.describe(t), true, t);
    }

    // ------------------------------------------------------------------ 非流式桥

    private final class BlockingBridge extends ChannelInboundHandlerAdapter {

        private final MonoSink<HttpResponse> sink;
        private final ChannelPool pool;
        /** 本次生效的非流式首响应超时（毫秒）：优先单次覆盖，否则回落全局 requestTimeoutMs；<= 0 关闭。 */
        private final long firstResponseTimeoutMs;
        private io.netty.handler.codec.http.HttpResponse headers;
        private CompositeByteBuf body;
        private long bodyBytes;
        /** 取消（abort）来自 Reactor 线程、读写在 EventLoop，须保证可见性。 */
        private volatile boolean done;
        private volatile ChannelHandlerContext ctx;
        /** 首响应超时定时器：发出请求后首响应超时上限内未收到响应头即报 FIRST_TOKEN_TIMEOUT。 */
        private volatile io.netty.util.concurrent.ScheduledFuture<?> firstResponseTimer;

        BlockingBridge(MonoSink<HttpResponse> sink, ChannelPool pool, Long overrideFirstResponseTimeoutMs) {
            this.sink = sink;
            this.pool = pool;
            this.firstResponseTimeoutMs = overrideFirstResponseTimeoutMs != null
                    ? overrideFirstResponseTimeoutMs.longValue()
                    : config.requestTimeoutMs();
        }

        @Override
        public void handlerAdded(ChannelHandlerContext ctx) {
            this.ctx = ctx;
            long ms = firstResponseTimeoutMs;
            if (ms > 0) {
                firstResponseTimer = ctx.channel().eventLoop().schedule(
                        () -> fail(ctx, new AgentException(ErrorCodes.FIRST_TOKEN_TIMEOUT,
                                "非流式首响应超时（" + ms + "ms）", true)),
                        ms, java.util.concurrent.TimeUnit.MILLISECONDS);
            }
        }

        private void cancelFirstResponseTimer() {
            io.netty.util.concurrent.ScheduledFuture<?> timer = this.firstResponseTimer;
            if (timer != null) {
                timer.cancel(false);
                this.firstResponseTimer = null;
            }
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            try {
                if (done) {
                    return;
                }
                if (msg instanceof io.netty.handler.codec.http.HttpResponse r) {
                    cancelFirstResponseTimer();
                    headers = r;
                    body = ctx.alloc().compositeBuffer();
                    bodyBytes = 0;
                } else if (msg instanceof HttpContent c) {
                    if (body == null) {
                        body = ctx.alloc().compositeBuffer();
                    }
                    int readable = c.content().readableBytes();
                    if (readable > 0) {
                        bodyBytes += readable;
                        int limit = config.maxResponseBytes();
                        if (limit > 0 && bodyBytes > limit) {
                            fail(ctx, new AgentException(ErrorCodes.MODEL_ERROR,
                                    "非流式响应体超过最大允许长度（" + bodyBytes + " > " + limit + " bytes）", false));
                            return;
                        }
                        body.addComponent(true, c.content().retain());
                    }
                    if (c instanceof LastHttpContent) {
                        complete(ctx);
                    }
                } else {
                    ctx.fireChannelRead(msg);
                }
            } catch (Throwable t) {
                fail(ctx, t);
            } finally {
                ReferenceCountUtil.release(msg);
            }
        }

        private void complete(ChannelHandlerContext ctx) {
            if (done) {
                return;
            }
            done = true;
            cancelFirstResponseTimer();
            byte[] bytes = new byte[body.readableBytes()];
            body.readBytes(bytes);
            body.release();
            body = null;
            boolean keepAlive = headers != null && HttpUtil.isKeepAlive(headers);
            cleanup(ctx, keepAlive);
            sink.success(new HttpResponse(headers.status().code(), toMap(headers.headers()), bytes));
        }

        private void cleanup(ChannelHandlerContext ctx, boolean keepAlive) {
            Channel ch = ctx.channel();
            if (keepAlive && ch.isActive()) {
                ctx.pipeline().remove(this);
                ch.eventLoop().execute(() -> pool.release(ch));
            } else {
                // 关闭路径保留自身在 pipeline 尾部，静默吸收 HttpClientCodec 触发的 PrematureChannelClosureException
                closeAndRelease(pool, ch);
            }
        }

        void fail(ChannelHandlerContext ctx, Throwable cause) {
            if (done) {
                return;
            }
            done = true;
            cancelFirstResponseTimer();
            if (body != null && body.refCnt() > 0) {
                body.release();
                body = null;
            }
            cleanup(ctx, false);
            sink.error(mapTransport(cause));
        }

        /** 写请求失败等无上下文场景。 */
        void fail(Throwable cause) {
            if (done) {
                return;
            }
            cancelFirstResponseTimer();
            ChannelHandlerContext c = this.ctx;
            if (c != null) {
                fail(c, cause);
            } else {
                done = true;
                sink.error(mapTransport(cause));
            }
        }

        /** 外层装配失败时静默废弃：仅置终止标志，阻止后续 channelInactive 重复清理。 */
        void abandon() {
            done = true;
            cancelFirstResponseTimer();
        }

        /** 订阅取消：切到 EventLoop 串行释放缓冲并关连接，避免与 channelRead 并发释放及 PrematureChannelClosureException 告警。 */
        void abort() {
            ChannelHandlerContext c = this.ctx;
            if (c == null) {
                done = true;
                cancelFirstResponseTimer();
                return;
            }
            Channel ch = c.channel();
            if (ch.eventLoop().inEventLoop()) {
                abortOnEventLoop(c);
            } else {
                ch.eventLoop().execute(() -> abortOnEventLoop(c));
            }
        }

        private void abortOnEventLoop(ChannelHandlerContext c) {
            if (done) {
                return;
            }
            done = true;
            cancelFirstResponseTimer();
            if (body != null && body.refCnt() > 0) {
                body.release();
                body = null;
            }
            closeAndRelease(pool, c.channel());
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            fail(ctx, cause);
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            if (!done) {
                fail(ctx, new IOException("连接在响应完成前关闭"));
            }
        }
    }

    // ------------------------------------------------------------------ 流式桥

    private final class StreamBridge extends ChannelInboundHandlerAdapter {

        private final FluxSink<SseFrame> sink;
        private final ChannelPool pool;
        private final SseFrameDecoder decoder;
        private final FrameMode mode;
        /** 单次调用覆盖的流式读空闲超时（毫秒）：null 沿用全局 idleTimeoutSec，<= 0 关闭。 */
        private final Long overrideIdleTimeoutMs;
        private final DemandCounter demand = new DemandCounter();

        private io.netty.handler.codec.http.HttpResponse headers;
        private boolean errorMode;
        /** 取消（abort）来自 Reactor 线程、读写在 EventLoop，须保证可见性。 */
        private volatile boolean finished;
        private volatile boolean written;
        /** 是否已收到响应头：首字节前的 prefill 静默期不判空闲断流（交给 resilience 层首字节超时）。 */
        private boolean responseStarted;
        /** 最近一次收到响应头或数据帧的时间戳，供单次拉长 idleTimeoutMs 时校核。 */
        private long lastReadNanos;
        private final StringBuilder errBody = new StringBuilder();

        StreamBridge(FluxSink<SseFrame> sink, ChannelPool pool, SseFrameDecoder decoder,
                     FrameMode mode, Long overrideIdleTimeoutMs) {
            this.sink = sink;
            this.pool = pool;
            this.decoder = decoder;
            this.mode = mode;
            this.overrideIdleTimeoutMs = overrideIdleTimeoutMs;
        }

        void onRequest(long n) {
            demand.add(n);
            maybeRead();
        }

        void written() {
            written = true;
            maybeRead();
        }

        private void maybeRead() {
            Channel ch = currentChannel();
            if (written && !finished && ch != null && ch.isRegistered() && ch.isActive() && demand.hasDemand()) {
                ch.read();
            }
        }

        private Channel currentChannel() {
            ChannelHandlerContext c = this.ctx;
            return c != null ? c.channel() : null;
        }

        private volatile ChannelHandlerContext ctx;

        @Override
        public void handlerAdded(ChannelHandlerContext ctx) {
            this.ctx = ctx;
        }

        /** 订阅取消：切到 EventLoop 串行释放解码器并关连接，保留自身在 pipeline 吸收关闭期 PrematureChannelClosureException。 */
        void abort() {
            ChannelHandlerContext c = this.ctx;
            if (c == null) {
                finished = true;
                return;
            }
            Channel ch = c.channel();
            if (ch.eventLoop().inEventLoop()) {
                abortOnEventLoop(c);
            } else {
                ch.eventLoop().execute(() -> abortOnEventLoop(c));
            }
        }

        private void abortOnEventLoop(ChannelHandlerContext c) {
            if (finished) {
                return;
            }
            finished = true;
            decoder.release();
            closeAndRelease(pool, c.channel());
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            if (finished) {
                ReferenceCountUtil.release(msg);
                return;
            }
            if (msg instanceof io.netty.handler.codec.http.HttpResponse r) {
                headers = r;
                responseStarted = true;
                lastReadNanos = System.nanoTime();
                if (r.status().code() >= 400) {
                    errorMode = true;
                }
                ReferenceCountUtil.release(msg);
                return;
            }
            if (msg instanceof ByteBuf raw) {
                lastReadNanos = System.nanoTime();
                if (errorMode) {
                    // 错误响应体可能是任意格式，不做 SSE 字段解析；累积上限 4KB 防御超大错误体
                    if (errBody.length() < MAX_ERR_BODY_CHARS) {
                        errBody.append(raw.toString(StandardCharsets.UTF_8));
                    }
                    raw.release();
                    return;
                }
                // 解码器发出的原始帧 → 解析 event/data 字段；
                // 所有权已转移到 extract，异常路径必须兜底释放，否则 raw 泄漏
                SseFrame frame;
                try {
                    frame = SseStreamHandler.extract(raw, mode);
                } catch (Throwable t) {
                    ByteBufUtils.releaseQuietly(raw);
                    fail(ctx, t);
                    return;
                }
                if (frame == null) {
                    if (mode == FrameMode.SSE && !finished) {
                        // SSE 注释保活帧（如 : keep-alive）：以零分配心跳帧刷新活跃状态，不扣减数据 demand
                        sink.next(SseFrame.heartbeat());
                    }
                    return;
                }
                if (finished) {
                    frame.release();
                    return;
                }
                demand.consume();
                sink.next(frame);
                return;
            }
            ctx.fireChannelRead(msg);
        }

        @Override
        public void channelReadComplete(ChannelHandlerContext ctx) {
            // autoRead=false 时在每轮读取末尾统一按需续读：覆盖响应头与首帧分包、半帧累积、注释帧与错误体续读
            maybeRead();
            ctx.fireChannelReadComplete();
        }

        @Override
        public void userEventTriggered(ChannelHandlerContext ctx, Object evt) {
            if (evt == SseFrameDecoder.StreamEnd.INSTANCE) {
                if (errorMode) {
                    fail(ctx, httpError());
                } else {
                    finish(ctx);
                }
                return;
            }
            if (evt instanceof IdleStateEvent) {
                // 首字节前的静默是 prefill 的正常形态（超大上下文可达数分钟），
                // 不判空闲断流；收到响应后读空闲超过阈值才判断流
                if (!responseStarted) {
                    return;
                }
                if (overrideIdleTimeoutMs != null) {
                    long limitMs = overrideIdleTimeoutMs.longValue();
                    if (limitMs <= 0) {
                        return;
                    }
                    long idleMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(
                            System.nanoTime() - lastReadNanos);
                    if (idleMs < limitMs) {
                        return;
                    }
                    fail(ctx, new AgentException(ErrorCodes.IDLE_TIMEOUT,
                            "流式读取空闲超时（" + limitMs + "ms）", true));
                    return;
                }
                fail(ctx, new AgentException(ErrorCodes.IDLE_TIMEOUT,
                        "流式读取空闲超时（" + config.idleTimeoutSec() + "s）", true));
                return;
            }
            ctx.fireUserEventTriggered(evt);
        }

        private AgentException httpError() {
            return HttpErrors.of(headers == null ? 500 : headers.status().code(), errBody.toString());
        }

        private void finish(ChannelHandlerContext ctx) {
            if (finished) {
                return;
            }
            finished = true;
            boolean keepAlive = headers == null || HttpUtil.isKeepAlive(headers);
            Channel ch = ctx.channel();
            ch.config().setAutoRead(true);
            if (keepAlive && ch.isActive()) {
                ctx.pipeline().remove(this);
                ch.eventLoop().execute(() -> pool.release(ch));
            } else {
                closeAndRelease(pool, ch);
            }
            sink.complete();
        }

        void fail(ChannelHandlerContext ctx, Throwable cause) {
            if (finished) {
                return;
            }
            finished = true;
            decoder.release();
            // 不提前 remove(this)：保留在 pipeline 尾部吸收关闭期 PrematureChannelClosureException
            closeAndRelease(pool, ctx.channel());
            AgentException e = errorMode ? httpError() : mapTransport(cause);
            sink.error(e);
        }

        /** 写请求失败等无上下文场景。 */
        void fail(Throwable cause) {
            if (finished) {
                return;
            }
            ChannelHandlerContext c = this.ctx;
            if (c != null) {
                fail(c, cause);
            } else {
                finished = true;
                sink.error(mapTransport(cause));
            }
        }

        /** 外层装配失败时静默废弃：仅置终止标志，阻止后续 channelInactive 重复清理。 */
        void abandon() {
            finished = true;
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            fail(ctx, cause);
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            if (!finished) {
                fail(ctx, new IOException("连接在流完成前关闭"));
            }
        }
    }

    private static Map<String, String> toMap(HttpHeaders headers) {
        Map<String, String> out = new java.util.LinkedHashMap<>();
        for (Map.Entry<String, String> e : headers) {
            out.put(e.getKey(), e.getValue());
        }
        return out;
    }

    @Override
    public void close() {
        pools.values().forEach(ChannelPool::close);
        pools.clear();
        dnsResolver.close();
        group.shutdownGracefully(0, 2, java.util.concurrent.TimeUnit.SECONDS);
    }
}
