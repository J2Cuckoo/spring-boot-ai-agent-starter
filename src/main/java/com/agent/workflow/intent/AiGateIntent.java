package com.agent.workflow.intent;

import com.agent.model.ModelRef;
import com.agent.workflow.WorkflowStep;
import com.agent.workflow.steps.AiGateStep;

/**
 * AI 门禁意图节点：门禁模型生成指令，执行模型产出结果，门禁模型判定达标与否，
 * 未达标按反馈改进重试，最多 maxIterations 轮；最终结果写入 {@code output.<key>}。
 *
 * <pre>{@code
 * graph.aiGate(g -> g
 *         .key("quality-gate")
 *         .gatekeeper("openai:strong")        // 或 .gatekeeper(ModelRef.of(...))
 *         .worker("anthropic:sonnet")
 *         .threshold(0.85)
 *         .maxIterations(5));
 * }</pre>
 */
public final class AiGateIntent implements IntentSpec {

    private String key;
    private String gatekeeper;                 // provider:model，null 用默认模型
    private String worker;
    private Double threshold;
    private Integer maxIterations;

    /** 自定义节点 key（缺省自动分配 aiGate-N）。 */
    public AiGateIntent key(String key) {
        this.key = key;
        return this;
    }

    /** 门禁模型（provider:model 字符串），负责生成指令与判定。 */
    public AiGateIntent gatekeeper(String model) {
        this.gatekeeper = model;
        return this;
    }

    /** 门禁模型（ModelRef 配置对象）。 */
    public AiGateIntent gatekeeper(ModelRef model) {
        this.gatekeeper = model == null ? null : model.ref();
        return this;
    }

    /** 执行模型（provider:model 字符串），负责产出结果。 */
    public AiGateIntent worker(String model) {
        this.worker = model;
        return this;
    }

    /** 执行模型（ModelRef 配置对象）。 */
    public AiGateIntent worker(ModelRef model) {
        this.worker = model == null ? null : model.ref();
        return this;
    }

    /** 达标分数阈值（0-1），达到即通过；缺省以判定 pass 为准。 */
    public AiGateIntent threshold(double threshold) {
        this.threshold = Double.valueOf(threshold);
        return this;
    }

    /** 最大迭代轮数，缺省 5。 */
    public AiGateIntent maxIterations(int maxIterations) {
        this.maxIterations = Integer.valueOf(maxIterations);
        return this;
    }

    @Override
    public WorkflowStep buildStep(String resolvedKey, com.agent.Agent defaultAgent, NodeBinder binder) {
        return new AiGateStep(defaultAgent, gatekeeper, worker,
                threshold == null ? 0.85 : threshold.doubleValue(),
                maxIterations == null ? 5 : maxIterations.intValue(),
                "output." + resolvedKey);
    }

    @Override
    public String customKey() {
        return key;
    }
}
