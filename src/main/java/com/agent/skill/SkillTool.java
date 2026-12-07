package com.agent.skill;

import com.agent.contract.ChatEvent;
import com.agent.contract.ChatRequest;
import com.agent.contract.Message;
import com.agent.contract.Tool;
import com.agent.pipeline.Interceptor;
import com.agent.pipeline.InterceptorContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 技能工具：项目启动时加载的全部技能，以一个 {@value #NAME} 工具提供给模型，
 * 由模型在交互中按语义自行决定是否使用。
 * <p><b>加载与使用分离</b>：加载发生在启动期（skill.md 文档与已注册技能全部读入）；
 * 使用发生在模型交互中——模型判断当前请求需要某项技能时调用 {@value #NAME}，此刻打印「使用技能」日志，
 * 并把技能内容（skill.md）或执行结果（已注册技能）返回给模型继续作答。不使用技能的交互不打印任何日志。</p>
 * <p>同时作为拦截器把技能清单（标识、名称、一句说明）注入 system 上下文，供模型按语义判断；
 * 技能说明本身不再每次整份注入，用到时才加载。请求不带 {@value #NAME} 工具时
 * （没有技能，显式指定了别的工具，或该模型不支持工具调用）不注入清单。</p>
 * <p>模型不支持工具调用时（平台回报后由 SDK 按模型记住，不再附带任何工具），技能在该模型上不可用；
 * 用技能需要支持工具调用的模型。</p>
 */
public final class SkillTool implements Tool, Interceptor {

    /** 工具名，模型据此发起技能调用。 */
    public static final String NAME = "use_skill";

    private static final Logger log = LoggerFactory.getLogger(SkillTool.class);

    /** Markdown 标题行：skill.md 的名称取首个标题。 */
    private static final Pattern HEADING = Pattern.compile("^#{1,6}\\s+(.+?)\\s*#*\\s*$");

    /** 清单里每项技能说明的长度上限（字符）：清单只供模型判断是否相关，全文在使用时才加载。 */
    private static final int DESCRIPTION_MAX_CHARS = 200;

    private static final String CATALOG_HEADER = """
            # 可用技能
            需要运用下列技能时，先调用 use_skill 工具（skill 填技能标识）加载并使用，再按返回的说明或结果处理当前请求；与当前请求无关的技能不要调用。
            """;

    private static final String DESCRIPTION = "使用技能。按语义判断当前请求是否需要运用某个已加载的技能："
            + "需要时调用（skill 填技能标识），返回该技能的说明或执行结果，再据此处理请求。"
            + "可用技能见系统提示的「可用技能」清单。";

    /**
     * 已加载的 skill.md 技能。
     *
     * @param id          标识：文件名去掉 .skill.md
     * @param name        名称：首个标题，没有标题时同标识
     * @param description 一句说明：首个标题之后的第一段文字
     * @param content     技能说明全文，使用时返回给模型
     */
    public record Document(String id, String name, String description, String content) {

        /** 按文件名与 skill.md 全文解析出技能；空内容的文件不构成技能，返回 null。 */
        public static Document of(String fileName, String content) {
            if (content == null || content.isBlank()) {
                return null;
            }
            String id = fileName.endsWith(".skill.md")
                    ? fileName.substring(0, fileName.length() - ".skill.md".length()) : fileName;
            String name = null;
            String description = "";
            for (String line : content.split("\n")) {
                String text = line.trim();
                if (text.isEmpty()) {
                    continue;
                }
                Matcher heading = HEADING.matcher(text);
                if (heading.matches()) {
                    name = name == null ? heading.group(1) : name;
                } else if (description.isEmpty()) {
                    description = text.length() <= DESCRIPTION_MAX_CHARS
                            ? text : text.substring(0, DESCRIPTION_MAX_CHARS) + "…";
                }
            }
            return new Document(id, name == null ? id : name, description, content);
        }
    }

    private final Map<String, Document> documents;
    /** 已注册的可执行技能（未配置或 include-registry=false 时为 null，此时只提供 skill.md 技能）。 */
    private final SkillManager registered;
    /** 注入 system 的技能清单，构造期预计算；没有技能时为空。 */
    private final String catalog;
    private final Map<String, Object> parameters;

    public SkillTool(List<Document> documents, SkillManager registered) {
        Map<String, Document> docs = new LinkedHashMap<>();
        for (Document document : documents) {
            docs.putIfAbsent(document.id(), document);   // 标识重复时以先加载的为准
        }
        this.documents = Collections.unmodifiableMap(docs);
        this.registered = registered;

        List<String> ids = new ArrayList<>(docs.keySet());
        StringBuilder catalog = new StringBuilder();
        docs.values().forEach(document ->
                catalog.append(line(document.id(), document.name(), document.description())).append('\n'));
        if (registered != null) {
            List<Skill> skills = new ArrayList<>(registered.all());
            skills.sort(Comparator.comparing(Skill::id));
            for (Skill skill : skills) {
                if (docs.containsKey(skill.id())) {
                    log.warn("技能标识重复：已注册技能 {} 与同名 skill.md 冲突，以 skill.md 为准", skill.id());
                    continue;
                }
                ids.add(skill.id());
                catalog.append(line(skill.id(), skill.name(), skill.description())).append('\n');
            }
        }
        this.catalog = ids.isEmpty() ? "" : CATALOG_HEADER + catalog;
        this.parameters = parameters(ids);
    }

    /** 是否没有任何技能；没有技能时不注册工具、不注入清单。 */
    public boolean isEmpty() {
        return catalog.isEmpty();
    }

    /** 注入 system 的技能清单（测试与宿主诊断用），没有技能时为空串。 */
    public String catalog() {
        return catalog;
    }

    // ------------------------------------------------------------ 拦截器：注入技能清单

    @Override
    public int order() {
        return 30;
    }

    @Override
    public Mono<ChatRequest> before(ChatRequest in, InterceptorContext ctx) {
        if (catalog.isEmpty() || in.tools().stream().noneMatch(tool -> NAME.equals(tool.name()))) {
            return Mono.just(in);
        }
        return Mono.just(in.toBuilder()
                .messages(Message.prependSystem(in.messages(), catalog + "\n"))
                .build());
    }

    @Override
    public Flux<ChatEvent> after(Flux<ChatEvent> events, InterceptorContext ctx) {
        return events;
    }

    // ------------------------------------------------------------ 工具：模型按语义使用技能

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String description() {
        return DESCRIPTION;
    }

    @Override
    public Map<String, Object> parameters() {
        return parameters;
    }

    /** 使用技能：skill.md 返回说明全文，已注册技能带入参执行并返回结果。找不到技能时不打印日志。 */
    @Override
    public String execute(Map<String, Object> arguments) {
        Object skill = arguments.get("skill");
        if (skill == null || skill.toString().isBlank()) {
            return "缺少技能标识（skill），可用技能见系统提示的「可用技能」清单";
        }
        String id = skill.toString().trim();
        Document document = documents.get(id);
        if (document != null) {
            recordUse(document.name(), document.id());
            return "已加载技能「" + document.name() + "」，请按以下说明处理当前请求：\n\n" + document.content().trim();
        }
        Skill executable = registered == null ? null : registered.find(id).orElse(null);
        if (executable == null) {
            return "技能不存在：" + id + "，可用技能见系统提示的「可用技能」清单";
        }
        recordUse(executable.name(), executable.id());
        SkillResult result = registered.execute(id, args(arguments), null);
        String output = result == null || result.output() == null ? "" : result.output();
        if (output.isBlank()) {
            return "技能「" + label(executable.name(), executable.id()) + "」没有返回结果";
        }
        return result.success() ? output : "技能「" + label(executable.name(), executable.id()) + "」执行失败：" + output;
    }

    /** 记录一次技能使用：模型按语义调用技能，或自动编排执行技能子任务时调用。 */
    public static void recordUse(String name, String id) {
        log.info("使用技能：{}", label(name, id));
    }

    /** 技能的展示名：名称（标识）；名称与标识相同时只显示标识。 */
    public static String label(String name, String id) {
        return name == null || name.isBlank() || name.equals(id) ? id : name + "（" + id + "）";
    }

    private static Map<String, Object> parameters(List<String> ids) {
        Map<String, Object> skill = new LinkedHashMap<>();
        skill.put("type", "string");
        skill.put("description", "技能标识：「可用技能」清单每一项里「：」前的部分；清单项没有「：」时即整项名称");
        skill.put("enum", List.copyOf(ids));
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("type", "object");
        args.put("description", "技能的执行参数（JSON 对象）；只有已注册的可执行技能需要");
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("skill", skill);
        properties.put("args", args);
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", List.of("skill"));
        return Collections.unmodifiableMap(schema);
    }

    /** 工具入参里的技能参数：只接受 JSON 对象，拷贝一份交给技能。 */
    private static Map<String, Object> args(Map<String, Object> arguments) {
        if (arguments.get("args") instanceof Map<?, ?> raw) {
            Map<String, Object> args = new LinkedHashMap<>();
            raw.forEach((key, value) -> args.put(String.valueOf(key), value));
            return args;
        }
        return Map.of();
    }

    /** 技能清单一行：- 标识：名称——说明（名称与标识相同时省略名称），不含换行。 */
    public static String line(String id, String name, String description) {
        String title = name == null || name.isBlank() || name.equals(id) ? id : id + "：" + name;
        String brief = description == null || description.isBlank() ? "" : "——" + description.trim();
        return "- " + title + brief;
    }
}
