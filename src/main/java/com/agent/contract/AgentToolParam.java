package com.agent.contract;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 工具入参说明注解：{@link AgentTool} 方法的每个参数必须标注（含入参说明），
 * 缺失时注册失败。
 *
 * <p>参数名取 {@link #name()}，缺省用反射参数名——反射名依赖宿主以 {@code -parameters}
 * 编译，无法解析（得到 arg0 形式）且未显式指定时注册失败。</p>
 */
@Target(ElementType.PARAMETER)
@Retention(RetentionPolicy.RUNTIME)
public @interface AgentToolParam {

    /** 参数名（模型生成参数的键）；缺省用反射参数名。 */
    String name() default "";

    /** 参数说明（含义、格式、示例），供模型正确生成参数。 */
    String description();

    /** 是否必填；必填参数缺失时执行失败并回填原因。 */
    boolean required() default true;
}
