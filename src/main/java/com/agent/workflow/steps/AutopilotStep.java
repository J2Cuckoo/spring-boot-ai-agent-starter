package com.agent.workflow.steps;

import com.agent.Agent;
import com.agent.contract.AgentException;
import com.agent.contract.ChatEvent;
import com.agent.contract.ErrorCodes;
import com.agent.model.ModelRef;
import com.agent.output.Conversation;
import com.agent.output.JsonOutputException;
import com.agent.serialize.JacksonConfig;
import com.agent.skill.Skill;
import com.agent.skill.SkillManager;
import com.agent.skill.SkillResult;
import com.agent.skill.SkillTool;
import com.agent.util.SdkSchedulers;
import com.agent.workflow.WorkflowContext;
import com.agent.workflow.WorkflowEvent;
import com.agent.workflow.WorkflowStep;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 自主任务编排节点：「拆解 → 执行 → 核验 → 推进」循环，收口时整合出最终结果。
 * <p><b>推进判定权在代码，不在模型</b>：首轮把主任务解析为可核验的标准清单（写入 {@code autopilot.criteria} 可审计），
 * 此后子任务结果逐条核验，全部满足即完成。模型只负责制定标准、拆解与执行子任务、核验单条标准，
 * 无权声明主任务完成。</p>
 * <p>子任务调度：无依赖的子任务并行执行，有依赖的在其依赖完成后执行，依赖的结果作为上游输入传给后续子任务
 * （模型执行的子任务进提示词，技能执行的子任务经 {@code upstream} 参数传入）。子任务失败不中断编排，
 * 失败如实回灌给下一轮拆解。</p>
 * <p>输出即结果：基于全部子任务结果整合出最终结果，写入输出键并随链路下抛。文本终结直接得到结果；
 * 流式终结逐 token 收到结果（{@link WorkflowEvent.ModelEvent}），进度经 {@link WorkflowEvent.Iteration} 发布；
 * JSON 与文件终结由 {@code GraphExecution} 按同一内容处理。节点自身不产出任何进度报告。</p>
 * <p>输出格式：没有指定格式的一律普通文本——子任务结果与最终结果都要求模型输出普通文本，喂给模型的数据
 * （技能清单、标准、已执行子任务、参数、上游结果）也按普通文本呈现；只有必须解析结构的标准、拆解、核验
 * 三个环节才要求模型输出 JSON。</p>
 * <p>标准全部满足即完成。达到轮数上限或连续两轮拆不出子任务时同样整合输出，并要求结果对未满足部分如实说明缺口，
 * {@code autopilot.completed} 记为 false。失败不伪装成结果：模型调用失败、结构化输出纠偏后仍不合法、工作流取消，
 * 均作为节点失败上抛。</p>
 * <p>上下文产物：{@code autopilot.criteria} 标准清单；{@code autopilot.completed} 是否全部满足；
 * {@code autopilot.results} 各子任务结果；{@code autopilot.result.<子任务id>} 单条结果。</p>
 */
public final class AutopilotStep implements WorkflowStep {

    private static final Logger log = LoggerFactory.getLogger(AutopilotStep.class);

    /** 默认最大编排轮数（每轮可新增多个子任务；此值只防失控）。 */
    public static final int DEFAULT_MAX_ROUNDS = 8;
    /** 每轮子任务数上限。 */
    private static final int MAX_SUBTASKS_PER_ROUND = 12;
    /** 连续多少轮拆不出子任务即停止。 */
    private static final int IDLE_ROUNDS_LIMIT = 2;
    /** 已执行子任务进入拆解提示词的结果预览长度上限（字符）：拆解只需了解已完成内容，不必携带全文。 */
    private static final int PREVIEW_MAX_CHARS = 1000;
    /** 单条子任务结果进入执行、核验与整合提示词的长度上限（字符），防异常超大输出撑爆上下文。 */
    private static final int RESULT_MAX_CHARS = 20_000;
    /** 提示词里没有可列的数据时的占位。 */
    private static final String NONE = "（无）";

    // ------------------------------------------------------------ 提示词（喂给模型的数据一律普通文本；只有要解析结构的环节才要求模型输出 JSON）

    private static final String CRITERIA_PROMPT = """
            依据任务制定完成标准，每条标准必须可依据子任务结果判定是否满足。
            输出JSON：{"criteria":["标准1","标准2"]}
            任务：
            %s""";

    private static final String PLAN_PROMPT = """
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
            已执行子任务：
            %s
            主任务：
            %s""";

    private static final String VERIFY_PROMPT = """
            逐条判定标准是否被满足，仅依据子任务结果判定；依据不足判false。
            输出JSON：{"checks":[{"goal":标准序号,"satisfied":true或false}]}
            待判定标准：
            %s
            子任务结果：
            %s""";

    private static final String EXECUTE_PROMPT = """
            执行子任务，只输出结果（普通文本，不要输出 JSON）。
            主任务：%s
            子任务：%s
            参数：
            %s
            上游结果：
            %s""";

    private static final String SYNTHESIZE_PROMPT = """
            依据子任务结果完成主任务，只输出最终结果（普通文本，不要输出 JSON）。
            主任务：%s
            子任务结果：
            %s""";

    private static final String GAP_INSTRUCTION = """

            以下标准尚未满足，对应内容如实说明缺口，不得编造：
            %s""";

    private static final String CORRECTION = """

            上一次输出结构不符（%s），严格按要求的 JSON 结构重新输出。""";

    private final Agent agent;
    private final String model;                            // provider:model，null 用默认模型
    private final String inputKey;
    private final String outputKey;
    private final String key;                              // 节点名：outputKey 带 "output." 前缀时取 key
    private final int maxRounds;
    /** 模型调用钩子：生产走 Agent 完整链路；测试注入脚本化响应。 */
    private final Function<String, String> modelCall;

    // ------------------------------------------------------------ 构造

    public AutopilotStep(Agent agent, String model, String inputKey, String outputKey) {
        this(agent, model, inputKey, outputKey, DEFAULT_MAX_ROUNDS, null);
    }

    public AutopilotStep(Agent agent, ModelRef model, String inputKey, String outputKey) {
        this(agent, model == null ? null : model.ref(), inputKey, outputKey);
    }

    public AutopilotStep(Agent agent, String model, String inputKey, String outputKey, int maxRounds) {
        this(agent, model, inputKey, outputKey, maxRounds, null);
    }

    AutopilotStep(Agent agent, String model, String inputKey, String outputKey,
                  int maxRounds, Function<String, String> modelCall) {
        if (inputKey == null || inputKey.isBlank()) {
            throw new IllegalArgumentException("自主编排节点缺少输入键");
        }
        this.agent = agent;
        this.model = model;
        this.inputKey = inputKey;
        this.outputKey = outputKey;
        this.key = outputKey != null && outputKey.startsWith("output.")
                ? outputKey.substring("output.".length()) : null;
        this.maxRounds = Math.max(1, maxRounds);
        this.modelCall = modelCall;
    }

    @Override
    public String name() {
        return key != null ? key : "autopilot";
    }

    @Override
    public Flux<WorkflowEvent> execute(WorkflowContext ctx) {
        Object input = ctx.get(inputKey);
        if (input == null || input.toString().isBlank()) {
            throw new IllegalArgumentException("自主编排节点 " + name() + " 缺少输入 " + inputKey);
        }
        return new Run(ctx, input.toString()).start();
    }

    // ------------------------------------------------------------ 单次编排（各次执行的状态互不共享）

    /**
     * 一次编排的执行态：标准只在首轮写入，满足集只在核验处串行修改，子任务记录由并行子任务并发写入。
     */
    private final class Run {

        private static final String CANCELLED = "工作流已取消";

        private final WorkflowContext ctx;
        private final String task;
        private final List<String> criteria = new ArrayList<>();
        private final Set<Integer> satisfied = new LinkedHashSet<>();
        private final Map<String, TaskRecord> records = new ConcurrentHashMap<>();

        Run(WorkflowContext ctx, String task) {
            this.ctx = ctx;
            this.task = task;
        }

        private Flux<WorkflowEvent> start() {
            if (ctx.isCancelled()) {
                return Flux.error(new IllegalStateException(CANCELLED));
            }
            return Mono.fromCallable(() -> structured(CRITERIA_PROMPT.formatted(task), "完成标准解析", this::parseCriteria))
                    .subscribeOn(SdkSchedulers.io())
                    .flatMapMany(list -> {
                        criteria.addAll(list);
                        ctx.put("autopilot.criteria", List.copyOf(list));
                        return Flux.concat(
                                Flux.just(new WorkflowEvent.Iteration(name(), 0,
                                        "完成标准 " + list.size() + " 条：" + String.join("；", list))),
                                round(1, 0));
                    });
        }

        // ------------------------------------------------------------ 轮次推进（完成判定全在代码）

        private Flux<WorkflowEvent> round(int round, int idleRounds) {
            if (ctx.isCancelled()) {
                return Flux.error(new IllegalStateException(CANCELLED));
            }
            if (satisfied.size() == criteria.size()) {
                return finish(true, null, round - 1);
            }
            if (round > maxRounds) {
                return finish(false, "达到最大轮数 " + maxRounds, maxRounds);
            }
            if (idleRounds >= IDLE_ROUNDS_LIMIT) {
                return finish(false, "连续 " + IDLE_ROUNDS_LIMIT + " 轮未拆解出子任务", round - 1);
            }
            return Mono.fromCallable(() -> plan(round))
                    .subscribeOn(SdkSchedulers.io())
                    .flatMapMany(subtasks -> {
                        if (ctx.isCancelled()) {
                            return Flux.<WorkflowEvent>error(new IllegalStateException(CANCELLED));
                        }
                        if (subtasks.isEmpty()) {
                            return round(round + 1, idleRounds + 1);
                        }
                        return Flux.concat(
                                Flux.just(new WorkflowEvent.Iteration(name(), round, "第 " + round + " 轮拆解出 "
                                        + subtasks.size() + " 个子任务：" + String.join("、", titles(subtasks)))),
                                executeLayer(round, subtasks, new LinkedHashSet<>(records.keySet())),
                                Mono.fromCallable(() -> verify(round)).subscribeOn(SdkSchedulers.io()).flux(),
                                Flux.defer(() -> round(round + 1, 0)));
                    });
        }

        /**
         * 依赖分层执行：依赖均已完成（含此前各轮）的子任务并行执行，其余在其依赖完成后执行；
         * 依赖成环时逐个执行兜底——仅此情形退化为串行。
         */
        private Flux<WorkflowEvent> executeLayer(int round, List<SubTask> remaining, Set<String> finished) {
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
            Flux<WorkflowEvent> batch = Flux.merge(ready.stream().map(t -> execute(round, t)).toList());
            return rest.isEmpty() ? batch
                    : batch.concatWith(Flux.defer(() -> executeLayer(round, rest, nextFinished)));
        }

        /** 单个子任务：失败不中断编排，失败原因登记后回灌给下一轮拆解。 */
        private Flux<WorkflowEvent> execute(int round, SubTask t) {
            return Mono.fromCallable(() -> run(t))
                    .subscribeOn(SdkSchedulers.io())
                    .map(outcome -> settle(round, t, outcome))
                    .onErrorResume(e -> {
                        log.warn("子任务「{}」执行异常：{}", t.title(), e.getMessage());
                        return Mono.just(settle(round, t, new TaskOutcome(false, "异常: " + e.getMessage())));
                    })
                    .flux();
        }

        /** 登记执行记录并发布进度事件。 */
        private WorkflowEvent settle(int round, SubTask t, TaskOutcome outcome) {
            records.put(t.id(), new TaskRecord(t.id(), t.title(), round, t.goals(), outcome));
            ctx.put("autopilot.result." + t.id(), outcome.output());
            return new WorkflowEvent.Iteration(name(), round,
                    "子任务「" + t.title() + "」" + (outcome.success() ? "完成：" : "失败：") + outcome.output());
        }

        /** 技能调用或模型推理（均带依赖子任务的结果作为上游输入），结果如实返回。 */
        private TaskOutcome run(SubTask t) {
            List<TaskRecord> upstream = new ArrayList<>();
            for (String id : t.dependsOn()) {
                TaskRecord r = records.get(id);
                if (r != null) {
                    upstream.add(r);
                }
            }
            return t.hasSkill() ? skill(t, upstream) : infer(t, upstream);
        }

        private TaskOutcome skill(SubTask t, List<TaskRecord> upstream) {
            SkillManager manager = agent.config().skillManager();
            if (manager == null) {
                return new TaskOutcome(false, "技能管理器未配置，无法执行 " + t.skill());
            }
            Map<String, Object> args = new LinkedHashMap<>(t.args());
            if (!upstream.isEmpty()) {
                Map<String, String> results = new LinkedHashMap<>();
                upstream.forEach(r -> results.put(r.id(), r.output()));
                args.put("upstream", results);
            }
            // 拆解时按语义选定的技能在此使用
            manager.find(t.skill()).ifPresent(skill -> SkillTool.recordUse(skill.name(), skill.id()));
            SkillResult result = manager.execute(t.skill(), args, null);
            if (result == null) {
                return new TaskOutcome(false, "技能无返回: " + t.skill());
            }
            String output = result.output() == null ? "" : result.output();
            if (output.isBlank()) {
                return new TaskOutcome(false, "技能 " + t.skill() + " 未返回结果");
            }
            return new TaskOutcome(result.success(), output);
        }

        /** 无匹配技能的子任务：由模型执行（用本节点指定的模型，工具与技能照常自动加载）。 */
        private TaskOutcome infer(SubTask t, List<TaskRecord> upstream) {
            String answer = text(EXECUTE_PROMPT.formatted(task, t.title(), argsText(t.args()), tasksText(upstream, false)));
            return answer == null || answer.isBlank()
                    ? new TaskOutcome(false, "模型未返回结果")
                    : new TaskOutcome(true, answer);
        }

        /**
         * 核验：对本轮拿到新证据的未满足标准逐条判定（布尔，无整体裁量）。
         * 证据取该标准累计的全部子任务结果（含此前各轮）；本轮无新证据的标准不重复核验。
         */
        private WorkflowEvent verify(int round) {
            List<Integer> targets = new ArrayList<>();
            for (TaskRecord r : records.values()) {
                if (r.success() && r.round() == round) {
                    for (int goal : r.goals()) {
                        if (!satisfied.contains(goal) && !targets.contains(goal)) {
                            targets.add(goal);
                        }
                    }
                }
            }
            if (!targets.isEmpty()) {
                List<TaskRecord> evidence = executed().stream()
                        .filter(TaskRecord::success)
                        .filter(r -> r.goals().stream().anyMatch(targets::contains))
                        .toList();
                JsonNode checks = structured(VERIFY_PROMPT.formatted(standardsText(targets), tasksText(evidence, false)),
                        "标准核验", node -> array(node, "checks"));
                for (JsonNode check : checks) {
                    int goal = check.path("goal").asInt(0);
                    if (check.path("satisfied").asBoolean(false) && targets.contains(goal)) {
                        satisfied.add(goal);
                    }
                }
            }
            return new WorkflowEvent.Iteration(name(), round,
                    "第 " + round + " 轮核验完成，标准满足 " + satisfied.size() + "/" + criteria.size());
        }

        /** 收口：登记结论并发布进度事件，随后整合最终结果。 */
        private Flux<WorkflowEvent> finish(boolean completed, String reason, int rounds) {
            ctx.put("autopilot.completed", completed);
            Map<String, String> results = new LinkedHashMap<>();
            executed().forEach(r -> results.put(r.id(), (r.success() ? "" : "失败：") + r.output()));
            ctx.put("autopilot.results", results);
            String progress = "标准满足 " + satisfied.size() + "/" + criteria.size()
                    + "，共执行 " + records.size() + " 个子任务";
            return Flux.concat(
                    Flux.just(new WorkflowEvent.Iteration(name(), rounds,
                            completed ? "编排完成：" + progress : "编排结束：" + progress + "，" + reason)),
                    Flux.defer(this::synthesize));
        }

        /** 整合：基于全部子任务结果产出最终结果，token 逐事件透传。未完成时要求结果如实说明缺口。 */
        private Flux<WorkflowEvent> synthesize() {
            if (ctx.isCancelled()) {
                return Flux.error(new IllegalStateException(CANCELLED));
            }
            String base = SYNTHESIZE_PROMPT.formatted(task, tasksText(executed(), false));
            String prompt = satisfied.size() == criteria.size()
                    ? base
                    : base + GAP_INSTRUCTION.formatted(standardsText(unmet()));
            Flux<ChatEvent> events = modelCall != null
                    ? Mono.fromCallable(() -> ChatEvent.token(modelCall.apply(prompt)))
                            .subscribeOn(SdkSchedulers.io()).flux()
                    : agent.executeEvents(chat(prompt), true);
            StringBuilder content = new StringBuilder();
            return events
                    .doOnNext(e -> {
                        if (e instanceof ChatEvent.TokenEvent t) {
                            content.append(t.delta() == null ? "" : t.delta());
                        }
                    })
                    .map(e -> (WorkflowEvent) new WorkflowEvent.ModelEvent(name(), e))
                    .onErrorMap(e -> e instanceof AgentException ae ? stageFailure("整合最终结果", ae) : e)
                    .doOnComplete(() -> record(content.toString()));
        }

        /** 最终结果写入输出键并随链路下抛。 */
        private void record(String result) {
            ctx.put("output." + name(), result);
            if (outputKey != null) {
                ctx.put(outputKey, result);
            }
            ctx.flow(result);
        }

        // ------------------------------------------------------------ 拆解与解析

        private List<SubTask> plan(int round) {
            List<Integer> unmet = unmet();
            return structured(PLAN_PROMPT.formatted(MAX_SUBTASKS_PER_ROUND, skillsText(),
                            standardsText(unmet), tasksText(executed(), true), task),
                    "子任务拆解", node -> parsePlan(node, round, unmet));
        }

        private List<String> parseCriteria(JsonNode node) {
            List<String> out = new ArrayList<>();
            for (JsonNode c : array(node, "criteria")) {
                String text = JacksonConfig.text(c, "").trim();
                if (!text.isEmpty()) {
                    out.add(text);
                }
            }
            if (out.isEmpty()) {
                throw new IllegalArgumentException("模型未给出任何完成标准");
            }
            return out;
        }

        /** 解析子任务计划：非法项跳过，全部非法返回空列表（由调用方计入无进展轮）。 */
        private List<SubTask> parsePlan(JsonNode node, int round, List<Integer> unmet) {
            List<SubTask> tasks = new ArrayList<>();
            Set<String> ids = new LinkedHashSet<>(records.keySet());   // 与此前各轮的 id 不冲突
            for (JsonNode item : array(node, "subtasks")) {
                if (tasks.size() >= MAX_SUBTASKS_PER_ROUND) {
                    break;
                }
                String title = JacksonConfig.text(item.path("title"), "").trim();
                if (!item.isObject() || title.isEmpty()) {
                    continue;
                }
                String id = uniqueId(JacksonConfig.text(item.path("id"), ""), ids, "t" + round + "-" + (tasks.size() + 1));
                List<Integer> goals = integers(item.path("goals"), criteria.size());
                if (goals.isEmpty()) {
                    goals.addAll(unmet);   // 未声明服务哪条标准：按服务全部未满足标准处理
                }
                List<String> dependsOn = texts(item.path("dependsOn"));
                dependsOn.remove(id);
                tasks.add(new SubTask(id, title, JacksonConfig.text(item.path("skill"), "").trim(),
                        args(item.path("args")), goals, dependsOn));
            }
            Set<String> known = new LinkedHashSet<>(records.keySet());
            tasks.forEach(t -> known.add(t.id()));
            tasks.forEach(t -> t.dependsOn().retainAll(known));   // 模型臆造的依赖 id 剔除，避免永远不可调度
            return tasks;
        }

        // ------------------------------------------------------------ 喂给模型的数据（一律普通文本）

        private List<Integer> unmet() {
            List<Integer> out = new ArrayList<>();
            for (int i = 1; i <= criteria.size(); i++) {
                if (!satisfied.contains(i)) {
                    out.add(i);
                }
            }
            return out;
        }

        /** 标准清单：按序号逐行。 */
        private String standardsText(List<Integer> goals) {
            return goals.isEmpty() ? NONE
                    : goals.stream().map(goal -> goal + ". " + criteria.get(goal - 1))
                            .collect(Collectors.joining("\n"));
        }

        /** 技能清单：每个技能一行「- 标识：名称——说明」，按标识排序。 */
        private String skillsText() {
            SkillManager manager = agent.config().skillManager();
            if (manager == null || manager.all().isEmpty()) {
                return NONE;
            }
            return manager.all().stream()
                    .sorted(Comparator.comparing(Skill::id))
                    .map(skill -> SkillTool.line(skill.id(), skill.name(), skill.description()))
                    .collect(Collectors.joining("\n"));
        }

        /** 已执行的全部子任务，按执行轮次与 id 稳定排序（并行完成顺序不定，提示词需可复现）。 */
        private List<TaskRecord> executed() {
            return records.values().stream()
                    .sorted(Comparator.comparingInt(TaskRecord::round).thenComparing(TaskRecord::id))
                    .toList();
        }

        /**
         * 子任务清单文本：每个子任务先一行「id 标题：完成或失败」，下一行起是它的结果（失败时是原因）；
         * preview 时结果只取预览。
         */
        private static String tasksText(List<TaskRecord> tasks, boolean preview) {
            if (tasks.isEmpty()) {
                return NONE;
            }
            return tasks.stream()
                    .map(r -> r.id() + " " + r.title() + "：" + (r.success() ? "完成" : "失败") + "\n"
                            + clip(r.output(), preview ? PREVIEW_MAX_CHARS : RESULT_MAX_CHARS))
                    .collect(Collectors.joining("\n\n"));
        }

        /** 子任务参数文本：每个参数一行「名称：值」；嵌套的对象与数组本身是结构化取值，保持 JSON 写法。 */
        private static String argsText(Map<String, Object> args) {
            if (args.isEmpty()) {
                return NONE;
            }
            return args.entrySet().stream()
                    .map(arg -> arg.getKey() + "：" + (arg.getValue() instanceof Map || arg.getValue() instanceof Collection
                            ? toJson(arg.getValue()) : String.valueOf(arg.getValue())))
                    .collect(Collectors.joining("\n"));
        }

        private static List<String> titles(List<SubTask> subtasks) {
            return subtasks.stream().map(SubTask::title).toList();
        }

        /** 取数组字段；缺失或非数组视为结构不符（触发纠偏）。 */
        private static JsonNode array(JsonNode node, String field) {
            JsonNode items = node.path(field);
            if (!items.isArray()) {
                throw new IllegalArgumentException(field + " 应为数组");
            }
            return items;
        }

        /** 读标准序号数组（容错：单个数值或数值字符串按单元素处理），只保留有效序号并去重。 */
        private static List<Integer> integers(JsonNode node, int max) {
            List<Integer> out = new ArrayList<>();
            if (node.isArray()) {
                for (JsonNode n : node) {
                    addIndex(out, n, max);
                }
            } else {
                addIndex(out, node, max);
            }
            return out;
        }

        private static void addIndex(List<Integer> out, JsonNode n, int max) {
            int value = n.asInt(0);
            if (value >= 1 && value <= max && !out.contains(value)) {
                out.add(value);
            }
        }

        /** 读字符串数组（容错：单个字符串按单元素处理），去空去重。 */
        private static List<String> texts(JsonNode node) {
            List<String> out = new ArrayList<>();
            if (node.isArray()) {
                for (JsonNode n : node) {
                    addText(out, JacksonConfig.text(n, ""));
                }
            } else {
                addText(out, JacksonConfig.text(node, ""));
            }
            return out;
        }

        private static void addText(List<String> out, String value) {
            String text = value.trim();
            if (!text.isEmpty() && !out.contains(text)) {
                out.add(text);
            }
        }

        /** 读子任务参数：缺失或非对象时为空 Map。 */
        private static Map<String, Object> args(JsonNode node) {
            Map<String, Object> args = new LinkedHashMap<>();
            if (node.isObject()) {
                for (Map.Entry<String, JsonNode> arg : node.properties()) {
                    args.put(arg.getKey(), JacksonConfig.mapper().convertValue(arg.getValue(), Object.class));
                }
            }
            return args;
        }

        /** 子任务 id 规整：缺失按轮次与序号补齐，与已有 id 冲突时加序号后缀。 */
        private static String uniqueId(String raw, Set<String> taken, String fallback) {
            String base = raw.isBlank() ? fallback : raw;
            String id = base;
            for (int n = 2; !taken.add(id); n++) {
                id = base + "-" + n;
            }
            return id;
        }

        private static String clip(String s, int max) {
            return s.length() <= max ? s : s.substring(0, max) + "…";
        }
    }

    // ------------------------------------------------------------ 模型调用

    /** 本次对话：节点指定了模型则切换，否则用默认模型。 */
    private Conversation chat(String prompt) {
        Conversation conversation = agent.chat(prompt);
        return model == null || model.isBlank() ? conversation : conversation.using(model);
    }

    private String text(String prompt) {
        return modelCall != null ? modelCall.apply(prompt) : chat(prompt).write();
    }

    /** 结构化输出的原始 JSON：走 SDK 的 JSON 终结（JSON 模式，非法 JSON 自动纠偏一次）。 */
    private JsonNode callJson(String prompt) {
        return modelCall != null
                ? Conversation.parseStrict(modelCall.apply(prompt), JsonNode.class, null)
                : chat(prompt).write(JsonNode.class);
    }

    /**
     * 结构化调用：输出经 JSON 纠偏后仍可能结构不符，此时带上具体问题再纠偏一次；
     * 仍不符即作为节点失败上抛。模型调用自身的错误（平台、网络）不做二次请求：
     * 错误码与可重试标记原样保留，只补上是编排的哪一环失败。
     */
    private <T> T structured(String prompt, String stage, Function<JsonNode, T> parse) {
        String problem;
        try {
            return parse.apply(callJson(prompt));
        } catch (JsonOutputException | IllegalArgumentException e) {
            problem = e.getMessage();
        } catch (AgentException e) {
            throw stageFailure(stage, e);
        }
        try {
            return parse.apply(callJson(prompt + CORRECTION.formatted(problem)));
        } catch (JsonOutputException | IllegalArgumentException e) {
            throw stageFailure(stage, new AgentException(ErrorCodes.MODEL_ERROR, e.getMessage(), false, e));
        } catch (AgentException e) {
            throw stageFailure(stage, e);
        }
    }

    /** 给模型调用错误补上环节名：错误码与可重试标记原样保留。 */
    private AgentException stageFailure(String stage, AgentException e) {
        return new AgentException(e.code(),
                "自主编排「" + name() + "」" + stage + "失败：" + e.getMessage(), e.retryable(), e);
    }

    private static String toJson(Object data) {
        try {
            return JacksonConfig.mapper().writeValueAsString(data);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("编排数据序列化失败", e);
        }
    }

    // ------------------------------------------------------------ 内部模型

    /** 子任务：skill 为空表示由模型执行；goals 为结果可满足的标准序号；dependsOn 为须先完成的子任务 id。 */
    record SubTask(String id, String title, String skill, Map<String, Object> args,
                   List<Integer> goals, List<String> dependsOn) {
        boolean hasSkill() {
            return skill != null && !skill.isBlank();
        }
    }

    /** 子任务执行记录（round 为产出轮次：核验只看本轮新证据）。 */
    record TaskRecord(String id, String title, int round, List<Integer> goals, TaskOutcome outcome) {
        boolean success() {
            return outcome.success();
        }

        String output() {
            return outcome.output();
        }
    }

    record TaskOutcome(boolean success, String output) {
    }
}
