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
 * 裁判对抗：裁判模型指定目标，两方执行模型从不同角度产出，裁判对比判定优缺点
 * 并同步给两方，双方整合后重新产出，循环到任意一方达标。
 * 逐轮响应式推进：每轮模型调用独立调度到 IO 池，事件逐轮发射。
 */
public final class JudgeAdversarialStep implements WorkflowStep {

    private static final String TARGET_PROMPT = """
            制定对抗目标与验收要求。只输出目标。""";

    private static final String SIDE_PROMPT = """
            目标：
            %s
            立场：%s
            反馈（据此改进）：
            %s
            只输出方案。""";

    private static final String JUDGE_PROMPT = """
            对比两方结果。
            输出JSON：{"passA":true或false,"passB":true或false,"prosA":"优点","consA":"缺点","prosB":"优点","consB":"缺点"}
            目标：
            %s
            甲方：
            %s
            乙方：
            %s""";

    private final Agent agent;
    private final String judge;
    private final String sideA;
    private final String sideB;
    private final int maxIterations;
    private final String outputKey;

    public JudgeAdversarialStep(Agent agent, String judge, String sideA, String sideB,
                                int maxIterations, String outputKey) {
        this.agent = agent;
        this.judge = judge;
        this.sideA = sideA;
        this.sideB = sideB;
        this.maxIterations = Math.max(1, maxIterations);
        this.outputKey = outputKey == null ? "output.judgeAdversarial" : outputKey;
    }

    /** 模型用 {@link com.agent.model.ModelRef} 指定（null 用默认模型）。 */
    public JudgeAdversarialStep(Agent agent, com.agent.model.ModelRef judge,
                                com.agent.model.ModelRef sideA, com.agent.model.ModelRef sideB,
                                int maxIterations, String outputKey) {
        this(agent, judge == null ? null : judge.ref(),
                sideA == null ? null : sideA.ref(),
                sideB == null ? null : sideB.ref(), maxIterations, outputKey);
    }

    @Override
    public String name() {
        return AiGateStep.nodeName(outputKey);
    }

    @Override
    public Flux<WorkflowEvent> execute(WorkflowContext ctx) {
        AtomicReference<String> feedbackA = new AtomicReference<>("（无）");
        AtomicReference<String> feedbackB = new AtomicReference<>("（无）");
        AtomicReference<String> resultA = new AtomicReference<>("");
        AtomicReference<String> resultB = new AtomicReference<>("");
        AtomicReference<Judgement> last = new AtomicReference<>();
        AtomicBoolean settled = new AtomicBoolean(false);
        return Mono.fromCallable(() -> call(agent, judge, TARGET_PROMPT))
                .subscribeOn(com.agent.util.SdkSchedulers.io())
                .flatMapMany(target -> Flux.range(1, maxIterations)
                        .concatMap(i -> Mono.fromCallable(() -> {
                                    String a = call(agent, sideA,
                                            SIDE_PROMPT.formatted(target, "工程效率优先", feedbackA.get()));
                                    String b = call(agent, sideB,
                                            SIDE_PROMPT.formatted(target, "稳健与可维护性优先", feedbackB.get()));
                                    resultA.set(a);
                                    resultB.set(b);
                                    Judgement j = judge(target, a, b);
                                    last.set(j);
                                    settled.set(j.passA() || j.passB());
                                    if (!settled.get()) {
                                        feedbackA.set("优点：" + j.prosA() + "；缺点：" + j.consA()
                                                + "；对方优点：" + j.prosB());
                                        feedbackB.set("优点：" + j.prosB() + "；缺点：" + j.consB()
                                                + "；对方优点：" + j.prosA());
                                    }
                                    return (WorkflowEvent) new WorkflowEvent.Iteration(name(), i,
                                            "A " + (j.passA() ? "达标" : "未达标")
                                                    + " / B " + (j.passB() ? "达标" : "未达标"));
                                })
                                .subscribeOn(com.agent.util.SdkSchedulers.io()))
                        .takeUntil(e -> settled.get()))
                .doOnComplete(() -> record(ctx, last.get(), resultA.get(), resultB.get()));
    }

    private void record(WorkflowContext ctx, Judgement j, String resultA, String resultB) {
        String winner = j != null && j.passA() && !j.passB() ? resultA
                : j != null && j.passB() && !j.passA() ? resultB
                : resultA + "\n\n---\n\n" + resultB;
        ctx.put(outputKey, winner);
        ctx.addMessage(name() + "：" + winner);
        ctx.flow(winner);   // 获胜方结果作为链路流转内容继续下抛
    }

    private record Judgement(boolean passA, boolean passB, String prosA, String consA,
                             String prosB, String consB) {
    }

    private Judgement judge(String target, String a, String b) {
        String json = call(agent, judge, JUDGE_PROMPT.formatted(target, a, b));
        try {
            JsonNode node = JacksonConfig.mapper().readTree(com.agent.output.Conversation.stripCodeFence(json));
            return new Judgement(
                    node.path("passA").asBoolean(false),
                    node.path("passB").asBoolean(false),
                    JacksonConfig.text(node.path("prosA"), ""),
                    JacksonConfig.text(node.path("consA"), ""),
                    JacksonConfig.text(node.path("prosB"), ""),
                    JacksonConfig.text(node.path("consB"), ""));
        } catch (Exception e) {
            return new Judgement(false, false, "", json, "", "");
        }
    }

    private String call(Agent a, String model, String prompt) {
        return a.chat(prompt).using(model).write();
    }
}
