package com.agent.workflow;

import com.agent.Agent;

import java.util.function.Function;

/**
 * 流程节点：本质是一次直接可调用的 agent——节点的行为固定为
 * 「取链路当前内容 → 交给本节点的 agent（{@code agent.chat(内容)}）→ agent 返回的内容继续随链路下抛」。
 *
 * <p>定义即一个 key 加一个 agent：key 图内唯一（重复报错），缺省由图自动分配不重复的
 * {@code node-N}；agent 可不填，缺省用图默认 agent。节点即模板：同一实例可在多处
 * （含意图分支）引用，引用复用同一绑定，不重复占 key。</p>
 *
 * <p>意图节点也是流程节点：七类意图工厂（{@code condition} 等七类）接受与返回的都是
 * {@code GraphNode}。</p>
 *
 * <pre>{@code
 * GraphNode summary = GraphNode.of("summary", agent2);   // key + agent（agent 缺省用默认）
 * graph.start()
 *      .node("search")            // 节点一：默认 agent 处理流转内容
 *      .node(summary)             // 节点二：预定义节点（agent2 执行）
 *      .node(GraphNode.condition(c -> c.when(条件).then(hiNode).otherwise(loNode)))
 *      .end();                    // 输出链路最终内容（记录于默认键 answer）
 * }</pre>
 */
public final class GraphNode {

    private enum Kind { AGENT, STEP, INTENT }

    private final Kind kind;
    private final String key;                            // null = 自动分配（INTENT 存自动前缀）
    private final Agent agent;                           // AGENT：null = 图默认
    private final WorkflowStep step;                     // STEP（内部测试/扩展用）
    private final com.agent.workflow.intent.IntentSpec intent;   // INTENT

    private GraphNode(Kind kind, String key, Agent agent, WorkflowStep step,
                      com.agent.workflow.intent.IntentSpec intent) {
        this.kind = kind;
        this.key = key;
        this.agent = agent;
        this.step = step;
        this.intent = intent;
    }

    // ------------------------------------------------------------ 流程节点（key + agent）

    /** 流程节点：默认 key（自动分配）、图默认 agent。 */
    public static GraphNode of() {
        return of(null, null);
    }

    /** 流程节点：自定义 key、图默认 agent。 */
    public static GraphNode of(String key) {
        return of(key, null);
    }

    /** 流程节点：默认 key、指定执行 agent。 */
    public static GraphNode of(Agent agent) {
        return of(null, agent);
    }

    /** 流程节点：自定义 key + 指定执行 agent。 */
    public static GraphNode of(String key, Agent agent) {
        return new GraphNode(Kind.AGENT, key, agent, null, null);
    }

    // ------------------------------------------------------------ 意图节点工厂（接受与返回都是流程节点）

    /** 条件意图节点：条件成立走 then 节点，否则走 otherwise 节点（缺省跳过）。 */
    public static GraphNode condition(
            Function<com.agent.workflow.intent.ConditionIntent, com.agent.workflow.intent.ConditionIntent> spec) {
        return intent(spec.apply(new com.agent.workflow.intent.ConditionIntent()), "condition");
    }

    /** 并行意图节点：全部分支并行异步执行，完成后汇聚推进。 */
    public static GraphNode parallel(
            Function<com.agent.workflow.intent.ParallelIntent, com.agent.workflow.intent.ParallelIntent> spec) {
        return intent(spec.apply(new com.agent.workflow.intent.ParallelIntent()), "parallel");
    }

    /** 循环意图节点：条件成立反复执行 body，直至条件不成立或达到轮数上限。 */
    public static GraphNode loop(
            Function<com.agent.workflow.intent.LoopIntent, com.agent.workflow.intent.LoopIntent> spec) {
        return intent(spec.apply(new com.agent.workflow.intent.LoopIntent()), "loop");
    }

    /** 人工干预意图节点：暂停等待人工信号，批准走 approve 节点，驳回走 reject 节点。 */
    public static GraphNode human(
            Function<com.agent.workflow.intent.HumanIntent, com.agent.workflow.intent.HumanIntent> spec) {
        return intent(spec.apply(new com.agent.workflow.intent.HumanIntent()), "human");
    }

    /** 自主编排意图节点：「拆解 → 执行 → 核验 → 推进」循环（完成判定权在代码）。 */
    public static GraphNode autopilot(
            Function<com.agent.workflow.intent.AutopilotIntent, com.agent.workflow.intent.AutopilotIntent> spec) {
        return intent(spec.apply(new com.agent.workflow.intent.AutopilotIntent()), "autopilot");
    }

    /** AI 门禁意图节点：门禁模型判定执行结果，未达标按反馈改进重试。 */
    public static GraphNode aiGate(
            Function<com.agent.workflow.intent.AiGateIntent, com.agent.workflow.intent.AiGateIntent> spec) {
        return intent(spec.apply(new com.agent.workflow.intent.AiGateIntent()), "aiGate");
    }

    /** 裁判对抗意图节点：甲方乙方交替出方案，裁判对比判定，任一方达标即收敛。 */
    public static GraphNode judgeAdversarial(
            Function<com.agent.workflow.intent.JudgeAdversarialIntent, com.agent.workflow.intent.JudgeAdversarialIntent> spec) {
        return intent(spec.apply(new com.agent.workflow.intent.JudgeAdversarialIntent()), "judgeAdversarial");
    }

    private static GraphNode intent(com.agent.workflow.intent.IntentSpec spec, String autoPrefix) {
        return new GraphNode(Kind.INTENT, autoPrefix, null, null, spec);
    }

    /** 自定义步骤节点（包内/测试扩展用，公开 API 只暴露 key + agent 形态）。 */
    static GraphNode step(String key, WorkflowStep step) {
        if (step == null) {
            throw new IllegalArgumentException("节点 " + (key == null ? "(自动key)" : key) + " 缺少执行步骤");
        }
        return new GraphNode(Kind.STEP, key, null, step, null);
    }

    String customKey() {
        return kind == Kind.INTENT ? intent.customKey() : key;
    }

    /** 自动 key 前缀（INTENT 为意图名，其余为 node）。 */
    String autoPrefix() {
        return kind == Kind.INTENT ? key : "node";
    }

    /**
     * 挂载到图：解析唯一 key 并绑定执行步骤。
     * 流程节点绑定为「当前内容 → 节点 agent → 返回值下抛」；意图节点构建其编排步骤。
     */
    GraphNode bind(String resolvedKey, Agent defaultAgent,
                   com.agent.workflow.intent.NodeBinder binder) {
        WorkflowStep bound = switch (kind) {
            case AGENT -> new com.agent.workflow.steps.AgentNodeStep(
                    agent != null ? agent : defaultAgent, resolvedKey);
            case STEP -> step;
            case INTENT -> intent.buildStep(resolvedKey, defaultAgent, binder);
        };
        return new GraphNode(kind, resolvedKey, null, bound, null);
    }

    WorkflowStep boundStep() {
        return step;
    }

    /** 节点 key（未挂载前为自定义 key 或 null，挂载后为解析后的唯一 key）。 */
    public String key() {
        return key;
    }
}
