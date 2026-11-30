package com.agent.workflow.steps;

import com.agent.Agent;
import com.agent.model.ModelRef;
import com.agent.serialize.JacksonConfig;
import com.agent.skill.SkillManager;
import com.agent.skill.SkillProgress;
import com.agent.skill.SkillResult;
import com.agent.util.SdkSchedulers;
import com.agent.workflow.WorkflowContext;
import com.agent.workflow.WorkflowEvent;
import com.agent.workflow.WorkflowStep;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * 自主任务编排节点：「拆解 → 执行 → 核验 → 推进」循环。
 * <p><b>推进判定权在代码，不在模型</b>：模型只负责拆解与执行子任务，无权声明主任务完成。
 * 完成判定按优先级：</p>
 * <ol>
 *   <li>宿主谓词 {@code Predicate<WorkflowContext>}：每轮执行后求值，为真即完成（纯代码判定）；</li>
 *   <li>宿主完成标准清单：逐条核验，全部满足即完成（核验只判定单条证据是否满足单条标准，
 *       无整体裁量权）；</li>
 *   <li>两者均未提供：首轮把主任务解析为可核验的标准清单（一次性，写入
 *       {@code autopilot.criteria} 可审计），此后同 2。</li>
 * </ol>
 * <p>子任务调度：无依赖的子任务全部并行异步执行（技能调用与模型推理均卸载 IO 线程池），
 * 有真实前后依赖的在依赖屏障处同步等待，依赖成环时逐个同步执行兜底。每批子任务全部完成后
 * 结果回灌进入下一轮，直至完成判定为真、或达到轮数/无进展上限，输出确定性核验报告。</p>
 * <p>终止条件与上下文产物：最终报告写入输出键与 {@code output.autopilot}；
 * 各子任务结果写入 {@code autopilot.results}；{@code autopilot.completed} 标记是否完成；
 * {@code autopilot.criteria} 为生效的标准清单。</p>
 */
public final class AutopilotStep implements WorkflowStep {

    private static final Logger log = LoggerFactory.getLogger(AutopilotStep.class);

    /** 默认最大编排轮数（每轮可新增多个子任务；此值只防失控）。 */
    public static final int DEFAULT_MAX_ROUNDS = 8;
    /** 每轮子任务数上限。 */
    private static final int MAX_SUBTASKS_PER_ROUND = 12;
    /** 单条子任务结果进入提示词与报告的长度上限（字符）。 */
    private static final int EVIDENCE_MAX_CHARS = 1000;

    // ------------------------------------------------------------ 提示词（零冗余、语义唯一）

    private static final String CRITERIA_PROMPT = """
            依据任务制定完成标准。每条标准必须可依据子任务结果判定真伪。
            输出JSON：{"criteria":["标准1","标准2"]}
            任务：
            %s""";

    private static final String PLAN_PROMPT_WITH_GOALS = """
            拆解主任务为子任务，子任务须服务于未满足标准。
            输出JSON：{"subtasks":[{"id":"t<轮>-<序>","title":"动作","skill":"技能id或空串","args":{},"goals":[标准序号],"dependsOn":["须先完成的id"]}]}
            规则：
            - skill：技能清单中匹配项的id；无匹配填空串，由模型执行该子任务。
            - goals：本子任务结果可满足的标准序号，整数数组。
            - dependsOn：仅填必须先完成的子任务id；可并行留空数组。
            - 子任务数≤%d。
            技能清单：
            %s
            未满足标准：
            %s
            已完成子任务：
            %s
            主任务：
            %s""";

    private static final String PLAN_PROMPT_NO_GOALS = """
            拆解主任务为子任务。
            输出JSON：{"subtasks":[{"id":"t<轮>-<序>","title":"动作","skill":"技能id或空串","args":{},"dependsOn":["须先完成的id"]}]}
            规则：
            - skill：技能清单中匹配项的id；无匹配填空串，由模型执行该子任务。
            - dependsOn：仅填必须先完成的子任务id；可并行留空数组。
            - 子任务数≤%d。
            技能清单：
            %s
            已完成子任务：
            %s
            主任务：
            %s""";

    private static final String VERIFY_PROMPT = """
            逐条判定标准是否被证据满足。仅依据证据判定；证据不足判false。
            输出JSON：{"checks":[{"goal":标准序号,"satisfied":true或false}]}
            标准：
            %s
            证据：
            %s""";

    private static final String INFER_PROMPT = """
            执行子任务：%s
            参数：%s
            只输出结果。""";

    private final Agent agent;
    private final String model;                            // provider:model，null 用默认模型
    private final String inputKey;
    private final String outputKey;
    private final List<String> hostCriteria;               // 宿主提供的完成标准（可空）
    private final Predicate<WorkflowContext> completion;   // 宿主完成谓词（可空，最高优先级）
    private final int maxRounds;
    /** 模型调用钩子：生产走 Agent 完整链路；测试注入脚本化响应。 */
    private final Function<String, String> modelCall;

    // ------------------------------------------------------------ 构造（标准与谓词互斥，谓词优先）

    public AutopilotStep(Agent agent, String model, String inputKey, String outputKey) {
        this(agent, model, inputKey, outputKey, null, null, DEFAULT_MAX_ROUNDS, null);
    }

    public AutopilotStep(Agent agent, ModelRef model, String inputKey, String outputKey) {
        this(agent, model == null ? null : model.ref(), inputKey, outputKey);
    }

    /** 完成标准由宿主显式提供：逐条核验，全部满足即完成。 */
    public AutopilotStep(Agent agent, String model, String inputKey, String outputKey,
                         List<String> criteria) {
        this(agent, model, inputKey, outputKey, criteria, null, DEFAULT_MAX_ROUNDS, null);
    }

    public AutopilotStep(Agent agent, ModelRef model, String inputKey, String outputKey,
                         List<String> criteria) {
        this(agent, model == null ? null : model.ref(), inputKey, outputKey, criteria);
    }

    /** 完成条件由宿主谓词判定（纯代码，无核验调用）。 */
    public AutopilotStep(Agent agent, String model, String inputKey, String outputKey,
                         Predicate<WorkflowContext> completion) {
        this(agent, model, inputKey, outputKey, null, completion, DEFAULT_MAX_ROUNDS, null);
    }

    public AutopilotStep(Agent agent, ModelRef model, String inputKey, String outputKey,
                         Predicate<WorkflowContext> completion) {
        this(agent, model == null ? null : model.ref(), inputKey, outputKey, completion);
    }

    /** 全参构造。 */
    public AutopilotStep(Agent agent, String model, String inputKey, String outputKey,
                         List<String> criteria, Predicate<WorkflowContext> completion, int maxRounds) {
        this(agent, model, inputKey, outputKey, criteria, completion, maxRounds, null);
    }

    AutopilotStep(Agent agent, String model, String inputKey, String outputKey,
                  List<String> criteria, Predicate<WorkflowContext> completion,
                  int maxRounds, Function<String, String> modelCall) {
        this.agent = agent;
        this.model = model;
        this.inputKey = inputKey;
        this.outputKey = outputKey;
        this.hostCriteria = sanitizeCriteria(criteria);
        this.completion = completion;
        this.maxRounds = Math.max(1, maxRounds);
        this.modelCall = modelCall;
    }

    private static List<String> sanitizeCriteria(List<String> criteria) {
        if (criteria == null) {
            return null;
        }
        List<String> out = criteria.stream()
                .filter(c -> c != null && !c.isBlank())
                .map(String::trim)
                .toList();
        return out.isEmpty() ? null : out;
    }

    @Override
    public String name() {
        return "autopilot";
    }

    @Override
    public Flux<WorkflowEvent> execute(WorkflowContext ctx) {
        String task = String.valueOf(ctx.get(inputKey));
        Map<String, TaskRecord> results = new ConcurrentHashMap<>();   // 子任务 id -> 执行记录
        ctx.put("autopilot.task", task);
        if (completion != null) {
            return runRounds(ctx, task, null, new LinkedHashSet<>(), results, 1, 0);
        }
        return Mono.fromCallable(() -> hostCriteria != null ? hostCriteria : extractCriteria(task))
                .subscribeOn(SdkSchedulers.io())
                .flatMapMany(criteria -> {
                    ctx.put("autopilot.criteria", criteria);
                    return runRounds(ctx, task, criteria, new LinkedHashSet<>(), results, 1, 0);
                })
                .onErrorResume(e -> {
                    log.warn("完成标准解析失败：{}", e.getMessage());
                    return finish(ctx, results, null, Set.of(), false, "完成标准解析失败，未开始编排");
                });
    }

    // ------------------------------------------------------------ 轮次推进（完成判定全在代码）

    private Flux<WorkflowEvent> runRounds(WorkflowContext ctx, String task, List<String> criteria,
                                          Set<Integer> satisfied, Map<String, TaskRecord> results,
                                          int round, int idleRounds) {
        if (ctx.isCancelled()) {
            return finish(ctx, results, criteria, satisfied, false, "工作流已取消");
        }
        if (completion != null ? completion.test(ctx) : satisfied.size() >= criteria.size()) {
            return finish(ctx, results, criteria, satisfied, true, null);
        }
        if (round > maxRounds) {
            return finish(ctx, results, criteria, satisfied, false, "达到最大轮数 " + maxRounds);
        }
        if (idleRounds >= 2) {
            return finish(ctx, results, criteria, satisfied, false, "连续两轮未产出可执行子任务");
        }
        return Mono.fromCallable(() ->
                        parsePlan(callModel(planPrompt(task, criteria, satisfied, results)), criteria))
                .subscribeOn(SdkSchedulers.io())
                .flatMapMany(subtasks -> {
                    if (ctx.isCancelled()) {
                        return finish(ctx, results, criteria, satisfied, false, "工作流已取消");
                    }
                    if (subtasks.isEmpty()) {
                        return runRounds(ctx, task, criteria, satisfied, results, round + 1, idleRounds + 1);
                    }
                    return runLayer(ctx, round, subtasks, new LinkedHashSet<>(), results)
                            .concatWith(Flux.defer(() -> Flux.just(
                                    verifyRound(ctx, criteria, satisfied, results, round))))
                            .concatWith(Flux.defer(() -> runRounds(ctx, task, criteria,
                                    satisfied, results, round + 1, 0)));
                });
    }

    /**
     * 核验：标准模式下，用本轮新产出的证据对未满足标准做一次批量判定
     * （逐条布尔，无整体裁量）；谓词模式无核验调用。
     */
    private WorkflowEvent verifyRound(WorkflowContext ctx, List<String> criteria,
                                      Set<Integer> satisfied, Map<String, TaskRecord> results, int round) {
        if (criteria == null) {
            return roundEvent(round, null, satisfied);
        }
        Map<Integer, List<TaskRecord>> evidence = new LinkedHashMap<>();
        for (TaskRecord r : results.values()) {
            if (!r.success() || r.round() != round) {
                continue;   // 只用本轮新证据，旧证据不重复核验
            }
            for (int goal : r.goals()) {
                if (goal >= 1 && goal <= criteria.size() && !satisfied.contains(goal)) {
                    evidence.computeIfAbsent(goal, g -> new ArrayList<>()).add(r);
                }
            }
        }
        if (evidence.isEmpty()) {
            return roundEvent(round, criteria, satisfied);
        }
        try {
            String std = evidence.keySet().stream()
                    .map(g -> g + ". " + criteria.get(g - 1))
                    .collect(Collectors.joining("\n"));
            String ev = evidence.values().stream()
                    .flatMap(List::stream)
                    .map(r -> "[" + r.id() + "] " + truncate(r.output()))
                    .collect(Collectors.joining("\n"));
            JsonNode node = JacksonConfig.mapper()
                    .readTree(com.agent.output.Conversation.stripCodeFence(
                            callModel(VERIFY_PROMPT.formatted(std, ev))));
            for (JsonNode check : node.path("checks")) {
                int goal = check.path("goal").asInt(0);
                if (check.path("satisfied").asBoolean(false)
                        && goal >= 1 && goal <= criteria.size() && evidence.containsKey(goal)) {
                    satisfied.add(goal);
                }
            }
        } catch (Exception e) {
            log.warn("标准核验失败，本轮满足集不变：{}", e.getMessage());
        }
        return roundEvent(round, criteria, satisfied);
    }

    private WorkflowEvent roundEvent(int round, List<String> criteria, Set<Integer> satisfied) {
        String progress = criteria == null
                ? "第 " + round + " 轮完成"
                : "第 " + round + " 轮完成，标准满足 " + satisfied.size() + "/" + criteria.size();
        return new WorkflowEvent.Iteration(name(), round, progress);
    }

    /**
     * 依赖分层执行：ready 集合（依赖均已完成）并行跑，剩余递归。
     * 依赖成环时逐个同步执行兜底——仅此情形退化为串行。
     */
    private Flux<WorkflowEvent> runLayer(WorkflowContext ctx, int round, List<SubTask> remaining,
                                         Set<String> finished, Map<String, TaskRecord> results) {
        List<SubTask> ready = new ArrayList<>();
        List<SubTask> rest = new ArrayList<>();
        for (SubTask t : remaining) {
            (finished.containsAll(t.dependsOn()) ? ready : rest).add(t);
        }
        if (ready.isEmpty() && !rest.isEmpty()) {
            ready.add(rest.remove(0));
        }
        if (ready.isEmpty()) {
            return Flux.empty();
        }
        Set<String> nextFinished = new LinkedHashSet<>(finished);
        ready.forEach(t -> nextFinished.add(t.id()));
        Flux<WorkflowEvent> batch = Flux.merge(
                ready.stream().map(t -> executeTask(ctx, round, t, results)).toList());
        return rest.isEmpty() ? batch
                : batch.concatWith(Flux.defer(() -> runLayer(ctx, round, rest, nextFinished, results)));
    }

    /** 单个子任务：技能调用或模型推理，均异步执行；结果如实记录，失败不中断推进。 */
    private Flux<WorkflowEvent> executeTask(WorkflowContext ctx, int round, SubTask t,
                                            Map<String, TaskRecord> results) {
        return Mono.fromCallable(() -> t.hasSkill() ? runSkill(t) : runInference(t))
                .subscribeOn(SdkSchedulers.io())
                .map(outcome -> {
                    TaskRecord record = new TaskRecord(t.id(), round, t.goals(), outcome);
                    results.put(t.id(), record);
                    ctx.put("autopilot.result." + t.id(), record.output());
                    ctx.addMessage("[autopilot:" + t.id() + "] " + record.output());
                    return (WorkflowEvent) new WorkflowEvent.Iteration(name(), round,
                            t.id() + (record.success() ? " 完成" : " 失败") + ": " + record.output());
                })
                .onErrorResume(e -> {
                    TaskRecord record = new TaskRecord(t.id(), round, t.goals(),
                            new TaskOutcome(false, "异常: " + e.getMessage()));
                    results.put(t.id(), record);
                    ctx.put("autopilot.result." + t.id(), record.output());
                    log.warn("子任务 {} 执行异常：{}", t.id(), e.getMessage());
                    return Mono.just(new WorkflowEvent.Iteration(name(), round,
                            t.id() + " 异常: " + e.getMessage()));
                })
                .flux();
    }

    private TaskOutcome runSkill(SubTask t) {
        SkillManager manager = agent.config().skillManager();
        if (manager == null) {
            return new TaskOutcome(false, "技能管理器未配置，无法执行 " + t.skill());
        }
        SkillResult r = manager.execute(t.skill(), t.args(),
                (SkillProgress) (stage, percent) -> {
                });
        return r == null ? new TaskOutcome(false, "技能无返回: " + t.skill())
                : new TaskOutcome(r.success(), (r.success() ? "" : "失败: ") + r.output());
    }

    /** 无匹配技能的子任务：由模型执行（用本节点指定的模型）。 */
    private TaskOutcome runInference(SubTask t) {
        String answer = callModel(INFER_PROMPT.formatted(t.title(), t.args()));
        return new TaskOutcome(true, answer);
    }

    // ------------------------------------------------------------ 提示词组装与解析

    private String planPrompt(String task, List<String> criteria, Set<Integer> satisfied,
                              Map<String, TaskRecord> results) {
        String done = results.isEmpty() ? "（无）"
                : results.values().stream()
                        .map(r -> "- [" + r.id() + "] " + truncate(r.output()))
                        .collect(Collectors.joining("\n"));
        if (criteria == null) {
            return PLAN_PROMPT_NO_GOALS.formatted(MAX_SUBTASKS_PER_ROUND, catalog(), done, task);
        }
        String unmet = unmetLines(criteria, satisfied);
        return PLAN_PROMPT_WITH_GOALS.formatted(MAX_SUBTASKS_PER_ROUND, catalog(), unmet, done, task);
    }

    private String unmetLines(List<String> criteria, Set<Integer> satisfied) {
        String lines = IntStream.rangeClosed(1, criteria.size())
                .filter(i -> !satisfied.contains(i))
                .mapToObj(i -> i + ". " + criteria.get(i - 1))
                .collect(Collectors.joining("\n"));
        return lines.isEmpty() ? "（无）" : lines;
    }

    private String catalog() {
        SkillManager manager = agent.config().skillManager();
        if (manager == null || manager.all().isEmpty()) {
            return "（无）";
        }
        return manager.all().stream()
                .map(s -> "- " + s.id() + "：" + s.name() + "——" + s.description())
                .collect(Collectors.joining("\n"));
    }

    /** 首轮标准提取（仅当宿主未提供标准与谓词时调用一次）；失败由 execute 的 onErrorResume 收口。 */
    private List<String> extractCriteria(String task) throws Exception {
        String raw = callModel(CRITERIA_PROMPT.formatted(task));
        JsonNode node = JacksonConfig.mapper()
                .readTree(com.agent.output.Conversation.stripCodeFence(raw));
        List<String> out = new ArrayList<>();
        for (JsonNode c : node.path("criteria")) {
            String text = c.asText("");
            if (!text.isBlank()) {
                out.add(text.trim());
            }
        }
        if (out.isEmpty()) {
            throw new IllegalStateException("完成标准为空: " + truncate(raw));
        }
        return out;
    }

    /** 解析子任务计划；非法项跳过，全部失败返回空列表（由调用方计入无进展轮）。 */
    private List<SubTask> parsePlan(String raw, List<String> criteria) {
        List<SubTask> tasks = new ArrayList<>();
        try {
            JsonNode node = JacksonConfig.mapper()
                    .readTree(com.agent.output.Conversation.stripCodeFence(raw));
            Set<String> ids = new LinkedHashSet<>();
            for (JsonNode item : node.path("subtasks")) {
                if (!item.isObject() || tasks.size() >= MAX_SUBTASKS_PER_ROUND) {
                    continue;
                }
                String id = normalizeId(item.path("id").asText(""), ids);
                List<Integer> goals = new ArrayList<>();
                for (JsonNode g : item.path("goals")) {
                    int n = g.asInt(0);
                    if (n >= 1 && (criteria == null || n <= criteria.size()) && !goals.contains(n)) {
                        goals.add(n);
                    }
                }
                List<String> dependsOn = new ArrayList<>();
                for (JsonNode dep : item.path("dependsOn")) {
                    String d = dep.asText("");
                    if (!d.isBlank() && !d.equals(id)) {
                        dependsOn.add(d);
                    }
                }
                tasks.add(new SubTask(id, item.path("title").asText(id),
                        item.path("skill").asText("").trim(), readArgs(item), goals, dependsOn));
            }
        } catch (Exception e) {
            log.warn("子任务计划解析失败：{}", e.getMessage());
        }
        return tasks;
    }

    /** 读取子任务 args；缺失或非对象时返回空 Map。 */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> readArgs(JsonNode item) {
        try {
            Map<String, Object> args = (Map<String, Object>) JacksonConfig.mapper()
                    .convertValue(item.path("args"), Map.class);
            return args == null ? Map.of() : args;
        } catch (Exception e) {
            return Map.of();
        }
    }

    private String normalizeId(String raw, Set<String> seen) {
        String id = raw == null || raw.isBlank() ? "t?" : raw.trim();
        String candidate = id;
        int n = 2;
        while (!seen.add(candidate)) {
            candidate = id + "-" + n++;
        }
        return candidate;
    }

    // ------------------------------------------------------------ 收口（确定性报告）

    /** 输出确定性核验报告：标准逐条状态 + 子任务结果，完成与否由代码判定。 */
    private Flux<WorkflowEvent> finish(WorkflowContext ctx, Map<String, TaskRecord> results,
                                       List<String> criteria, Set<Integer> satisfied,
                                       boolean completed, String reason) {
        Map<String, String> outputs = new LinkedHashMap<>();
        results.forEach((id, r) -> outputs.put(id, (r.success() ? "" : "失败：") + r.output()));
        ctx.put("autopilot.results", outputs);
        ctx.put("autopilot.completed", completed);
        String report;
        if (criteria == null) {
            report = (completed ? "完成：完成条件满足" : "未完成：" + reason);
        } else {
            StringBuilder sb = new StringBuilder();
            sb.append(completed ? "完成：标准全部满足（" : "未完成：标准满足 ")
                    .append(satisfied.size()).append("/").append(criteria.size()).append("）");
            if (!completed && reason != null) {
                sb.append("，").append(reason);
            }
            for (int i = 1; i <= criteria.size(); i++) {
                sb.append("\n").append(satisfied.contains(i) ? "[✓] " : "[✗] ")
                        .append(i).append(". ").append(criteria.get(i - 1));
            }
            report = sb.toString();
        }
        if (!outputs.isEmpty()) {
            report += "\n子任务结果：\n" + outputs.entrySet().stream()
                    .map(e -> "- [" + e.getKey() + "] " + truncate(e.getValue()))
                    .collect(Collectors.joining("\n"));
        }
        ctx.put(outputKey == null ? "output." + name() : outputKey, report);
        ctx.put("output." + name(), report);
        ctx.addMessage("[autopilot] " + report);
        String note = completed ? "完成，共 " + results.size() + " 个子任务"
                : reason + "，标准满足 " + satisfied.size() + "/"
                        + (criteria == null ? 0 : criteria.size());
        return Flux.just(new WorkflowEvent.Iteration(name(), 0, note));
    }

    private static String truncate(String s) {
        if (s == null) {
            return "";
        }
        return s.length() <= EVIDENCE_MAX_CHARS ? s
                : s.substring(0, EVIDENCE_MAX_CHARS) + "…";
    }

    /** 模型调用：可注入（测试），生产走 Agent 完整链路（记忆、拦截器同样生效）；内部编排不加载工具。 */
    private String callModel(String prompt) {
        if (modelCall != null) {
            return modelCall.apply(prompt);
        }
        var conversation = agent.chat(prompt).noTools();
        if (model != null && !model.isBlank()) {
            conversation.using(model);
        }
        return conversation.write();
    }

    // ------------------------------------------------------------ 内部模型

    /** 子任务：技能 id 为空表示由模型执行；goals 为可满足的标准序号；dependsOn 为须先完成的 id。 */
    record SubTask(String id, String title, String skill, Map<String, Object> args,
                   List<Integer> goals, List<String> dependsOn) {
        boolean hasSkill() {
            return skill != null && !skill.isBlank();
        }
    }

    /** 子任务执行记录（round 用于核验时只取本轮新证据）。 */
    record TaskRecord(String id, int round, List<Integer> goals, TaskOutcome outcome) {
        boolean success() {
            return outcome.success();
        }

        String output() {
            return outcome.brief();
        }
    }

    record TaskOutcome(boolean success, String brief) {
    }
}
