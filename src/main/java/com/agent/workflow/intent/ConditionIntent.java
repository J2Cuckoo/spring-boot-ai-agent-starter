package com.agent.workflow.intent;

import com.agent.workflow.GraphNode;
import com.agent.workflow.WorkflowContext;
import com.agent.workflow.WorkflowStep;
import com.agent.workflow.steps.ConditionStep;

import java.util.function.Predicate;

/**
 * 条件意图节点：条件成立走 then 节点，否则走 otherwise 节点（缺省跳过）。
 * 分支传流程节点（{@link GraphNode} 预定义引用）或图内已声明节点的 key（字符串引用）。
 *
 * <pre>{@code
 * graph.condition(c -> c
 *         .when(ctx -> (int) ctx.get("score") >= 60)
 *         .then(passNode)             // 或 .then("pass")（主链已声明节点的 key）
 *         .otherwise(retryNode));
 * }</pre>
 */
public final class ConditionIntent implements IntentSpec {

    private String key;
    private Predicate<WorkflowContext> condition;
    private Object thenBranch;      // GraphNode 或已声明节点 key（String）
    private Object elseBranch;      // 同上，null 缺省跳过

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

    /** 成立分支（必填）：传流程节点。 */
    public ConditionIntent then(GraphNode node) {
        this.thenBranch = node;
        return this;
    }

    /** 成立分支（必填）：传图内已声明节点的 key。 */
    public ConditionIntent then(String nodeKey) {
        this.thenBranch = Intents.branchKey(nodeKey, "then");
        return this;
    }

    /** 不成立分支（缺省跳过）：传流程节点。 */
    public ConditionIntent otherwise(GraphNode node) {
        this.elseBranch = node;
        return this;
    }

    /** 不成立分支（缺省跳过）：传图内已声明节点的 key。 */
    public ConditionIntent otherwise(String nodeKey) {
        this.elseBranch = Intents.branchKey(nodeKey, "otherwise");
        return this;
    }

    @Override
    public WorkflowStep buildStep(String resolvedKey, com.agent.Agent defaultAgent, NodeBinder binder) {
        if (condition == null) {
            throw new IllegalArgumentException("条件意图节点 " + resolvedKey + " 缺少条件（.when(...)）");
        }
        WorkflowStep thenStep = Intents.bindRef(thenBranch, binder);
        if (thenStep == null) {
            throw new IllegalArgumentException("条件意图节点 " + resolvedKey + " 缺少成立分支（.then(...)）");
        }
        WorkflowStep elseStep = elseBranch == null
                ? Intents.noop(resolvedKey + "-otherwise")
                : Intents.bindRef(elseBranch, binder);
        return new ConditionStep(condition, thenStep, elseStep);
    }

    @Override
    public String customKey() {
        return key;
    }
}
