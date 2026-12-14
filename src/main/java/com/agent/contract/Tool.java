package com.agent.contract;

import java.util.Map;

/**
 * 工具 SPI（声明式注册）。<b>推荐用注解定义工具</b>（{@link AgentTool} + {@link AgentToolParam}
 * 标注方法，SDK 自动生成定义并注册），本接口作为适配契约保留：注解方法经
 * {@code AnnotatedTool} 适配为本接口，也支持直接实现。
 *
 * <p>注册后工具默认自动加载进所有模型交互（模型自行选择调用）；
 * {@code conversation.tools("name")} 可只加载指定工具。模型返回 tool_call 后
 * SDK 自动执行 {@link #execute(Map)} 并回填结果。</p>
 */
public interface Tool {

    /** 工具名（唯一，模型据此发起调用）。 */
    String name();

    /** 工具描述（供模型理解用途）。 */
    String description();

    /** 参数 JSON Schema（含 type/properties/required）。 */
    Map<String, Object> parameters();

    /** 执行逻辑：入参为模型返回的参数，返回结果字符串回填给模型。 */
    String execute(Map<String, Object> arguments);

    /** 带记忆 ID 执行：注解工具的 {@link AgentMemoryId} 形参由此注入；其余工具与 {@link #execute(Map)} 相同。 */
    default String execute(Map<String, Object> arguments, String memoryId) {
        return execute(arguments);
    }

    /** 转工具定义，供 {@code conversation.tool(...)} 声明。 */
    default ToolSpec spec() {
        return ToolSpec.of(name(), description(), parameters());
    }
}
