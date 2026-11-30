package com.agent.workflow.intent;

import com.agent.workflow.WorkflowContext;
import com.agent.workflow.WorkflowStep;

/**
 * 意图节点公共工具：无操作空节点。包内可见。
 */
final class Intents {

    private Intents() {
    }

    /** 空节点：条件分支缺省时跳过（不产出）。 */
    static WorkflowStep noop(String name) {
        return new WorkflowStep() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public reactor.core.publisher.Flux<com.agent.workflow.WorkflowEvent> execute(WorkflowContext ctx) {
                return reactor.core.publisher.Flux.empty();
            }
        };
    }
}
