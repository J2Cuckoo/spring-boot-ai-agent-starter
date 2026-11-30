package com.agent.workflow.intent;

import com.agent.workflow.GraphNode;
import com.agent.workflow.WorkflowStep;

/**
 * 节点挂载器：把节点模板绑定到图（解析图内唯一 key、构建执行步骤）。由 AgentGraph 提供，
 * 意图节点构建内部分支时使用。
 */
public interface NodeBinder {

    WorkflowStep bind(GraphNode node);
}
