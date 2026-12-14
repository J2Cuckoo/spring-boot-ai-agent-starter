package com.agent.pipeline.impl;

import com.agent.contract.ChatEvent;
import com.agent.contract.ChatRequest;
import com.agent.contract.Message;
import com.agent.memory.DefaultMemoryStore;
import com.agent.memory.MemoryConsolidator;
import com.agent.memory.MemoryStore;
import com.agent.memory.MemoryTier;
import com.agent.pipeline.Interceptor;
import com.agent.pipeline.InterceptorContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * 记忆功能拦截器：请求前按 内存热记忆→临时→短期→长期 顺序装配记忆上下文；
 * 响应后把用户输入与回答写入临时记忆，轮次达标时后台触发整合浓缩。
 * <p>需要定制记忆读写逻辑时，继承本类并覆盖 {@link #loadMemory} / {@link #saveMemory}，
 * 装配与触发时机保持不变；覆盖 {@link #memoryId} 可指定记忆 ID 的取值。</p>
 */
public class MemoryInterceptor implements Interceptor {

    private static final Logger log = LoggerFactory.getLogger(MemoryInterceptor.class);

    /** 请求级记忆选项在 InterceptorContext 中的键。 */
    public static final String OPTIONS_KEY = "memory.options";

    protected final MemoryStore store;
    protected final MemoryConsolidator consolidator;   // 可为 null（无 Redis 时不会装配本拦截器）

    public MemoryInterceptor(MemoryStore store, MemoryConsolidator consolidator) {
        this.store = store;
        this.consolidator = consolidator;
    }

    @Override
    public int order() {
        return 40;
    }

    @Override
    public Mono<ChatRequest> before(ChatRequest in, InterceptorContext ctx) {
        return Mono.fromCallable(() -> {
            // 记忆 ID 与记忆读写同键，先写入上下文供工具的 memoryId 形参取值；单次调用关闭记忆时同样提供
            ctx.attr(InterceptorContext.MEMORY_ID_KEY, memoryId(ctx));
            return injectMemory(in, ctx);
        }).subscribeOn(com.agent.util.SdkSchedulers.io());
    }

    private ChatRequest injectMemory(ChatRequest in, InterceptorContext ctx) {
        // 请求级选项：conversation.memory().enabled(false)/tier(...)/namespace(...)/sessionId(...)
        com.agent.memory.MemoryOptions options = options(ctx);
        if (Boolean.FALSE.equals(options.enabled())) {
            return in;   // 单次调用关闭记忆
        }
        String ns = namespace(options, ctx);
        String conv = memoryId(ctx);
        StringBuilder memory = new StringBuilder();
        // 查询顺序：热内存 → 临时 → 短期 → 长期，命中即止；tier 选项限定单层
        MemoryTier[] tiers = options.tier() != null
                ? new MemoryTier[]{options.tier()}
                : new MemoryTier[]{MemoryTier.TEMPORARY, MemoryTier.SHORT_TERM, MemoryTier.LONG_TERM};
        String[] labels = {"临时记忆", "短期记忆", "长期记忆"};
        for (int i = 0; i < tiers.length && memory.isEmpty(); i++) {
            String value = loadMemory(ns, conv, tiers[i]);
            if (value != null && !value.isBlank()) {
                memory.append(labelOf(tiers[i], labels)).append('：').append(value).append('\n');
            }
        }
        if (memory.isEmpty()) {
            return in;
        }
        String injected = "# 记忆上下文\n" + memory + "\n\n";
        List<Message> messages = Message.prependSystem(in.messages(), injected);
        return in.toBuilder().messages(messages).build();
    }

    /** 单次对话写入记忆的回答字符上限：防止长流式输出在堆内存中无界累积引发 OOM。 */
    private static final int MAX_MEMORY_ANSWER_CHARS = 65_536;

    @Override
    public Flux<ChatEvent> after(Flux<ChatEvent> events, InterceptorContext ctx) {
        com.agent.memory.MemoryOptions options = ctx.attr(OPTIONS_KEY);
        if (options != null && Boolean.FALSE.equals(options.enabled())) {
            return events;   // 单次调用关闭记忆：不做任何文本累积，零内存开销
        }
        return Flux.defer(() -> {
            StringBuilder content = new StringBuilder();
            return events
                    .doOnNext(e -> {
                        if (e instanceof ChatEvent.TokenEvent t && t.delta() != null
                                && content.length() < MAX_MEMORY_ANSWER_CHARS) {
                            int remain = MAX_MEMORY_ANSWER_CHARS - content.length();
                            content.append(t.delta().length() <= remain
                                    ? t.delta() : t.delta().substring(0, remain));
                        }
                    })
                    .doFinally(signal -> {
                        if (signal == reactor.core.publisher.SignalType.ON_COMPLETE) {
                            persist(ctx, content.toString());   // 异步写回，不阻塞完成信号
                        }
                    });
        });
    }

    /** 响应后写入记忆：切到 IO 池异步执行，Redis/文件往返不占完成信号线程。 */
    private void persist(InterceptorContext ctx, String content) {
        Mono.fromRunnable(() -> {
            try {
                com.agent.memory.MemoryOptions options = options(ctx);
                if (Boolean.FALSE.equals(options.enabled())) {
                    return;   // 单次调用关闭记忆：不写入
                }
                String ns = namespace(options, ctx);
                String conv = memoryId(ctx);
                String userPrompt = lastUserPrompt(ctx);
                saveMemory(ns, conv, "Q: " + userPrompt + "\nA: " + content);
                if (store instanceof DefaultMemoryStore dms) {
                    dms.bumpRound(ns);
                    if (consolidator != null) {
                        consolidator.maybeConsolidate(ns);
                    }
                }
            } catch (Exception e) {
                log.debug("记忆写入失败: {}", e.getMessage());
            }
        }).subscribeOn(com.agent.util.SdkSchedulers.io()).subscribe();
    }

    private static com.agent.memory.MemoryOptions options(InterceptorContext ctx) {
        com.agent.memory.MemoryOptions options = ctx.attr(OPTIONS_KEY);
        return options == null ? com.agent.memory.MemoryOptions.DEFAULT : options;
    }

    private static String namespace(com.agent.memory.MemoryOptions options, InterceptorContext ctx) {
        return options.namespace() != null && !options.namespace().isBlank()
                ? options.namespace() : ctx.namespace();
    }

    /**
     * 记忆 ID：记忆读写的键，同时注入工具的 {@code @AgentMemoryId} 形参。
     * 缺省取请求级 sessionId，未指定时为命名空间（即模型级共享）；可覆盖以指定取值（如按登录用户）。
     */
    protected String memoryId(InterceptorContext ctx) {
        com.agent.memory.MemoryOptions options = options(ctx);
        String sessionId = options.sessionId();
        return sessionId != null && !sessionId.isBlank()
                ? sessionId.trim() : namespace(options, ctx);
    }

    private static String labelOf(MemoryTier tier, String[] defaultLabels) {
        return switch (tier) {
            case TEMPORARY -> defaultLabels[0];
            case SHORT_TERM -> defaultLabels[1];
            case LONG_TERM -> defaultLabels[2];
        };
    }

    /** 读取某层记忆（默认走 MemoryStore，可覆盖以替换读取来源）。 */
    protected String loadMemory(String namespace, String key, MemoryTier tier) {
        return store.load(namespace, key, String.class, tier).orElse(null);
    }

    /** 保存临时记忆（默认走 MemoryStore，可覆盖以替换写入目标）。 */
    protected void saveMemory(String namespace, String key, String content) {
        store.save(namespace, key, content, MemoryTier.TEMPORARY);
    }

    private String lastUserPrompt(InterceptorContext ctx) {
        return ctx.<String>attr("memory.userPrompt");
    }
}
