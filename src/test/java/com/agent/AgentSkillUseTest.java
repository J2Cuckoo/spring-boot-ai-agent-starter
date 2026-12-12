package com.agent;

import ch.qos.logback.classic.Level;
import com.agent.config.AgentAutoConfiguration;
import com.agent.model.Provider;
import com.agent.model.ProviderType;
import com.agent.serialize.JacksonConfig;
import com.agent.skill.DefaultSkillManager;
import com.agent.skill.Skill;
import com.agent.skill.SkillManager;
import com.agent.skill.SkillProgress;
import com.agent.skill.SkillResult;
import com.agent.skill.SkillTool;
import com.agent.workflow.AgentGraph;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 技能的加载与使用（端到端，本地平台模拟模型的工具调用）：
 * 技能启动时全部加载；模型在交互中按语义自行决定是否使用——使用的那一刻打印「使用技能」，不用不打印。
 */
@Timeout(60)
class AgentSkillUseTest {

    private static final String PRICING =
            "# 定价分析\n根据竞品信息给出定价建议\n\n## 步骤\n1. 列出竞品\n2. 对比定价\n3. 给出建议区间与理由";
    private static final String ANSWER = "建议定价 89 元。";

    /** 记录入参并回显的技能。 */
    private static final class EchoSkill implements Skill {

        final List<Map<String, Object>> argsSeen = new ArrayList<>();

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

    /** Spring 宿主注册一个技能。 */
    @Configuration(proxyBeanMethods = false)
    static class EchoSkillConfig {

        @Bean
        SkillManager hostSkillManager() {
            return manager(new EchoSkill());
        }
    }

    /**
     * 平台脚本：请求里已带工具结果则直接作答；否则请求语义命中 trigger 时使用技能（发起 use_skill 调用），
     * 其余情况不使用技能直接作答。
     */
    private static LocalPlatform platform(String trigger, String skillCallArgs) throws InterruptedException {
        return LocalPlatform.start((streaming, body) -> {
            if (!body.contains("\"role\":\"tool\"") && body.contains(trigger)) {
                return streaming
                        ? LocalPlatform.Reply.toolCallStream("call_1", SkillTool.NAME, skillCallArgs)
                        : LocalPlatform.Reply.toolCall("call_1", SkillTool.NAME, skillCallArgs);
            }
            return streaming ? LocalPlatform.Reply.sse(ANSWER) : LocalPlatform.Reply.chat(ANSWER);
        });
    }

    private static SkillManager manager(Skill... skills) {
        DefaultSkillManager manager = new DefaultSkillManager();
        for (Skill skill : skills) {
            manager.register(skill);
        }
        return manager;
    }

    /** Builder 模式的 agent：skill.md 技能 pricing 与已注册技能 echo，启动时全部加载。 */
    private static SkillTool skills() {
        return new SkillTool(List.of(SkillTool.Document.of("pricing.skill.md", PRICING)), manager(new EchoSkill()));
    }

    private static Agent agent(LocalPlatform platform, SkillTool skills) {
        return Agent.builder()
                .registerProvider(Provider.builder("local", ProviderType.OPENAI_CHAT_COMPLETIONS)
                        .baseUrl(platform.baseUrl())
                        .apiKey("k")
                        .build())
                .defaultModel("local:gpt-x")
                .tool(skills)
                .addInterceptor(skills)
                .build();
    }

    private static JsonNode request(String body) {
        try {
            return JacksonConfig.mapper().readTree(body);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String systemOf(String body) {
        return request(body).path("messages").get(0).path("content").asText();
    }

    @Test
    void modelUsesSkillBySemanticsAndUseIsLogged() throws InterruptedException {
        try (LocalPlatform platform = platform("调研竞品", "{\"skill\":\"pricing\"}")) {
            SkillTool skills = skills();
            try (Agent agent = agent(platform, skills); LogCapture logs = new LogCapture(SkillTool.class)) {
                String result = agent.chat("调研竞品并给出定价建议").write();

                assertThat(result).isEqualTo(ANSWER);
                List<String> requests = platform.requests();
                assertThat(requests).hasSize(2);
                // 使用的那一刻打印，且只打印这一次
                assertThat(logs.messages()).containsExactly("used skill :pricing");
                assertThat(logs.events()).allMatch(e -> e.getLevel() == Level.INFO);
                // 提示词里只有技能清单，技能说明全文用到时才加载
                assertThat(systemOf(requests.get(0))).isEqualTo(skills.catalog() + "\n");
                assertThat(requests.get(0)).contains("\"name\":\"use_skill\"");
                assertThat(requests.get(1)).contains("给出建议区间与理由");
            }
        }
    }

    @Test
    void interactionWithoutSkillUsePrintsNothing() throws InterruptedException {
        try (LocalPlatform platform = platform("调研竞品", "{\"skill\":\"pricing\"}")) {
            try (Agent agent = agent(platform, skills()); LogCapture logs = new LogCapture(SkillTool.class)) {
                // 语义不涉及任何技能：模型不调用 use_skill
                assertThat(agent.chat("你好").write()).isEqualTo(ANSWER);

                assertThat(platform.requests()).hasSize(1);
                assertThat(platform.requests().get(0)).doesNotContain("\"role\":\"tool\"");
                assertThat(logs.messages()).isEmpty();
            }
        }
    }

    @Test
    void registeredSkillIsExecutedWithModelGivenArgsWhenUsed() throws InterruptedException {
        try (LocalPlatform platform = platform("回声", "{\"skill\":\"echo\",\"args\":{\"text\":\"你好\"}}")) {
            try (Agent agent = agent(platform, skills()); LogCapture logs = new LogCapture(SkillTool.class)) {
                assertThat(agent.chat("请回声一下").write()).isEqualTo(ANSWER);

                // 已注册技能带入参执行，执行结果回填给模型
                assertThat(logs.messages()).containsExactly("used skill :echo");
                assertThat(platform.requests().get(1)).contains("回显：你好");
            }
        }
    }

    @Test
    void skillUseWorksOnStreamingPath() throws InterruptedException {
        try (LocalPlatform platform = platform("调研竞品", "{\"skill\":\"pricing\"}")) {
            try (Agent agent = agent(platform, skills()); LogCapture logs = new LogCapture(SkillTool.class)) {
                // 流程节点走流式协议：工具调用以增量帧下发
                AgentGraph graph = new AgentGraph(agent).start("question").node("answer").end("answer");
                String result = graph.execute().input("question", "调研竞品并给出定价建议").output();

                assertThat(result).isEqualTo(ANSWER);
                assertThat(platform.requests()).hasSize(2);
                assertThat(logs.messages()).containsExactly("used skill :pricing");
            }
        }
    }

    @Test
    void springHostWithoutSkillsAddsNothingToTheInteraction() throws InterruptedException {
        try (LocalPlatform platform = platform("调研竞品", "{\"skill\":\"pricing\"}");
             LogCapture logs = new LogCapture(SkillTool.class)) {
            spring(platform).run(ctx -> {
                assertThat(ctx.getBean(SkillTool.class).isEmpty()).isTrue();
                ctx.getBean(Agent.class).chat("调研竞品并给出定价建议").write();
            });

            // 没有加载任何技能：不提供 use_skill 工具，不注入清单，不打印
            List<String> requests = platform.requests();
            assertThat(requests).hasSize(1);
            assertThat(requests.get(0)).doesNotContain("use_skill").doesNotContain("可用技能");
            assertThat(logs.messages()).isEmpty();
        }
    }

    @Test
    void springHostLoadsEverySkillAndTheModelUsesThemBySemantics(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("host-tool.skill.md"), "# 宿主技能\n宿主自带的专属工具说明。");

        try (LocalPlatform platform = platform("宿主", "{\"skill\":\"host-tool\"}");
             LogCapture logs = new LogCapture(SkillTool.class)) {
            spring(platform)
                    .withUserConfiguration(EchoSkillConfig.class)
                    .withPropertyValues("spring.agent.skills.paths[0]=" + dir.toAbsolutePath())
                    .run(ctx -> {
                        ctx.getBean(Agent.class).chat("请用宿主技能处理").write();
                        // 启动时全部加载：配置路径的 skill.md 与已注册技能都提供给模型
                        assertThat(ctx.getBean(SkillTool.class).catalog())
                                .contains("- host-tool：宿主技能——宿主自带的专属工具说明。")
                                .contains("- echo：回显——原样返回");
                    });

            List<String> requests = platform.requests();
            assertThat(requests).hasSize(2);
            assertThat(requests.get(0)).contains("\"enum\":[\"host-tool\",\"echo\"]");
            assertThat(requests.get(1)).contains("宿主自带的专属工具说明");
            assertThat(logs.messages()).containsExactly("used skill :host-tool");
        }
    }

    @Test
    void explicitSkillAndTriggerWorkInJsonStructuredOutputMode() throws Exception {
        String md = """
                ---
                name: story-plan
                description: 故事立项技能
                triggers:
                  - 立项整合
                ---
                # 故事立项
                必须输出规范书名。
                """;
        SkillTool skills = new SkillTool(List.of(SkillTool.Document.of("SKILL.md", null, md)), null);
        // 模拟 JSON 约束模式下模型不发 tool_call 直接输出 JSON（各平台 json_object 常见行为）
        try (LocalPlatform platform = LocalPlatform.start((streaming, body) ->
                LocalPlatform.Reply.chat("{\"title\":\"星海纪元\"}"));
             Agent agent = agent(platform, skills);
             LogCapture logs = new LogCapture(SkillTool.class)) {
            // 1) 显式 .skill("story-plan") 在 write(Class) JSON 模式下直接激活并打日志
            JsonNode explicit = agent.chat("整理一下").skill("story-plan").write(JsonNode.class);
            assertThat(explicit.path("title").asText()).isEqualTo("星海纪元");
            assertThat(platform.requests().get(0)).contains("必须输出规范书名。");
            assertThat(logs.messages()).containsExactly("used skill :story-plan");

            // 2) 未显式调用 .skill，但命中 triggers 时同样自动激活并打日志
            JsonNode triggered = agent.chat("请帮我立项整合").write(JsonNode.class);
            assertThat(triggered.path("title").asText()).isEqualTo("星海纪元");
            assertThat(platform.requests().get(1)).contains("必须输出规范书名。");
            assertThat(logs.messages()).containsExactly(
                    "used skill :story-plan", "used skill :story-plan");
        }
    }

    private static ApplicationContextRunner spring(LocalPlatform platform) {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(AgentAutoConfiguration.class))
                .withPropertyValues(
                        "spring.agent.default-model=local:gpt-x",
                        "spring.agent.providers[0].local.base-url=" + platform.baseUrl(),
                        "spring.agent.providers[0].local.api-key=k");
    }
}
