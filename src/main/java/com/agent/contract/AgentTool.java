package com.agent.contract;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 工具定义注解（声明式，替代实现 {@link Tool} 接口）：标注在 public 方法上，
 * 方法即工具，SDK 生成 JSON Schema 并自动闭环执行。
 *
 * <p>规则：</p>
 * <ul>
 *   <li>方法每个参数必须标注 {@link AgentToolParam}（含入参说明），否则注册失败；
 *       标注 {@link AgentMemoryId} 的记忆 ID 形参除外，它由 SDK 注入，不是模型的入参；</li>
 *   <li>{@link #name()} 缺省用方法名，注册后全局唯一（重复时后注册覆盖并告警）；</li>
 *   <li>{@link #result()} 为输出说明（出参描述），与功能描述一并提供给模型，缺省不加；</li>
 *   <li>返回值序列化为字符串回填模型：String 原样、其余 JSON、void 固定“执行成功”。</li>
 * </ul>
 *
 * <pre>{@code
 * public class WeatherService {
 *     {@literal @}AgentTool(name = "weather", description = "查询城市实时天气",
 *             result = "返回JSON：{city,temperature,condition}")
 *     public WeatherInfo query({@literal @}AgentToolParam(description = "城市名，如：北京") String city) { ... }
 * }}</pre>
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface AgentTool {

    /** 工具名（唯一，模型据此发起调用）；缺省用方法名。 */
    String name() default "";

    /** 工具功能描述（供模型理解用途与选择时机）。 */
    String description();

    /** 输出说明（出参描述：返回值的结构与内容），供模型解读结果；缺省不附加。 */
    String result() default "";
}
