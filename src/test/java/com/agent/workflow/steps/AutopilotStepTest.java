package com.agent.workflow.steps;

import com.agent.Agent;
import com.agent.skill.DefaultSkillManager;
import com.agent.skill.Skill;
import com.agent.skill.SkillProgress;
import com.agent.skill.SkillResult;
import com.agent.workflow.WorkflowContext;
import com.agent.workflow.WorkflowEvent;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

class AutopilotStepTest {

    /** 记录执行线程与起止时间的假技能（可模拟耗时任务）。 */
    private static final class RecordingSkill implements Skill {
        final String id;
        final long costMs;
        final List<long[]> windows = new CopyOnWriteArrayList<>();   // [startNanos, endNanos]
        final List<String> threads = new CopyOnWriteArrayList<>();

        RecordingSkill(String id, long costMs) {
            this.id = id;
            this.costMs = costMs;
        }

        @Override
        public String id() {
            return id;
        }

        @Override
        public String name() {
            return id + " 技能";
        }

        @Override
        public String description() {
            return "测试技能 " + id;
        }

        @Override
        public SkillResult execute(Map<String, Object> args, SkillProgress progress) {
            long start = System.nanoTime();
            threads.add(Thread.currentThread().getName());
            try {
                Thread.sleep(costMs);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            windows.add(new long[]{start, System.nanoTime()});
            return SkillResult.ok(id + " 完成");
        }
    }

    /** 按提示词关键词分发的脚本化模型（标准提取/计划/核验按内容路由），并记录全部提示词。 */
    private static final class ScriptedModel implements Function<String, String> {
        final List<String> prompts = new CopyOnWriteArrayList<>();
        final Map<String, String> byKeyword = new java.util.LinkedHashMap<>();
        String fallback = "非JSON";

        ScriptedModel on(String keyword, String response) {
            byKeyword.put(keyword, response);
            return this;
        }

        ScriptedModel fallback(String response) {
            this.fallback = response;
            return this;
        }

        @Override
        public String apply(String prompt) {
            prompts.add(prompt);
            for (Map.Entry<String, String> e : byKeyword.entrySet()) {
                if (prompt.contains(e.getKey())) {
                    return e.getValue();
                }
            }
            return fallback;
        }

        long countContaining(String keyword) {
            return prompts.stream().filter(p -> p.contains(keyword)).count();
        }
    }

    private Agent agentWith(Skill... skills) {
        DefaultSkillManager manager = new DefaultSkillManager();
        for (Skill s : skills) {
            manager.register(s);
        }
        return Agent.builder().skillManager(manager).build();
    }

    @Test
    void completesOnlyWhenAllExtractedCriteriaVerified() {
        RecordingSkill s1 = new RecordingSkill("search", 20);
        RecordingSkill s2 = new RecordingSkill("translate", 20);
        ScriptedModel model = new ScriptedModel()
                .on("依据任务制定完成标准", """
                        {"criteria":["拿到检索结果","拿到译文"]}
                        """)
                .on("拆解主任务", """
                        {"subtasks":[
                          {"id":"t1-1","title":"搜索","skill":"search","args":{},"goals":[1],"dependsOn":[]},
                          {"id":"t1-2","title":"翻译","skill":"translate","args":{},"goals":[2],"dependsOn":[]}]}
                        """)
                .on("逐条判定", """
                        {"checks":[{"goal":1,"satisfied":true},{"goal":2,"satisfied":true}]}
                        """);
        Agent agent = agentWith(s1, s2);
        AutopilotStep step = new AutopilotStep(agent, "openai:fast", "q", "out", 8, model);

        WorkflowContext ctx = new WorkflowContext();
        ctx.put("q", "主任务");
        step.execute(ctx).collectList().block(java.time.Duration.ofSeconds(10));

        // 提取 1 次 + 计划 1 次 + 核验 1 次；报告为确定性核验结果；标准可审计
        assertThat(model.countContaining("依据任务制定完成标准")).isEqualTo(1);
        assertThat(model.countContaining("拆解主任务")).isEqualTo(1);
        assertThat(model.countContaining("逐条判定")).isEqualTo(1);
        assertThat(ctx.get("autopilot.criteria")).isEqualTo(List.of("拿到检索结果", "拿到译文"));
        assertThat(ctx.get("autopilot.completed")).isEqualTo(true);
        assertThat((String) ctx.get("out"))
                .contains("完成：标准全部满足（2/2）")
                .contains("[✓] 1. 拿到检索结果")
                .contains("[✓] 2. 拿到译文")
                .contains("[t1-1] search 完成");
    }

    @Test
    void modelCannotDeclareCompletionByItself() {
        // 模型自答 done=true 且不再给子任务：引擎不采纳，两轮无进展后如实报告未完成
        ScriptedModel model = new ScriptedModel()
                .on("依据任务制定完成标准", """
                        {"criteria":["必须拿到检索结果"]}
                        """)
                .on("拆解主任务", """
                        {"done":true,"subtasks":[],"summary":"我认为已完成"}
                        """);
        Agent agent = agentWith();
        AutopilotStep step = new AutopilotStep(agent, null, "q", "out", 8, model);

        WorkflowContext ctx = new WorkflowContext();
        ctx.put("q", "主任务");
        step.execute(ctx).collectList().block(java.time.Duration.ofSeconds(10));

        assertThat(model.countContaining("拆解主任务")).isEqualTo(2);
        assertThat(ctx.get("autopilot.completed")).isEqualTo(false);
        assertThat((String) ctx.get("out"))
                .contains("未完成")
                .contains("[✗] 1. 必须拿到检索结果");
    }

    @Test
    void unverifiedCriterionBlocksCompletionAndFeedsNextRound() {
        RecordingSkill skill = new RecordingSkill("search", 10);
        ScriptedModel model = new ScriptedModel()
                .on("依据任务制定完成标准", """
                        {"criteria":["结果必须包含三个数据源"]}
                        """)
                .on("拆解主任务", """
                        {"subtasks":[{"id":"t1-1","title":"搜索","skill":"search","args":{},"goals":[1],"dependsOn":[]}]}
                        """)
                .on("逐条判定", """
                        {"checks":[{"goal":1,"satisfied":false}]}
                        """);
        Agent agent = agentWith(skill);
        AutopilotStep step = new AutopilotStep(agent, "openai:fast", "q", "out", 2, model);

        WorkflowContext ctx = new WorkflowContext();
        ctx.put("q", "主任务");
        step.execute(ctx).collectList().block(java.time.Duration.ofSeconds(10));

        // 第二轮计划携带未满足标准与第一轮结果；轮数耗尽后如实报告未完成
        assertThat(model.countContaining("拆解主任务")).isEqualTo(2);
        assertThat(model.prompts.get(2)).contains("1. 结果必须包含三个数据源").contains("[t1-1]");
        assertThat(ctx.get("autopilot.completed")).isEqualTo(false);
        assertThat((String) ctx.get("out")).contains("达到最大轮数").contains("[✗] 1.");
        assertThat(skill.windows).hasSize(2);
    }

    @Test
    void independentSubtasksRunInParallel() {
        RecordingSkill s1 = new RecordingSkill("search", 400);
        RecordingSkill s2 = new RecordingSkill("translate", 400);
        ScriptedModel model = new ScriptedModel()
                .on("依据任务制定完成标准", """
                        {"criteria":["A","B"]}
                        """)
                .on("拆解主任务", """
                        {"subtasks":[
                          {"id":"t1-1","title":"搜索","skill":"search","args":{},"goals":[1],"dependsOn":[]},
                          {"id":"t1-2","title":"翻译","skill":"translate","args":{},"goals":[2],"dependsOn":[]}]}
                        """)
                .on("逐条判定", """
                        {"checks":[{"goal":1,"satisfied":true},{"goal":2,"satisfied":true}]}
                        """);
        Agent agent = agentWith(s1, s2);
        AutopilotStep step = new AutopilotStep(agent, "openai:fast", "q", "out", 8, model);

        long begin = System.nanoTime();
        WorkflowContext ctx = new WorkflowContext();
        ctx.put("q", "主任务");
        List<WorkflowEvent> events = step.execute(ctx).collectList().block(java.time.Duration.ofSeconds(10));
        long elapsedMs = (System.nanoTime() - begin) / 1_000_000;

        assertThat(ctx.get("autopilot.completed")).isEqualTo(true);
        // 并行：总耗时远小于串行的 800ms；两个子任务在不同线程
        assertThat(elapsedMs).isLessThan(750);
        assertThat(s1.threads.get(0)).isNotEqualTo(s2.threads.get(0));
        assertThat(events).anyMatch(e -> e instanceof WorkflowEvent.Iteration i && i.summary().contains("t1-1"));
    }

    @Test
    void dependentSubtaskWaitsForDependency() {
        RecordingSkill first = new RecordingSkill("first", 100);
        RecordingSkill second = new RecordingSkill("second", 50);
        ScriptedModel model = new ScriptedModel()
                .on("依据任务制定完成标准", """
                        {"criteria":["两步完成"]}
                        """)
                .on("拆解主任务", """
                        {"subtasks":[
                          {"id":"t1-1","title":"第一步","skill":"first","args":{},"goals":[1],"dependsOn":[]},
                          {"id":"t1-2","title":"第二步","skill":"second","args":{},"goals":[1],"dependsOn":["t1-1"]}]}
                        """)
                .on("逐条判定", """
                        {"checks":[{"goal":1,"satisfied":true}]}
                        """);
        Agent agent = agentWith(first, second);
        AutopilotStep step = new AutopilotStep(agent, "openai:fast", "q", "out", 8, model);

        WorkflowContext ctx = new WorkflowContext();
        ctx.put("q", "主任务");
        step.execute(ctx).collectList().block(java.time.Duration.ofSeconds(10));

        // t1-2 的开始必须不早于 t1-1 的结束（依赖屏障同步）
        assertThat(first.windows.get(0)[1]).isLessThanOrEqualTo(second.windows.get(0)[0]);
        assertThat(ctx.get("autopilot.completed")).isEqualTo(true);
    }

    @Test
    void circularDependencyFallsBackToSerialExecution() {
        RecordingSkill a = new RecordingSkill("skA", 30);
        RecordingSkill b = new RecordingSkill("skB", 30);
        ScriptedModel model = new ScriptedModel()
                .on("依据任务制定完成标准", """
                        {"criteria":["两步完成"]}
                        """)
                .on("拆解主任务", """
                        {"subtasks":[
                          {"id":"t1-1","title":"A","skill":"skA","args":{},"goals":[1],"dependsOn":["t1-2"]},
                          {"id":"t1-2","title":"B","skill":"skB","args":{},"goals":[1],"dependsOn":["t1-1"]}]}
                        """)
                .on("逐条判定", """
                        {"checks":[{"goal":1,"satisfied":true}]}
                        """);
        Agent agent = agentWith(a, b);
        AutopilotStep step = new AutopilotStep(agent, null, "q", "out", 8, model);

        WorkflowContext ctx = new WorkflowContext();
        ctx.put("q", "主任务");
        step.execute(ctx).collectList().block(java.time.Duration.ofSeconds(10));

        // 环依赖不卡死：逐个同步执行兜底，核验通过后完成
        assertThat(a.windows).hasSize(1);
        assertThat(b.windows).hasSize(1);
        assertThat(ctx.get("autopilot.completed")).isEqualTo(true);
    }

    @Test
    void maxRoundsReachedOutputsAggregatedResults() {
        RecordingSkill skill = new RecordingSkill("loop", 10);
        // 每轮都要求继续，永不满足；2 轮上限后收口
        ScriptedModel model = new ScriptedModel()
                .on("依据任务制定完成标准", """
                        {"criteria":["拿到结果"]}
                        """)
                .on("拆解主任务", """
                        {"subtasks":[{"id":"t1","title":"再算","skill":"loop","args":{},"goals":[1],"dependsOn":[]}]}
                        """)
                .on("逐条判定", """
                        {"checks":[{"goal":1,"satisfied":false}]}
                        """);
        Agent agent = agentWith(skill);
        AutopilotStep step = new AutopilotStep(agent, "openai:fast", "q", "out", 2, model);

        WorkflowContext ctx = new WorkflowContext();
        ctx.put("q", "主任务");
        step.execute(ctx).collectList().block(java.time.Duration.ofSeconds(10));

        assertThat(model.countContaining("拆解主任务")).isEqualTo(2);
        assertThat((String) ctx.get("out")).contains("达到最大轮数").contains("loop 完成");
        assertThat(ctx.get("autopilot.completed")).isEqualTo(false);
    }

    @Test
    void criteriaExtractionFailureEndsPrecisely() {
        ScriptedModel model = new ScriptedModel().fallback("非JSON垃圾");
        Agent agent = agentWith();
        AutopilotStep step = new AutopilotStep(agent, null, "q", "out", 8, model);

        WorkflowContext ctx = new WorkflowContext();
        ctx.put("q", "主任务");
        step.execute(ctx).collectList().block(java.time.Duration.ofSeconds(10));

        // 标准解析失败：不开始编排，如实报错
        assertThat((String) ctx.get("out")).contains("完成标准解析失败");
        assertThat(ctx.get("autopilot.completed")).isEqualTo(false);
    }
}
