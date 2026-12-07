package com.agent.workflow;

import com.agent.Agent;
import com.agent.workflow.intent.AiGateIntent;
import com.agent.workflow.intent.AutopilotIntent;
import com.agent.workflow.intent.ConditionIntent;
import com.agent.workflow.intent.HumanIntent;
import com.agent.workflow.intent.JudgeAdversarialIntent;
import com.agent.workflow.intent.LoopIntent;
import com.agent.workflow.intent.NodeBinder;
import com.agent.workflow.intent.ParallelIntent;
import com.agent.workflow.steps.SequentialStep;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;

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
 * <p><b>意图节点包含流程节点</b>：七类意图 {@code condition} / {@code parallel} / {@code loop} /
 * {@code human} / {@code autopilot} / {@code aiGate} / {@code judgeAdversarial} 与 {@code node}
 * 同级，直接作为链上编排方法声明（{@code graph.condition(...)}）。意图内部的分支、循环体、
 * 并行臂都是流程节点：可传预定义 {@link GraphNode} 实例，也可按 key 引用主链已声明节点
 * （字符串，先声明后引用、先引用后声明均可，{@code end} 收口时解析）——引用复用同一绑定，
 * 不新建节点、不重复占 key。</p>
 *
 * <p>节点形态（{@link GraphNode}）：模型（{@code of(key, agent)}）、子图
 * （{@code of(key, subGraph)}——凡能用 agent 的节点位，同样能用 {@link AgentGraph}）、
 * 自定义步骤（{@code step}，包内扩展用）；意图经链上方法声明，不经 {@link GraphNode} 工厂。</p>
 *
 * <pre>{@code
 * GraphNode hi = GraphNode.of("hi");                       // 分支用预定义节点
 * GraphNode lo = GraphNode.of("lo");
 *
 * AgentGraph graph = new AgentGraph(agent)
 *         .start()                                                 // 固定节点：入口（装载用户输入）
 *         .node("search")                                          // 流程节点：自定义 key，默认 agent
 *         .node("summary", agent2)                                 // 流程节点：指定执行 agent
 *         .condition(c -> c.when(ctx -> quality(ctx) > 60)         // 意图节点：与 node 同级
 *                 .then(hi).otherwise("summary"))                  // 分支：节点实例或已声明 key
 *         .parallel(p -> p.branch("search").branch("summary"))     // 并行意图：分支按 key 引用主链节点
 *         .loop(l -> l.whileCtx(ctx -> ctx.current("round") < 3).body(lo))   // 循环意图
 *         .human(h -> h.prompt("是否发布？")                         // 人工干预意图
 *                 .approve(hi).reject(lo))
 *         .autopilot(a -> a.model("openai:fast")
 *                 .input("question").output("report"))             // 自主编排意图
 *         .end("report");                                          // 固定节点：出口
 *
 * String result = graph.execute().input("问题").output();
 * }</pre>
 *
 * <p>链路最终内容在 end 收口时记录于输出键。输出与 Agent 单次调用同一规范（四种终结互斥）：{@code output()}（文本，不指定格式时的默认）、
 * {@code output(Class)}（JSON，指定了才输出 JSON）、{@code output(AgentFileRef)}（结果文本直接写入文件）、
 * {@code stream().subscribe(...).output()}（流式事件）。</p>
 */
public final class AgentGraph {

    private final Agent agent;               // 图默认 agent（null = 默认执行体是子图）
    private final AgentGraph defaultGraph;   // 图默认执行体为子图（与 agent 互斥）
    private final String name;
    private final List<WorkflowStep> steps = new ArrayList<>();
    /** 节点 key 注册表：图内唯一，重复即报错。 */
    private final Set<String> usedKeys = new LinkedHashSet<>();
    /** 已挂载节点（按实例标识）：同一实例再次引用复用绑定。 */
    private final Map<GraphNode, GraphNode> attachedNodes = new IdentityHashMap<>();
    /** 已声明 key → 绑定节点：意图分支按 key 引用时复用同一绑定。 */
    private final Map<String, GraphNode> nodesByKey = new LinkedHashMap<>();
    /** 前向引用的分支占位步骤：end() 收口时统一解析（引用的 key 必须已声明）。 */
    private final List<KeyRefStep> pendingRefs = new ArrayList<>();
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
        this(agent, null, name);
    }

    /** 子图构造：图默认执行体为另一个 {@link AgentGraph}——流程节点缺省 agent 时由子图执行。 */
    public AgentGraph(AgentGraph defaultGraph) {
        this(null, defaultGraph, null);
    }

    /** 子图构造带名。意图节点需要真实 Agent，本形态下声明意图会报错。 */
    public AgentGraph(AgentGraph defaultGraph, String name) {
        this(null, defaultGraph, name);
    }

    private AgentGraph(Agent agent, AgentGraph defaultGraph, String name) {
        if (agent == null && defaultGraph == null) {
            throw new IllegalArgumentException("AgentGraph 需要默认 agent 或默认子图");
        }
        this.agent = agent;
        this.defaultGraph = defaultGraph;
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
        resolvePendingRefs();   // 定义收口：前向引用的分支 key 在此解析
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

    /** 流程节点：默认 key、指定执行子图——凡能用 agent 的节点位，同样能用 {@link AgentGraph}。 */
    public AgentGraph node(AgentGraph subgraph) {
        checkDefining();
        steps.add(attach(GraphNode.of(subgraph)).boundStep());
        return this;
    }

    /** 流程节点：自定义 key + 指定执行子图（全新上下文执行，输出继续下抛）。 */
    public AgentGraph node(String key, AgentGraph subgraph) {
        checkDefining();
        steps.add(attach(GraphNode.of(key, subgraph)).boundStep());
        return this;
    }

    /**
     * 流程节点：引用预定义 {@link GraphNode}（多处引用复用绑定）。意图不经此声明——
     * 七类意图是 {@code condition} 等同名链上方法，与 {@code node} 同级。
     */
    public AgentGraph node(GraphNode predefined) {
        checkDefining();
        if (predefined == null) {
            throw new IllegalArgumentException("引用节点不能为空");
        }
        steps.add(attach(predefined).boundStep());
        return this;
    }

    // ------------------------------------------------------------ 意图节点（与 node 同级，直接写在链上）

    /** 条件意图节点：条件成立走 then 分支，否则走 otherwise 分支（缺省跳过）。 */
    public AgentGraph condition(Function<ConditionIntent, ConditionIntent> spec) {
        return intent(spec, ConditionIntent::new, "condition");
    }

    /** 并行意图节点：全部分支并行异步执行，完成后汇聚推进。 */
    public AgentGraph parallel(Function<ParallelIntent, ParallelIntent> spec) {
        return intent(spec, ParallelIntent::new, "parallel");
    }

    /** 循环意图节点：条件成立反复执行 body，直至条件不成立或达到轮数上限。 */
    public AgentGraph loop(Function<LoopIntent, LoopIntent> spec) {
        return intent(spec, LoopIntent::new, "loop");
    }

    /** 人工干预意图节点：暂停等待人工信号，批准走 approve 分支，驳回走 reject 分支。 */
    public AgentGraph human(Function<HumanIntent, HumanIntent> spec) {
        return intent(spec, HumanIntent::new, "human");
    }

    /**
     * 自主编排意图节点：制定标准 → 拆解 → 执行 → 核验 → 推进，循环至标准全部满足后整合出最终结果
     * （完成判定权在代码）；节点输出即最终结果本身，随链路下抛。
     */
    public AgentGraph autopilot(Function<AutopilotIntent, AutopilotIntent> spec) {
        return intent(spec, AutopilotIntent::new, "autopilot");
    }

    /** AI 门禁意图节点：门禁模型判定执行结果，未达标按反馈改进重试。 */
    public AgentGraph aiGate(Function<AiGateIntent, AiGateIntent> spec) {
        return intent(spec, AiGateIntent::new, "aiGate");
    }

    /** 裁判对抗意图节点：甲方乙方交替出方案，裁判对比判定，任一方达标即收敛。 */
    public AgentGraph judgeAdversarial(Function<JudgeAdversarialIntent, JudgeAdversarialIntent> spec) {
        return intent(spec, JudgeAdversarialIntent::new, "judgeAdversarial");
    }

    /** 意图节点统一接入：构建意图声明 → 作为流程节点挂载到主链。意图需要真实 Agent，子图默认执行体下不可用。 */
    private <T extends com.agent.workflow.intent.IntentSpec> AgentGraph intent(
            Function<T, T> spec, Supplier<T> create, String autoPrefix) {
        checkDefining();
        if (agent == null) {
            throw new IllegalStateException("意图节点需要图默认 Agent（new AgentGraph(agent)）；当前图默认执行体是子图");
        }
        steps.add(attach(GraphNode.intent(spec.apply(create.get()), autoPrefix)).boundStep());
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

    /** 内部：跑一次，返回输出键的值。子工作流引用（SubWorkflowStep）经此嵌套执行。 */
    public Object runOnce(Map<String, Object> inputs) {
        return runContext(inputs).get(outputKey);
    }

    /**
     * 内部：响应式执行一次已定义工作流（子图节点经此桥接，子图事件并入父链事件流，
     * 不阻塞占用 IO 线程）。ctx 须已装载输入键并把输入写入 flow；结束时做 end 收口
     * （最终内容记录于输出键），调用方经 {@code ctx.get(outputKey)} 读取。
     */
    public Flux<WorkflowEvent> runReactive(WorkflowContext ctx) {
        if (!ended || outputKey == null) {
            throw new IllegalStateException("子图定义未完成：必须以 .start(输入键) 开始、.end(输出键) 结尾");
        }
        return new WorkflowOrchestrator().run(stepEntry(), ctx)
                .doOnComplete(() -> ctx.put(outputKey, ctx.flow()));
    }

    /** 图默认 Agent；默认执行体为子图时抛出明确错误（意图节点与 JSON 纠偏都需要真实 Agent）。 */
    public Agent agentRef() {
        if (agent == null) {
            throw new IllegalStateException("图默认执行体是子图（new AgentGraph(subGraph)），没有可直接调用的 Agent；"
                    + "如需子图执行请用 .node(subGraph) 显式声明节点");
        }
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

    // ------------------------------------------------------------ key 注册与节点挂载

    /**
     * 挂载节点模板：首次挂载解析唯一 key 并绑定步骤；同一节点实例再次引用时
     * 复用已绑定的 key 与步骤（引用不是新声明，不占用新 key）。挂载后登记
     * key → 绑定节点，供意图分支按 key 引用。
     */
    private GraphNode attach(GraphNode node) {
        GraphNode bound = attachedNodes.get(node);
        if (bound != null) {
            return bound;
        }
        bound = node.bind(registerKey(node.customKey(), node.autoPrefix()), this, binder());
        attachedNodes.put(node, bound);
        nodesByKey.put(bound.key(), bound);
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

    /** 意图内部分支的挂载器：节点实例挂载绑定；key 引用已声明节点，未声明的先占位待 end 收口解析。 */
    private NodeBinder binder() {
        return new NodeBinder() {
            @Override
            public WorkflowStep bind(GraphNode node) {
                return attach(node).boundStep();
            }

            @Override
            public WorkflowStep bind(String key) {
                GraphNode bound = nodesByKey.get(key);
                if (bound != null) {
                    return bound.boundStep();
                }
                KeyRefStep pending = new KeyRefStep(key);
                pendingRefs.add(pending);
                return pending;
            }
        };
    }

    /** 前向引用在此收口：全部占位必须解析到已声明节点，否则定义失败。 */
    private void resolvePendingRefs() {
        for (KeyRefStep ref : pendingRefs) {
            ref.resolve(nodesByKey);
        }
        pendingRefs.clear();
    }

    /**
     * 分支按 key 引用的占位步骤：定义期占位，end() 收口时解析到被引用节点的绑定步骤，
     * 执行期原样透传（与直接引用同一绑定）。
     */
    private static final class KeyRefStep implements WorkflowStep {
        private final String key;
        private WorkflowStep delegate;

        private KeyRefStep(String key) {
            this.key = key;
        }

        void resolve(Map<String, GraphNode> registry) {
            GraphNode bound = registry.get(key);
            if (bound == null) {
                throw new IllegalArgumentException(
                        "分支引用的节点 key 未声明: " + key + "（须在图内经 .node(key, ...) 声明）");
            }
            this.delegate = bound.boundStep();
        }

        @Override
        public String name() {
            return delegate.name();
        }

        @Override
        public Flux<WorkflowEvent> execute(WorkflowContext ctx) {
            return delegate.execute(ctx);
        }
    }

    private void checkDefining() {
        if (ended) {
            throw new IllegalStateException("工作流已以 .end() 完成定义，不能再修改");
        }
    }
}
