package com.agent;

import com.agent.config.AgentAutoConfiguration;
import com.agent.executor.ModelLimitations;
import com.agent.model.Provider;
import com.agent.model.ProviderType;
import com.agent.pipeline.Interceptor;
import com.agent.pipeline.impl.LoggingInterceptor;
import com.agent.serialize.JacksonConfig;
import com.agent.skill.DefaultSkillManager;
import com.agent.skill.Skill;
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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 模型不支持工具调用时直接请求模型（端到端，本地平台复刻硅基流动的真实回报）：
 * 平台回报「Function call is not supported for this model」后，SDK 按模型记住，
 * 同一次调用内不带工具直接重发，该模型的后续请求从组装起就不带工具——调用照常成功，全程不打印日志。
 */
@Timeout(60)
class AgentModelLimitationsTest {

    /** 硅基流动对「模型不支持工具调用」的回报原文。 */
    private static final String NO_TOOLS =
            "{\"code\":20037,\"message\":\"Function call is not supported for this model.\",\"data\":null}";
    private static final String NO_JSON_MODE =
            "{\"message\":\"response_format json_object is not supported for this model\"}";
    private static final String UNKNOWN_PARAMETER =
            "{\"error\":{\"message\":\"Unrecognized request argument supplied: enable_thinking\","
                    + "\"type\":\"invalid_request_error\",\"param\":null,\"code\":null}}";
    private static final String ANSWER = "好的。";

    private static String model(String body) {
        try {
            return JacksonConfig.text(JacksonConfig.mapper().readTree(body).path("model"), "");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static JsonNode request(String body) {
        try {
            return JacksonConfig.mapper().readTree(body);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 平台脚本：只对 r1 模型拒绝带工具定义的请求，其余正常作答。 */
    private static LocalPlatform platform() throws InterruptedException {
        return LocalPlatform.start((streaming, body) -> body.contains("\"tools\":[{") && "r1".equals(model(body))
                ? LocalPlatform.Reply.badRequest(NO_TOOLS)
                : streaming ? LocalPlatform.Reply.sse(ANSWER) : LocalPlatform.Reply.chat(ANSWER));
    }

    private static Agent agent(LocalPlatform platform, String defaultModel) {
        DefaultSkillManager manager = new DefaultSkillManager();
        manager.register(new EchoSkill());
        return Agent.builder()
                .registerProvider(Provider.builder("local", ProviderType.OPENAI_CHAT_COMPLETIONS)
                        .baseUrl(platform.baseUrl())
                        .apiKey("k")
                        .build())
                .defaultModel(defaultModel)
                .skillManager(manager)            // 有技能：每次请求都会带上 use_skill 工具
                .build();
    }

    /** 降级路径上可能打日志的两个 logger 都被捕获：全程必须一条都不打。 */
    private static void assertNothingLogged(LogCapture... captures) {
        for (LogCapture capture : captures) {
            assertThat(capture.messages()).isEmpty();
        }
    }

    @Test
    void modelWithoutToolCallSupportIsRequestedDirectlyWithoutTools() throws InterruptedException {
        try (LocalPlatform platform = platform();
             LogCapture limits = new LogCapture(ModelLimitations.class);
             LogCapture failures = new LogCapture(LoggingInterceptor.class)) {
            try (Agent agent = agent(platform, "local:r1")) {
                assertThat(agent.chat("一").write()).isEqualTo(ANSWER);
                // 第一次：平台拒绝带工具的请求 → SDK 按模型记住，同一次调用内直接请求模型
                //（不带工具、不注入技能清单），调用成功
                List<String> requests = platform.requests();
                assertThat(requests).hasSize(2);
                assertThat(requests.get(0)).contains("\"name\":\"use_skill\"").contains("可用技能");
                assertThat(requests.get(1)).doesNotContain("\"tools\"").doesNotContain("可用技能");
                // 之后该模型从一开始就不带工具，直接请求
                assertThat(agent.chat("二").write()).isEqualTo(ANSWER);
                assertThat(platform.requests()).hasSize(3);
                assertThat(platform.requests().get(2)).doesNotContain("\"tools\"").doesNotContain("可用技能");
                // 全程不打印任何东西
                assertNothingLogged(limits, failures);
            }
        }
    }

    @Test
    void limitationOfOneModelDoesNotAffectOthers() throws InterruptedException {
        try (LocalPlatform platform = platform();
             LogCapture limits = new LogCapture(ModelLimitations.class);
             LogCapture failures = new LogCapture(LoggingInterceptor.class)) {
            try (Agent agent = agent(platform, "local:r1")) {
                agent.chat("一").write();
                // 另一个模型支持工具调用：每次都照常带工具，平台也照常应答
                assertThat(agent.chat("二").using("local:tool-model").write()).isEqualTo(ANSWER);
                assertThat(model(platform.requests().get(2))).isEqualTo("tool-model");
                assertThat(platform.requests().get(2)).contains("\"name\":\"use_skill\"");
                // 回到不支持工具调用的模型：仍然不带工具
                agent.chat("三").write();
                assertThat(platform.requests().get(3)).doesNotContain("\"tools\"");
                assertNothingLogged(limits, failures);
            }
        }
    }

    @Test
    void modelWithoutJsonModeSupportStillGetsJson() throws InterruptedException {
        try (LocalPlatform platform = LocalPlatform.start((streaming, body) -> body.contains("\"response_format\"")
                ? LocalPlatform.Reply.badRequest(NO_JSON_MODE)
                : LocalPlatform.Reply.chat("{\"ok\":true}"));
             LogCapture limits = new LogCapture(ModelLimitations.class);
             LogCapture failures = new LogCapture(LoggingInterceptor.class)) {
            try (Agent agent = agent(platform, "local:r1")) {
                // 平台拒绝 JSON 输出模式 → 去掉 response_format 直接重发，提示词仍要求 JSON，解析成功
                assertThat(agent.chat("给我 JSON").write(JsonNode.class).path("ok").asBoolean()).isTrue();
                assertThat(platform.requests()).hasSize(2);
                assertThat(platform.requests().get(0)).contains("\"response_format\"");
                assertThat(platform.requests().get(1)).doesNotContain("\"response_format\"").contains("只输出合法 JSON");
                // 之后不再请求 JSON 输出模式
                assertThat(agent.chat("再来").write(JsonNode.class).path("ok").asBoolean()).isTrue();
                assertThat(platform.requests()).hasSize(3);
                assertThat(platform.requests().get(2)).doesNotContain("\"response_format\"");
                assertNothingLogged(limits, failures);
            }
        }
    }

    @Test
    void rejectedThinkingSwitchIsDroppedAndTheCallProceeds() throws InterruptedException {
        // OpenAI 对未知参数的回报原文：不认识 enable_thinking
        try (LocalPlatform platform = LocalPlatform.start((streaming, body) -> body.contains("\"enable_thinking\"")
                ? LocalPlatform.Reply.badRequest(UNKNOWN_PARAMETER)
                : streaming ? LocalPlatform.Reply.sse(ANSWER) : LocalPlatform.Reply.chat(ANSWER));
             LogCapture limits = new LogCapture(ModelLimitations.class);
             LogCapture failures = new LogCapture(LoggingInterceptor.class)) {
            try (Agent agent = agent(platform, "local:gpt-x")) {
                assertThat(agent.chat("一").thinking(false).write()).isEqualTo(ANSWER);
                List<String> requests = platform.requests();
                // 第一次：平台拒绝带开关的请求 → SDK 按模型记住，同一次调用内去掉开关重发，调用成功
                assertThat(requests).hasSize(2);
                assertThat(requests.get(0)).contains("\"enable_thinking\":false");
                assertThat(requests.get(1)).doesNotContain("enable_thinking").contains("\"name\":\"use_skill\"");
                // 之后该模型从一开始就不带开关；工具照常
                assertThat(agent.chat("二").thinking(false).write()).isEqualTo(ANSWER);
                assertThat(platform.requests()).hasSize(3);
                assertThat(platform.requests().get(2)).doesNotContain("enable_thinking").contains("\"name\":\"use_skill\"");
                // 全程不打印任何东西
                assertNothingLogged(limits, failures);
            }
        }
    }

    @Test
    void autopilotRunsOnAModelWithoutToolCallSupport() throws InterruptedException {
        // 平台：按环节脚本化应答，并拒绝一切带工具定义的请求
        try (LocalPlatform platform = LocalPlatform.start((streaming, body) -> {
            if (body.contains("\"tools\":[{")) {
                return LocalPlatform.Reply.badRequest(NO_TOOLS);
            }
            if (body.contains("依据任务制定完成标准")) {
                return LocalPlatform.Reply.chat("{\"criteria\":[\"给出定价建议\"]}");
            }
            if (body.contains("拆解主任务为子任务")) {
                return LocalPlatform.Reply.chat("{\"subtasks\":[{\"id\":\"t1-1\",\"title\":\"给出定价建议\",\"skill\":\"\","
                        + "\"args\":{},\"goals\":[1],\"dependsOn\":[]}]}");
            }
            if (body.contains("逐条判定标准是否被满足")) {
                return LocalPlatform.Reply.chat("{\"checks\":[{\"goal\":1,\"satisfied\":true}]}");
            }
            if (body.contains("执行子任务，只输出结果")) {
                return LocalPlatform.Reply.chat("建议定价 89 元");
            }
            return LocalPlatform.Reply.sse("建议定价 89 元。");
        })) {
            try (Agent agent = agent(platform, "local:r1");
                 LogCapture limits = new LogCapture(ModelLimitations.class);
                 LogCapture failures = new LogCapture(LoggingInterceptor.class);
                 LogCapture skills = new LogCapture(SkillTool.class)) {
                AgentGraph graph = new AgentGraph(agent)
                        .start("question")
                        .autopilot(a -> a.input("question").output("answer"))
                        .end("answer");

                // 模型不支持工具调用也能跑完编排，拿到最终结果
                String result = graph.execute().input("question", "调研竞品并给出定价建议").output();
                assertThat(result).isEqualTo("建议定价 89 元。");
                List<String> requests = platform.requests();
                assertThat(requests).hasSize(6);   // 首个请求被拒后直接请求一次，其后 4 次模型交互各一次
                assertThat(requests.get(0)).contains("\"name\":\"use_skill\"").contains("可用技能");
                // 重发的请求与其后的每一次交互：不带工具，也不带技能清单
                assertThat(requests.subList(1, requests.size()))
                        .allSatisfy(b -> assertThat(b).doesNotContain("\"tools\"").doesNotContain("可用技能"));
                // 模型没有调用过技能：不打印使用技能；降级过程也不打印
                assertThat(skills.messages()).isEmpty();
                assertNothingLogged(limits, failures);
            }
        }
    }

    @Test
    void springHostPutsEachInterceptorIntoTheChainOnce(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("host.skill.md"), "# 宿主技能\n宿主技能说明。");
        try (LocalPlatform platform = platform()) {
            spring(platform, dir).run(ctx -> {
                Agent agent = ctx.getBean(Agent.class);
                List<Interceptor> chain = agent.pipeline().interceptors();
                // 内置拦截器与技能工具也都是 Interceptor Bean：同一个只入链一次
                assertThat(chain.stream().distinct().count()).isEqualTo(chain.size());
                assertThat(chain).filteredOn(i -> i instanceof SkillTool).hasSize(1);
                assertThat(chain).filteredOn(i -> i instanceof LoggingInterceptor).hasSize(1);

                agent.chat("你好").write();
                // 技能清单只注入一次
                String system = request(platform.requests().get(0)).path("messages").get(0).path("content").asText();
                assertThat(system).isEqualTo(ctx.getBean(SkillTool.class).catalog() + "\n");
            });
        }
    }

    @Test
    void springHostWithoutSkillsHasNoSkillToolInTheChain() throws InterruptedException {
        try (LocalPlatform platform = platform()) {
            spring(platform, null).run(ctx -> {
                List<Interceptor> chain = ctx.getBean(Agent.class).pipeline().interceptors();
                assertThat(chain).noneMatch(i -> i instanceof SkillTool);
                assertThat(chain.stream().distinct().count()).isEqualTo(chain.size());
            });
        }
    }

    /** Spring 宿主：默认模型为支持工具调用的 tool-model。 */
    private static ApplicationContextRunner spring(LocalPlatform platform, Path skillDir) {
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(AgentAutoConfiguration.class))
                .withPropertyValues(
                        "spring.agent.default-model=local:tool-model",
                        "spring.agent.providers[0].local.base-url=" + platform.baseUrl(),
                        "spring.agent.providers[0].local.api-key=k");
        return skillDir == null ? runner
                : runner.withPropertyValues("spring.agent.skills.paths[0]=" + skillDir.toAbsolutePath());
    }

    private static final class EchoSkill implements Skill {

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
            return SkillResult.ok("ok");
        }
    }
}
