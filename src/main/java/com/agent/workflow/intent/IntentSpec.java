package com.agent.workflow.intent;

import com.agent.Agent;
import com.agent.workflow.WorkflowStep;

/**
 * 意图声明契约：意图节点接受的与返回的都是流程节点——分支经 {@link NodeBinder} 挂载为流程节点，
 * 意图自身也经 {@link com.agent.workflow.GraphNode} 工厂（如 {@code GraphNode.condition(...)}）
 * 构建为流程节点接入编排。
 */
public interface IntentSpec {

    /** 构建执行步骤（挂载期调用：resolvedKey 为图内唯一 key）。 */
    WorkflowStep buildStep(String resolvedKey, Agent defaultAgent, NodeBinder binder);

    /** 自定义 key（null 表示由图自动分配）。 */
    String customKey();
}
