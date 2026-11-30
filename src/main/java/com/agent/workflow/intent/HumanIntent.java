package com.agent.workflow.intent;

import com.agent.workflow.GraphNode;
import com.agent.workflow.WorkflowStep;
import com.agent.workflow.steps.HumanInterventionStep;

/**
 * 人工干预意图节点：暂停等待人工信号，批准走 approve 节点，驳回走 reject 节点。
 * 分支直接传流程节点（{@link GraphNode}）。
 *
 * <pre>{@code
 * graph.human(h -> h
 *         .prompt("是否发布？")
 *         .approve(publishNode)
 *         .reject(rollbackNode));
 * }</pre>
 */
public final class HumanIntent implements IntentSpec {

    private String key;
    private String prompt;
    private GraphNode approveNode;
    private GraphNode rejectNode;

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

    /** 批准分支节点（必填）。 */
    public HumanIntent approve(GraphNode node) {
        this.approveNode = node;
        return this;
    }

    /** 驳回分支节点（必填）。 */
    public HumanIntent reject(GraphNode node) {
        this.rejectNode = node;
        return this;
    }

    @Override
    public WorkflowStep buildStep(String resolvedKey, com.agent.Agent defaultAgent, NodeBinder binder) {
        if (prompt == null || prompt.isBlank()) {
            throw new IllegalArgumentException("人工干预节点 " + resolvedKey + " 缺少提示（.prompt(...)）");
        }
        if (approveNode == null) {
            throw new IllegalArgumentException("人工干预节点 " + resolvedKey + " 缺少批准分支（.approve(...)）");
        }
        if (rejectNode == null) {
            throw new IllegalArgumentException("人工干预节点 " + resolvedKey + " 缺少驳回分支（.reject(...)）");
        }
        return new HumanInterventionStep(prompt, binder.bind(approveNode), binder.bind(rejectNode));
    }

    @Override
    public String customKey() {
        return key;
    }
}
