package com.agent.model;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ModelRegistryTest {

    @Test
    void registerAndResolveTwoDimension() {
        ModelRegistry registry = new ModelRegistry();
        registry.registerProvider(Provider.openai("k1"));
        registry.registerProvider(Provider.ollama("http://localhost:11434"));
        registry.registerModel(ModelConfig.of("fast", "openai", "gpt-x"));
        registry.registerModel(ModelConfig.of("slow", "openai", "gpt-4o"));
        registry.registerModel(ModelConfig.of("local", "ollama", "llama3:8b"));

        assertThat(registry.resolve("openai", "fast").modelName()).isEqualTo("gpt-x");
        assertThat(registry.resolve("openai:slow").modelName()).isEqualTo("gpt-4o");
        // Ollama 别名含冒号：按第一个 : 分割
        assertThat(registry.resolve("ollama:local").modelName()).isEqualTo("llama3:8b");

        Map<String, ModelConfig> openaiModels = registry.models("openai");
        assertThat(openaiModels).containsKeys("fast", "slow").hasSize(2);
    }

    @Test
    void unregisteredModelResolvesDirectlyUnderConfiguredProvider() {
        ModelRegistry registry = new ModelRegistry();
        registry.registerProvider(Provider.builder("openai", ProviderType.OPENAI_CHAT_COMPLETIONS)
                .baseUrl("https://api.openai.com/v1").apiKey("k1")
                .temperature(0.5).maxTokens(4096).thinking(false)
                .build());

        // 未注册模型：模型名即厂商真实名，直接解析；继承 provider 级默认参数；是否存在交给平台判定
        ModelConfig direct = registry.resolve("openai:gpt-x");
        assertThat(direct.modelName()).isEqualTo("gpt-x");
        assertThat(direct.ref()).isEqualTo("openai:gpt-x");
        assertThat(direct.temperature()).isEqualTo(0.5);
        assertThat(direct.maxTokens()).isEqualTo(4096);
        assertThat(direct.thinking()).isFalse();
        // 带冒号的模型名（Ollama 标签）同样免注册
        registry.registerProvider(Provider.ollama("http://localhost:11434"));
        assertThat(registry.resolve("ollama:llama3:8b").modelName()).isEqualTo("llama3:8b");
        // 注册表只包含显式声明的模型
        assertThat(registry.all()).isEmpty();
    }

    @Test
    void registeredAliasTakesPrecedenceOverDirectReference() {
        ModelRegistry registry = new ModelRegistry();
        registry.registerProvider(Provider.openai("k1"));
        registry.registerModel(ModelConfig.builder("fast", "openai", "gpt-x").temperature(0.1).build());

        // 别名带模型级参数；同一模型按真实名引用仍是免注册直解
        assertThat(registry.resolve("openai:fast").temperature()).isEqualTo(0.1);
        assertThat(registry.resolve("openai:gpt-x").temperature()).isNull();
    }

    @Test
    void unconfiguredProviderRejected() {
        ModelRegistry registry = new ModelRegistry();
        registry.registerProvider(Provider.openai("k1"));
        assertThatThrownBy(() -> registry.resolve("ghost:model"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("未注册的 provider: ghost");
        assertThat(registry.tryResolve("ghost:model")).isEmpty();
        assertThat(registry.tryResolve("no-colon")).isEmpty();
        assertThat(registry.tryResolve("openai:gpt-x")).isPresent();
    }

    @Test
    void modelWithoutProviderThrows() {
        ModelRegistry registry = new ModelRegistry();
        assertThatThrownBy(() -> registry.registerModel(ModelConfig.of("m", "ghost", "x")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("未注册的 provider");
    }

    @Test
    void illegalRefRejected() {
        ModelRegistry registry = new ModelRegistry();
        registry.registerProvider(Provider.openai("k1"));
        assertThatThrownBy(() -> registry.resolve("no-colon"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("非法模型引用");
        assertThatThrownBy(() -> registry.resolve("openai:"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("非法模型引用");
    }

    // ------------------------------------------------------------ 档位（turn）

    private static ModelRegistry turnedRegistry(boolean turn, ModelTier... tiers) {
        ModelRegistry registry = new ModelRegistry();
        registry.registerProvider(Provider.builder("siliconflow", ProviderType.OPENAI_CHAT_COMPLETIONS)
                .baseUrl("https://api.siliconflow.cn/v1").apiKey("k").turn(turn).build());
        for (ModelTier tier : tiers) {
            String key = tier.name().toLowerCase(java.util.Locale.ROOT);
            registry.registerModel(ModelConfig.builder(key, "siliconflow", "model-" + key)
                    .tier(tier).build());
        }
        return registry;
    }

    @Test
    void tierResolutionUnderTurnedProvider() {
        ModelRegistry registry = turnedRegistry(true, ModelTier.values());

        registry.validateTiers();
        assertThat(registry.tieredProvider()).contains("siliconflow");
        assertThat(registry.resolveTier(ModelTier.SONNET).modelName()).isEqualTo("model-sonnet");
        assertThat(registry.tryResolveTier(ModelTier.HAIKU)).isPresent();
        // type 即别名：provider:sonnet 直接引用
        assertThat(registry.resolve("siliconflow:fable").tier()).isEqualTo(ModelTier.FABLE);
    }

    @Test
    void turnOffByDefaultMeansNoTierRouting() {
        ModelRegistry registry = turnedRegistry(false, ModelTier.FABLE);

        // turn 默认 false：不参与自动路由，校验通过
        registry.validateTiers();
        assertThat(registry.tieredProvider()).isEmpty();
        assertThat(registry.tryResolveTier(ModelTier.FABLE)).isEmpty();
        assertThatThrownBy(() -> registry.resolveTier(ModelTier.FABLE))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("未配置档位模型");
        // type 声明的模型仍可作为普通别名引用
        assertThat(registry.resolve("siliconflow:fable").modelName()).isEqualTo("model-fable");
    }

    @Test
    void turnedProviderMustDeclareAllFourTiers() {
        ModelRegistry registry = turnedRegistry(true, ModelTier.FABLE, ModelTier.SONNET);

        assertThatThrownBy(registry::validateTiers)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("四档模型必须齐全")
                .hasMessageContaining("opus");
        assertThatThrownBy(() -> registry.resolveTier(ModelTier.OPUS))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("缺少: opus");
    }

    @Test
    void duplicateTierRejected() {
        ModelRegistry registry = turnedRegistry(true, ModelTier.values());
        registry.registerModel(ModelConfig.builder("sonnet2", "siliconflow", "model-sonnet-2")
                .tier(ModelTier.SONNET).build());

        assertThatThrownBy(registry::validateTiers)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("重复声明")
                .hasMessageContaining("siliconflow:sonnet2");
    }

    @Test
    void multipleTurnedProvidersRejected() {
        ModelRegistry registry = turnedRegistry(true, ModelTier.values());
        registry.registerProvider(Provider.builder("other", ProviderType.OPENAI_CHAT_COMPLETIONS)
                .baseUrl("https://api.other.com/v1").apiKey("k").turn(true).build());

        assertThatThrownBy(registry::validateTiers)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("多个 provider 同时开启 turn");
    }

    @Test
    void tierParseRejectsUnknownValue() {
        assertThatThrownBy(() -> ModelTier.parse("reasoning"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("无法识别的模型档位")
                .hasMessageContaining("fable / opus / sonnet / haiku");
        // 大小写不敏感
        assertThat(ModelTier.parse("  SONNET ")).isEqualTo(ModelTier.SONNET);
    }
}
