package com.agent.workflow.intent;

import com.agent.model.ModelRef;
import com.agent.workflow.WorkflowStep;
import com.agent.workflow.steps.AutopilotStep;

/**
 * 自主编排意图节点：把「拆解 → 执行 → 核验 → 推进」循环接入主控制链路。
 * 完成判定权在代码：首轮把主任务解析为可核验的标准清单（写入 {@code autopilot.criteria} 可审计），
 * 此后逐条核验推进，模型无权声明主任务完成。节点输出是基于全部子任务结果整合出的最终结果，
 * 写入输出键并随链路下抛；进度经流式终结的 Iteration 事件发布。
 *
 * <pre>{@code
 * graph.autopilot(a -> a
 *         .model("openai:fast")            // 或 .model(ModelRef.of(...))，缺省用默认模型
 *         .input("question")
 *         .output("answer")
 *         .maxRounds(6));
 * }</pre>
 */
public final class AutopilotIntent implements IntentSpec {

    private String key;
    private String model;                                  // provider:model，null 用默认模型
    private String inputKey;
    private String outputKey;
    private Integer maxRounds;

    /** 自定义节点 key（缺省自动分配 autopilot-N）。 */
    public AutopilotIntent key(String key) {
        this.key = key;
        return this;
    }

    /** 编排模型（provider:model 字符串）。 */
    public AutopilotIntent model(String model) {
        this.model = model;
        return this;
    }

    /** 编排模型（ModelRef 配置对象）。 */
    public AutopilotIntent model(ModelRef model) {
        this.model = model == null ? null : model.ref();
        return this;
    }

    /** 主任务所在键（必填）。 */
    public AutopilotIntent input(String inputKey) {
        this.inputKey = inputKey;
        return this;
    }

    /** 最终结果写入键（必填）。 */
    public AutopilotIntent output(String outputKey) {
        this.outputKey = outputKey;
        return this;
    }

    /** 最大编排轮数，缺省 {@link AutopilotStep#DEFAULT_MAX_ROUNDS}。 */
    public AutopilotIntent maxRounds(int maxRounds) {
        this.maxRounds = Integer.valueOf(maxRounds);
        return this;
    }

    @Override
    public WorkflowStep buildStep(String resolvedKey, com.agent.Agent defaultAgent, NodeBinder binder) {
        if (inputKey == null || inputKey.isBlank()) {
            throw new IllegalArgumentException("自主编排节点 " + resolvedKey + " 缺少输入键（.input(...)）");
        }
        if (outputKey == null || outputKey.isBlank()) {
            throw new IllegalArgumentException("自主编排节点 " + resolvedKey + " 缺少输出键（.output(...)）");
        }
        int rounds = maxRounds == null ? AutopilotStep.DEFAULT_MAX_ROUNDS : maxRounds.intValue();
        return new AutopilotStep(defaultAgent, model, inputKey, outputKey, rounds);
    }

    @Override
    public String customKey() {
        return key;
    }
}
