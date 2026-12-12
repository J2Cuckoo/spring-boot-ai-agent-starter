package com.agent.skill;

import ch.qos.logback.classic.Level;
import com.agent.LogCapture;
import com.agent.contract.ChatRequest;
import com.agent.contract.Message;
import com.agent.contract.ToolSpec;
import com.agent.model.ModelConfig;
import com.agent.pipeline.InterceptorContext;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

class SkillToolTest {

    private static final String PRICING =
            "# 定价分析\n根据竞品信息给出定价建议\n\n## 步骤\n1. 列出竞品\n2. 对比定价\n3. 给出建议区间与理由";
    private static final String CATALOG_HEADER = """
            # 可用技能
            需要运用下列技能时，先调用 use_skill 工具（skill 填技能标识）加载并使用，再按返回的说明或结果处理当前请求；与当前请求无关的技能不要调用。
            """;

    /** 记录入参并原样回显的假技能。 */
    private static final class EchoSkill implements Skill {

        final List<Map<String, Object>> argsSeen = new CopyOnWriteArrayList<>();

        @Override
        public String id() {
            return "echo";
        }

        @Override
        public String name() {
            return "回显";
        }

        @Override
        public String description() {
            return "原样返回";
        }

        @Override
        public SkillResult execute(Map<String, Object> args, SkillProgress progress) {
            argsSeen.add(args);
            return SkillResult.ok("回显：" + args.get("text"));
        }
    }

    private static SkillManager manager(Skill... skills) {
        DefaultSkillManager manager = new DefaultSkillManager();
        for (Skill skill : skills) {
            manager.register(skill);
        }
        return manager;
    }

    private static ChatRequest request(ToolSpec... tools) {
        return ChatRequest.builder()
                .addMessage(Message.user("调研竞品并给出定价建议"))
                .tools(List.of(tools))
                .build();
    }

    private static InterceptorContext ctx() {
        return new InterceptorContext("openai:m", ModelConfig.of("m", "openai", "gpt"), null);
    }

    @Test
    void skillMdIsLoadedOnUseAndLogged() {
        SkillTool tool = new SkillTool(List.of(SkillTool.Document.of("pricing.skill.md", PRICING)), null);
        try (LogCapture logs = new LogCapture(SkillTool.class)) {
            String result = tool.execute(Map.of("skill", "pricing"));

            // 使用的那一刻打印，并把技能说明全文返回给模型
            assertThat(logs.messages()).containsExactly("used skill :pricing");
            assertThat(logs.events()).allMatch(e -> e.getLevel() == Level.INFO);
            assertThat(result).isEqualTo("已加载技能「定价分析」，请按以下说明处理当前请求：\n\n" + PRICING);
        }
    }

    @Test
    void registeredSkillIsExecutedWithArgsAndLogged() {
        EchoSkill echo = new EchoSkill();
        SkillTool tool = new SkillTool(List.of(), manager(echo));
        try (LogCapture logs = new LogCapture(SkillTool.class)) {
            String result = tool.execute(Map.of("skill", "echo", "args", Map.of("text", "你好")));

            assertThat(result).isEqualTo("回显：你好");
            assertThat(echo.argsSeen).containsExactly(Map.of("text", "你好"));
            assertThat(logs.messages()).containsExactly("used skill :echo");
        }
    }

    @Test
    void failedRegisteredSkillReportsFailure() {
        Skill broken = new Skill() {
            @Override
            public String id() {
                return "broken";
            }

            @Override
            public String name() {
                return "坏技能";
            }

            @Override
            public String description() {
                return "总是失败";
            }

            @Override
            public SkillResult execute(Map<String, Object> args, SkillProgress progress) {
                return SkillResult.fail("缺少数据");
            }
        };
        SkillTool tool = new SkillTool(List.of(), manager(broken));

        assertThat(tool.execute(Map.of("skill", "broken"))).isEqualTo("技能「坏技能（broken）」执行失败：缺少数据");
    }

    @Test
    void nothingIsLoggedWhenNoSkillIsUsed() {
        SkillTool tool = new SkillTool(List.of(SkillTool.Document.of("pricing.skill.md", PRICING)), manager(new EchoSkill()));
        try (LogCapture logs = new LogCapture(SkillTool.class)) {
            // 标识不存在、缺少标识：都不是使用，不打印
            assertThat(tool.execute(Map.of("skill", "ghost"))).startsWith("技能不存在：ghost");
            assertThat(tool.execute(Map.of())).startsWith("缺少技能标识");
            assertThat(logs.messages()).isEmpty();
        }
    }

    @Test
    void catalogListsSkillsAndIsInjectedOnlyWhenTheToolIsPresent() {
        SkillTool tool = new SkillTool(List.of(SkillTool.Document.of("pricing.skill.md", PRICING)), manager(new EchoSkill()));
        String catalog = CATALOG_HEADER + "- pricing：定价分析——根据竞品信息给出定价建议\n" + "- echo：回显——原样返回\n";
        assertThat(tool.catalog()).isEqualTo(catalog);

        // 请求带 use_skill 工具：只注入清单，技能说明全文不进提示词（用到时才加载）
        String system = tool.before(request(tool.spec()), ctx()).block().messages().get(0).content();
        assertThat(system).isEqualTo(catalog + "\n");
        assertThat(system).doesNotContain("给出建议区间与理由");

        // 请求不带 use_skill（显式指定了别的工具，或没有任何工具）：不注入
        ChatRequest otherTool = request(ToolSpec.of("weather", "查天气", Map.of()));
        assertThat(tool.before(otherTool, ctx()).block().messages()).isEqualTo(otherTool.messages());
        ChatRequest noTool = request();
        assertThat(tool.before(noTool, ctx()).block().messages()).isEqualTo(noTool.messages());
    }

    @Test
    void toolDefinitionOffersEveryLoadedSkillById() {
        SkillTool tool = new SkillTool(List.of(SkillTool.Document.of("pricing.skill.md", PRICING)), manager(new EchoSkill()));

        assertThat(tool.name()).isEqualTo("use_skill");
        // skill 标识的取值范围：skill.md 在前，已注册技能在后
        assertThat(skillIds(tool)).containsExactly("pricing", "echo");
        assertThat(tool.parameters().get("required")).isEqualTo(List.of("skill"));
    }

    /** 工具参数里 skill 标识的取值范围。 */
    @SuppressWarnings("unchecked")
    private static List<String> skillIds(SkillTool tool) {
        Map<String, Object> properties = (Map<String, Object>) tool.parameters().get("properties");
        return (List<String>) ((Map<String, Object>) properties.get("skill")).get("enum");
    }

    @Test
    void isEmptyWhenNothingIsLoaded() {
        assertThat(new SkillTool(List.of(), null).isEmpty()).isTrue();
        assertThat(new SkillTool(List.of(), manager()).isEmpty()).isTrue();
        // 空内容的 skill.md 不构成技能
        assertThat(SkillTool.Document.of("blank.skill.md", "  \n")).isNull();
        assertThat(new SkillTool(List.of(SkillTool.Document.of("pricing.skill.md", PRICING)), null).isEmpty()).isFalse();
    }

    @Test
    void skillMdNameAndDescriptionAreParsedFromTheDocument() {
        // 名称取首个标题，说明取标题后的第一段
        SkillTool.Document titled = SkillTool.Document.of("pricing.skill.md", PRICING);
        assertThat(titled.id()).isEqualTo("pricing");
        assertThat(titled.name()).isEqualTo("定价分析");
        assertThat(titled.description()).isEqualTo("根据竞品信息给出定价建议");
        // 没有标题：名称取文件名，说明取第一段
        SkillTool.Document untitled = SkillTool.Document.of("translate.skill.md", "\n翻译成英文并润色。\n\n正文");
        assertThat(untitled.name()).isEqualTo("translate");
        assertThat(untitled.description()).isEqualTo("翻译成英文并润色。");
        // 过长的说明在清单里截断，全文保留
        SkillTool.Document verbose = SkillTool.Document.of("long.skill.md", "# 长技能\n" + "长".repeat(300));
        assertThat(verbose.description()).hasSize(201).endsWith("…");
        assertThat(verbose.content()).contains("长".repeat(300));
    }

    @Test
    void yamlFrontmatterParsesNameDescriptionTriggersAndBody() {
        String md = """
                ---
                name: project-plan
                description: 灵感立项与故事拆线说明。
                version: 1.0
                triggers:
                  - 一句话灵感
                  - 立项整合
                downstream:
                  - skill: next-step
                    role: 后续输入
                ---

                # 灵感立项
                这里是具体执行规范。
                """;
        // 标准目录结构 SKILL.md：id 取 frontmatter name，展示名取正文标题，description 不再被误解析为 ---
        SkillTool.Document doc = SkillTool.Document.of("SKILL.md", "fallback-dir", md);
        assertThat(doc).isNotNull();
        assertThat(doc.id()).isEqualTo("project-plan");
        assertThat(doc.name()).isEqualTo("灵感立项");
        assertThat(doc.description()).isEqualTo("灵感立项与故事拆线说明。");
        assertThat(doc.triggers()).containsExactly("一句话灵感", "立项整合");
        assertThat(doc.content()).startsWith("# 灵感立项").doesNotContain("version: 1.0");

        SkillTool tool = new SkillTool(List.of(doc), null);
        assertThat(tool.catalog())
                .contains("- project-plan：灵感立项——灵感立项与故事拆线说明。（触发词：一句话灵感、立项整合）");
    }

    @Test
    void triggersAutoActivateSkillEvenWithoutToolsAndLogUsage() {
        String md = """
                ---
                name: plan-skill
                description: 项目规划技能
                triggers: [立项整合, 故事灵感线]
                ---
                请按三步整合项目。
                """;
        SkillTool tool = new SkillTool(List.of(SkillTool.Document.of("SKILL.md", null, md)), null);

        // 命中触发词：即便请求处于无工具模式（如模型不支持工具或 JSON 模式），也能自动预激活并打印日志
        try (LogCapture logs = new LogCapture(SkillTool.class)) {
            InterceptorContext context = ctx();
            ChatRequest hit = ChatRequest.builder()
                    .addMessage(Message.user("帮我做一次立项整合"))
                    .responseFormat("json")
                    .build();
            ChatRequest out = tool.before(hit, context).block();
            assertThat(out.messages().get(0).content()).contains("请按三步整合项目。");
            assertThat(logs.messages()).containsExactly("used skill :plan-skill");
            assertThat(context.<List<String>>attr(SkillTool.USED_SKILLS_KEY)).containsExactly("plan-skill");
        }

        // 未命中触发词：不预激活、不打日志
        try (LogCapture logs = new LogCapture(SkillTool.class)) {
            ChatRequest miss = ChatRequest.builder().addMessage(Message.user("今天天气真好")).build();
            ChatRequest out = tool.before(miss, ctx()).block();
            assertThat(out.messages()).isEqualTo(miss.messages());
            assertThat(logs.messages()).isEmpty();
        }
    }
}
