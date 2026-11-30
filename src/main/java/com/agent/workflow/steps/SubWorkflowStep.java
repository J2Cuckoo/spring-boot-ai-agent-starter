package com.agent.workflow.steps;

import com.agent.workflow.AgentGraph;
import com.agent.workflow.WorkflowContext;
import com.agent.workflow.WorkflowEvent;
import com.agent.workflow.WorkflowStep;
import reactor.core.publisher.Flux;

/**
 * 子工作流节点：把流转内容交给另一个 {@link AgentGraph} 执行。
 * 子图创建全新 WorkflowContext——状态完全隔离，仅交换一对输入/输出；
 * 事件并入父链事件流（可被流式终结订阅）。
 */
public final class SubWorkflowStep implements WorkflowStep {

    private final AgentGraph sub;
    private final String key;

    /** 生产构造：流转内容交给子图执行，输出写 {@code output.<key>} 并继续下抛。 */
    public SubWorkflowStep(AgentGraph sub, String key) {
        this.sub = sub;
        this.key = key;
    }

    @Override
    public String name() {
        return key;
    }

    @Override
    public Flux<WorkflowEvent> execute(WorkflowContext parentCtx) {
        return Flux.defer(() -> {
            Object in = parentCtx.flow();
            WorkflowContext subCtx = new WorkflowContext();
            subCtx.put(sub.inputKey(), in == null ? "" : in);
            subCtx.flow(in);
            return sub.runReactive(subCtx)
                    .doOnComplete(() -> {
                        Object out = subCtx.get(sub.outputKey());
                        parentCtx.put("output." + key, out);
                        parentCtx.flow(out);
                        parentCtx.addMessage("[" + key + "] " + out);
                    });
        });
    }
}
