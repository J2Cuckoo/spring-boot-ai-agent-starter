package com.agent;

import com.agent.config.AgentAutoConfiguration;
import com.agent.model.Provider;
import com.agent.model.ProviderType;
import com.agent.pipeline.impl.SkillInjectInterceptor;
import com.agent.skill.DefaultSkillManager;
import com.agent.skill.Skill;
import com.agent.skill.SkillProgress;
import com.agent.skill.SkillResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 每次模型交互打印自动加载的技能（端到端）：本地平台收到的每个请求，
 * 都对应一行列出本次自动加载技能的日志；没有加载任何技能时不打印。
 */
@Timeout(30)
class AgentSkillLoadLogTest {

    private static final String LOADED = "自动加载技能：2 个（问候（greet）、回显（echo））";

    @Test
    void everyModelInteractionLogsTheAutoLoadedSkills() throws InterruptedException {
        try (LocalPlatform platform = LocalPlatform.start((streaming, body) -> streaming
                ? LocalPlatform.Reply.sse("好") : LocalPlatform.Reply.chat("好"))) {
            DefaultSkillManager manager = new DefaultSkillManager();
            manager.register(new TestSkill("greet", "问候", "打招呼"));
            manager.register(new TestSkill("echo", "回显", "原样返回"));
            Agent agent = Agent.builder()
                    .registerProvider(Provider.builder("local", ProviderType.OPENAI_CHAT_COMPLETIONS)
                            .baseUrl(platform.baseUrl())
                            .apiKey("k")
                            .build())
                    .defaultModel("local:gpt-x")
                    .skillManager(manager)
                    .build();
            try (LogCapture logs = new LogCapture(SkillInjectInterceptor.class)) {
                agent.chat("一").write();
                agent.chat("二").using("local:qwen-y").write();
                agent.chat("三").stream().subscribe(e -> {
                }).write();

                // 一次交互一行：阻塞、切换模型、流式各一次
                assertThat(platform.requests()).hasSize(3);
                assertThat(logs.messages()).containsExactly(
                        "local:gpt-x " + LOADED, "local:qwen-y " + LOADED, "local:gpt-x " + LOADED);
                // 技能清单确实注入到了每一次请求
                assertThat(platform.requests()).allSatisfy(body -> assertThat(body).contains("# 可用技能"));
            } finally {
                agent.close();
            }
        }
    }

    @Test
    void printsNothingWhenNoSkillIsLoaded() throws InterruptedException {
        // Spring 宿主：技能注入拦截器始终装配，但没有加载任何技能时每个模型调用都不打印
        try (LocalPlatform platform = LocalPlatform.start((streaming, body) -> streaming
                ? LocalPlatform.Reply.sse("好") : LocalPlatform.Reply.chat("好"));
             LogCapture logs = new LogCapture(SkillInjectInterceptor.class)) {
            new ApplicationContextRunner()
                    .withConfiguration(AutoConfigurations.of(AgentAutoConfiguration.class))
                    .withPropertyValues(
                            "spring.agent.default-model=local:gpt-x",
                            "spring.agent.providers[0].local.base-url=" + platform.baseUrl(),
                            "spring.agent.providers[0].local.api-key=k")
                    .run(ctx -> {
                        Agent agent = ctx.getBean(Agent.class);
                        agent.chat("一").write();
                        agent.chat("二").write();

                        // 两次模型交互都发生，但没有任何技能加载：不打印
                        assertThat(platform.requests()).hasSize(2);
                        assertThat(platform.requests()).noneMatch(body -> body.contains("可用技能"));
                        assertThat(logs.messages()).isEmpty();
                    });
        }
    }

    private record TestSkill(String id, String name, String description) implements Skill {

        @Override
        public SkillResult execute(Map<String, Object> args, SkillProgress progress) {
            return SkillResult.ok("ok");
        }
    }
}
