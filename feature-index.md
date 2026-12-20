# 功能索引

## 模型注册与引用（provider/model 两维）

- 靶点：`src/main/java/com/agent/model/ModelRegistry.java : resolve : 36`
- 变更入口：`src/main/java/com/agent/model/ModelRegistry.java`
- 相关文件：
  - `src/main/java/com/agent/model/ModelConfig.java` — 模型别名/真实名/参数/tier 档位
  - `src/main/java/com/agent/model/Provider.java` — 提供商（协议/端点/key/turn 档位开关）
  - `src/main/java/com/agent/model/ModelRef.java` — provider:model 类型安全引用
  - `src/main/java/com/agent/model/ProviderRegistry.java` — 仅供理解
  - `src/main/java/com/agent/output/Conversation.java : using(...)` — 调用侧模型切换（String/ModelRef/ModelTier）
  - `src/main/java/com/agent/config/AgentProperties.java` — 已删顶层 models/ModelProps（2026-12-20 彻底清理）
- 依赖方向 / 数据流：`Conversation.using → Agent.resolveModel → ModelRegistry.resolve`
- 易变点：引用分割规则（第一个 `:`）与免注册直解语义是稳定核心，勿动；模型声明的唯一入口是 provider 内嵌 models（编程式经 `Agent.Builder.modelRegistry(ModelRegistry)` 组合）

## 默认模型配置（default-provider / default-model 分离）

- 靶点：`src/main/java/com/agent/config/AgentAutoConfiguration.java : effectiveDefaultRef`
- 变更入口：`src/main/java/com/agent/config/AgentAutoConfiguration.java`
- 相关文件：
  - `src/main/java/com/agent/config/AgentProperties.java` — defaultProvider/defaultModel 字段
  - `src/main/java/com/agent/Agent.java : resolveModel` — 报错文案与解析
- 依赖方向 / 数据流：`AgentProperties + ModelRegistry → effectiveDefaultRef（合并校验 + turn 回落）→ Agent.Builder.defaultModel → resolveModel`
- 易变点：旧式 `default-model: provider:别名` 兼容分支；两键同配且带 `:` 时必须报错；default-model 缺省时回落 turn 的 fable 档（显式配置优先，default-provider 指向非 turn provider 且无 default-model 仍报错）

## 档位模型与自动路由（turn / type: fable-opus-sonnet-haiku）

- 靶点：`src/main/java/com/agent/model/ModelRegistry.java : resolveTier / validateTiers`
- 变更入口：`src/main/java/com/agent/model/ModelRegistry.java`
- 相关文件：
  - `src/main/java/com/agent/model/ModelTier.java` — 档位枚举与 parse
  - `src/main/java/com/agent/model/ModelConfig.java : tier` — 将修改（档位字段）
  - `src/main/java/com/agent/model/Provider.java : turn` — 将修改（开关字段）
  - `src/main/java/com/agent/config/AgentAutoConfiguration.java : modelRegistry` — type 解析 + 启动校验；`memoryConsolidator` — HAIKU 路由
  - `src/main/java/com/agent/pipeline/impl/HumanizeInterceptor.java : effectiveGateModel` — gate.model 缺省走 SONNET
  - `src/main/java/com/agent/Agent.java : chat(String, ModelTier) / tierRef / tierRefOrNull` — 软回落与硬指定
  - `src/main/java/com/agent/output/Conversation.java : using(ModelTier)` — 显式档位（无 turn 报错）
  - `src/test/java/com/agent/model/ModelRegistryTest.java`、`src/test/java/com/agent/config/AgentAutoConfigurationTest.java` — 档位用例
- 依赖方向 / 数据流：`配置(type/turn) → ModelRegistry（解析+校验）→ Agent 自动路由（整合=haiku、门禁=sonnet）/ 调用侧显式档位`
- 易变点：turn=true 四档齐全校验（缺失启动报错）、开启 turn 的 provider 至多一个

## provider 配置解析（扁平键还原）

- 靶点：`src/main/java/com/agent/config/ProviderConfigReader.java : readProviders`
- 变更入口：`src/main/java/com/agent/config/ProviderConfigReader.java`
- 相关文件：
  - `src/main/java/com/agent/config/AgentAutoConfiguration.java : providerRegistry / modelRegistry` — 消费配置树（turn/type/thinking 等键）
  - `src/test/java/com/agent/config/ProviderConfigReaderTest.java` — 仅供理解
- 依赖方向 / 数据流：`Environment 扁平键 → readProviders（对象树）→ provider/model 注册`
- 易变点：models[n] 混合列表（字符串/对象）聚合；新增 provider 级键只需在消费处取 `cfg.get(key)`
