package com.agent.workflow.intent;

import com.agent.workflow.GraphNode;
import com.agent.workflow.WorkflowContext;
import com.agent.workflow.WorkflowStep;
import com.agent.workflow.steps.LoopStep;

import java.util.function.Predicate;

/**
 * 循环意图节点：条件成立时反复执行 body 节点，直至条件不成立或达到轮数上限。
 * 循环体传流程节点（{@link GraphNode}）或图内已声明节点的 key（字符串引用）。
 *
 * <pre>{@code
 * graph.loop(l -> l
 *         .whileCtx(ctx -> ctx.current("round") < 3)
 *         .body(polishNode));         // 或 .body("polish")（主链已声明节点的 key）
 * }</pre>
 */
public final class LoopIntent implements IntentSpec {

    /** 轮数上限缺省值。 */
    public static final int DEFAULT_MAX_ITERATIONS = 10;

    private String key;
    private Predicate<WorkflowContext> condition;
    private Object bodyBranch;      // GraphNode 或已声明节点 key（String）
    private int maxIterations = DEFAULT_MAX_ITERATIONS;

    /** 自定义节点 key（缺省自动分配 loop-N）。 */
    public LoopIntent key(String key) {
        this.key = key;
        return this;
    }

    /** 循环条件（必填）：返回 true 继续执行 body。 */
    public LoopIntent whileCtx(Predicate<WorkflowContext> condition) {
        this.condition = condition;
        return this;
    }

    /** 循环体（必填）：传流程节点。 */
    public LoopIntent body(GraphNode node) {
        this.bodyBranch = node;
        return this;
    }

    /** 循环体（必填）：传图内已声明节点的 key。 */
    public LoopIntent body(String nodeKey) {
        this.bodyBranch = Intents.branchKey(nodeKey, "body");
        return this;
    }

    /** 轮数上限（防失控），缺省 {@value DEFAULT_MAX_ITERATIONS}。 */
    public LoopIntent maxIterations(int maxIterations) {
        this.maxIterations = maxIterations;
        return this;
    }

    @Override
    public WorkflowStep buildStep(String resolvedKey, com.agent.Agent defaultAgent, NodeBinder binder) {
        if (condition == null) {
            throw new IllegalArgumentException("循环意图节点 " + resolvedKey + " 缺少条件（.whileCtx(...)）");
        }
        WorkflowStep bodyStep = Intents.bindRef(bodyBranch, binder);
        if (bodyStep == null) {
            throw new IllegalArgumentException("循环意图节点 " + resolvedKey + " 缺少循环体（.body(...)）");
        }
        return new LoopStep(condition, bodyStep, Math.max(1, maxIterations));
    }

    @Override
    public String customKey() {
        return key;
    }
}
