package com.agent;

import com.agent.config.AgentAutoConfiguration;
import com.agent.contract.AgentException;
import com.agent.contract.AgentJsonFormatFiled;
import com.agent.contract.ChatEvent;
import com.agent.contract.ErrorCodes;
import com.agent.model.Provider;
import com.agent.model.ProviderType;
import com.agent.resilience.ResilienceConfig;
import com.agent.serialize.JacksonConfig;
import com.agent.transport.NettyHttpConfig;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpRequestDecoder;
import io.netty.handler.codec.http.HttpResponseEncoder;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 端到端验证：按次超时覆盖（含传输层透传）、blockingJson 两轮共享截止时间、
 * 流式思考模型保活、Spring 装配 enabled=false 避免双层重试。
 */
@Timeout(30)
class AgentTimeoutOverrideTest {

    public static class Answer {
        @AgentJsonFormatFiled(desc = "结果内容")
        private String value;

        public String getValue() {
            return value;
        }

        public void setValue(String value) {
            this.value = value;
        }
    }

    @FunctionalInterface
    private interface AsyncHandler {
        void handle(ChannelHandlerContext ctx, FullHttpRequest req, int seq);
    }

    private static final class TimedServer implements AutoCloseable {

        private final NioEventLoopGroup group;
        private final int port;
        private final AtomicInteger count;

        private TimedServer(NioEventLoopGroup group, int port, AtomicInteger count) {
            this.group = group;
            this.port = port;
            this.count = count;
        }

        static TimedServer start(AsyncHandler handler) throws InterruptedException {
            NioEventLoopGroup group = new NioEventLoopGroup(1);
            AtomicInteger seq = new AtomicInteger();
            ServerBootstrap sb = new ServerBootstrap()
                    .group(group)
                    .channel(NioServerSocketChannel.class)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            ch.pipeline().addLast(new HttpRequestDecoder());
                            ch.pipeline().addLast(new HttpResponseEncoder());
                            ch.pipeline().addLast(new HttpObjectAggregator(1 << 20));
                            ch.pipeline().addLast(new SimpleChannelInboundHandler<FullHttpRequest>() {
                                @Override
                                protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest req) {
                                    handler.handle(ctx, req, seq.incrementAndGet());
                                }
                            });
                        }
                    });
            int port = ((java.net.InetSocketAddress) sb.bind("127.0.0.1", 0).sync().channel().localAddress()).getPort();
            return new TimedServer(group, port, seq);
        }

        int requestCount() {
            return count.get();
        }

        String baseUrl() {
            return "http://127.0.0.1:" + port + "/v1";
        }

        @Override
        public void close() {
            group.shutdownGracefully(0, 2, TimeUnit.SECONDS);
        }
    }

    private static String chatJson(String content) {
        ObjectNode root = JacksonConfig.mapper().createObjectNode();
        ObjectNode choice = root.putArray("choices").addObject();
        choice.put("index", 0);
        choice.putObject("message").put("role", "assistant").put("content", content);
        choice.put("finish_reason", "stop");
        return root.toString();
    }

    private static void sendJson(ChannelHandlerContext ctx, int status, String json) {
        if (!ctx.channel().isActive()) {
            return;
        }
        DefaultFullHttpResponse resp = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1, HttpResponseStatus.valueOf(status),
                Unpooled.wrappedBuffer(json.getBytes(StandardCharsets.UTF_8)));
        HttpUtil.setKeepAlive(resp, true);
        resp.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json");
        HttpUtil.setContentLength(resp, resp.content().readableBytes());
        ctx.writeAndFlush(resp);
    }

    @Test
    void perCallFirstTokenTimeoutLongerThanTransportDefaultIsNotCutShort() throws InterruptedException {
        // 服务端 450ms 后才返回非流式响应；全局 transport.requestTimeoutMs 仅 200ms
        try (TimedServer server = TimedServer.start((ctx, req, seq) ->
                ctx.executor().schedule(() -> sendJson(ctx, 200, chatJson("慢响应成功")), 450, TimeUnit.MILLISECONDS));
             Agent agent = Agent.builder()
                     .registerProvider(Provider.builder("local", ProviderType.OPENAI_CHAT_COMPLETIONS)
                             .baseUrl(server.baseUrl()).apiKey("k").build())
                     .defaultModel("local:m")
                     .transport(NettyHttpConfig.builder().requestTimeoutMs(200).build())
                     .resilience(ResilienceConfig.builder()
                             .enabled(true)
                             .breakerEnabled(false)
                             .retryMaxAttempts(1)
                             .firstTokenTimeout(Duration.ofSeconds(10))
                             .requestTimeout(Duration.ZERO)
                             .build())
                     .build()) {
            // 未覆盖时受全局 transport.requestTimeoutMs=200ms 限制而首响应超时
            assertThatThrownBy(() -> agent.chat("hi").write())
                    .isInstanceOf(AgentException.class)
                    .satisfies(e -> assertThat(((AgentException) e).code()).isEqualTo(ErrorCodes.FIRST_TOKEN_TIMEOUT));

            // 单次覆盖大于全局传输超时 → 透传至 BlockingBridge，正常等到响应
            assertThat(agent.chat("hi").firstTokenTimeout(Duration.ofSeconds(2)).write())
                    .isEqualTo("慢响应成功");

            // 单次显式关闭首响应超时（ZERO）→ 同样不被全局 200ms 掐断
            assertThat(agent.chat("hi").firstTokenTimeout(Duration.ZERO).write())
                    .isEqualTo("慢响应成功");
        }
    }

    @Test
    void perCallShortFirstTokenTimeoutTriggersRetryAndRecovers() throws InterruptedException {
        try (TimedServer server = TimedServer.start((ctx, req, seq) -> {
            if (seq == 1) {
                // 第一次挂住 2s，应被 200ms 单次首包超时取消并触发重试
                ctx.executor().schedule(() -> sendJson(ctx, 200, chatJson("太晚了")), 2, TimeUnit.SECONDS);
            } else {
                sendJson(ctx, 200, chatJson("重试成功"));
            }
        });
             Agent agent = Agent.builder()
                     .registerProvider(Provider.builder("local", ProviderType.OPENAI_CHAT_COMPLETIONS)
                             .baseUrl(server.baseUrl()).apiKey("k").build())
                     .defaultModel("local:m")
                     .resilience(ResilienceConfig.builder()
                             .enabled(true)
                             .breakerEnabled(false)
                             .retryMaxAttempts(2)
                             .retryBackoff(Duration.ofMillis(20))
                             .firstTokenTimeout(Duration.ofSeconds(10))
                             .requestTimeout(Duration.ZERO)
                             .build())
                     .build()) {
            String result = agent.chat("hi")
                    .firstTokenTimeout(Duration.ofMillis(200))
                    .requestTimeout(Duration.ofSeconds(3))
                    .write();
            assertThat(result).isEqualTo("重试成功");
            assertThat(server.requestCount()).isEqualTo(2);
        }
    }

    @Test
    void blockingJsonCorrectionSharesSingleRequestTimeoutBudget() throws InterruptedException {
        // 第 1 轮 350ms 后返回非法 JSON；第 2 轮（纠偏）也要 350ms 才返回合法 JSON
        try (TimedServer server = TimedServer.start((ctx, req, seq) -> {
            String reply = seq % 2 == 1 ? "not-valid-json" : "{\"value\":\"ok\"}";
            ctx.executor().schedule(() -> sendJson(ctx, 200, chatJson(reply)), 350, TimeUnit.MILLISECONDS);
        });
             Agent agent = Agent.builder()
                     .registerProvider(Provider.builder("local", ProviderType.OPENAI_CHAT_COMPLETIONS)
                             .baseUrl(server.baseUrl()).apiKey("k").build())
                     .defaultModel("local:m")
                     .resilience(ResilienceConfig.builder()
                             .enabled(true)
                             .breakerEnabled(false)
                             .retryMaxAttempts(1)
                             .firstTokenTimeout(Duration.ofSeconds(10))
                             .requestTimeout(Duration.ZERO)
                             .build())
                     .build()) {
            // 两轮合计需 ~700ms，总预算 500ms 必须在第二轮剩余预算耗尽处切断，不能各给 500ms
            long start = System.nanoTime();
            assertThatThrownBy(() -> agent.chat("给我结构化结果")
                    .requestTimeout(Duration.ofMillis(500))
                    .write(Answer.class))
                    .isInstanceOf(AgentException.class)
                    .satisfies(e -> {
                        AgentException ae = (AgentException) e;
                        assertThat(ae.code()).isEqualTo(ErrorCodes.TIMEOUT);
                        assertThat(ae.retryable()).isFalse();
                    });
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertThat(elapsedMs).isLessThan(680);

            // 总预算充足（2s）时两轮纠偏正常成功
            Answer ok = agent.chat("给我结构化结果")
                    .requestTimeout(Duration.ofSeconds(2))
                    .write(Answer.class);
            assertThat(ok.getValue()).isEqualTo("ok");
        }
    }

    @Test
    void streamingReasoningChunksKeepAlivePastFirstTokenTimeout() throws InterruptedException {
        // 思考模型：4 段 reasoning_content 每次间隔 150ms（合计 600ms > 300ms 首包超时），随后输出正文
        try (TimedServer server = TimedServer.start((ctx, req, seq) -> {
            DefaultHttpResponse resp = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
            HttpUtil.setKeepAlive(resp, true);
            HttpUtil.setTransferEncodingChunked(resp, true);
            resp.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/event-stream");
            ctx.writeAndFlush(resp);

            for (int i = 1; i <= 4; i++) {
                int step = i;
                ctx.executor().schedule(() -> {
                    if (!ctx.channel().isActive()) {
                        return;
                    }
                    String chunk = "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":null,"
                            + "\"reasoning_content\":\"思考" + step + "\"}}]}\n\n";
                    ctx.writeAndFlush(new DefaultHttpContent(
                            Unpooled.wrappedBuffer(chunk.getBytes(StandardCharsets.UTF_8))));
                }, 150L * i, TimeUnit.MILLISECONDS);
            }
            ctx.executor().schedule(() -> {
                if (!ctx.channel().isActive()) {
                    return;
                }
                String tail = "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"最终答案\"}}]}\n\n"
                        + "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                        + "data: [DONE]\n\n";
                ctx.write(new DefaultHttpContent(Unpooled.wrappedBuffer(tail.getBytes(StandardCharsets.UTF_8))));
                ctx.writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT);
            }, 720, TimeUnit.MILLISECONDS);
        });
             Agent agent = Agent.builder()
                     .registerProvider(Provider.builder("local", ProviderType.OPENAI_CHAT_COMPLETIONS)
                             .baseUrl(server.baseUrl()).apiKey("k").build())
                     .defaultModel("local:deepseek-r1")
                     .resilience(ResilienceConfig.builder()
                             .enabled(true)
                             .breakerEnabled(false)
                             .retryMaxAttempts(1)
                             .build())
                     .build()) {
            StringBuilder tokens = new StringBuilder();
            List<ChatEvent.HeartbeatEvent> heartbeats = new CopyOnWriteArrayList<>();

            agent.chat("推理一下")
                    .firstTokenTimeout(Duration.ofMillis(300))
                    .interEventIdle(Duration.ofMillis(300))
                    .stream()
                    .subscribe(e -> {
                        if (e instanceof ChatEvent.TokenEvent t) {
                            tokens.append(t.delta());
                        } else if (e instanceof ChatEvent.HeartbeatEvent h) {
                            heartbeats.add(h);
                        }
                    })
                    .write();

            assertThat(tokens.toString()).isEqualTo("最终答案");
            assertThat(heartbeats).hasSize(4);
        }
    }

    @Test
    void perCallInterEventIdleLongerThanTransportIdleTimeoutIsNotCutShort() throws InterruptedException {
        // 全局 transport.idleTimeoutSec = 1s，流式服务端两帧间隔 1.4s；单次设 interEventIdle=3s 不应被传输层提前断流
        try (TimedServer server = TimedServer.start((ctx, req, seq) -> {
            DefaultHttpResponse resp = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
            HttpUtil.setKeepAlive(resp, true);
            HttpUtil.setTransferEncodingChunked(resp, true);
            resp.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/event-stream");
            ctx.writeAndFlush(resp);

            String first = "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"前\"}}]}\n\n";
            ctx.writeAndFlush(new DefaultHttpContent(Unpooled.wrappedBuffer(first.getBytes(StandardCharsets.UTF_8))));

            ctx.executor().schedule(() -> {
                if (!ctx.channel().isActive()) {
                    return;
                }
                String second = "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"后\"}}]}\n\n"
                        + "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                        + "data: [DONE]\n\n";
                ctx.write(new DefaultHttpContent(Unpooled.wrappedBuffer(second.getBytes(StandardCharsets.UTF_8))));
                ctx.writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT);
            }, 1400, TimeUnit.MILLISECONDS);
        });
             Agent agent = Agent.builder()
                     .registerProvider(Provider.builder("local", ProviderType.OPENAI_CHAT_COMPLETIONS)
                             .baseUrl(server.baseUrl()).apiKey("k").build())
                     .defaultModel("local:m")
                     .transport(NettyHttpConfig.builder().idleTimeoutSec(1).build())
                     .resilience(ResilienceConfig.builder()
                             .enabled(true)
                             .breakerEnabled(false)
                             .retryMaxAttempts(1)
                             .interEventIdle(Duration.ofSeconds(10))
                             .build())
                     .build()) {
            StringBuilder out = new StringBuilder();
            agent.chat("慢流")
                    .interEventIdle(Duration.ofSeconds(3))
                    .stream()
                    .subscribe(e -> {
                        if (e instanceof ChatEvent.TokenEvent t) {
                            out.append(t.delta());
                        }
                    })
                    .write();
            assertThat(out.toString()).isEqualTo("前后");
        }
    }

    @Test
    void springAutoConfigResilienceDisabledDoesNotDoubleRetry() throws InterruptedException {
        try (TimedServer server = TimedServer.start((ctx, req, seq) ->
                sendJson(ctx, 500, "{\"error\":{\"message\":\"boom\"}}"))) {
            new ApplicationContextRunner()
                    .withConfiguration(AutoConfigurations.of(AgentAutoConfiguration.class))
                    .withPropertyValues(
                            "spring.agent.default-model=local:m",
                            "spring.agent.providers[0].local.base-url=" + server.baseUrl(),
                            "spring.agent.providers[0].local.api-key=k",
                            "spring.agent.resilience.enabled=false",
                            "spring.agent.resilience.retry-max-attempts=2",
                            "spring.agent.resilience.retry-backoff=10ms")
                    .run(ctx -> {
                        Agent agent = ctx.getBean(Agent.class);
                        assertThatThrownBy(() -> agent.chat("hi").write())
                                .isInstanceOf(AgentException.class);
                        // 过去因 Agent 未接入 ResilienceManager，会导致内核与 RetryInterceptor 双层重试（2x3=6 次）；
                        // 接入后严格只走单层重试（恰好 2 次尝试）
                        assertThat(server.requestCount()).isEqualTo(2);
                    });
        }
    }

    @Test
    void cancellingInFlightStreamOrInterruptingThreadLogsZeroPrematureClosureWarnings() throws InterruptedException {
        // 复现现场：流式响应进行中，调用线程被中断（如宿主虚拟线程被取消）或订阅取消 →
        // Netty 关闭连接时绝不能向 DefaultChannelPipeline 冒泡 PrematureChannelClosureException 告警
        try (TimedServer server = TimedServer.start((ctx, req, seq) -> {
            DefaultHttpResponse resp = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
            HttpUtil.setKeepAlive(resp, true);
            HttpUtil.setTransferEncodingChunked(resp, true);
            resp.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/event-stream");
            ctx.writeAndFlush(resp);
            String chunk = "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"第一段\"}}]}\n\n";
            ctx.writeAndFlush(new DefaultHttpContent(Unpooled.wrappedBuffer(chunk.getBytes(StandardCharsets.UTF_8))));
            // 故意挂住不发后续，等待客户端中断取消
        });
             LogCapture nettyPipelineLogs = new LogCapture(io.netty.channel.DefaultChannelPipeline.class);
             Agent agent = Agent.builder()
                     .registerProvider(Provider.builder("local", ProviderType.OPENAI_CHAT_COMPLETIONS)
                             .baseUrl(server.baseUrl()).apiKey("k").build())
                     .defaultModel("local:m")
                     .resilience(ResilienceConfig.builder().enabled(false).build())
                     .build()) {
            java.util.concurrent.CountDownLatch gotFirst = new java.util.concurrent.CountDownLatch(1);
            Thread worker = new Thread(() -> {
                try {
                    agent.chat("hi").stream()
                            .subscribe(e -> {
                                if (e instanceof ChatEvent.TokenEvent) {
                                    gotFirst.countDown();
                                }
                            })
                            .write();
                } catch (RuntimeException ignored) {
                    // 线程中断导致 blockLast 退出，触发 Reactor cancel -> StreamBridge.abort()
                }
            });
            worker.start();
            assertThat(gotFirst.await(5, TimeUnit.SECONDS)).isTrue();
            worker.interrupt();
            worker.join(5000);
            // 给 EventLoop 一点时间完成 close() 与 channelInactive 传播
            Thread.sleep(200);
            assertThat(nettyPipelineLogs.messages())
                    .as("中止在飞流式连接时不得在 DefaultChannelPipeline 冒泡 PrematureChannelClosureException")
                    .isEmpty();
        }
    }

    @Test
    void sseCommentKeepAliveRefreshesHeartbeatPastFirstTokenTimeout() throws InterruptedException {
        // 平台发 SSE 注释心跳（: keep-alive）持续 600ms，显式设 300ms 首包超时仍不误杀
        try (TimedServer server = TimedServer.start((ctx, req, seq) -> {
            DefaultHttpResponse resp = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
            HttpUtil.setKeepAlive(resp, true);
            HttpUtil.setTransferEncodingChunked(resp, true);
            resp.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/event-stream");
            ctx.writeAndFlush(resp);

            for (int i = 1; i <= 4; i++) {
                ctx.executor().schedule(() -> {
                    if (ctx.channel().isActive()) {
                        ctx.writeAndFlush(new DefaultHttpContent(
                                Unpooled.wrappedBuffer(": keep-alive\n\n".getBytes(StandardCharsets.UTF_8))));
                    }
                }, 150L * i, TimeUnit.MILLISECONDS);
            }
            ctx.executor().schedule(() -> {
                if (ctx.channel().isActive()) {
                    String tail = "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"心跳后正文\"}}]}\n\n"
                            + "data: [DONE]\n\n";
                    ctx.write(new DefaultHttpContent(Unpooled.wrappedBuffer(tail.getBytes(StandardCharsets.UTF_8))));
                    ctx.writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT);
                }
            }, 720, TimeUnit.MILLISECONDS);
        });
             Agent agent = Agent.builder()
                     .registerProvider(Provider.builder("local", ProviderType.OPENAI_CHAT_COMPLETIONS)
                             .baseUrl(server.baseUrl()).apiKey("k").build())
                     .defaultModel("local:m")
                     .resilience(ResilienceConfig.builder().enabled(true).breakerEnabled(false).retryMaxAttempts(1).build())
                     .build()) {
            StringBuilder out = new StringBuilder();
            agent.chat("等一下")
                    .firstTokenTimeout(Duration.ofMillis(300))
                    .interEventIdle(Duration.ofMillis(300))
                    .stream()
                    .subscribe(e -> {
                        if (e instanceof ChatEvent.TokenEvent t) {
                            out.append(t.delta());
                        }
                    })
                    .write();
            assertThat(out.toString()).isEqualTo("心跳后正文");
        }
    }

    @Test
    void oversizedNonStreamingResponseFailsFastWithoutOom() throws InterruptedException {
        String big = "A".repeat(4096);
        try (TimedServer server = TimedServer.start((ctx, req, seq) -> sendJson(ctx, 200, chatJson(big)));
             Agent agent = Agent.builder()
                     .registerProvider(Provider.builder("local", ProviderType.OPENAI_CHAT_COMPLETIONS)
                             .baseUrl(server.baseUrl()).apiKey("k").build())
                     .defaultModel("local:m")
                     .transport(NettyHttpConfig.builder().maxResponseBytes(512).build())
                     .resilience(ResilienceConfig.builder().enabled(true).breakerEnabled(false).retryMaxAttempts(1).build())
                     .build()) {
            assertThatThrownBy(() -> agent.chat("big").write())
                    .isInstanceOf(AgentException.class)
                    .hasMessageContaining("非流式响应体超过最大允许长度")
                    .satisfies(e -> assertThat(((AgentException) e).retryable()).isFalse());
        }
    }

    @Test
    void burstExceedingBoundedPoolRejectsCleanlyWithoutLeakingConnections() throws InterruptedException {
        // 小连接池 + 小等待队列，突发 50 并发：超限快速拒绝不堆积 OOM，且放行后连接池恢复健康可复用
        try (TimedServer server = TimedServer.start((ctx, req, seq) ->
                ctx.executor().schedule(() -> sendJson(ctx, 200, chatJson("ok-" + seq)), 150, TimeUnit.MILLISECONDS));
             Agent agent = Agent.builder()
                     .registerProvider(Provider.builder("local", ProviderType.OPENAI_CHAT_COMPLETIONS)
                             .baseUrl(server.baseUrl()).apiKey("k").build())
                     .defaultModel("local:m")
                     .transport(NettyHttpConfig.builder()
                             .maxConnectionsPerEndpoint(2)
                             .maxPendingAcquires(4)
                             .acquireTimeoutMs(2000)
                             .build())
                     .resilience(ResilienceConfig.builder().enabled(false).build())
                     .build()) {
            int total = 30;
            java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(16);
            AtomicInteger ok = new AtomicInteger();
            AtomicInteger rejected = new AtomicInteger();
            java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(total);
            for (int i = 0; i < total; i++) {
                pool.submit(() -> {
                    try {
                        String r = agent.chat("burst").write();
                        if (r != null && r.startsWith("ok-")) {
                            ok.incrementAndGet();
                        }
                    } catch (AgentException e) {
                        rejected.incrementAndGet();
                    } finally {
                        latch.countDown();
                    }
                });
            }
            assertThat(latch.await(15, TimeUnit.SECONDS)).isTrue();
            pool.shutdownNow();
            assertThat(ok.get()).isGreaterThanOrEqualTo(2);
            assertThat(rejected.get()).isGreaterThan(0);
            assertThat(ok.get() + rejected.get()).isEqualTo(total);

            // 突发过后连接池无泄漏，新请求立即成功
            assertThat(agent.chat("after-burst").write()).startsWith("ok-");
        }
    }

    @Test
    void unknownToolCallFromModelDoesNotThrowNpeAndFeedsBackErrorToModel() throws InterruptedException {
        // 模型幻觉调用未声明工具（如 Qwen3 编造不存在工具名）→ 不得在 ToolSchemaValidator NPE，
        // 应回填「工具不可用」给模型自行纠偏并顺利完成流式回答
        List<String> receivedBodies = new CopyOnWriteArrayList<>();
        try (TimedServer server = TimedServer.start((ctx, req, seq) -> {
            receivedBodies.add(req.content().toString(StandardCharsets.UTF_8));
            DefaultHttpResponse resp = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
            HttpUtil.setKeepAlive(resp, true);
            HttpUtil.setTransferEncodingChunked(resp, true);
            resp.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/event-stream");
            ctx.write(resp);
            String sse;
            if (seq == 1) {
                // 第一轮：流式发起未知工具调用，且后续 chunk 带空串 name="" 复现 SiliconFlow/Qwen3
                sse = "data: {\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_1\","
                        + "\"function\":{\"name\":\"ghost_tool\",\"arguments\":\"{\\\"q\\\":\"}}]}}]}\n\n"
                        + "data: {\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"\","
                        + "\"function\":{\"name\":\"\",\"arguments\":\"\\\"test\\\"}\"}}]}}]}\n\n"
                        + "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\n"
                        + "data: [DONE]\n\n";
            } else {
                // 第二轮：模型收到工具不可用提示后直接输出最终答案
                sse = "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"已纠偏并回答\"}}]}\n\n"
                        + "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                        + "data: [DONE]\n\n";
            }
            ctx.write(new DefaultHttpContent(Unpooled.wrappedBuffer(sse.getBytes(StandardCharsets.UTF_8))));
            ctx.writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT);
        });
             Agent agent = Agent.builder()
                     .registerProvider(Provider.builder("local", ProviderType.OPENAI_CHAT_COMPLETIONS)
                             .baseUrl(server.baseUrl()).apiKey("k").build())
                     .defaultModel("local:qwen3")
                     .tool(new com.agent.contract.Tool() {
                         @Override
                         public String name() {
                             return "real_tool";
                         }

                         @Override
                         public String description() {
                             return "真实工具";
                         }

                         @Override
                         public java.util.Map<String, Object> parameters() {
                             return java.util.Map.of("type", "object", "properties", java.util.Map.of());
                         }

                         @Override
                         public String execute(java.util.Map<String, Object> arguments) {
                             return "ok";
                         }
                     })
                     .build()) {
            StringBuilder out = new StringBuilder();
            agent.chat("帮我查一下").stream()
                    .subscribe(e -> {
                        if (e instanceof ChatEvent.TokenEvent t) {
                            out.append(t.delta());
                        }
                    })
                    .write();
            assertThat(out.toString()).isEqualTo("已纠偏并回答");
            assertThat(receivedBodies).hasSize(2);
            assertThat(receivedBodies.get(1)).contains("工具不可用: ghost_tool").contains("real_tool");
        }
    }
}
