package com.agent.workflow.intent;

import com.agent.workflow.GraphNode;
import com.agent.workflow.WorkflowContext;
import com.agent.workflow.WorkflowStep;
import com.agent.workflow.steps.ConditionStep;

import java.util.function.Predicate;

/**
 * 条件意图节点：条件成立走 then 节点，否则走 otherwise 节点（缺省跳过）。
 * 分支直接传流程节点（{@link GraphNode} 预定义引用）。
 *
 * <pre>{@code
 * graph.condition(c -> c
 *         .when(ctx -> (int) ctx.get("score") >= 60)
 *         .then(passNode)
 *         .otherwise(retryNode));
 * }</pre>
 */
public final class ConditionIntent implements IntentSpec {

    private String key;
    private Predicate<WorkflowContext> condition;
    private GraphNode thenNode;
    private GraphNode elseNode;

    /** 自定义节点 key（缺省自动分配 condition-N）。 */
    public ConditionIntent key(String key) {
        this.key = key;
        return this;
    }

    /** 分支条件（必填）。 */
    public ConditionIntent when(Predicate<WorkflowContext> condition) {
        this.condition = condition;
        return this;
    }

    /** 成立分支节点（必填）。 */
    public ConditionIntent then(GraphNode node) {
        this.thenNode = node;
        return this;
    }

    /** 不成立分支节点（缺省跳过）。 */
    public ConditionIntent otherwise(GraphNode node) {
        this.elseNode = node;
        return this;
    }

    @Override
    public WorkflowStep buildStep(String resolvedKey, com.agent.Agent defaultAgent, NodeBinder binder) {
        if (condition == null) {
            throw new IllegalArgumentException("条件意图节点 " + resolvedKey + " 缺少条件（.when(...)）");
        }
        if (thenNode == null) {
            throw new IllegalArgumentException("条件意图节点 " + resolvedKey + " 缺少成立分支（.then(...)）");
        }
        WorkflowStep thenStep = binder.bind(thenNode);
        WorkflowStep elseStep = elseNode == null
                ? Intents.noop(resolvedKey + "-otherwise")
                : binder.bind(elseNode);
        return new ConditionStep(condition, thenStep, elseStep);
    }

    @Override
    public String customKey() {
        return key;
    }
}
