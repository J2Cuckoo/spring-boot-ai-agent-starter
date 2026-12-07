package com.agent.workflow.steps;

import com.agent.workflow.WorkflowContext;
import com.agent.workflow.WorkflowEvent;
import com.agent.workflow.WorkflowStep;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.List;

/**
 * 顺序执行：串行推进，前序输出写入 {@code output.<step>} 供后续节点读取。
 * 包装层统一发 StepStarted / StepCompleted / StepFailed，节点自身只发领域事件。
 * 节点失败（含工作流取消）在发出 StepFailed 后把错误继续上抛：链路在此中断，调用方必须感知失败，
 * 后续节点不会拿着上一步的旧内容继续执行。
 */
public final class SequentialStep implements WorkflowStep {

    private final List<WorkflowStep> steps;

    public SequentialStep(List<WorkflowStep> steps) {
        this.steps = List.copyOf(steps);
    }

    @Override
    public String name() {
        return "sequential(" + steps.size() + ")";
    }

    @Override
    public Flux<WorkflowEvent> execute(WorkflowContext ctx) {
        List<Flux<WorkflowEvent>> fluxes = new ArrayList<>(steps.size());
        for (WorkflowStep step : steps) {
            fluxes.add(wrap(step, ctx));
        }
        return Flux.concat(fluxes);
    }

    /** 单节点包装：Started + 节点领域事件 + Completed（输出取 ctx）；失败先发 StepFailed 再上抛。 */
    public static Flux<WorkflowEvent> wrap(WorkflowStep step, WorkflowContext ctx) {
        return Flux.defer(() -> {
            if (ctx.isCancelled()) {
                return failed(step, new IllegalStateException("工作流已取消"));
            }
            return Flux.concat(
                    Flux.just(new WorkflowEvent.StepStarted(step.name())),
                    step.execute(ctx),
                    Mono.fromCallable(() -> new WorkflowEvent.StepCompleted(
                            step.name(), ctx.get("output." + step.name()))));
        }).onErrorResume(e -> failed(step, e));
    }

    /** 节点失败：订阅方先收到带原因的 StepFailed，随后收到错误信号。 */
    private static Flux<WorkflowEvent> failed(WorkflowStep step, Throwable error) {
        return Flux.concat(
                Flux.just(new WorkflowEvent.StepFailed(step.name(), error)),
                Flux.<WorkflowEvent>error(error));
    }
}
