package com.agent.tool;

import com.agent.contract.AgentTool;
import com.agent.contract.Tool;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 注解工具扫描：把对象中带 {@code @AgentTool} 的 public 方法适配为 {@link Tool} 列表。
 * 注解标在非 public 方法上时注册失败（精确报错），防止静默漏注册。
 */
public final class ToolAnnotations {

    /** 扫描对象（含继承的 public 方法）；同一对象内工具名重复即抛出。 */
    public static List<Tool> scan(Object bean) {
        Class<?> type = bean.getClass();
        List<Tool> out = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (Method m : type.getMethods()) {
            if (m.getAnnotation(AgentTool.class) != null) {
                out.add(register(bean, m, names));
            }
        }
        for (Method m : type.getDeclaredMethods()) {
            if (m.getAnnotation(AgentTool.class) != null && !Modifier.isPublic(m.getModifiers())) {
                throw new IllegalArgumentException("@AgentTool 方法必须为 public: "
                        + type.getName() + "#" + m.getName());
            }
        }
        return out;
    }

    private static Tool register(Object bean, Method m, Set<String> names) {
        AnnotatedTool tool = AnnotatedTool.of(bean, m);
        if (!names.add(tool.name())) {
            throw new IllegalArgumentException("同一对象内工具名重复: " + tool.name()
                    + "（" + bean.getClass().getName() + "）");
        }
        return tool;
    }

    private ToolAnnotations() {
    }
}
