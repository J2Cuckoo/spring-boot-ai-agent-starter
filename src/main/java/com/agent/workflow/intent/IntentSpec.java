package com.agent.workflow.intent;

import com.agent.Agent;
import com.agent.workflow.WorkflowStep;

/**
 * 意图声明契约：七类意图（condition / parallel / loop / human / autopilot / aiGate /
 * judgeAdversarial）经 {@link com.agent.workflow.AgentGraph} 的同名链上方法接入主控制
 * 链路（与 {@code node} 同级）；意图内部分支是流程节点，经 {@link NodeBinder} 挂载——
 * 可传预定义节点实例，也可按 key 引用图内已声明节点。
 */
public interface IntentSpec {

    /** 构建执行步骤（挂载期调用：resolvedKey 为图内唯一 key）。 */
    WorkflowStep buildStep(String resolvedKey, Agent defaultAgent, NodeBinder binder);

    /** 自定义 key（null 表示由图自动分配）。 */
    String customKey();
}
