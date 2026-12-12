package com.agent.workflow.steps;

import com.agent.Agent;
import com.agent.serialize.JacksonConfig;
import com.agent.workflow.WorkflowContext;
import com.agent.workflow.WorkflowEvent;
import com.agent.workflow.WorkflowStep;
import com.fasterxml.jackson.databind.JsonNode;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * AI 门禁：门禁模型先生成目标/研究方向，执行模型按指导产出，门禁模型判定，
 * 达标（score ≥ threshold 或 pass）放行，否则反馈微调循环，maxIterations 兜底。
 * 逐轮响应式推进：每轮模型调用独立调度到 IO 池，事件逐轮发射。
 */
public final class AiGateStep implements WorkflowStep {

    private static final String INSTRUCTION_PROMPT = """
            为执行方生成目标指令，含验收要点。只输出指令。""";

    private static final String WORKER_PROMPT = """
            指令：
            %s
            反馈（据此改进）：
            %s""";

    private static final String VERDICT_PROMPT = """
            判定结果是否达标。
            输出JSON：{"pass":true或false,"score":0到1的小数,"feedback":"改进建议"}
            指令：
            %s
            结果：
            %s""";

    private final Agent agent;
    private final String gatekeeper;    // provider:model
    private final String worker;        // provider:model
    private final double threshold;
    private final int maxIterations;
    private final String outputKey;

    public AiGateStep(Agent agent, String gatekeeper, String worker,
                      double threshold, int maxIterations, String outputKey) {
        this.agent = agent;
        this.gatekeeper = gatekeeper;
        this.worker = worker;
        this.threshold = threshold;
        this.maxIterations = Math.max(1, maxIterations);
        this.outputKey = outputKey == null ? "output.aiGate" : outputKey;
    }

    /** 模型用 {@link com.agent.model.ModelRef} 指定（null 用默认模型）。 */
    public AiGateStep(Agent agent, com.agent.model.ModelRef gatekeeper, com.agent.model.ModelRef worker,
                      double threshold, int maxIterations, String outputKey) {
        this(agent, gatekeeper == null ? null : gatekeeper.ref(),
                worker == null ? null : worker.ref(), threshold, maxIterations, outputKey);
    }

    @Override
    public String name() {
        return nodeName(outputKey);
    }

    @Override
    public Flux<WorkflowEvent> execute(WorkflowContext ctx) {
        AtomicReference<String> feedback = new AtomicReference<>("（无）");
        AtomicReference<String> result = new AtomicReference<>("");
        AtomicBoolean settled = new AtomicBoolean(false);
        return Mono.fromCallable(() -> call(agent, gatekeeper, INSTRUCTION_PROMPT))
                .subscribeOn(com.agent.util.SdkSchedulers.io())
                .flatMapMany(instruction -> Flux.range(1, maxIterations)
                        .concatMap(i -> Mono.fromCallable(() -> {
                                    String round = call(agent, worker,
                                            WORKER_PROMPT.formatted(instruction, feedback.get()));
                                    result.set(round);
                                    Verdict verdict = verdict(instruction, round);
                                    boolean pass = verdict.pass() || verdict.score() >= threshold;
                                    settled.set(pass);
                                    if (!pass) {
                                        feedback.set(verdict.feedback());
                                    }
                                    return (WorkflowEvent) new WorkflowEvent.Iteration(name(), i,
                                            "score=" + verdict.score() + (pass ? " 达标" : " 未达标"));
                                })
                                .subscribeOn(com.agent.util.SdkSchedulers.io()))
                        .takeUntil(e -> settled.get()))
                .doOnComplete(() -> record(ctx, result.get()));
    }

    private void record(WorkflowContext ctx, String result) {
        ctx.put(outputKey, result);
        ctx.addMessage(name() + "：" + result);
        ctx.flow(result);   // 结果作为链路流转内容继续下抛
    }

    private Verdict verdict(String instruction, String result) {
        String json = call(agent, gatekeeper, VERDICT_PROMPT.formatted(instruction, result));
        boolean pass = false;
        double score = 0;
        String feedback = "";
        try {
            String stripped = com.agent.output.Conversation.stripCodeFence(json);
            JsonNode node = JacksonConfig.mapper().readTree(stripped);
            pass = node.path("pass").asBoolean(false);
            score = node.path("score").asDouble(0);
            feedback = JacksonConfig.text(node.path("feedback"), "");
        } catch (Exception ignored) {
            feedback = "判定输出无法解析，原样返回：" + json;
        }
        return new Verdict(pass, score, feedback);
    }

    private record Verdict(boolean pass, double score, String feedback) {
    }

    private String call(Agent a, String model, String prompt) {
        return a.chat(prompt).using(model).write();
    }

    /** 节点名取自输出键（output.<key> → key），与 SequentialStep 的输出约定对齐。 */
    static String nodeName(String outputKey) {
        return outputKey.startsWith("output.") ? outputKey.substring("output.".length()) : outputKey;
    }
}
