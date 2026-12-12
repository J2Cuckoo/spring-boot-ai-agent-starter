package com.agent.workflow.steps;

import com.agent.Agent;
import com.agent.LogCapture;
import com.agent.contract.AgentException;
import com.agent.contract.ChatEvent;
import com.agent.skill.Skill;
import com.agent.skill.SkillProgress;
import com.agent.skill.SkillResult;
import com.agent.skill.SkillTool;
import com.agent.workflow.WorkflowContext;
import com.agent.workflow.WorkflowEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AutopilotStepTest {

    /** 各环节提示词的识别关键词。 */
    private static final String CRITERIA = "依据任务制定完成标准";
    private static final String PLAN = "拆解主任务为子任务";
    private static final String VERIFY = "逐条判定标准是否被满足";
    private static final String EXECUTE = "执行子任务，只输出结果";
    private static final String SYNTHESIZE = "依据子任务结果完成主任务";

    private static final String CRITERIA_JSON = "{\"criteria\":[\"拿到检索结果\",\"拿到译文\"]}";
    private static final String PLAN_JSON = """
            {"subtasks":[
              {"id":"t1-1","title":"搜索","skill":"search","args":{},"goals":[1],"dependsOn":[]},
              {"id":"t1-2","title":"翻译","skill":"translate","args":{},"goals":[2],"dependsOn":[]}]}
            """;
    private static final String ALL_SATISFIED = """
            {"checks":[{"goal":1,"satisfied":true},{"goal":2,"satisfied":true}]}
            """;
    private static final String RESULT = "调研结论与定价建议";

    /** 记录执行线程、起止时间与入参的假技能（可模拟耗时任务与异常）。 */
    private static class RecordingSkill implements Skill {

        final String id;
        final long costMs;
        final String output;
        final RuntimeException failure;
        final List<long[]> windows = new CopyOnWriteArrayList<>();   // [startNanos, endNanos]
        final List<String> threads = new CopyOnWriteArrayList<>();
        final List<Map<String, Object>> argsSeen = new CopyOnWriteArrayList<>();

        RecordingSkill(String id, long costMs, String output, RuntimeException failure) {
            this.id = id;
            this.costMs = costMs;
            this.output = output;
            this.failure = failure;
        }

        static RecordingSkill quick(String id) {
            return new RecordingSkill(id, 10, id + " 完成", null);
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
            argsSeen.add(args);
            try {
                Thread.sleep(costMs);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            windows.add(new long[]{start, System.nanoTime()});
            if (failure != null) {
                throw failure;
            }
            return SkillResult.ok(output);
        }
    }

    /** 脚本化模型：按提示词关键词路由；同一关键词的多次应答按序出队，最后一个保持不变。 */
    private static final class ScriptedModel implements Function<String, String> {

        final List<String> prompts = new CopyOnWriteArrayList<>();
        private final Map<String, Deque<String>> responses = new LinkedHashMap<>();

        ScriptedModel on(String keyword, String... replies) {
            responses.put(keyword, new ArrayDeque<>(List.of(replies)));
            return this;
        }

        @Override
        public synchronized String apply(String prompt) {
            prompts.add(prompt);
            for (Map.Entry<String, Deque<String>> e : responses.entrySet()) {
                if (prompt.contains(e.getKey())) {
                    Deque<String> queue = e.getValue();
                    String reply = queue.poll();
                    if (queue.isEmpty()) {
                        queue.add(reply);
                    }
                    return reply;
                }
            }
            return "非JSON垃圾";
        }

        List<String> promptsContaining(String keyword) {
            return prompts.stream().filter(p -> p.contains(keyword)).toList();
        }

        String promptContaining(String keyword) {
            return promptsContaining(keyword).get(0);
        }
    }

    private final List<Agent> agents = new ArrayList<>();

    @AfterEach
    void closeAgents() {
        agents.forEach(Agent::close);
    }

    private Agent agentWith(Skill... skills) {
        com.agent.skill.DefaultSkillManager manager = new com.agent.skill.DefaultSkillManager();
        for (Skill s : skills) {
            manager.register(s);
        }
        Agent agent = Agent.builder().skillManager(manager).build();
        agents.add(agent);
        return agent;
    }

    private static WorkflowContext context() {
        WorkflowContext ctx = new WorkflowContext();
        ctx.put("q", "主任务");
        return ctx;
    }

    private static List<WorkflowEvent> execute(WorkflowContext ctx, AutopilotStep step) {
        return step.execute(ctx).collectList().block(Duration.ofSeconds(10));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> results(WorkflowContext ctx) {
        return (Map<String, String>) ctx.get("autopilot.results");
    }

    private static List<String> summaries(List<WorkflowEvent> events) {
        return events.stream().filter(e -> e instanceof WorkflowEvent.Iteration)
                .map(e -> ((WorkflowEvent.Iteration) e).summary()).toList();
    }

    private static List<String> tokens(List<WorkflowEvent> events) {
        return events.stream().filter(e -> e instanceof WorkflowEvent.ModelEvent)
                .map(e -> ((WorkflowEvent.ModelEvent) e).event())
                .filter(e -> e instanceof ChatEvent.TokenEvent)
                .map(e -> ((ChatEvent.TokenEvent) e).delta()).toList();
    }

    // ------------------------------------------------------------ 输出即结果

    @Test
    void usingASkillIsLoggedWhenTheSubtaskRunsIt() {
        RecordingSkill s1 = RecordingSkill.quick("search");
        RecordingSkill s2 = RecordingSkill.quick("translate");
        ScriptedModel model = new ScriptedModel()
                .on(CRITERIA, CRITERIA_JSON)
                .on(PLAN, PLAN_JSON)
                .on(VERIFY, ALL_SATISFIED)
                .on(SYNTHESIZE, RESULT);
        WorkflowContext ctx = context();
        try (LogCapture logs = new LogCapture(SkillTool.class)) {
            execute(ctx, new AutopilotStep(agentWith(s1, s2), "openai:fast", "q", "out", 8, model));

            // 拆解按语义选定的两个技能子任务：各在执行时打印一次；标准、拆解、核验、整合没有使用技能，不打印
            assertThat(logs.messages()).containsExactlyInAnyOrder(
                    "使用技能：search 技能（search）", "使用技能：translate 技能（translate）");
        }
    }

    @Test
    void outputsSynthesizedResultAndStreamsItsTokens() {
        RecordingSkill s1 = RecordingSkill.quick("search");
        RecordingSkill s2 = RecordingSkill.quick("translate");
        ScriptedModel model = new ScriptedModel()
                .on(CRITERIA, CRITERIA_JSON)
                .on(PLAN, PLAN_JSON)
                .on(VERIFY, ALL_SATISFIED)
                .on(SYNTHESIZE, RESULT);
        WorkflowContext ctx = context();
        List<WorkflowEvent> events = execute(ctx, new AutopilotStep(agentWith(s1, s2), "openai:fast", "q", "out", 8, model));

        // 输出即整合出的最终结果（纯文本），写入输出键并随链路下抛，不含任何进度标记
        assertThat(ctx.get("out")).isEqualTo(RESULT);
        assertThat(ctx.get("output.autopilot")).isEqualTo(RESULT);
        assertThat(ctx.flow()).isEqualTo(RESULT);
        assertThat(ctx.get("autopilot.completed")).isEqualTo(Boolean.TRUE);
        assertThat(ctx.get("autopilot.criteria")).isEqualTo(List.of("拿到检索结果", "拿到译文"));
        assertThat(ctx.get("autopilot.results")).isEqualTo(Map.of("t1-1", "search 完成", "t1-2", "translate 完成"));
        // 整合提示词带主任务与全部子任务的完整结果（普通文本）；标准全部满足时不带缺口说明
        assertThat(model.promptContaining(SYNTHESIZE)).isEqualTo(
                "依据子任务结果完成主任务，只输出最终结果（普通文本，不要输出 JSON）。\n"
                + "主任务：主任务\n"
                + "子任务结果：\n"
                + "t1-1 搜索：完成\nsearch 完成\n\n"
                + "t1-2 翻译：完成\ntranslate 完成");
        // 标准解析、拆解、核验、整合各调用一次
        assertThat(model.promptsContaining(CRITERIA)).hasSize(1);
        assertThat(model.promptsContaining(PLAN)).hasSize(1);
        assertThat(model.promptsContaining(VERIFY)).hasSize(1);
        assertThat(model.promptsContaining(SYNTHESIZE)).hasSize(1);
        // 最终结果的 token 以 ModelEvent 透传
        assertThat(tokens(events)).containsExactly(RESULT);
        // 进度事件为自然语言文本：标准 → 拆解 → 各子任务 → 核验 → 结论，不带任何标签
        List<String> summaries = summaries(events);
        assertThat(summaries).hasSize(6).noneMatch(s -> s.contains("["));
        assertThat(summaries.subList(0, 2)).containsExactly(
                "完成标准 2 条：拿到检索结果；拿到译文",
                "第 1 轮拆解出 2 个子任务：搜索、翻译");
        assertThat(summaries.subList(2, 4)).containsExactlyInAnyOrder(
                "子任务「搜索」完成：search 完成",
                "子任务「翻译」完成：translate 完成");
        assertThat(summaries.subList(4, 6)).containsExactly(
                "第 1 轮核验完成，标准满足 2/2",
                "编排完成：标准满足 2/2，共执行 2 个子任务");
    }

    @Test
    void promptDataIsPlainTextAndOnlyStructuredStagesAskForJson() {
        RecordingSkill first = RecordingSkill.quick("first");
        ScriptedModel model = new ScriptedModel()
                .on(CRITERIA, "{\"criteria\":[\"拿到检索结果\"]}")
                .on(PLAN, """
                        {"subtasks":[
                          {"id":"t1-1","title":"第一步","skill":"first","args":{},"goals":[1],"dependsOn":[]},
                          {"id":"t1-2","title":"第二步","skill":"","args":{"格式":"表格","范围":[1,2]},"goals":[1],"dependsOn":["t1-1"]}]}
                        """)
                .on(VERIFY, "{\"checks\":[{\"goal\":1,\"satisfied\":true}]}")
                .on(EXECUTE, "第二步结果")
                .on(SYNTHESIZE, RESULT);
        execute(context(), new AutopilotStep(agentWith(first), "openai:fast", "q", "out", 8, model));

        // 拆解提示词：技能清单、未满足标准、已执行子任务逐行呈现
        assertThat(model.promptContaining(PLAN)).contains(
                "技能清单：\n- first：first 技能——测试技能 first\n"
                        + "未满足标准：\n1. 拿到检索结果\n"
                        + "已执行子任务：\n（无）\n"
                        + "主任务：\n主任务");
        // 执行提示词：参数与上游结果逐行呈现；嵌套的数组本身是结构化取值，保持 JSON 写法
        assertThat(model.promptContaining(EXECUTE)).isEqualTo(
                "执行子任务，只输出结果（普通文本，不要输出 JSON）。\n"
                        + "主任务：主任务\n"
                        + "子任务：第二步\n"
                        + "参数：\n格式：表格\n范围：[1,2]\n"
                        + "上游结果：\nt1-1 第一步：完成\nfirst 完成");
        // 核验提示词：待判定标准与子任务结果逐行呈现
        assertThat(model.promptContaining(VERIFY)).isEqualTo(
                "逐条判定标准是否被满足，仅依据子任务结果判定；依据不足判false。\n"
                        + "输出JSON：{\"checks\":[{\"goal\":标准序号,\"satisfied\":true或false}]}\n"
                        + "待判定标准：\n1. 拿到检索结果\n"
                        + "子任务结果：\nt1-1 第一步：完成\nfirst 完成\n\nt1-2 第二步：完成\n第二步结果");
        // 子任务结果没有被包成 JSON 数据；要求模型输出 JSON 的只有必须解析结构的标准、拆解、核验三个环节
        assertThat(model.prompts).allSatisfy(prompt -> assertThat(prompt)
                .doesNotContain("\"status\":").doesNotContain("\"output\":")
                .doesNotContain("\"criterion\":").doesNotContain("\"description\":"));
        assertThat(model.prompts.stream().filter(prompt -> prompt.contains("输出JSON：")).count()).isEqualTo(3);
    }

    @Test
    void modelCannotDeclareCompletionByItself() {
        // 模型自答 done=true 且不再给子任务：引擎不采纳，两轮无进展后按未完成收口，仍整合输出
        ScriptedModel model = new ScriptedModel()
                .on(CRITERIA, "{\"criteria\":[\"必须拿到检索结果\"]}")
                .on(PLAN, "{\"done\":true,\"subtasks\":[],\"summary\":\"我认为已完成\"}")
                .on(SYNTHESIZE, "尽力给出的结论");
        WorkflowContext ctx = context();
        List<WorkflowEvent> events = execute(ctx, new AutopilotStep(agentWith(), null, "q", "out", 8, model));

        assertThat(model.promptsContaining(PLAN)).hasSize(2);
        assertThat(ctx.get("out")).isEqualTo("尽力给出的结论");
        assertThat(ctx.get("autopilot.completed")).isEqualTo(Boolean.FALSE);
        // 未完成：整合时要求对缺口如实说明
        assertThat(model.promptContaining(SYNTHESIZE)).contains("以下标准尚未满足").contains("必须拿到检索结果");
        assertThat(summaries(events)).last().isEqualTo("编排结束：标准满足 0/1，共执行 0 个子任务，连续 2 轮未拆解出子任务");
    }

    @Test
    void unverifiedCriterionFeedsNextRound() {
        RecordingSkill skill = RecordingSkill.quick("search");
        ScriptedModel model = new ScriptedModel()
                .on(CRITERIA, "{\"criteria\":[\"结果必须包含三个数据源\"]}")
                .on(PLAN, """
                        {"subtasks":[{"id":"t1-1","title":"搜索","skill":"search","args":{},"goals":[1],"dependsOn":[]}]}
                        """)
                .on(VERIFY, "{\"checks\":[{\"goal\":1,\"satisfied\":false}]}")
                .on(SYNTHESIZE, "基于已有结果的结论");
        WorkflowContext ctx = context();
        List<WorkflowEvent> events = execute(ctx, new AutopilotStep(agentWith(skill), "openai:fast", "q", "out", 2, model));

        // 第二轮拆解携带未满足标准与第一轮执行记录（普通文本）
        List<String> plans = model.promptsContaining(PLAN);
        assertThat(plans).hasSize(2);
        assertThat(plans.get(1))
                .contains("未满足标准：\n1. 结果必须包含三个数据源\n")
                .contains("已执行子任务：\nt1-1 搜索：完成\nsearch 完成\n");
        // 轮数耗尽：仍整合输出并说明缺口，完成标记为 false
        assertThat(ctx.get("out")).isEqualTo("基于已有结果的结论");
        assertThat(ctx.get("autopilot.completed")).isEqualTo(Boolean.FALSE);
        assertThat(skill.windows).hasSize(2);
        assertThat(summaries(events)).last().isEqualTo("编排结束：标准满足 0/1，共执行 2 个子任务，达到最大轮数 2");
    }

    // ------------------------------------------------------------ 调度与数据流

    @Test
    void independentSubtasksRunInParallel() {
        RecordingSkill s1 = new RecordingSkill("search", 400, "search 完成", null);
        RecordingSkill s2 = new RecordingSkill("translate", 400, "translate 完成", null);
        ScriptedModel model = new ScriptedModel()
                .on(CRITERIA, CRITERIA_JSON)
                .on(PLAN, PLAN_JSON)
                .on(VERIFY, ALL_SATISFIED)
                .on(SYNTHESIZE, RESULT);
        WorkflowContext ctx = context();
        long begin = System.nanoTime();
        execute(ctx, new AutopilotStep(agentWith(s1, s2), "openai:fast", "q", "out", 8, model));
        long elapsedMs = (System.nanoTime() - begin) / 1_000_000;

        assertThat(ctx.get("out")).isEqualTo(RESULT);
        // 并行：总耗时远小于串行的 800ms；两个子任务在不同线程
        assertThat(elapsedMs).isLessThan(750);
        assertThat(s1.threads.get(0)).isNotEqualTo(s2.threads.get(0));
    }

    @Test
    void dependentSubtaskReceivesUpstreamResultsAfterDependenciesFinish() {
        RecordingSkill first = new RecordingSkill("first", 100, "first 完成", null);
        RecordingSkill second = new RecordingSkill("second", 50, "second 看到了上游", null);
        ScriptedModel model = new ScriptedModel()
                .on(CRITERIA, CRITERIA_JSON)
                .on(PLAN, """
                        {"subtasks":[
                          {"id":"t1-1","title":"第一步","skill":"first","args":{},"goals":[1],"dependsOn":[]},
                          {"id":"t1-2","title":"第二步","skill":"second","args":{},"goals":[1],"dependsOn":["t1-1"]},
                          {"id":"t1-3","title":"汇总","skill":"","args":{"格式":"表格"},"goals":[2],"dependsOn":["t1-1","t1-2"]}]}
                        """)
                .on(VERIFY, ALL_SATISFIED)
                .on(EXECUTE, "模型汇总结果")
                .on(SYNTHESIZE, RESULT);
        WorkflowContext ctx = context();
        execute(ctx, new AutopilotStep(agentWith(first, second), "openai:fast", "q", "out", 8, model));

        // 依赖屏障：第二步的开始不早于第一步的结束
        assertThat(first.windows.get(0)[1]).isLessThanOrEqualTo(second.windows.get(0)[0]);
        // 技能子任务经 upstream 参数拿到依赖结果
        assertThat(second.argsSeen.get(0)).containsEntry("upstream", Map.of("t1-1", "first 完成"));
        assertThat(first.argsSeen.get(0)).doesNotContainKey("upstream");
        // 模型子任务在提示词里拿到主任务、自身参数与依赖结果（均为普通文本）
        assertThat(model.promptContaining(EXECUTE)).isEqualTo(
                "执行子任务，只输出结果（普通文本，不要输出 JSON）。\n"
                        + "主任务：主任务\n子任务：汇总\n参数：\n格式：表格\n"
                        + "上游结果：\nt1-1 第一步：完成\nfirst 完成\n\nt1-2 第二步：完成\nsecond 看到了上游");
        assertThat(ctx.get("out")).isEqualTo(RESULT);
    }

    @Test
    void dependenciesOnEarlierRoundsOrUnknownIdsDoNotSerializeExecution() {
        RecordingSkill seed = RecordingSkill.quick("seed");
        RecordingSkill a = new RecordingSkill("skA", 400, "A 完成", null);
        RecordingSkill b = new RecordingSkill("skB", 400, "B 完成", null);
        RecordingSkill c = new RecordingSkill("skC", 400, "C 完成", null);
        ScriptedModel model = new ScriptedModel()
                .on(CRITERIA, "{\"criteria\":[\"两步完成\"]}")
                .on(PLAN, """
                        {"subtasks":[{"id":"t1-1","title":"准备","skill":"seed","args":{},"goals":[1],"dependsOn":[]}]}
                        """, """
                        {"subtasks":[
                          {"id":"t2-1","title":"甲","skill":"skA","args":{},"goals":[1],"dependsOn":["t1-1"]},
                          {"id":"t2-2","title":"乙","skill":"skB","args":{},"goals":[1],"dependsOn":["t1-1"]},
                          {"id":"t2-3","title":"丙","skill":"skC","args":{},"goals":[1],"dependsOn":["模型臆造的id"]}]}
                        """)
                .on(VERIFY, "{\"checks\":[{\"goal\":1,\"satisfied\":false}]}", "{\"checks\":[{\"goal\":1,\"satisfied\":true}]}")
                .on(SYNTHESIZE, RESULT);
        WorkflowContext ctx = context();
        long begin = System.nanoTime();
        execute(ctx, new AutopilotStep(agentWith(seed, a, b, c), "openai:fast", "q", "out", 8, model));
        long elapsedMs = (System.nanoTime() - begin) / 1_000_000;

        // 此前各轮已完成的依赖与臆造的依赖都不构成等待：第二轮三个子任务并行（串行需 1200ms）
        assertThat(elapsedMs).isLessThan(1000);
        assertThat(a.windows.get(0)[1]).isGreaterThan(b.windows.get(0)[0]);
        assertThat(ctx.get("out")).isEqualTo(RESULT);
        assertThat(ctx.get("autopilot.completed")).isEqualTo(Boolean.TRUE);
    }

    @Test
    void circularDependencyFallsBackToSerialExecution() {
        RecordingSkill a = RecordingSkill.quick("skA");
        RecordingSkill b = RecordingSkill.quick("skB");
        ScriptedModel model = new ScriptedModel()
                .on(CRITERIA, "{\"criteria\":[\"两步完成\"]}")
                .on(PLAN, """
                        {"subtasks":[
                          {"id":"t1-1","title":"A","skill":"skA","args":{},"goals":[1],"dependsOn":["t1-2"]},
                          {"id":"t1-2","title":"B","skill":"skB","args":{},"goals":[1],"dependsOn":["t1-1"]}]}
                        """)
                .on(VERIFY, "{\"checks\":[{\"goal\":1,\"satisfied\":true}]}")
                .on(SYNTHESIZE, RESULT);
        WorkflowContext ctx = context();
        execute(ctx, new AutopilotStep(agentWith(a, b), null, "q", "out", 8, model));

        // 环依赖不卡死：逐个执行兜底，核验通过后完成
        assertThat(a.windows).hasSize(1);
        assertThat(b.windows).hasSize(1);
        assertThat(a.windows.get(0)[1]).isLessThanOrEqualTo(b.windows.get(0)[0]);
        assertThat(ctx.get("out")).isEqualTo(RESULT);
        assertThat(ctx.get("autopilot.completed")).isEqualTo(Boolean.TRUE);
    }

    @Test
    void failedSubtaskIsIsolatedAndFedBackToNextPlan() {
        RecordingSkill broken = new RecordingSkill("broken", 5, null, new IllegalStateException("boom"));
        RecordingSkill fine = RecordingSkill.quick("fine");
        ScriptedModel model = new ScriptedModel()
                .on(CRITERIA, "{\"criteria\":[\"标准一\",\"标准二\"]}")
                .on(PLAN, """
                        {"subtasks":[
                          {"id":"t1-1","title":"坏任务","skill":"broken","args":{},"goals":[1],"dependsOn":[]},
                          {"id":"t1-2","title":"好任务","skill":"fine","args":{},"goals":[2],"dependsOn":[]}]}
                        """, "{\"subtasks\":[]}")
                .on(VERIFY, "{\"checks\":[{\"goal\":2,\"satisfied\":false}]}")
                .on(SYNTHESIZE, "尽力结论");
        WorkflowContext ctx = context();
        List<WorkflowEvent> events = execute(ctx, new AutopilotStep(agentWith(broken, fine), "openai:fast", "q", "out", 8, model));

        // 失败子任务不中断编排，失败原因回灌给下一轮拆解；节点照常整合输出
        assertThat(ctx.get("out")).isEqualTo("尽力结论");
        assertThat(ctx.get("autopilot.completed")).isEqualTo(Boolean.FALSE);
        assertThat(results(ctx)).containsEntry("t1-1", "失败：异常: boom").containsEntry("t1-2", "fine 完成");
        assertThat(ctx.get("autopilot.result.t1-1")).isEqualTo("异常: boom");
        assertThat(summaries(events)).contains("子任务「坏任务」失败：异常: boom", "子任务「好任务」完成：fine 完成");
        // 回灌给下一轮拆解与整合的执行记录：失败项标明失败并带原因
        assertThat(model.promptsContaining(PLAN).get(1))
                .contains("已执行子任务：\nt1-1 坏任务：失败\n异常: boom\n\nt1-2 好任务：完成\nfine 完成\n");
        assertThat(model.promptContaining(SYNTHESIZE)).contains(
                "子任务结果：\nt1-1 坏任务：失败\n异常: boom\n\nt1-2 好任务：完成\nfine 完成");
    }

    @Test
    void subtasksWithoutGoalsServeAllUnmetCriteria() {
        RecordingSkill skill = RecordingSkill.quick("search");
        ScriptedModel model = new ScriptedModel()
                .on(CRITERIA, "{\"criteria\":[\"拿到检索结果\",\"拿到译文\"]}")
                .on(PLAN, "{\"subtasks\":[{\"id\":\"t1-1\",\"title\":\"搜索\",\"skill\":\"search\",\"args\":{}}]}")
                .on(VERIFY, ALL_SATISFIED)
                .on(SYNTHESIZE, RESULT);
        WorkflowContext ctx = context();
        execute(ctx, new AutopilotStep(agentWith(skill), null, "q", "out", 8, model));

        // 未声明 goals 的子任务按服务全部未满足标准处理：其结果进入核验证据
        assertThat(model.promptContaining(VERIFY)).contains("search 完成");
        assertThat(ctx.get("out")).isEqualTo(RESULT);
        assertThat(ctx.get("autopilot.completed")).isEqualTo(Boolean.TRUE);
    }

    @Test
    void evidenceIsNotTruncatedButPlanningSeesPreviewOnly() {
        String verbose = "甲".repeat(1500) + "结尾标记";
        RecordingSkill skill = new RecordingSkill("verbose", 5, verbose, null);
        ScriptedModel model = new ScriptedModel()
                .on(CRITERIA, "{\"criteria\":[\"拿到长结果\"]}")
                .on(PLAN, """
                        {"subtasks":[{"id":"t1-1","title":"长任务","skill":"verbose","args":{},"goals":[1],"dependsOn":[]}]}
                        """)
                .on(VERIFY, "{\"checks\":[{\"goal\":1,\"satisfied\":false}]}")
                .on(SYNTHESIZE, RESULT);
        WorkflowContext ctx = context();
        execute(ctx, new AutopilotStep(agentWith(skill), null, "q", "out", 2, model));

        // 核验依据完整证据，不因截断误判
        assertThat(model.promptContaining(VERIFY)).contains("结尾标记");
        // 拆解只需了解已完成内容：按预览携带
        assertThat(model.promptsContaining(PLAN).get(1))
                .contains("甲".repeat(1000) + "…")
                .doesNotContain("结尾标记");
        // 整合拿到完整结果
        assertThat(model.promptContaining(SYNTHESIZE)).contains("结尾标记");
    }

    // ------------------------------------------------------------ 失败即上抛

    @Test
    void malformedStructuredOutputFailsTheNodeInsteadOfReturningReport() {
        ScriptedModel model = new ScriptedModel();   // 恒返回非 JSON
        WorkflowContext ctx = context();
        assertThatThrownBy(() -> execute(ctx, new AutopilotStep(agentWith(), null, "q", "out", 8, model)))
                .isInstanceOf(AgentException.class)
                .hasMessageContaining("完成标准解析失败");

        // 结构纠偏一次后仍非法即失败；失败不伪装成结果
        assertThat(model.prompts).hasSize(2);
        assertThat(model.prompts.get(1)).contains("上一次输出结构不符");
        assertThat(ctx.get("out")).isNull();
        assertThat(ctx.get("output.autopilot")).isNull();
        assertThat(ctx.get("autopilot.completed")).isNull();
    }

    @Test
    void structuralMismatchIsCorrectedOnce() {
        ScriptedModel model = new ScriptedModel()
                .on(CRITERIA, "{\"criteria\":\"一条标准\"}", "{\"criteria\":[\"一条标准\"]}")
                .on(PLAN, "{\"subtasks\":[]}")
                .on(SYNTHESIZE, "直接作答");
        WorkflowContext ctx = context();
        execute(ctx, new AutopilotStep(agentWith(), null, "q", "out", 8, model));

        // 结构不符带具体问题纠偏一次
        List<String> criteriaCalls = model.promptsContaining(CRITERIA);
        assertThat(criteriaCalls).hasSize(2);
        assertThat(criteriaCalls.get(1)).contains("上一次输出结构不符（criteria 应为数组）");
        assertThat(ctx.get("autopilot.criteria")).isEqualTo(List.of("一条标准"));
        assertThat(ctx.get("out")).isEqualTo("直接作答");
    }

    @Test
    void modelErrorKeepsItsCodeAndNamesTheStage() {
        ScriptedModel model = new ScriptedModel()
                .on(CRITERIA, CRITERIA_JSON)
                .on(PLAN, PLAN_JSON)
                .on(VERIFY, ALL_SATISFIED);
        // 平台限流只在整合环节发生
        Function<String, String> rateLimited = prompt -> {
            if (prompt.contains(SYNTHESIZE)) {
                throw new AgentException(com.agent.contract.ErrorCodes.RATE_LIMITED, "触发限流", true);
            }
            return model.apply(prompt);
        };
        WorkflowContext ctx = context();
        assertThatThrownBy(() -> execute(ctx, new AutopilotStep(agentWith(), null, "q", "out", 8, rateLimited)))
                .isInstanceOf(AgentException.class)
                .hasMessageContaining("整合最终结果失败")
                .hasMessageContaining("触发限流")
                // 错误码与可重试标记原样保留
                .satisfies(e -> {
                    assertThat(((AgentException) e).code()).isEqualTo(com.agent.contract.ErrorCodes.RATE_LIMITED);
                    assertThat(((AgentException) e).retryable()).isTrue();
                });
        // 整合失败不留下半截结果
        assertThat(ctx.get("out")).isNull();
        assertThat(ctx.get("output.autopilot")).isNull();
    }

    @Test
    void missingInputFailsFast() {
        AutopilotStep step = new AutopilotStep(agentWith(), null, "q", "out", 8, new ScriptedModel());
        WorkflowContext ctx = new WorkflowContext();
        assertThatThrownBy(() -> step.execute(ctx))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("缺少输入 q");
        ctx.put("q", " ");
        assertThatThrownBy(() -> step.execute(ctx))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("缺少输入 q");
    }

    @Test
    void cancelledWorkflowFailsWithoutCallingTheModel() {
        ScriptedModel model = new ScriptedModel();
        WorkflowContext ctx = context();
        ctx.cancel();
        assertThatThrownBy(() -> execute(ctx, new AutopilotStep(agentWith(), null, "q", "out", 8, model)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("工作流已取消");
        assertThat(model.prompts).isEmpty();
        assertThat(ctx.get("out")).isNull();
    }
}
