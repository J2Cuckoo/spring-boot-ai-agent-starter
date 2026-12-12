package com.agent.workflow.intent;

import com.agent.model.ModelRef;
import com.agent.workflow.WorkflowStep;
import com.agent.workflow.steps.JudgeAdversarialStep;

/**
 * 裁判对抗意图节点：甲方（工程效率优先）与乙方（稳健可维护优先）交替出方案，
 * 裁判对比判定，任一方达标即收敛；获胜方结果写入 {@code output.<key>}。
 *
 * <pre>{@code
 * graph.judgeAdversarial(j -> j
 *         .key("court")
 *         .judge("openai:strong")             // 或 .judge(ModelRef.of(...))
 *         .sideA("openai:fast")
 *         .sideB("ollama:local")
 *         .maxIterations(6));
 * }</pre>
 */
public final class JudgeAdversarialIntent implements IntentSpec {

    private String key;
    private String judge;                      // provider:model，null 用默认模型
    private String sideA;
    private String sideB;
    private Integer maxIterations;

    /** 自定义节点 key（缺省自动分配 judgeAdversarial-N）。 */
    public JudgeAdversarialIntent key(String key) {
        this.key = key;
        return this;
    }

    /** 裁判模型（provider:model 字符串）。 */
    public JudgeAdversarialIntent judge(String model) {
        this.judge = model;
        return this;
    }

    /** 裁判模型（ModelRef 配置对象）。 */
    public JudgeAdversarialIntent judge(ModelRef model) {
        this.judge = model == null ? null : model.ref();
        return this;
    }

    /** 甲方模型（provider:model 字符串）。 */
    public JudgeAdversarialIntent sideA(String model) {
        this.sideA = model;
        return this;
    }

    /** 甲方模型（ModelRef 配置对象）。 */
    public JudgeAdversarialIntent sideA(ModelRef model) {
        this.sideA = model == null ? null : model.ref();
        return this;
    }

    /** 乙方模型（provider:model 字符串）。 */
    public JudgeAdversarialIntent sideB(String model) {
        this.sideB = model;
        return this;
    }

    /** 乙方模型（ModelRef 配置对象）。 */
    public JudgeAdversarialIntent sideB(ModelRef model) {
        this.sideB = model == null ? null : model.ref();
        return this;
    }

    /** 最大迭代轮数，缺省 5。 */
    public JudgeAdversarialIntent maxIterations(int maxIterations) {
        this.maxIterations = Integer.valueOf(maxIterations);
        return this;
    }

    @Override
    public WorkflowStep buildStep(String resolvedKey, com.agent.Agent defaultAgent, NodeBinder binder) {
        return new JudgeAdversarialStep(defaultAgent, judge, sideA, sideB,
                maxIterations == null ? 5 : maxIterations.intValue(),
                "output." + resolvedKey);
    }

    @Override
    public String customKey() {
        return key;
    }
}
