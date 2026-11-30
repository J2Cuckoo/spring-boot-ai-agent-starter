package com.agent.workflow.intent;

import com.agent.workflow.GraphNode;
import com.agent.workflow.WorkflowContext;
import com.agent.workflow.WorkflowStep;

/**
 * 意图节点公共工具：无操作空节点与分支引用解析。包内可见。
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

    /**
     * 解析意图分支引用：流程节点（{@link GraphNode}）或图内已声明节点 key（String）二选一。
     * 两者都未设置返回 null（必填与否由调用方决定）。
     */
    static WorkflowStep bindRef(Object ref, NodeBinder binder) {
        if (ref instanceof GraphNode node) {
            return binder.bind(node);
        }
        if (ref instanceof String key) {
            return binder.bind(key);
        }
        return null;
    }

    /** 分支 key 规整：空白报错，其余 trim（供分支 key 重载在声明期即失败）。 */
    static String branchKey(String key, String branchName) {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("分支 " + branchName + " 的节点 key 不能为空");
        }
        return key.trim();
    }
}
