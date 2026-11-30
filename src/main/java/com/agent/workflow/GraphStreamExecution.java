package com.agent.workflow;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * 工作流流式终结阶段：{@code graph.execute().input(...).stream().subscribe(回调).output()}。
 * subscribe 声明在 stream 之后、output 之前；output 阻塞至事件流消费完毕，返回 end 声明的输出值。
 */
public final class GraphStreamExecution {

    private static final Logger log = LoggerFactory.getLogger(GraphStreamExecution.class);

    private final AgentGraph graph;
    private final Map<String, Object> inputs;
    private final List<Consumer<WorkflowEvent>> callbacks = new CopyOnWriteArrayList<>();
    private Consumer<Throwable> errorCallback;
    private Runnable completeCallback;

    GraphStreamExecution(AgentGraph graph, Map<String, Object> inputs) {
        this.graph = graph;
        this.inputs = inputs;
    }

    /** 订阅工作流事件（节点生命周期、迭代进度、模型事件透传）。 */
    public GraphStreamExecution subscribe(Consumer<WorkflowEvent> onEvent) {
        if (onEvent != null) {
            callbacks.add(onEvent);
        }
        return this;
    }

    /** 订阅工作流事件与错误/完成回调。 */
    public GraphStreamExecution subscribe(Consumer<WorkflowEvent> onEvent,
                                          Consumer<Throwable> onError, Runnable onComplete) {
        subscribe(onEvent);
        this.errorCallback = onError;
        this.completeCallback = onComplete;
        return this;
    }

    /** 流式执行：事件逐个分发回调，阻塞至完成，返回 end 声明的输出键的值。 */
    @SuppressWarnings("unchecked")
    public <T> T output() {
        if (!inputs.containsKey(graph.inputKey())) {
            throw new IllegalStateException("缺少输入 " + graph.inputKey()
                    + "（定义时 .start(\"" + graph.inputKey() + "\") 声明，执行时用 .input(...) 提供）");
        }
        WorkflowContext ctx = new WorkflowContext();
        inputs.forEach(ctx::put);
        WorkflowStep entry = graph.stepEntry();
        // 回调切到 IO 池分发并隔离异常：回调抛错/阻塞不影响工作流推进与事件源线程
        Flux<WorkflowEvent> flow = new WorkflowOrchestrator().run(entry, ctx)
                .publishOn(com.agent.util.SdkSchedulers.io());
        for (Consumer<WorkflowEvent> callback : callbacks) {
            flow = flow.doOnNext(e -> {
                try {
                    callback.accept(e);
                } catch (Exception ex) {
                    log.warn("流式订阅回调异常（已跳过）: {}", ex.getMessage());
                }
            });
        }
        if (errorCallback != null) {
            flow = flow.doOnError(errorCallback);
        }
        if (completeCallback != null) {
            flow = flow.doOnComplete(completeCallback::run);
        }
        flow.blockLast();
        Object out = ctx.flow();          // end 收口：最终内容记录于输出键
        ctx.put(graph.outputKey(), out);
        return (T) out;
    }
}
