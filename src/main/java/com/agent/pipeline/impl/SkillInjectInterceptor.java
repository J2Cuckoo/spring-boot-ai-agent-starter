package com.agent.pipeline.impl;

import com.agent.contract.ChatEvent;
import com.agent.contract.ChatRequest;
import com.agent.contract.Message;
import com.agent.pipeline.Interceptor;
import com.agent.pipeline.InterceptorContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 技能注入拦截器：把宿主提供的一份或多份 skill.md（或技能清单）组装进 system 上下文。
 * skill.md 由宿主应用提供（{@code spring.agent.skills.paths} 或宿主 classpath 的
 * {@code skills/*.skill.md}），SDK 自身不内置任何 skill.md。
 * 注入文本与技能摘要在构造期预计算，请求期零额外开销。
 * 每次模型交互打印本次自动加载的技能（INFO）；没有加载任何技能时不打印。
 */
public final class SkillInjectInterceptor implements Interceptor {

    private static final Logger log = LoggerFactory.getLogger(SkillInjectInterceptor.class);

    /** Markdown 标题行：未提供技能名称时据此识别文档标题。 */
    private static final Pattern HEADING = Pattern.compile("^#{1,6}\\s+(.+?)\\s*#*\\s*$");

    private final List<String> skillDocs;
    /** 实际加载（注入）的技能名称，按注入顺序；为空表示没有加载任何技能。 */
    private final List<String> skillNames;
    private final String injected;
    /** 每次交互打印的技能摘要，构造期预计算。 */
    private final String loaded;

    /**
     * 一份技能文档及其覆盖的技能名称：skill.md 一份文档是一个技能；
     * 已注册技能清单一份文档覆盖多个技能。
     */
    public record Document(List<String> skills, String content) {

        public Document {
            if (skills.isEmpty()) {
                throw new IllegalArgumentException("技能文档至少登记一个技能名称");
            }
            skills = List.copyOf(skills);
        }

        /** 单技能文档。 */
        public static Document of(String skill, String content) {
            return new Document(List.of(skill), content);
        }
    }

    /** 未提供技能名称：每份文档按一个技能计，名称取文档首个标题，无标题记为「未命名技能」。 */
    public SkillInjectInterceptor(List<String> skillDocs) {
        this(new SkillSet(skillDocs == null ? List.of()
                : skillDocs.stream().map(doc -> Document.of(titleOf(doc), doc)).toList()));
    }

    /** 构造入参：带技能名称的文档集（独立类型，避免与 {@code (List<String>)} 构造器签名冲突）。 */
    private record SkillSet(List<Document> documents) {
    }

    private SkillInjectInterceptor(SkillSet skillSet) {
        this.skillDocs = skillSet.documents().stream().map(Document::content).toList();
        // 空内容的文档不构成技能，不计入加载
        List<Document> effective = skillSet.documents().stream()
                .filter(d -> !d.content().trim().isEmpty())
                .toList();
        this.injected = effective.isEmpty() ? "" : "# 可用技能\n\n" + effective.stream()
                .map(Document::content)
                .map(String::trim)
                .collect(Collectors.joining("\n\n---\n\n")) + "\n\n";
        this.skillNames = effective.stream().flatMap(d -> d.skills().stream()).toList();
        this.loaded = skillNames.size() + " 个（" + String.join("、", skillNames) + "）";
    }

    /** 按技能名称与文档构造：每份文档登记它覆盖的技能，供每次交互打印。 */
    public static SkillInjectInterceptor of(List<Document> documents) {
        return new SkillInjectInterceptor(new SkillSet(documents));
    }

    /** 已装配的技能文档（测试与宿主诊断用）。 */
    public List<String> skillDocs() {
        return skillDocs;
    }

    /** 自动加载的全部技能名称，按注入顺序。 */
    public List<String> skillNames() {
        return skillNames;
    }

    @Override
    public int order() {
        return 30;
    }

    @Override
    public Mono<ChatRequest> before(ChatRequest in, InterceptorContext ctx) {
        if (injected.isEmpty()) {
            return Mono.just(in);   // 没有加载任何技能：不注入，也不打印
        }
        log.info("{} 自动加载技能：{}", ctx.namespace(), loaded);
        return Mono.just(in.toBuilder()
                .messages(Message.prependSystem(in.messages(), injected))
                .build());
    }

    @Override
    public Flux<ChatEvent> after(Flux<ChatEvent> events, InterceptorContext ctx) {
        return events;
    }

    private static String titleOf(String doc) {
        for (String line : doc.split("\n")) {
            Matcher heading = HEADING.matcher(line);
            if (heading.matches()) {
                return heading.group(1);
            }
        }
        return "未命名技能";
    }
}
