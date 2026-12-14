package com.agent.contract;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 记忆 ID 形参：标注在 {@link AgentTool} 方法的某个参数上，执行时由 SDK 注入当前记忆 ID
 * （与记忆读写同键），不是模型生成的入参，不进入工具参数定义；方法不标注即不使用。
 * <p>记忆 ID 默认取请求级 sessionId，未指定时为记忆命名空间；可在
 * {@code MemoryInterceptor} 中覆盖 {@code memoryId} 方法指定取值。</p>
 *
 * <pre>{@code
 * {@literal @}AgentTool(description = "查询当前用户的待办")
 * public List<Todo> todos({@literal @}AgentMemoryId String memoryId,
 *                         {@literal @}AgentToolParam(description = "待办状态") String status) { ... }
 * }</pre>
 */
@Target(ElementType.PARAMETER)
@Retention(RetentionPolicy.RUNTIME)
public @interface AgentMemoryId {
}
