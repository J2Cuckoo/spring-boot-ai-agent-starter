package com.agent.workflow.intent;

import com.agent.workflow.GraphNode;
import com.agent.workflow.WorkflowStep;

/**
 * 节点挂载器：由 AgentGraph 提供，意图节点构建内部分支时使用——分支既可传流程节点
 * （{@link GraphNode} 预定义引用），也可按 key 引用图内已声明节点（字符串引用，复用同一绑定）。
 */
public interface NodeBinder {

    /** 挂载节点模板（解析图内唯一 key、构建执行步骤）。 */
    WorkflowStep bind(GraphNode node);

    /** 按 key 引用图内已声明节点：复用其绑定，不新建节点、不重复占 key。 */
    WorkflowStep bind(String key);
}
