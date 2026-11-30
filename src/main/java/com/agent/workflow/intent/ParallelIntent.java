package com.agent.workflow.intent;

import com.agent.workflow.GraphNode;
import com.agent.workflow.WorkflowStep;
import com.agent.workflow.steps.ParallelStep;

import java.util.ArrayList;
import java.util.List;

/**
 * 并行意图节点：全部分支并行异步执行，完成后汇聚推进。
 * 分支传流程节点（{@link GraphNode}）或图内已声明节点的 key（字符串引用）。
 *
 * <pre>{@code
 * graph.parallel(p -> p
 *         .branch(enNode)             // 节点实例
 *         .branch("zh"));             // 或主链已声明节点的 key
 * }</pre>
 */
public final class ParallelIntent implements IntentSpec {

    private String key;
    private final List<Object> branches = new ArrayList<>();

    /** 自定义节点 key（缺省自动分配 parallel-N）。 */
    public ParallelIntent key(String key) {
        this.key = key;
        return this;
    }

    /** 并行分支（至少一个）：传流程节点。 */
    public ParallelIntent branch(GraphNode node) {
        if (node != null) {
            branches.add(node);
        }
        return this;
    }

    /** 并行分支（至少一个）：传图内已声明节点的 key。 */
    public ParallelIntent branch(String nodeKey) {
        branches.add(Intents.branchKey(nodeKey, "branch"));
        return this;
    }

    @Override
    public WorkflowStep buildStep(String resolvedKey, com.agent.Agent defaultAgent, NodeBinder binder) {
        if (branches.isEmpty()) {
            throw new IllegalArgumentException("并行意图节点 " + resolvedKey + " 至少需要一个分支（.branch(...)）");
        }
        List<WorkflowStep> steps = new ArrayList<>(branches.size());
        for (Object branch : branches) {
            steps.add(Intents.bindRef(branch, binder));
        }
        return new ParallelStep(steps);
    }

    @Override
    public String customKey() {
        return key;
    }
}
