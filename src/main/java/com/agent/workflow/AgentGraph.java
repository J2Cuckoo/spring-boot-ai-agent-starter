package com.agent.workflow;

import com.agent.Agent;
import com.agent.workflow.steps.SequentialStep;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 主控制链路：按书写顺序对节点做编排，链式写法即执行流程。
 *
 * <p><b>固定节点</b>：{@code start}（入口，声明输入键）/ {@code end}（出口，声明输出键）。</p>
 *
 * <p><b>流程节点 {@code node}</b>：本质是对流转内容的处理——把当前内容交给节点对应的
 * agent（{@code agent.chat(内容)}），agent 返回的内容继续随链路下抛。定义为一个 key 加一个
 * agent：key 图内唯一（重复报错；缺省自动分配不重复的 {@code node-N}），agent 可不填
 * （缺省用图默认 agent）。从 start 起 {@code .node().x.x.node()} 链式书写即最直白的顺序执行。</p>
 *
 * <p><b>意图节点即流程节点</b>：{@link GraphNode} 工厂 {@code condition} / {@code parallel} /
 * {@code loop} / {@code human} / {@code autopilot} / {@code aiGate} / {@code judgeAdversarial}
 * 接受并返回的都是流程节点——意图内部声明条件与分支（均为流程节点），生成的意图节点
 * 经 {@code .node(...)} 接入编排（同一实例多处引用复用同一绑定）。</p>
 *
 * <p>节点形态（{@link GraphNode} 工厂）：模型（{@code of}）、技能（{@code skill}）、
 * 工具（{@code tool}）、子图（{@code sub}）、自定义步骤（{@code step}）、意图（{@code condition}
 * 等七类）。</p>
 *
 * <pre>{@code
 * AgentGraph graph = new AgentGraph(agent)
 *         .start()                                            // 固定节点：入口（输入键默认 question）
 *         .node("search")                                     // 流程节点：默认 agent 处理流转内容
 *         .node("summary", agent2)                             // 流程节点：指定执行 agent
 *         .node(GraphNode.condition(c -> c.when(ctx -> quality(ctx) > 60)
 *                 .then(hiNode).otherwise(loNode)))
 *         .node(GraphNode.parallel(p -> p.branch(enNode).branch(zhNode)))
 *         .node(GraphNode.loop(l -> l.whileCtx(ctx -> ctx.current("round") < 3).body(polishNode)))
 *         .node(GraphNode.human(h -> h.prompt("是否发布？").approve(pubNode).reject(rbNode)))
 *         .node(GraphNode.autopilot(a -> a.model("openai:fast")
 *                 .input("question").output("report")))
 *         .end("report");                                     // 固定节点：出口
 *
 * String result = graph.execute().input("问题").output();
 * }</pre>
 *
 * <p>链路最终内容在 end 收口时记录于输出键。输出与 Agent 单次调用同一规范（四种终结互斥）：{@code output()}（字符串）、
 * {@code output(Class)}（JSON 纠偏）、{@code output(AgentFileRef)}（响应信封文件）、
 * {@code stream().subscribe(...).output()}（流式事件）。</p>
 */
public final class AgentGraph {

    private final Agent agent;
    private final String name;
    private final List<WorkflowStep> steps = new ArrayList<>();
    /** 节点 key 注册表：图内唯一，重复即报错。 */
    private final Set<String> usedKeys = new LinkedHashSet<>();
    /** 已挂载节点（按实例标识）：同一实例再次引用复用绑定。 */
    private final Map<GraphNode, GraphNode> attachedNodes = new IdentityHashMap<>();
    private final AtomicInteger keyCounter = new AtomicInteger();
    private String inputKey;
    private String outputKey;
    private boolean ended;

    /** 直接构造：{@code new AgentGraph(agent)}。 */
    public AgentGraph(Agent agent) {
        this(agent, null);
    }

    /** 带名构造（便于嵌套引用与诊断日志）。 */
    public AgentGraph(Agent agent, String name) {
        this.agent = agent;
        this.name = name == null || name.isBlank() ? "graph" : name;
    }

    // ------------------------------------------------------------ 固定节点

    /** 默认输入键。 */
    public static final String DEFAULT_INPUT_KEY = "question";
    /** 默认输出键。 */
    public static final String DEFAULT_OUTPUT_KEY = "answer";

    /** 入口固定节点：输入键默认 {@value DEFAULT_INPUT_KEY}（必须第一个调用）。 */
    public AgentGraph start() {
        return start(DEFAULT_INPUT_KEY);
    }

    /** 入口固定节点：自定义输入键。 */
    public AgentGraph start(String inputKey) {
        checkDefining();
        if (inputKey == null || inputKey.isBlank()) {
            throw new IllegalArgumentException("start 输入键不能为空");
        }
        this.inputKey = inputKey;
        return this;
    }

    /** 出口固定节点：输出键默认 {@value DEFAULT_OUTPUT_KEY}（必须最后一个调用）。 */
    public AgentGraph end() {
        return end(DEFAULT_OUTPUT_KEY);
    }

    /** 出口固定节点：自定义输出键。 */
    public AgentGraph end(String outputKey) {
        checkDefining();
        if (outputKey == null || outputKey.isBlank()) {
            throw new IllegalArgumentException("end 输出键不能为空");
        }
        if (inputKey == null) {
            throw new IllegalStateException("必须先 .start() 再 .end()");
        }
        this.outputKey = outputKey;
        this.ended = true;
        return this;
    }

    // ------------------------------------------------------------ 流程节点

    /** 流程节点：默认 key（自动分配）、图默认 agent——把流转内容交给 agent，返回值继续下抛。 */
    public AgentGraph node() {
        checkDefining();
        steps.add(attach(GraphNode.of()).boundStep());
        return this;
    }

    /** 流程节点：自定义 key、图默认 agent。 */
    public AgentGraph node(String key) {
        checkDefining();
        steps.add(attach(GraphNode.of(key)).boundStep());
        return this;
    }

    /** 流程节点：默认 key、指定执行 agent。 */
    public AgentGraph node(Agent agent) {
        checkDefining();
        steps.add(attach(GraphNode.of(agent)).boundStep());
        return this;
    }

    /** 流程节点：自定义 key + 指定执行 agent；输出写入 {@code output.<key>}。 */
    public AgentGraph node(String key, Agent agent) {
        checkDefining();
        steps.add(attach(GraphNode.of(key, agent)).boundStep());
        return this;
    }

    /**
     * 流程节点：引用预定义 {@link GraphNode}（模型/技能/工具/子图/自定义步骤/意图；
     * 多处引用复用绑定）。意图节点经 {@code GraphNode.condition(...)} 等工厂生成，
     * 接受并返回的都是流程节点。
     */
    public AgentGraph node(GraphNode predefined) {
        checkDefining();
        if (predefined == null) {
            throw new IllegalArgumentException("引用节点不能为空");
        }
        steps.add(attach(predefined).boundStep());
        return this;
    }

    // ------------------------------------------------------------ 执行

    /** 创建一次执行（每次执行使用全新上下文，互不影响）。 */
    public GraphExecution execute() {
        if (!ended || outputKey == null) {
            throw new IllegalStateException("工作流定义未完成：必须以 .start(输入键) 开始、.end(输出键) 结尾");
        }
        return new GraphExecution(this);
    }

    /** 内部：跑一次并返回上下文（输出经 GraphExecution 的四种终结方式读取）。 */
    WorkflowContext runContext(Map<String, Object> inputs) {
        WorkflowContext ctx = new WorkflowContext();
        inputs.forEach(ctx::put);
        ctx.flow(inputs.get(inputKey));   // start 装载用户输入，沿链路逐节点下抛
        new WorkflowOrchestrator().runBlocking(stepEntry(), ctx);
        ctx.put(outputKey, ctx.flow());   // end 收口：最终内容记录于输出键
        return ctx;
    }

    /** 内部：主控制链路入口步骤（统一走顺序组合包装，单节点同样产生生命周期事件）。 */
    WorkflowStep stepEntry() {
        return new SequentialStep(steps);
    }

    /** 内部：跑一次，返回输出键的值。子图节点（GraphNode.sub）经此嵌套执行。 */
    public Object runOnce(Map<String, Object> inputs) {
        return runContext(inputs).get(outputKey);
    }

    public Agent agentRef() {
        return agent;
    }

    public String inputKey() {
        return inputKey;
    }

    public String outputKey() {
        return outputKey;
    }

    public String name() {
        return name;
    }

    /** 供嵌套引用的输入/输出契约描述。 */
    Map<String, Object> contract() {
        Map<String, Object> c = new java.util.LinkedHashMap<>();
        c.put("name", name);
        c.put("input", inputKey);
        c.put("output", outputKey);
        return c;
    }

    // ------------------------------------------------------------ key 注册与节点挂载

    /**
     * 挂载节点模板：首次挂载解析唯一 key 并绑定步骤；同一节点实例再次引用时
     * 复用已绑定的 key 与步骤（引用不是新声明，不占用新 key）。
     */
    private GraphNode attach(GraphNode node) {
        GraphNode bound = attachedNodes.get(node);
        if (bound != null) {
            return bound;
        }
        bound = node.bind(registerKey(node.customKey(), node.autoPrefix()), agent, binder());
        attachedNodes.put(node, bound);
        return bound;
    }

    /** key 解析：自定义查重报错，缺省按前缀 + 全图计数器分配（不重复）。 */
    private String registerKey(String customKey, String autoPrefix) {
        String key = customKey != null && !customKey.isBlank()
                ? customKey.trim()
                : autoPrefix + "-" + keyCounter.incrementAndGet();
        if (!usedKeys.add(key)) {
            throw new IllegalArgumentException("节点 key 重复: " + key + "（图 " + name + " 内 key 必须唯一）");
        }
        return key;
    }

    /** 意图内部分支节点的挂载器。 */
    private com.agent.workflow.intent.NodeBinder binder() {
        return node -> attach(node).boundStep();
    }

    private void checkDefining() {
        if (ended) {
            throw new IllegalStateException("工作流已以 .end() 完成定义，不能再修改");
        }
    }
}
