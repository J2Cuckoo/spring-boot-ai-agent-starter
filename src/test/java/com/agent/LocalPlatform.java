package com.agent;

import com.agent.serialize.JacksonConfig;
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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

/**
 * 测试用本地 OpenAI 兼容平台（Netty）：按请求体内容脚本化应答，覆盖非流式 JSON 与流式 SSE 两条路径。
 * 记录全部收到的请求体，供断言平台实际收到的模型名与参数。
 */
final class LocalPlatform implements AutoCloseable {

    /** 一次应答。 */
    record Reply(int status, String contentType, String body) {

        static Reply notFound(String body) {
            return new Reply(404, "application/json", body);
        }

        /** 请求被平台拒绝（400），如模型不支持某项请求能力。 */
        static Reply badRequest(String body) {
            return new Reply(400, "application/json", body);
        }

        /** 非流式 chat.completion：单条 assistant 消息。 */
        static Reply chat(String content) {
            ObjectNode root = JacksonConfig.mapper().createObjectNode();
            ObjectNode choice = root.putArray("choices").addObject();
            choice.put("index", 0);
            choice.putObject("message").put("role", "assistant").put("content", content);
            choice.put("finish_reason", "stop");
            return new Reply(200, "application/json", root.toString());
        }

        /** 流式 SSE：逐段下发 delta，以 finish_reason 与 [DONE] 收尾。 */
        static Reply sse(String... deltas) {
            StringBuilder body = new StringBuilder();
            for (String delta : deltas) {
                ObjectNode frame = JacksonConfig.mapper().createObjectNode();
                frame.putArray("choices").addObject().put("index", 0)
                        .putObject("delta").put("content", delta);
                body.append("data: ").append(frame).append("\n\n");
            }
            body.append("data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n")
                    .append("data: [DONE]\n\n");
            return new Reply(200, "text/event-stream", body.toString());
        }

        /** 非流式：发起一次工具调用（模型决定使用某工具/技能）。 */
        static Reply toolCall(String callId, String name, String argumentsJson) {
            ObjectNode root = JacksonConfig.mapper().createObjectNode();
            ObjectNode choice = root.putArray("choices").addObject();
            choice.put("index", 0);
            ObjectNode message = choice.putObject("message");
            message.put("role", "assistant");
            message.putNull("content");
            toolCallNode(message.putArray("tool_calls").addObject(), callId, name, argumentsJson);
            choice.put("finish_reason", "tool_calls");
            return new Reply(200, "application/json", root.toString());
        }

        /** 流式：以增量帧发起一次工具调用，以 finish_reason 与 [DONE] 收尾。 */
        static Reply toolCallStream(String callId, String name, String argumentsJson) {
            ObjectNode frame = JacksonConfig.mapper().createObjectNode();
            toolCallNode(frame.putArray("choices").addObject().put("index", 0)
                    .putObject("delta").putArray("tool_calls").addObject(), callId, name, argumentsJson);
            return new Reply(200, "text/event-stream", "data: " + frame + "\n\n"
                    + "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\n"
                    + "data: [DONE]\n\n");
        }

        private static void toolCallNode(ObjectNode call, String callId, String name, String argumentsJson) {
            call.put("index", 0);
            call.put("id", callId);
            call.put("type", "function");
            call.putObject("function").put("name", name).put("arguments", argumentsJson);
        }
    }

    /** 应答脚本：入参为是否流式请求与请求体。 */
    interface Script {

        Reply respond(boolean streaming, String requestBody) throws IOException;
    }

    private final NioEventLoopGroup serverGroup;
    private final int port;
    private final List<String> requests;

    private LocalPlatform(int port, NioEventLoopGroup serverGroup, List<String> requests) {
        this.port = port;
        this.serverGroup = serverGroup;
        this.requests = requests;
    }

    static LocalPlatform start(Script script) throws InterruptedException {
        List<String> requests = new CopyOnWriteArrayList<>();
        NioEventLoopGroup serverGroup = new NioEventLoopGroup(1);
        ServerBootstrap sb = new ServerBootstrap()
                .group(serverGroup)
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
                                String body = req.content().toString(StandardCharsets.UTF_8);
                                requests.add(body);
                                Reply reply;
                                try {
                                    reply = script.respond(req.headers()
                                            .containsValue(HttpHeaderNames.ACCEPT, "text/event-stream", true), body);
                                } catch (IOException e) {
                                    throw new IllegalStateException(e);
                                }
                                if ("text/event-stream".equals(reply.contentType())) {
                                    chunked(ctx, reply.body());
                                } else {
                                    full(ctx, reply);
                                }
                            }
                        });
                    }
                });
        int port = ((java.net.InetSocketAddress) sb.bind("127.0.0.1", 0).sync().channel().localAddress()).getPort();
        return new LocalPlatform(port, serverGroup, requests);
    }

    /** provider 的 base-url（不含 /chat/completions）。 */
    String baseUrl() {
        return "http://127.0.0.1:" + port + "/v1";
    }

    /** 平台收到的请求体，按到达顺序。 */
    List<String> requests() {
        return requests;
    }

    private static void full(ChannelHandlerContext ctx, Reply reply) {
        DefaultFullHttpResponse resp = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1,
                HttpResponseStatus.valueOf(reply.status()),
                Unpooled.wrappedBuffer(reply.body().getBytes(StandardCharsets.UTF_8)));
        HttpUtil.setKeepAlive(resp, true);
        resp.headers().set(HttpHeaderNames.CONTENT_TYPE, reply.contentType());
        HttpUtil.setContentLength(resp, resp.content().readableBytes());
        ctx.writeAndFlush(resp);
    }

    private static void chunked(ChannelHandlerContext ctx, String body) {
        DefaultHttpResponse resp = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
        HttpUtil.setKeepAlive(resp, true);
        HttpUtil.setTransferEncodingChunked(resp, true);
        resp.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/event-stream");
        ctx.write(resp);
        ctx.write(new DefaultHttpContent(Unpooled.wrappedBuffer(body.getBytes(StandardCharsets.UTF_8))));
        ctx.writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT);
    }

    @Override
    public void close() {
        serverGroup.shutdownGracefully(0, 2, TimeUnit.SECONDS);
    }
}
