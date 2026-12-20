package com.agent.model;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * (provider, modelName) 二维注册表。引用语法 {@code provider:model} 以第一个
 * {@code :} 分割，模型别名可再含 {@code :}（如 Ollama 标签 {@code llama3:8b}）。
 * <p>模型无需预先注册：provider 已配置（平台与 key 存在）即可按真实模型名直接引用，
 * 模型是否存在由平台判定（不存在时调用报 {@code MODEL_NOT_FOUND}）；
 * {@link #registerModel} 只用于声明别名与模型级参数。</p>
 */
public final class ModelRegistry {

    private final Map<String, ModelConfig> models = new ConcurrentHashMap<>();
    private final ProviderRegistry providers = new ProviderRegistry();

    public void registerProvider(Provider provider) {
        providers.register(provider);
    }

    public void registerModel(ModelConfig model) {
        providers.find(model.provider())
                .orElseThrow(() -> new IllegalArgumentException(
                        "模型 " + model.ref() + " 引用了未注册的 provider: " + model.provider()));
        models.put(model.provider() + "\u0000" + model.name(), model);
    }

    /**
     * 解析模型：已注册（别名或带模型级参数）优先；未注册但 provider 已配置时，
     * 以引用中的模型名作为厂商真实名直接构造，并继承 provider 级默认参数。
     * 只有 provider 未配置才报错。
     */
    public ModelConfig resolve(String provider, String model) {
        if (provider == null || provider.isBlank() || model == null || model.isBlank()) {
            throw new IllegalArgumentException(
                    "非法模型引用: " + provider + ":" + model + "，应为 provider:model（如 openai:your-model）");
        }
        ModelConfig registered = models.get(provider + "\u0000" + model);
        if (registered != null) {
            return registered;
        }
        Provider p = providers.require(provider);
        return ModelConfig.builder(model, provider, model)
                .temperature(p.temperature())
                .maxTokens(p.maxTokens())
                .thinking(p.thinking())
                .build();
    }

    /** {@code provider:model} 引用解析。 */
    public ModelConfig resolve(String providerModel) {
        if (providerModel == null || providerModel.isBlank()) {
            throw new IllegalArgumentException("模型引用不能为空，格式 provider:model");
        }
        int idx = providerModel.indexOf(':');
        if (idx <= 0) {
            throw new IllegalArgumentException(
                    "非法模型引用: " + providerModel + "，应为 provider:model（如 openai:your-model）");
        }
        return resolve(providerModel.substring(0, idx), providerModel.substring(idx + 1));
    }

    /** 解析模型；引用非法或 provider 未配置时返回空。 */
    public Optional<ModelConfig> tryResolve(String providerModel) {
        try {
            return Optional.of(resolve(providerModel));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    // ------------------------------------------------------------ 档位（turn）

    /**
     * 解析档位模型：取唯一开启 {@code turn: true} 的 provider 下以 {@code type} 声明的该档位模型。
     * 未开启 turn、档位缺失或声明重复时抛 {@link IllegalStateException}。
     */
    public ModelConfig resolveTier(ModelTier tier) {
        return resolveTierIn(requireTieredProvider(), tier);
    }

    /** 解析档位模型；未开启 turn 时返回空（其余配置错误照常抛出）。 */
    public Optional<ModelConfig> tryResolveTier(ModelTier tier) {
        return tieredProvider().map(p -> resolveTierIn(p, tier));
    }

    /**
     * 启动期校验档位配置：开启 {@code turn: true} 的 provider 至多一个（多于一个抛错）；
     * 开启时 fable / opus / sonnet / haiku 四档必须齐全且不重复，缺失即抛 {@link IllegalStateException}。
     * 未开启 turn 时为空操作。
     */
    public void validateTiers() {
        tieredProvider().ifPresent(provider -> {
            for (ModelTier tier : ModelTier.values()) {
                resolveTierIn(provider, tier);
            }
        });
    }

    /** 唯一开启 turn 的 provider 名；不存在返回空，多于一个抛错。 */
    public Optional<String> tieredProvider() {
        List<String> turned = providers.all().stream()
                .filter(Provider::turn)
                .map(Provider::name)
                .toList();
        if (turned.isEmpty()) {
            return Optional.empty();
        }
        if (turned.size() > 1) {
            throw new IllegalStateException("多个 provider 同时开启 turn: true（"
                    + String.join(", ", turned) + "），档位模型只能属于一个 provider");
        }
        return Optional.of(turned.get(0));
    }

    private String requireTieredProvider() {
        return tieredProvider().orElseThrow(() -> new IllegalStateException(
                "未配置档位模型：请在任一 provider 设置 turn: true，并在其 models 下用 "
                        + "type: fable / opus / sonnet / haiku 声明四档"));
    }

    /** 指定 provider 下该档位的唯一模型；缺失或重复时报错（错误信息带 provider 名）。 */
    private ModelConfig resolveTierIn(String provider, ModelTier tier) {
        List<ModelConfig> hits = models.values().stream()
                .filter(m -> m.provider().equals(provider) && m.tier() == tier)
                .toList();
        String key = tier.name().toLowerCase(java.util.Locale.ROOT);
        if (hits.isEmpty()) {
            throw new IllegalStateException("provider[" + provider + "] 开启了 turn: true，四档模型必须齐全，缺少: "
                    + key + "（在其 models 下用 type: " + key + " 声明）");
        }
        if (hits.size() > 1) {
            throw new IllegalStateException("provider[" + provider + "] 的 " + key + " 档模型重复声明: "
                    + hits.stream().map(ModelConfig::ref).collect(Collectors.joining(", ")));
        }
        return hits.get(0);
    }

    public Map<String, ModelConfig> models(String provider) {
        return models.values().stream()
                .filter(m -> m.provider().equals(provider))
                .collect(java.util.stream.Collectors.toMap(ModelConfig::name, m -> m));
    }

    public Map<String, ModelConfig> models() {
        return models.values().stream()
                .collect(java.util.stream.Collectors.toMap(ModelConfig::ref, m -> m));
    }

    public Collection<ModelConfig> all() {
        return models.values();
    }

    public ProviderRegistry providers() {
        return providers;
    }
}
