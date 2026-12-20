package com.agent.model;

import java.util.Map;

/**
 * 模型定义：name（本地别名）与 modelName（厂商真实名）分离，
 * 通过 {@code provider:name} 引用。
 */
public final class ModelConfig {

    private final String name;
    private final String provider;
    private final String modelName;
    private final Double temperature;
    private final Integer maxTokens;
    private final Boolean stream;
    private final Boolean thinking;            // 思考模式默认值：true 开启 / false 关闭 / null 由平台决定
    private final ModelTier tier;              // 档位（type 声明）：turn 开启时供 SDK 自动路由
    private final Map<String, Object> extra;
    private final Integer memoryDatabase;   // 覆盖全局 memory.database

    private ModelConfig(Builder b) {
        this.name = b.name;
        this.provider = b.provider;
        this.modelName = b.modelName;
        this.temperature = b.temperature;
        this.maxTokens = b.maxTokens;
        this.stream = b.stream;
        this.thinking = b.thinking;
        this.tier = b.tier;
        this.extra = b.extra == null ? Map.of() : Map.copyOf(b.extra);
        this.memoryDatabase = b.memoryDatabase;
    }

    public static ModelConfig of(String name, String provider, String modelName) {
        return builder(name, provider, modelName).build();
    }

    public static Builder builder(String name, String provider, String modelName) {
        return new Builder(name, provider, modelName);
    }

    public String name() {
        return name;
    }

    public String provider() {
        return provider;
    }

    public String modelName() {
        return modelName;
    }

    public Double temperature() {
        return temperature;
    }

    public Integer maxTokens() {
        return maxTokens;
    }

    public Boolean stream() {
        return stream;
    }

    /** 思考模式默认值：true 开启 / false 关闭 / null 由平台决定。 */
    public Boolean thinking() {
        return thinking;
    }

    /** 档位（由 {@code type: fable/opus/sonnet/haiku} 声明）；未声明为 null。 */
    public ModelTier tier() {
        return tier;
    }

    public Map<String, Object> extra() {
        return extra;
    }

    public Integer memoryDatabase() {
        return memoryDatabase;
    }

    public String ref() {
        return provider + ":" + name;
    }

    public static final class Builder {

        private final String name;
        private final String provider;
        private final String modelName;
        private Double temperature;
        private Integer maxTokens;
        private Boolean stream;
        private Boolean thinking;
        private ModelTier tier;
        private Map<String, Object> extra;
        private Integer memoryDatabase;

        private Builder(String name, String provider, String modelName) {
            this.name = name;
            this.provider = provider;
            this.modelName = modelName;
        }

        public Builder temperature(Double temperature) {
            this.temperature = temperature;
            return this;
        }

        public Builder temperature(double temperature) {
            this.temperature = Double.valueOf(temperature);
            return this;
        }

        public Builder maxTokens(Integer maxTokens) {
            this.maxTokens = maxTokens;
            return this;
        }

        public Builder maxTokens(int maxTokens) {
            this.maxTokens = Integer.valueOf(maxTokens);
            return this;
        }

        public Builder stream(Boolean stream) {
            this.stream = stream;
            return this;
        }

        public Builder stream(boolean stream) {
            this.stream = Boolean.valueOf(stream);
            return this;
        }

        /** 模型级思考模式默认值，覆盖 provider 级；单次调用可用 {@code conversation.thinking(...)} 覆盖。 */
        public Builder thinking(Boolean thinking) {
            this.thinking = thinking;
            return this;
        }

        /** 声明档位（{@code type: fable/opus/sonnet/haiku}），供 turn 开启时自动路由。 */
        public Builder tier(ModelTier tier) {
            this.tier = tier;
            return this;
        }

        public Builder extra(Map<String, Object> extra) {
            this.extra = extra;
            return this;
        }

        public Builder memoryDatabase(Integer memoryDatabase) {
            this.memoryDatabase = memoryDatabase;
            return this;
        }

        public Builder memoryDatabase(int memoryDatabase) {
            this.memoryDatabase = Integer.valueOf(memoryDatabase);
            return this;
        }

        public ModelConfig build() {
            return new ModelConfig(this);
        }
    }
}
