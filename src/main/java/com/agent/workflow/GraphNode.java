package com.agent.workflow;

import com.agent.Agent;

/**
 * 流程节点：本质是一次直接可调用的 agent——节点的行为固定为
 * 「取链路当前内容 → 交给本节点的 agent（{@code agent.chat(内容)}）→ agent 返回的内容继续随链路下抛」。
 *
 * <p>定义即一个 key 加一个 agent：key 图内唯一（重复报错），缺省由图自动分配不重复的
 * {@code node-N}；agent 可不填，缺省用图默认 agent。节点即模板：同一实例可在多处
 * （含意图分支）引用，引用复用同一绑定，不重复占 key。</p>
 *
 * <p>意图节点不在此声明：七类意图（{@code condition} 等）是 {@link AgentGraph} 链上的
 * 编排方法，与 {@code node} 同级直接写在链上；意图内部分支是流程节点，可传本类预定义
 * 实例，也可按 key 引用图内已声明节点。</p>
 *
 * <pre>{@code
 * GraphNode summary = GraphNode.of("summary", agent2);   // key + agent（agent 缺省用默认）
 * graph.start()
 *      .node("search")            // 节点一：默认 agent 处理流转内容
 *      .node(summary)             // 节点二：预定义节点（agent2 执行）
 *      .condition(c -> c.when(条件).then(hiNode).otherwise("summary"))   // 分支：实例或已声明 key
 *      .end();                    // 输出链路最终内容（记录于默认键 answer）
 * }</pre>
 */
public final class GraphNode {

    private enum Kind { AGENT, STEP, INTENT }

    private final Kind kind;
    private final String key;                            // null = 自动分配（INTENT 存自动前缀）
    private final Agent agent;                           // AGENT：null = 图默认
    private final AgentGraph subgraph;                   // AGENT：非 null = 由子图执行（与 agent 互斥）
    private final WorkflowStep step;                     // STEP（内部测试/扩展用）
    private final com.agent.workflow.intent.IntentSpec intent;   // INTENT

    private GraphNode(Kind kind, String key, Agent agent, AgentGraph subgraph, WorkflowStep step,
                      com.agent.workflow.intent.IntentSpec intent) {
        this.kind = kind;
        this.key = key;
        this.agent = agent;
        this.subgraph = subgraph;
        this.step = step;
        this.intent = intent;
    }

    // ------------------------------------------------------------ 流程节点（key + agent/子图）

    /** 流程节点：默认 key（自动分配）、图默认 agent。 */
    public static GraphNode of() {
        return of(null, (Agent) null);
    }

    /** 流程节点：自定义 key、图默认 agent。 */
    public static GraphNode of(String key) {
        return of(key, (Agent) null);
    }

    /** 流程节点：默认 key、指定执行 agent。 */
    public static GraphNode of(Agent agent) {
        return of(null, agent);
    }

    /** 流程节点：自定义 key + 指定执行 agent。 */
    public static GraphNode of(String key, Agent agent) {
        return new GraphNode(Kind.AGENT, key, agent, null, null, null);
    }

    /** 流程节点：默认 key、指定执行子图——凡能用 agent 的节点位，同样能用 {@link AgentGraph}。 */
    public static GraphNode of(AgentGraph subgraph) {
        return of(null, subgraph);
    }

    /** 流程节点：自定义 key + 指定执行子图（全新上下文执行，输出继续下抛）。 */
    public static GraphNode of(String key, AgentGraph subgraph) {
        if (subgraph == null) {
            throw new IllegalArgumentException("子图节点不能为空");
        }
        return new GraphNode(Kind.AGENT, key, null, subgraph, null, null);
    }

    // ------------------------------------------------------------ 意图节点（由 AgentGraph 链上方法构建）

    /** 意图节点构建（AgentGraph 的 condition/parallel 等链上方法经此接入，包内可见）。 */
    static GraphNode intent(com.agent.workflow.intent.IntentSpec spec, String autoPrefix) {
        return new GraphNode(Kind.INTENT, autoPrefix, null, null, null, spec);
    }

    /** 自定义步骤节点（包内/测试扩展用，公开 API 只暴露 key + agent 形态）。 */
    static GraphNode step(String key, WorkflowStep step) {
        if (step == null) {
            throw new IllegalArgumentException("节点 " + (key == null ? "(自动key)" : key) + " 缺少执行步骤");
        }
        return new GraphNode(Kind.STEP, key, null, null, step, null);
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
     * 流程节点绑定为「当前内容 → 节点 agent/子图 → 返回值下抛」；意图节点构建其编排步骤。
     */
    GraphNode bind(String resolvedKey, AgentGraph owner,
                   com.agent.workflow.intent.NodeBinder binder) {
        WorkflowStep bound = switch (kind) {
            case AGENT -> subgraph != null
                    ? new com.agent.workflow.steps.SubWorkflowStep(subgraph, resolvedKey)
                    : new com.agent.workflow.steps.AgentNodeStep(
                            agent != null ? agent : owner.agentRef(), resolvedKey);
            case STEP -> step;
            case INTENT -> intent.buildStep(resolvedKey, owner.agentRef(), binder);
        };
        return new GraphNode(kind, resolvedKey, null, null, bound, null);
    }

    WorkflowStep boundStep() {
        return step;
    }

    /** 节点 key（未挂载前为自定义 key 或 null，挂载后为解析后的唯一 key）。 */
    public String key() {
        return key;
    }
}
