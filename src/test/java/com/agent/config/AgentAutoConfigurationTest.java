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
                    "spring.agent.providers.openai.models[0].name=main",
                    "spring.agent.providers.openai.models[0].model-name=gpt-test",
                    "spring.agent.providers.openai.models[0].temperature=0.7",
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
                        "spring.agent.providers[0].qwen.models[3].name=legacy",
                        "spring.agent.providers[0].qwen.models[3].model-name=qwen3-legacy",
                        "spring.agent.providers[0].qwen.models[3].thinking=true")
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

    // ------------------------------------------------------------ 默认模型分离配置

    @Test
    void defaultProviderAndDefaultModelSplitBinds() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(AgentAutoConfiguration.class))
                .withPropertyValues(
                        "spring.agent.default-provider=openai",
                        "spring.agent.default-model=main",
                        "spring.agent.providers[0].openai.base-url=http://localhost:18080",
                        "spring.agent.providers[0].openai.api-key=test-key",
                        "spring.agent.providers[0].openai.models[0].name=main",
                        "spring.agent.providers[0].openai.models[0].model-name=gpt-test")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    Agent agent = ctx.getBean(Agent.class);
                    assertThat(agent.resolvedRef(agent.chat("hi"))).isEqualTo("openai:main");
                    // 模型真实名也可直接作为 default-model（免注册直解）
                    assertThat(agent.resolvedRef(agent.chat("hi").using("openai:gpt-real")))
                            .isEqualTo("openai:gpt-real");
                });
    }

    @Test
    void legacyCombinedDefaultModelStillWorks() {
        // 未配 default-provider 时，旧式 provider:别名 合并写法原样生效
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(AgentAutoConfiguration.class))
                .withPropertyValues(
                        "spring.agent.default-model=openai:main",
                        "spring.agent.providers[0].openai.base-url=http://localhost:18080",
                        "spring.agent.providers[0].openai.models[0]=main")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx.getBean(Agent.class).resolvedRef(
                            ctx.getBean(Agent.class).chat("hi"))).isEqualTo("openai:main");
                });
    }

    @Test
    void defaultProviderWithoutDefaultModelFails() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(AgentAutoConfiguration.class))
                .withPropertyValues(
                        "spring.agent.default-provider=openai",
                        "spring.agent.providers[0].openai.base-url=http://localhost:18080")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure())
                            .hasMessageContaining("缺少 spring.agent.default-model");
                });
    }

    @Test
    void defaultModelWithProviderPrefixRejectedUnderSplitConfig() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(AgentAutoConfiguration.class))
                .withPropertyValues(
                        "spring.agent.default-provider=openai",
                        "spring.agent.default-model=openai:main",
                        "spring.agent.providers[0].openai.base-url=http://localhost:18080")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure())
                            .hasMessageContaining("不应再带 provider 前缀");
                });
    }

    // ------------------------------------------------------------ 档位（turn）

    /** siliconflow 开启 turn 并齐全声明四档的基础属性。 */
    private static String[] tierProps() {
        return new String[]{
                "spring.agent.providers[0].siliconflow.base-url=https://api.siliconflow.cn/v1",
                "spring.agent.providers[0].siliconflow.api-key=test-key",
                "spring.agent.providers[0].siliconflow.turn=true",
                "spring.agent.providers[0].siliconflow.thinking=false",
                "spring.agent.providers[0].siliconflow.models[0].type=fable",
                "spring.agent.providers[0].siliconflow.models[0].model-name=zai-org/GLM-5.3",
                "spring.agent.providers[0].siliconflow.models[1].type=opus",
                "spring.agent.providers[0].siliconflow.models[1].model-name=deepseek-ai/DeepSeek-V4",
                "spring.agent.providers[0].siliconflow.models[2].type=sonnet",
                "spring.agent.providers[0].siliconflow.models[2].model-name=Qwen/Qwen3-72B",
                "spring.agent.providers[0].siliconflow.models[3].type=haiku",
                "spring.agent.providers[0].siliconflow.models[3].model-name=THUDM/GLM-Z1-9B-0414"};
    }

    private final ApplicationContextRunner tierRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(AgentAutoConfiguration.class))
            .withPropertyValues(tierProps())
            .withPropertyValues(
                    "spring.agent.default-provider=siliconflow",
                    "spring.agent.default-model=haiku");

    @Test
    void tierModelsBindAndRoute() {
        tierRunner.run(ctx -> {
            assertThat(ctx).hasNotFailed();
            ModelRegistry registry = ctx.getBean(ModelRegistry.class);
            Agent agent = ctx.getBean(Agent.class);

            // type 即别名：引用 siliconflow:sonnet；继承 provider 级参数
            assertThat(registry.resolveTier(com.agent.model.ModelTier.SONNET).modelName())
                    .isEqualTo("Qwen/Qwen3-72B");
            assertThat(registry.resolve("siliconflow:fable").modelName()).isEqualTo("zai-org/GLM-5.3");
            assertThat(registry.resolve("siliconflow:fable").thinking()).isFalse();

            // 显式 default-model 优先于 turn 回落；档位路由与显式档位
            assertThat(agent.resolvedRef(agent.chat("hi"))).isEqualTo("siliconflow:haiku");
            assertThat(agent.resolvedRef(agent.chat("hi", com.agent.model.ModelTier.OPUS)))
                    .isEqualTo("siliconflow:opus");
            assertThat(agent.resolvedRef(agent.chat("hi").using(com.agent.model.ModelTier.SONNET)))
                    .isEqualTo("siliconflow:sonnet");
        });
    }

    @Test
    void defaultModelOmittedUnderTurnFallsBackToFable() {
        // 只写 default-provider（开启 turn），省略 default-model：默认取 fable 档
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(AgentAutoConfiguration.class))
                .withPropertyValues(tierProps())
                .withPropertyValues("spring.agent.default-provider=siliconflow")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx.getBean(Agent.class).resolvedRef(
                            ctx.getBean(Agent.class).chat("hi"))).isEqualTo("siliconflow:fable");
                });
    }

    @Test
    void turnAloneWithoutDefaultKeysFallsBackToFable() {
        // 最小配置：只有开启 turn 的 provider，不写 default-provider / default-model
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(AgentAutoConfiguration.class))
                .withPropertyValues(tierProps())
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx.getBean(Agent.class).resolvedRef(
                            ctx.getBean(Agent.class).chat("hi"))).isEqualTo("siliconflow:fable");
                });
    }

    @Test
    void defaultProviderNotTurnedWithoutDefaultModelStillFails() {
        // default-provider 指向未开启 turn 的 provider 且缺 default-model：仍报错（不静默改道其他 turn 的 provider）
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(AgentAutoConfiguration.class))
                .withPropertyValues(tierProps())
                .withPropertyValues(
                        "spring.agent.default-provider=openai",
                        "spring.agent.providers[1].openai.base-url=http://localhost:18080")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure())
                            .hasMessageContaining("缺少 spring.agent.default-model");
                });
    }

    @Test
    void tierRoutingFallsBackToDefaultModelWithoutTurn() {
        // 未开启 turn：显式 using(ModelTier) 立即报错；chat(prompt, tier) 回落默认模型
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(AgentAutoConfiguration.class))
                .withPropertyValues(
                        "spring.agent.default-provider=openai",
                        "spring.agent.default-model=main",
                        "spring.agent.providers[0].openai.base-url=http://localhost:18080",
                        "spring.agent.providers[0].openai.models[0]=main")
                .run(ctx -> {
                    Agent agent = ctx.getBean(Agent.class);
                    assertThat(agent.resolvedRef(agent.chat("hi", com.agent.model.ModelTier.HAIKU)))
                            .isEqualTo("openai:main");
                    org.assertj.core.api.Assertions.assertThatThrownBy(
                                    () -> agent.chat("hi").using(com.agent.model.ModelTier.HAIKU))
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("未配置档位模型");
                });
    }

    @Test
    void turnedProviderMissingTierFailsStartup() {
        // 只声明三档（缺 haiku）：turn=true 时启动即报错并点名缺失档位
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(AgentAutoConfiguration.class))
                .withPropertyValues(
                        "spring.agent.providers[0].siliconflow.base-url=https://api.siliconflow.cn/v1",
                        "spring.agent.providers[0].siliconflow.turn=true",
                        "spring.agent.providers[0].siliconflow.models[0].type=fable",
                        "spring.agent.providers[0].siliconflow.models[0].model-name=zai-org/GLM-5.3",
                        "spring.agent.providers[0].siliconflow.models[1].type=opus",
                        "spring.agent.providers[0].siliconflow.models[1].model-name=deepseek-ai/DeepSeek-V4",
                        "spring.agent.providers[0].siliconflow.models[2].type=sonnet",
                        "spring.agent.providers[0].siliconflow.models[2].model-name=Qwen/Qwen3-72B")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure())
                            .hasMessageContaining("四档模型必须齐全")
                            .hasMessageContaining("haiku");
                });
    }

    @Test
    void unknownTierTypeFailsStartup() {
        tierRunner.withPropertyValues(
                        "spring.agent.providers[0].siliconflow.models[2].type=reasoning")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure())
                            .hasMessageContaining("无法识别的模型档位");
                });
    }

    @Test
    void tierModelWithoutModelNameFailsStartup() {
        tierRunner.withPropertyValues(
                        "spring.agent.providers[0].siliconflow.models[1].model-name=")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure())
                            .hasMessageContaining("缺少 model-name");
                });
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
