package com.agent.tool;

import com.agent.contract.AgentMemoryId;
import com.agent.contract.AgentTool;
import com.agent.contract.AgentToolParam;
import com.agent.contract.Tool;
import com.agent.contract.ToolSpec;
import com.agent.serialize.JacksonConfig;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 注解工具：把带 {@link AgentTool} 的方法适配为 {@link Tool}。
 * 注册期完成校验（描述必填、每个参数必须有 {@link AgentToolParam}、参数名可解析），
 * 执行期完成参数转换与结果序列化。标注 {@link AgentMemoryId} 的形参是记忆 ID，
 * 由 SDK 注入，不是模型生成的入参。
 */
public final class AnnotatedTool implements Tool {

    private static final String SYNTHETIC_PARAM = "arg\\d+";

    private final Object instance;
    private final Method method;
    private final String name;
    private final String description;
    private final Map<String, Object> parameters;
    private final List<String> paramNames;
    private final List<Boolean> requiredFlags;

    private AnnotatedTool(Object instance, Method method, String name, String description,
                          Map<String, Object> parameters, List<String> paramNames,
                          List<Boolean> requiredFlags) {
        this.instance = instance;
        this.method = method;
        this.name = name;
        this.description = description;
        this.parameters = parameters;
        this.paramNames = paramNames;
        this.requiredFlags = requiredFlags;
    }

    /** 从带 {@code @AgentTool} 注解的 public 方法构造，注册期校验失败即抛出。 */
    public static AnnotatedTool of(Object instance, Method method) {
        AgentTool meta = method.getAnnotation(AgentTool.class);
        if (meta == null) {
            throw new IllegalArgumentException("方法未标注 @AgentTool: " + method);
        }
        if (meta.description() == null || meta.description().isBlank()) {
            throw new IllegalArgumentException("工具 " + method.getName() + " 的 description 不能为空（"
                    + instance.getClass().getName() + "）");
        }
        String name = meta.name() == null || meta.name().isBlank() ? method.getName() : meta.name().trim();

        Parameter[] params = method.getParameters();
        // 形参名与形参一一对应；记忆 ID 形参（@AgentMemoryId）对应 null，执行时取 SDK 注入的值
        List<String> names = new ArrayList<>(params.length);
        List<Boolean> required = new ArrayList<>(params.length);
        Map<String, Object> properties = new LinkedHashMap<>();
        List<String> mandatory = new ArrayList<>();
        for (Parameter p : params) {
            if (p.getAnnotation(AgentMemoryId.class) != null) {
                // 记忆 ID 形参不是模型生成的入参：不进入参数定义，也不要求 @AgentToolParam
                names.add(null);
                required.add(Boolean.FALSE);
                continue;
            }
            AgentToolParam pa = p.getAnnotation(AgentToolParam.class);
            if (pa == null) {
                throw new IllegalArgumentException("工具 " + name + " 的参数 " + p.getName()
                        + " 缺少 @AgentToolParam 说明（" + instance.getClass().getName() + "#" + method.getName() + "）");
            }
            String pn = pa.name() == null || pa.name().isBlank() ? p.getName() : pa.name().trim();
            if (pn.matches(SYNTHETIC_PARAM)) {
                throw new IllegalArgumentException("工具 " + name + " 的参数 " + p.getType().getSimpleName()
                        + " 无法解析参数名（宿主未以 -parameters 编译）：请显式指定 @AgentToolParam(name=...)");
            }
            names.add(pn);
            required.add(Boolean.valueOf(pa.required()));
            properties.put(pn, paramDef(pa, p.getType()));
            if (pa.required()) {
                mandatory.add(pn);
            }
        }
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", mandatory);

        String description = meta.result() == null || meta.result().isBlank()
                ? meta.description()
                : meta.description() + "\n输出：" + meta.result();
        method.setAccessible(true);
        return new AnnotatedTool(instance, method, name, description, schema, names, required);
    }

    private static Map<String, Object> paramDef(AgentToolParam pa, Class<?> type) {
        Map<String, Object> def = new LinkedHashMap<>();
        def.put("type", jsonType(type));
        def.put("description", pa.description());
        if (type.isEnum()) {
            List<String> values = new ArrayList<>();
            for (Object e : type.getEnumConstants()) {
                values.add(((Enum<?>) e).name());
            }
            def.put("enum", values);
        }
        return def;
    }

    /** Java 类型 → JSON Schema 类型（与 ToolSchemaValidator 的类型体系一致）。 */
    static String jsonType(Class<?> type) {
        if (type == String.class || type == char.class || type == Character.class || type.isEnum()) {
            return "string";
        }
        if (type == int.class || type == long.class || type == short.class || type == byte.class
                || type == Integer.class || type == Long.class || type == Short.class || type == Byte.class) {
            return "integer";
        }
        if (type == double.class || type == float.class
                || type == Double.class || type == Float.class) {
            return "number";
        }
        if (type == boolean.class || type == Boolean.class) {
            return "boolean";
        }
        if (type.isArray() || List.class.isAssignableFrom(type)) {
            return "array";
        }
        return "object";   // Map 与 POJO
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public String description() {
        return description;
    }

    @Override
    public Map<String, Object> parameters() {
        return parameters;
    }

    @Override
    public String execute(Map<String, Object> arguments) {
        return execute(arguments, null);
    }

    /** 反射执行：普通形参按名称取值并转换类型，记忆 ID 形参取 SDK 注入的值，结果序列化为字符串回填模型。 */
    @Override
    public String execute(Map<String, Object> arguments, String memoryId) {
        Parameter[] params = method.getParameters();
        Object[] argv = new Object[params.length];
        for (int i = 0; i < params.length; i++) {
            String name = paramNames.get(i);
            Object raw = name == null ? memoryId : arguments == null ? null : arguments.get(name);
            argv[i] = convert(raw, params[i].getType());
        }
        try {
            Object result = method.invoke(instance, argv);
            return method.getReturnType() == void.class ? "执行成功" : serialize(result);
        } catch (java.lang.reflect.InvocationTargetException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            throw new IllegalStateException("执行异常: " + cause.getMessage(), cause);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("方法不可访问: " + method, e);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("结果序列化失败: " + e.getMessage(), e);
        }
    }

    private static Object convert(Object raw, Class<?> type) {
        if (raw == null) {
            if (type == boolean.class) {
                return Boolean.FALSE;
            }
            if (type.isPrimitive()) {
                return Integer.valueOf(0);
            }
            return null;
        }
        return JacksonConfig.mapper().convertValue(raw, type);
    }

    private String serialize(Object result) throws java.io.IOException {
        if (result == null) {
            return "（无返回）";
        }
        if (result instanceof String s) {
            return s;
        }
        return JacksonConfig.mapper().writeValueAsString(result);
    }

    @Override
    public ToolSpec spec() {
        return ToolSpec.of(name, description, parameters);
    }

    @Override
    public String toString() {
        return "AnnotatedTool(" + name + ")";
    }
}
