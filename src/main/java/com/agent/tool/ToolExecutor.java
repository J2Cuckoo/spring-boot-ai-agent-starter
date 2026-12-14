package com.agent.tool;

import com.agent.contract.Tool;
import com.agent.contract.ToolCall;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * 工具执行器：注册名 → 处理函数，执行结果以字符串回填给模型（Command 模式）。
 */
public final class ToolExecutor {

    /** 第二个入参为当前记忆 ID（没有记忆拦截器时为 null）。 */
    private final Map<String, BiFunction<ToolCall, String, String>> handlers = new ConcurrentHashMap<>();

    public void register(String name, Function<ToolCall, String> handler) {
        handlers.put(name, (call, memoryId) -> handler.apply(call));
    }

    /** 注册工具：执行时带入当前记忆 ID，供注解工具的 {@code @AgentMemoryId} 形参注入。 */
    public void register(Tool tool) {
        handlers.put(tool.name(), (call, memoryId) -> tool.execute(call.arguments(), memoryId));
    }

    public boolean isRegistered(String name) {
        return handlers.containsKey(name);
    }

    public boolean isEmpty() {
        return handlers.isEmpty();
    }

    public String execute(ToolCall call) {
        return execute(call, null);
    }

    /** 执行工具并带入记忆 ID；未注册或执行异常时返回错误描述字符串（交由模型自行调整）。 */
    public String execute(ToolCall call, String memoryId) {
        BiFunction<ToolCall, String, String> handler = handlers.get(call.name());
        if (handler == null) {
            return "工具未注册: " + call.name() + "（可用: " + handlers.keySet() + "）";
        }
        try {
            return handler.apply(call, memoryId);
        } catch (Exception e) {
            return "工具执行失败: " + call.name() + " -> " + e.getMessage();
        }
    }
}
