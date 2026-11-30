package com.agent.workflow.steps;

import com.agent.Agent;
import com.agent.contract.ChatEvent;
import com.agent.output.Conversation;
import com.agent.workflow.WorkflowContext;
import com.agent.workflow.WorkflowEvent;
import com.agent.workflow.WorkflowStep;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.function.Function;

/**
 * Agent 流转节点：把链路当前内容交给节点对应的 agent（{@code agent.chat(内容).write()}），
 * agent 返回的内容写 {@code output.<key>} 并继续随链路下抛。
 * token 以 ModelEvent 透传（供流式终结订阅）。
 */
public final class AgentNodeStep implements WorkflowStep {

    private final Agent agent;
    private final String key;
    /** 模型调用钩子：null 走生产路径；测试注入脚本化响应。 */
    private final Function<String, String> call;

    /** 生产构造：节点 agent 处理流转内容。 */
    public AgentNodeStep(Agent agent, String key) {
        this(agent, key, null);
    }

    AgentNodeStep(Agent agent, String key, Function<String, String> call) {
        this.agent = agent;
        this.key = key;
        this.call = call;
    }

    @Override
    public String name() {
        return key;
    }

    @Override
    public Flux<WorkflowEvent> execute(WorkflowContext ctx) {
        String input = String.valueOf(ctx.flow());
        if (call != null) {
            return Mono.fromCallable(() -> {
                        record(ctx, call.apply(input));
                        return (WorkflowEvent) new WorkflowEvent.StepCompleted(key, ctx.flow());
                    })
                    .subscribeOn(com.agent.util.SdkSchedulers.io())
                    .flux();
        }
        StringBuilder content = new StringBuilder();
        Conversation conversation = agent.chat(input);
        return conversation.agent().executeEvents(conversation, true)
                .doOnNext(e -> {
                    if (e instanceof ChatEvent.TokenEvent t) {
                        content.append(t.delta() == null ? "" : t.delta());
                    }
                })
                .map(e -> (WorkflowEvent) new WorkflowEvent.ModelEvent(key, e))
                .doOnComplete(() -> record(ctx, content.toString()));
    }

    private void record(WorkflowContext ctx, String text) {
        ctx.put("output." + key, text);
        ctx.flow(text);
        ctx.addMessage("[" + key + "] " + text);
    }
}
