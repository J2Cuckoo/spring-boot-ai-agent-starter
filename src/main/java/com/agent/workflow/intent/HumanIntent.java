package com.agent.workflow.intent;

import com.agent.workflow.GraphNode;
import com.agent.workflow.WorkflowStep;
import com.agent.workflow.steps.HumanInterventionStep;

/**
 * 人工干预意图节点：暂停等待人工信号，批准走 approve 节点，驳回走 reject 节点。
 * 分支传流程节点（{@link GraphNode}）或图内已声明节点的 key（字符串引用）。
 *
 * <pre>{@code
 * graph.human(h -> h
 *         .prompt("是否发布？")
 *         .approve(publishNode)       // 或 .approve("publish")（主链已声明节点的 key）
 *         .reject(rollbackNode));
 * }</pre>
 */
public final class HumanIntent implements IntentSpec {

    private String key;
    private String prompt;
    private Object approveBranch;   // GraphNode 或已声明节点 key（String）
    private Object rejectBranch;    // 同上

    /** 自定义节点 key（缺省自动分配 human-N）。 */
    public HumanIntent key(String key) {
        this.key = key;
        return this;
    }

    /** 干预提示（必填）。 */
    public HumanIntent prompt(String prompt) {
        this.prompt = prompt;
        return this;
    }

    /** 批准分支（必填）：传流程节点。 */
    public HumanIntent approve(GraphNode node) {
        this.approveBranch = node;
        return this;
    }

    /** 批准分支（必填）：传图内已声明节点的 key。 */
    public HumanIntent approve(String nodeKey) {
        this.approveBranch = Intents.branchKey(nodeKey, "approve");
        return this;
    }

    /** 驳回分支（必填）：传流程节点。 */
    public HumanIntent reject(GraphNode node) {
        this.rejectBranch = node;
        return this;
    }

    /** 驳回分支（必填）：传图内已声明节点的 key。 */
    public HumanIntent reject(String nodeKey) {
        this.rejectBranch = Intents.branchKey(nodeKey, "reject");
        return this;
    }

    @Override
    public WorkflowStep buildStep(String resolvedKey, com.agent.Agent defaultAgent, NodeBinder binder) {
        if (prompt == null || prompt.isBlank()) {
            throw new IllegalArgumentException("人工干预节点 " + resolvedKey + " 缺少提示（.prompt(...)）");
        }
        WorkflowStep approveStep = Intents.bindRef(approveBranch, binder);
        if (approveStep == null) {
            throw new IllegalArgumentException("人工干预节点 " + resolvedKey + " 缺少批准分支（.approve(...)）");
        }
        WorkflowStep rejectStep = Intents.bindRef(rejectBranch, binder);
        if (rejectStep == null) {
            throw new IllegalArgumentException("人工干预节点 " + resolvedKey + " 缺少驳回分支（.reject(...)）");
        }
        return new HumanInterventionStep(prompt, approveStep, rejectStep);
    }

    @Override
    public String customKey() {
        return key;
    }
}
