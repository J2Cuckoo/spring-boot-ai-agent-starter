package com.agent.model;

import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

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
