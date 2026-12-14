package com.agent.config;

import com.agent.Agent;
import com.agent.model.ModelRegistry;
import com.agent.resilience.ResilienceManager;
import com.agent.transport.NettyHttpClient;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class AgentAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(AgentAutoConfiguration.class))
            .withPropertyValues(
                    "spring.agent.default-model=openai:main",
                    "spring.agent.providers.openai.type=OPENAI",
                    "spring.agent.providers.openai.base-url=http://localhost:18080",
                    "spring.agent.providers.openai.api-key=test-key",
                    "spring.agent.models.main.provider=openai",
                    "spring.agent.models.main.model-name=gpt-test",
                    "spring.agent.models.main.temperature=0.7",
                    "spring.agent.memory.database=15",
                    "spring.agent.memory.cache.ttl=30m",
                    "spring.agent.memory.cache.max-size=20MB");

    @Test
    void bindsHostConfigAndAssemblesBeans() {
        runner.run(ctx -> {
            assertThat(ctx).hasSingleBean(Agent.class);
            assertThat(ctx).hasSingleBean(ModelRegistry.class);
            assertThat(ctx).hasSingleBean(com.agent.transport.NettyHttpClient.class);
            assertThat(ctx).hasSingleBean(com.agent.skill.SkillManager.class);
            assertThat(ctx).hasSingleBean(com.agent.skill.SkillTool.class);
            assertThat(ctx).doesNotHaveBean(com.agent.memory.MemoryStore.class);   // 无 Redis，降级关闭
            assertThat(ctx).doesNotHaveBean(com.agent.pipeline.impl.MemoryInterceptor.class);

            ModelRegistry registry = ctx.getBean(ModelRegistry.class);
            assertThat(registry.resolve("openai:main").modelName()).isEqualTo("gpt-test");
            assertThat(registry.resolve("openai:main").temperature()).isEqualTo(0.7);

            Agent agent = ctx.getBean(Agent.class);
            // 四种终结方式链路装配：chat 不触发调用；注册表贯通到 Agent
            assertThat(agent.chat("hi")).isNotNull();
            assertThat(agent.resolvedRef(agent.chat("hi"))).isEqualTo("openai:main");
        });
    }

    @Test
    void thinkingModeDefaultsFlowFromProviderToModels() {
        // 思考模式默认值：provider 级 → 模型级覆盖；未声明的模型同样继承 provider 级
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(AgentAutoConfiguration.class))
                .withPropertyValues(
                        "spring.agent.providers[0].qwen.base-url=http://localhost:18080",
                        "spring.agent.providers[0].qwen.thinking=false",
                        "spring.agent.providers[0].qwen.models[0]=qwen3",
                        "spring.agent.providers[0].qwen.models[1].name=reasoner",
                        "spring.agent.providers[0].qwen.models[1].model-name=qwen3-max",
                        "spring.agent.providers[0].qwen.models[1].thinking=true",
                        "spring.agent.providers[0].qwen.models[2].name=odd",
                        "spring.agent.providers[0].qwen.models[2].model-name=qwen3-odd",
                        "spring.agent.providers[0].qwen.models[2].thinking=maybe",
                        "spring.agent.models.legacy.provider=qwen",
                        "spring.agent.models.legacy.model-name=qwen3-legacy",
                        "spring.agent.models.legacy.thinking=true")
                .run(ctx -> {
                    ModelRegistry registry = ctx.getBean(ModelRegistry.class);
                    assertThat(registry.resolve("qwen:qwen3").thinking()).isFalse();
                    assertThat(registry.resolve("qwen:qwen3-unlisted").thinking()).isFalse();
                    assertThat(registry.resolve("qwen:reasoner").thinking()).isTrue();
                    // 只认 true / false：其余写法按未配置处理，回落 provider 级默认
                    assertThat(registry.resolve("qwen:odd").thinking()).isFalse();
                    assertThat(registry.resolve("qwen:legacy").thinking()).isTrue();
                    // 未配置思考模式的提供商：由平台决定
                    registry.registerProvider(com.agent.model.Provider.openai("k"));
                    assertThat(registry.resolve("openai:gpt-x").thinking()).isNull();
                });
    }

    @Test
    void humanGateOffByDefault() {
        runner.run(ctx -> assertThat(ctx).doesNotHaveBean(com.agent.pipeline.impl.HumanizeInterceptor.class));
    }

    @Test
    void humanGateOnRequiresModel() {
        runner.withPropertyValues(
                        "spring.agent.gate.human-gate=true",
                        "spring.agent.gate.model=openai:main")
                .run(ctx -> assertThat(ctx).hasSingleBean(com.agent.pipeline.impl.HumanizeInterceptor.class));
    }

    @Test
    void wiresResilienceAndTransportConfigIntoAgent() {
        runner.withPropertyValues(
                        "spring.agent.resilience.enabled=false",
                        "spring.agent.resilience.retry-max-attempts=5",
                        "spring.agent.resilience.request-timeout=45s",
                        "spring.agent.resilience.first-token-timeout=20s",
                        "spring.agent.resilience.inter-event-idle=15s",
                        "spring.agent.transport.connect-timeout-ms=3210",
                        "spring.agent.transport.request-timeout-ms=12345",
                        "spring.agent.transport.idle-timeout-sec=77")
                .run(ctx -> {
                    Agent agent = ctx.getBean(Agent.class);
                    ResilienceManager resilience = ctx.getBean(ResilienceManager.class);
                    NettyHttpClient http = ctx.getBean(NettyHttpClient.class);

                    // Agent 与拦截器共享同一份 ResilienceManager 及配置，避免 enabled=false 双层重试
                    assertThat(agent.resilience()).isSameAs(resilience);
                    assertThat(agent.config().resilience()).isSameAs(resilience.config());
                    assertThat(agent.config().resilience().enabled()).isFalse();
                    assertThat(agent.config().resilience().retryMaxAttempts()).isEqualTo(5);
                    assertThat(agent.config().resilience().requestTimeout()).isEqualTo(Duration.ofSeconds(45));
                    assertThat(agent.config().resilience().firstTokenTimeout()).isEqualTo(Duration.ofSeconds(20));
                    assertThat(agent.config().resilience().interEventIdle()).isEqualTo(Duration.ofSeconds(15));

                    assertThat(agent.config().httpClient()).isSameAs(http);
                    assertThat(agent.config().transport()).isSameAs(http.config());
                    assertThat(agent.config().transport().connectTimeoutMs()).isEqualTo(3210);
                    assertThat(agent.config().transport().requestTimeoutMs()).isEqualTo(12345);
                    assertThat(agent.config().transport().idleTimeoutSec()).isEqualTo(77);
                });
    }
}
