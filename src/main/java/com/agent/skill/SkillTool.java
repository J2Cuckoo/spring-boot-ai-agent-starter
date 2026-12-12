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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 技能工具：项目启动时加载的全部技能，提供三种正交的通用激活方式（兼容全平台、全模型、全输出模式）：
 * <ol>
 *   <li>模型按语义调用 {@value #NAME} 工具按需加载/执行；</li>
 *   <li>技能文档声明了 YAML frontmatter {@code triggers} 且请求命中触发词时，在请求前置阶段自动预激活
 *       （解决 JSON 约束模式或不支持工具调用的模型无法触发 {@value #NAME} 的问题）；</li>
 *   <li>调用方通过 {@code conversation.skill("id")} 显式声明本次必须运用的技能。</li>
 * </ol>
 * <p>无论通过哪种方式实际使用技能，均统一调用 {@link #recordUse(String, String)} 打印「使用技能」日志；
 * 不使用技能的交互不打印任何日志。</p>
 */
public final class SkillTool implements Tool, Interceptor {

    /** 工具名，模型据此发起技能调用。 */
    public static final String NAME = "use_skill";

    /** 单次调用显式声明的技能标识列表在 InterceptorContext 中的键。 */
    public static final String EXPLICIT_SKILLS_KEY = "skill.explicit";

    /** 本次调用前置阶段已预激活的技能标识列表在 InterceptorContext 中的键（供宿主/拦截器诊断）。 */
    public static final String USED_SKILLS_KEY = "skill.used";

    private static final Logger log = LoggerFactory.getLogger(SkillTool.class);

    /** Markdown 标题行：skill.md 的名称优先取正文首个标题。 */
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
     * @param id          标识：文件名去掉 .skill.md；若文件名为 SKILL.md 则取 frontmatter name 或父目录名
     * @param name        名称：正文首个标题，其次 frontmatter name，最后回落 id
     * @param description 一句说明：优先 frontmatter description，其次正文首段
     * @param content     技能说明正文，使用时返回给模型
     * @param triggers    可选触发词列表（来自 YAML frontmatter triggers），命中时可在任意模式自动预激活
     */
    public record Document(String id, String name, String description, String content, List<String> triggers) {

        public Document {
            triggers = triggers == null ? List.of() : List.copyOf(triggers);
        }

        public Document(String id, String name, String description, String content) {
            this(id, name, description, content, List.of());
        }

        /** 按文件名与 skill.md 全文解析出技能；空内容的文件不构成技能，返回 null。 */
        public static Document of(String fileName, String content) {
            return of(fileName, null, content);
        }

        /**
         * 按文件名、可选目录回落标识与文档全文解析出技能；
         * 兼容无 frontmatter 的纯 Markdown 与带标准 YAML frontmatter（name / description / triggers）的技能文档。
         */
        public static Document of(String fileName, String fallbackId, String content) {
            if (content == null || content.isBlank()) {
                return null;
            }
            String normalized = !content.isEmpty() && content.charAt(0) == 0xFEFF
                    ? content.substring(1) : content;
            Frontmatter fm = parseFrontmatter(normalized);
            String body = fm.body();

            String id = resolveId(fileName, fallbackId, fm.name());
            String headingName = null;
            String bodyDescription = "";
            for (String line : body.split("\r?\n")) {
                String text = line.trim();
                if (text.isEmpty()) {
                    continue;
                }
                Matcher heading = HEADING.matcher(text);
                if (heading.matches()) {
                    headingName = headingName == null ? heading.group(1) : headingName;
                } else if (bodyDescription.isEmpty()) {
                    bodyDescription = text;
                }
            }
            String name = headingName != null ? headingName
                    : (fm.name() != null && !fm.name().isBlank() ? fm.name() : id);
            String rawDesc = fm.description() != null && !fm.description().isBlank()
                    ? fm.description() : bodyDescription;
            String description = rawDesc.length() <= DESCRIPTION_MAX_CHARS
                    ? rawDesc : rawDesc.substring(0, DESCRIPTION_MAX_CHARS) + "…";
            String effectiveContent = fm.present() && !body.isBlank() ? body : normalized;
            return new Document(id, name, description, effectiveContent, fm.triggers());
        }

        private static String resolveId(String fileName, String fallbackId, String fmName) {
            String lower = fileName == null ? "" : fileName.toLowerCase(Locale.ROOT);
            if (lower.endsWith(".skill.md")) {
                return fileName.substring(0, fileName.length() - ".skill.md".length());
            }
            if ("skill.md".equals(lower)) {
                if (fmName != null && !fmName.isBlank()) {
                    return fmName.trim();
                }
                if (fallbackId != null && !fallbackId.isBlank()) {
                    return fallbackId.trim();
                }
            }
            if (fmName != null && !fmName.isBlank()) {
                return fmName.trim();
            }
            if (fallbackId != null && !fallbackId.isBlank()) {
                return fallbackId.trim();
            }
            return fileName == null ? "skill" : fileName;
        }
    }

    private record Frontmatter(boolean present, String name, String description, List<String> triggers, String body) {
    }

    /** 轻量 YAML frontmatter 解析：提取标量 name/description 与列表 triggers，不依赖第三方 YAML 库。 */
    private static Frontmatter parseFrontmatter(String text) {
        String[] lines = text.split("\r?\n", -1);
        int start = 0;
        while (start < lines.length && lines[start].trim().isEmpty()) {
            start++;
        }
        if (start >= lines.length || !"---".equals(lines[start].trim())) {
            return new Frontmatter(false, null, null, List.of(), text);
        }
        int end = -1;
        for (int i = start + 1; i < lines.length; i++) {
            String t = lines[i].trim();
            if ("---".equals(t) || "...".equals(t)) {
                end = i;
                break;
            }
        }
        if (end < 0) {
            return new Frontmatter(false, null, null, List.of(), text);
        }
        String name = null;
        StringBuilder desc = new StringBuilder();
        List<String> triggers = new ArrayList<>();
        String currentKey = null;
        boolean multilineDesc = false;

        for (int i = start + 1; i < end; i++) {
            String raw = lines[i];
            String trimmed = raw.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            boolean indented = !raw.isEmpty() && (raw.charAt(0) == ' ' || raw.charAt(0) == '\t');
            if (!indented) {
                multilineDesc = false;
                int colon = raw.indexOf(':');
                if (colon <= 0) {
                    currentKey = null;
                    continue;
                }
                String key = raw.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                String val = raw.substring(colon + 1).trim();
                currentKey = key;
                switch (key) {
                    case "name" -> name = unquote(val);
                    case "description" -> {
                        if ("|".equals(val) || ">".equals(val) || "|-".equals(val) || ">-".equals(val) || val.isEmpty()) {
                            multilineDesc = true;
                        } else {
                            desc.setLength(0);
                            desc.append(unquote(val));
                        }
                    }
                    case "triggers" -> {
                        if (val.startsWith("[") && val.endsWith("]")) {
                            for (String item : val.substring(1, val.length() - 1).split(",")) {
                                String cleaned = unquote(item.trim());
                                if (!cleaned.isEmpty()) {
                                    triggers.add(cleaned);
                                }
                            }
                        } else if (!val.isEmpty()) {
                            String cleaned = unquote(val);
                            if (!cleaned.isEmpty()) {
                                triggers.add(cleaned);
                            }
                        }
                    }
                    default -> {
                        // 其他元数据字段（version / downstream 等）忽略
                    }
                }
            } else if ("triggers".equals(currentKey) && trimmed.startsWith("-")) {
                String item = unquote(trimmed.substring(1).trim());
                if (!item.isEmpty()) {
                    triggers.add(item);
                }
            } else if ("description".equals(currentKey) && multilineDesc) {
                if (!desc.isEmpty()) {
                    desc.append(' ');
                }
                desc.append(trimmed);
            }
        }
        StringBuilder body = new StringBuilder();
        for (int i = end + 1; i < lines.length; i++) {
            if (i > end + 1) {
                body.append('\n');
            }
            body.append(lines[i]);
        }
        return new Frontmatter(true, name, desc.isEmpty() ? null : desc.toString(), triggers, body.toString().trim());
    }

    private static String unquote(String s) {
        if (s == null) {
            return "";
        }
        String t = s.trim();
        if (t.length() >= 2 && ((t.startsWith("\"") && t.endsWith("\"")) || (t.startsWith("'") && t.endsWith("'")))) {
            return t.substring(1, t.length() - 1).trim();
        }
        return t;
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
                catalog.append(catalogLine(document)).append('\n'));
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

    /** 全部已加载技能的标识（文档技能在前，已注册技能在后）。 */
    public List<String> skillIds() {
        List<String> ids = new ArrayList<>(documents.keySet());
        if (registered != null) {
            registered.all().stream()
                    .map(Skill::id)
                    .filter(id -> !documents.containsKey(id))
                    .sorted()
                    .forEach(ids::add);
        }
        return List.copyOf(ids);
    }

    private static String catalogLine(Document document) {
        String base = line(document.id(), document.name(), document.description());
        if (document.triggers().isEmpty()) {
            return base;
        }
        return base + "（触发词：" + String.join("、", document.triggers()) + "）";
    }

    /** 是否没有任何技能；没有技能时不注册工具、不注入清单。 */
    public boolean isEmpty() {
        return catalog.isEmpty();
    }

    /** 注入 system 的技能清单（测试与宿主诊断用），没有技能时为空串。 */
    public String catalog() {
        return catalog;
    }

    // ------------------------------------------------------------ 拦截器：注入技能清单 / 预激活命中技能

    @Override
    public int order() {
        return 30;
    }

    @Override
    public Mono<ChatRequest> before(ChatRequest in, InterceptorContext ctx) {
        if (catalog.isEmpty()) {
            return Mono.just(in);
        }
        List<String> explicit = ctx != null ? ctx.attr(EXPLICIT_SKILLS_KEY) : null;
        Set<String> activeDocIds = new LinkedHashSet<>();
        List<Skill> explicitExecutables = new ArrayList<>();

        // 1) 显式声明的技能：文档技能直接激活，已注册可执行技能引导调用，未知技能立即报错提示
        if (explicit != null && !explicit.isEmpty()) {
            for (String rawId : explicit) {
                String id = rawId == null ? "" : rawId.trim();
                if (documents.containsKey(id)) {
                    activeDocIds.add(id);
                } else if (registered != null && registered.find(id).isPresent()) {
                    explicitExecutables.add(registered.find(id).get());
                } else {
                    return Mono.error(new IllegalArgumentException(
                            "未加载技能: " + id + "（可用: " + skillIds() + "）"));
                }
            }
        }

        // 2) 声明了 triggers 的文档技能：若原始请求命中触发词则自动预激活（兼容 JSON 模式与无工具模型）
        String requestText = collectRequestText(in);
        if (!requestText.isEmpty()) {
            String lowerText = requestText.toLowerCase(Locale.ROOT);
            for (Document doc : documents.values()) {
                if (!activeDocIds.contains(doc.id()) && matchesAnyTrigger(lowerText, doc.triggers())) {
                    activeDocIds.add(doc.id());
                }
            }
        }

        boolean hasUseSkillTool = in.tools().stream().anyMatch(tool -> NAME.equals(tool.name()));
        if (activeDocIds.isEmpty() && explicitExecutables.isEmpty()) {
            if (!hasUseSkillTool) {
                return Mono.just(in);
            }
            return Mono.just(in.toBuilder()
                    .messages(Message.prependSystem(in.messages(), catalog + "\n"))
                    .build());
        }

        StringBuilder injected = new StringBuilder();
        List<String> usedIds = new ArrayList<>();
        String existingSystem = collectSystemText(in);
        for (String id : activeDocIds) {
            Document doc = documents.get(id);
            recordUse(doc.name(), doc.id());
            usedIds.add(doc.id());
            // 若宿主尚未在 system 中手动拼接该技能全文，则自动注入正文并提示无需重复调用 use_skill
            if (!alreadyPresent(existingSystem, doc.content())) {
                injected.append("# 已激活技能：").append(label(doc.name(), doc.id()))
                        .append("\n以下技能已自动加载生效，请直接按说明处理当前请求，无需再调用 use_skill 重复加载：\n\n")
                        .append(doc.content().trim()).append("\n\n");
            }
        }
        if (!explicitExecutables.isEmpty()) {
            injected.append("# 指定使用以下可执行技能\n请优先调用 use_skill 工具执行：");
            for (Skill skill : explicitExecutables) {
                injected.append(line(skill.id(), skill.name(), skill.description())).append('\n');
            }
            injected.append('\n');
        }
        if (hasUseSkillTool) {
            injected.append(catalog).append('\n');
        }
        if (ctx != null && !usedIds.isEmpty()) {
            ctx.attr(USED_SKILLS_KEY, List.copyOf(usedIds));
        }
        if (injected.isEmpty()) {
            return Mono.just(in);
        }
        return Mono.just(in.toBuilder()
                .messages(Message.prependSystem(in.messages(), injected.toString()))
                .build());
    }

    private static String collectRequestText(ChatRequest in) {
        StringBuilder sb = new StringBuilder();
        for (Message m : in.messages()) {
            if ((m.role() == Message.Role.USER || m.role() == Message.Role.SYSTEM) && m.content() != null) {
                sb.append(m.content()).append('\n');
            }
        }
        return sb.toString();
    }

    private static String collectSystemText(ChatRequest in) {
        StringBuilder sb = new StringBuilder();
        for (Message m : in.messages()) {
            if (m.role() == Message.Role.SYSTEM && m.content() != null) {
                sb.append(m.content()).append('\n');
            }
        }
        return sb.toString();
    }

    private static boolean matchesAnyTrigger(String lowerText, List<String> triggers) {
        if (triggers == null || triggers.isEmpty()) {
            return false;
        }
        for (String trigger : triggers) {
            if (trigger != null && !trigger.isBlank()
                    && lowerText.contains(trigger.trim().toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    /** 简单去重：若宿主已将同一份技能正文放进 system，避免重复塞入浪费上下文。 */
    private static boolean alreadyPresent(String existingSystem, String docContent) {
        if (existingSystem.isEmpty() || docContent == null || docContent.isBlank()) {
            return false;
        }
        String trimmed = docContent.trim();
        String fingerprint = trimmed.length() <= 120 ? trimmed : trimmed.substring(0, 120);
        return existingSystem.contains(fingerprint);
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

    /** 记录一次技能使用：模型按语义调用技能，触发词/显式激活，或自动编排执行技能子任务时调用。 */
    public static void recordUse(String name, String id) {
        String skillId = id != null && !id.isBlank() ? id : name;
        log.info("used skill :{}", skillId);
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
