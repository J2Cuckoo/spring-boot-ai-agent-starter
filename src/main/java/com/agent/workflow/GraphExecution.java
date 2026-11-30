package com.agent.workflow;

import com.agent.model.ModelConfig;
import com.agent.output.AgentFile;
import com.agent.output.AgentFileRef;
import com.agent.output.AgentJsonSchema;
import com.agent.output.Conversation;
import com.agent.output.JsonOutputException;
import com.agent.output.ResponseEnvelope;
import com.agent.output.ResponseFileWriter;
import com.agent.serialize.JacksonConfig;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 一次工作流执行：与 Agent 单次调用同一输出规范，四种终结方式互斥。
 * <pre>{@code
 * graph.execute().input("question", "问题").output();                       // 字符串
 * graph.execute().input("question", "问题").output(Report.class);           // JSON（失败自动纠偏一次）
 * graph.execute().input("question", "问题").output(AgentFileRef.of(".", "r.json"));  // 响应信封文件
 * graph.execute().input("question", "问题")
 *         .stream().subscribe(e -> ...).output();                          // 流式事件
 * }</pre>
 */
public final class GraphExecution {

    private final AgentGraph graph;
    private final Map<String, Object> inputs = new LinkedHashMap<>();

    GraphExecution(AgentGraph graph) {
        this.graph = graph;
    }

    /** 按输入键提供输入（定义时 .start(key) 声明的键）。 */
    public GraphExecution input(String key, Object value) {
        inputs.put(key, value);
        return this;
    }

    /** 便捷：单输入工作流直接给值，绑定到 start 声明的输入键。 */
    public GraphExecution input(Object value) {
        inputs.put(graph.inputKey(), value);
        return this;
    }

    /** 提供全部输入。 */
    public GraphExecution inputs(Map<String, Object> values) {
        inputs.putAll(values);
        return this;
    }

    /** 启动执行并阻塞到完成，返回 end 声明的输出键的值（字符串）。 */
    @SuppressWarnings("unchecked")
    public <T> T output() {
        return (T) runOutput();
    }

    /** 内部：执行并取原始输出值（避免泛型推断歧义）。 */
    private Object runOutput() {
        requireInput();
        return graph.runOnce(inputs);
    }

    /** JSON 终结：注入结构约束并反序列化为目标类型；解析失败自动纠偏一次，仍失败抛 {@link JsonOutputException}。 */
    public <T> T output(Class<T> type) {
        String raw = String.valueOf(runOutput());
        try {
            return JacksonConfig.mapper().readValue(Conversation.stripCodeFence(raw), type);
        } catch (Exception first) {
            String schema = AgentJsonSchema.schemaInstructionFor(type);
            String retry = graph.agentRef().chat(schema + "\n将内容转为符合该结构的合法JSON。\n内容：\n" + raw)
                    .noTools().write();
            try {
                return JacksonConfig.mapper().readValue(Conversation.stripCodeFence(retry), type);
            } catch (Exception second) {
                throw new JsonOutputException(second.getMessage(), raw);
            }
        }
    }

    /** 文件终结：以响应信封格式写文件（与 {@code conversation.write(AgentFileRef)} 同一结构），返回元数据。 */
    public AgentFile output(AgentFileRef fileRef) {
        Object content = runOutput();
        com.agent.Agent agent = graph.agentRef();
        String model = "default";
        String provider = "default";
        String ref = agent.config().defaultModel();
        if (ref != null && !ref.isBlank()) {
            ModelConfig mc = agent.config().registry().resolve(ref);
            model = mc.ref();
            provider = mc.provider();
        }
        return new ResponseFileWriter().write(fileRef, new ResponseEnvelope(
                "text", model, provider, content, null, null, "stop", Instant.now().toString()));
    }

    /** 进入流式订阅阶段：{@code .stream().subscribe(回调).output()}——
     * subscribe 声明在 stream 之后、output 之前，output 仍是结尾（阻塞至流消费完毕）。 */
    public GraphStreamExecution stream() {
        return new GraphStreamExecution(graph, inputs);
    }

    private void requireInput() {
        if (!inputs.containsKey(graph.inputKey())) {
            throw new IllegalStateException("缺少输入 " + graph.inputKey()
                    + "（定义时 .start(\"" + graph.inputKey() + "\") 声明，执行时用 .input(...) 提供）");
        }
    }
}
