# spring-boot-ai-agent-starter

一款面向 Spring Boot 的多模型 Agent Starter，统一封装多厂商大模型能力，提供流式、JSON、文件等多种返回形式，内置工具调用、技能扩展、记忆管理、RAG 检索、工作流编排与容错治理。
**使用前提**：项目需基于 JDK 17 或 21、Spring Boot 3.x 或 4.x；密钥、服务端点均由业务方外部配置，SDK 不硬编码任何接入信息。
## 目录

1. [引入依赖](#1-引入依赖)
2. [快速开始](#2-快速开始)
3. [输出方式](#3-输出方式)
4. [使用指南](#4-使用指南)
5. [非 Spring 环境](#5-非-spring-环境)
6. [错误码](#6-错误码)
7. [配置说明](#7-配置说明)

## 1. 引入依赖

### 1.1 环境要求
 JDK 17 及以上（17、21 均可正常使用），Spring Boot 3.x / 4.x。

> **双版本兼容说明**：SDK 以 Spring Boot 3.2.x 为编译基线构建（低版本编译，向上兼容 3.3 ~ 4.x），
> 对 Boot 3/4 有差异的自动装配类（如 Redis 装配在 Boot 4 中迁移重命名）一律按类名字符串引用，
> 同一份字节码在两代 Boot 下均可直接装配。SDK 工程内提供 `spring-boot4` 验证 profile，
> 在 Boot 4.x BOM 下编译并跑全部测试，保证每次发版两代 Boot 均验证通过：
>
> ```bash
> mvn clean test                      # 默认：Boot 3.2.x 基线（发布产物即此构建）
> mvn clean test -Pspring-boot4       # 验证：Boot 4.1.x BOM 下编译并全量测试
> ```

### 1.2 Maven 引入

```xml
<dependency>
    <groupId>io.github.j2cuckoo</groupId>
    <artifactId>spring-boot-ai-agent-starter</artifactId>
    <version>2.4.9</version>
</dependency>
```

Gradle：

```groovy
implementation 'io.github.j2cuckoo:spring-boot-ai-agent-starter:2.4.9'
```
### 1.3 可选依赖

记忆和 RAG 两个能力依赖按需引入，SDK 内标记为 optional：

| 能力 | 依赖 | 开关 |
| --- | --- | --- |
| 永久记忆 | `spring-boot-starter-data-redis` | `memory.enabled`，默认 true，缺 Redis 自动降级 |
| RAG | `io.milvus:milvus-sdk-java:2.4.1` | `rag.enabled`，默认 false |

```xml
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-data-redis</artifactId>
</dependency>
<dependency>
    <groupId>io.milvus</groupId>
    <artifactId>milvus-sdk-java</artifactId>
    <version>2.4.1</version>
</dependency>
```

### 1.4 依赖问题排查

宿主启动时报 `ClassNotFoundException: io.netty...` 或 Jackson 类找不到，通常是宿主本地仓库里 SDK 的 pom 丢了依赖列表。常见原因是用 `mvn install:install-file` 装包时没带 `-DpomFile`，Maven 会生成一个没有依赖的占位 pom。处理方式：

```bash
# 方式一：在 SDK 工程正常构建，把整个版本目录拷到宿主机器
mvn clean install
# 拷贝 io/github/j2cuckoo/spring-boot-ai-agent-starter/<version>/ 整个目录

# 方式二：手动装包时带 pom
mvn install:install-file -Dfile=spring-boot-ai-agent-starter-1.0.4.jar \
    -DgroupId=io.github.j2cuckoo -DartifactId=spring-boot-ai-agent-starter \
    -Dversion=1.0.4 -Dpackaging=jar -DpomFile=pom.xml
```

检查方法：打开宿主仓库中的 `spring-boot-ai-agent-starter-<version>.pom`，`<dependencies>` 里应有 netty-all、jackson-databind、bcprov 等。

## 2. 快速开始

### 2.1 最小配置

```yaml
spring:
  agent:
    default-provider: deepseek        # 默认厂商（推荐与 default-model 分开写）
    default-model: deepseek-chat      # 默认模型：该厂商下的别名或真实模型名
    providers:
      - deepseek:
          type: deepseek            # 写厂商名即按 Chat Completions 兼容格式处理并告警
          base-url: https://api.deepseek.com
          api-key: ${DEEPSEEK_API_KEY}
          models:
            - deepseek-chat         # 字符串形式，别名等于真实模型名
```

默认模型支持两种写法：新式 `default-provider` + `default-model` 分离配置（default-model 只写模型名），以及旧式合并写法 `default-model: provider:别名`——只配了 `default-model` 时按旧式解析，两者同时配置且 `default-model` 带 `:` 前缀时启动报错。

模型无需注册：provider 配置了端点与 key 之后，`provider:模型真实名` 可以直接引用该平台的任意模型（如 `deepseek:deepseek-reasoner`）；`models` 只用于声明别名或模型级参数。

### 2.2 最小代码

```java
import com.agent.Agent;
import org.springframework.beans.factory.annotation.Autowired;

@RestController
public class ChatController {

    @Autowired Agent agent;

    @GetMapping("/ask")
    public String ask(@RequestParam String q) {
        return agent.chat(q).write();
    }
}
```

Starter 自动装配 `Agent` Bean，宿主不需要 `@Import` 或手工创建。

### 2.3 整体执行流程

SDK 的所有入口（`chat` 单次调用与 AgentGraph 工作流）都遵循同一条执行管线：

```
用户输入
  ↓
拦截器链注入上下文（技能清单、记忆、RAG 召回）
  ↓
调用大模型（协议适配 → Netty 传输 → 事件流）
  ↓
模型按语义使用技能（需要时调用 use_skill：加载技能说明或执行技能，再继续作答）
  ↓
输出结果（write / write(Class) / write(AgentFileRef) / stream().subscribe(...).write()）
```

技能在项目启动时全部加载；单次调用中，技能清单、记忆、RAG 召回由拦截器链注入（`MemoryInterceptor`、`RagInterceptor` 可继承重载），技能用不用、用哪个由模型在交互中按语义决定（见 4.9 技能）。AgentGraph 中 `autopilot` 意图节点把整条链路循环全自动执行（制定标准 → 拆解 → 并行调度 → 核验推进 → 整合输出，见 4.10 工作流）。

## 3. 输出方式

链式调用一律以 `.write` 结尾。`.write` 之前可以接任意数量的配置方法。默认写法为阻塞式；需要流式时先调 `.stream()` 声明回调，最后仍以 `.write()` 收尾。

### 3.1 阻塞写法

```java
// 返回字符串
String text = agent.chat("Java 17 密封接口的作用?").write();

// 返回反序列化后的对象；输出不合法时自动纠偏重试一次，仍失败抛 JsonOutputException
Weather weather = agent.chat("北京今天天气如何").write(Weather.class);

// 写文件：结果文本直接写入文件，返回 AgentFile 元数据
AgentFile file = agent.chat("生成季度报告")
        .write(AgentFileRef.of("./output", "report.txt"));
```

输出格式只有显式指定才变：`write()` / `output()` / `write(AgentFileRef)` / `output(AgentFileRef)` 都不指定格式，一律是普通文本（文件里写的就是结果文本本身）；只有 `write(Class)` / `output(Class)` 才输出 JSON，`stream()` / `GraphExecution.stream()` 才是流式。SDK 内部的模型调用同样遵守：没有指定格式的调用一律要求普通文本，只有必须解析结构的环节才要求 JSON。

### 3.2 流式写法

`write()` 是链尾。流式时 `.stream()` 之后、`.write()` 之前用 `.subscribe(...)` 声明回调，可多次叠加；`.write()` 阻塞到事件流消费完毕：

```java
import com.agent.contract.ChatEvent;

agent.chat("写一个快速排序")
        .stream()
        .subscribe(e -> {
            if (e instanceof ChatEvent.TokenEvent t) {
                System.out.print(t.delta());
            }
        })
        .write();

// 结构化回调（onToken/onToolCall/onUsage/onHeartbeat/onComplete/onError）
agent.chat("讲故事")
        .stream()
        .subscribe(new ChatStreamSubscriber() {
            @Override public void onToken(String delta) { System.out.print(delta); }
            @Override public void onComplete(String finishReason) { System.out.println("\n完成：" + finishReason); }
        })
        .write();
```

调用 `.stream()` 之后不能再改配置或改用阻塞 write，否则抛 `IllegalStateException`；链已终结后再次调用 write 同样抛异常。

### 3.3 AgentFile

`write(AgentFileRef)` 返回 `AgentFile`：

| 字段 | 说明 |
| --- | --- |
| `absolutePath` | 文件绝对路径 |
| `relativePath` | 传入的目录，原样保留 |
| `fileName` | 文件名 |
| `fileType` | 扩展名小写，如 `json`，无扩展名为 `unknown` |
| `sizeBytes` | 文件大小，字节 |
| `sm3` | 国密 SM3 摘要，64 位十六进制 |
| `finishedAt` | 写入完成时间，ISO-8601 |

### 3.4 配置方法

以下方法都出现在 `.write` 之前，任意组合：

| 方法 | 说明 |
| --- | --- |
| `.system(String)` | 静态系统提示词 |
| `.systemTemplate(String)` 配合 `.variable(k, v)` / `.variables(Map)` | 模板提示词，支持 `{var}` 占位符 |
| `.temperature(double)`、`.maxTokens(int)` | 覆盖模型默认参数 |
| `.thinking(boolean)` | 开启或关闭本次调用的思考模式，见 4.2 |
| `.tool(Tool)`、`.tool(ToolSpec)` | 声明本次可用工具（追加） |
| `.tools(String...)` | 只加载指定已注册工具（未注册名报错） |
| `.using("provider:model")`、`.using(ModelRef)`、`.using(ModelTier)` | 切换模型（ModelTier 走 turn 开启的档位模型，见 4.1） |
| `.rag()`、`.rag(Consumer)` | 本次调用的 RAG 参数，见 4.4 |
| `.memory()`、`.memory(Consumer)` | 本次调用的记忆参数，见 4.4 |
| `.stream()` | 进入流式订阅阶段 |

## 4. 使用指南

### 4.1 多提供商多模型

```yaml
spring:
  agent:
    default-provider: openai
    default-model: gpt-4o-mini
    providers:
      - openai:
          type: chat-completions
          base-url: https://api.openai.com/v1
          api-key: ${OPENAI_API_KEY}
          models:
            - gpt-4o-mini
            - gpt-4o
      - anthropic:
          type: anthropic-messages
          base-url: https://api.anthropic.com/v1
          api-key: ${ANTHROPIC_API_KEY}
          models:
            - claude-sonnet-4-5
      - deepseek:
          type: deepseek
          base-url: https://api.deepseek.com/v1
          api-key: ${DEEPSEEK_API_KEY}
          max-tokens: 4096
          models:
            - deepseek-v4-flash
            - deepseek-v4-pro
      - siliconflow:                        # 档位轮换示例：turn 开启后四档模型供 SDK 自动路由
          turn: true                        # 可省，默认 false；true 时 models 必须齐全声明四档
          base-url: https://api.siliconflow.cn/v1
          api-key: ${SILICONFLOW_API_KEY}
          models:
            - type: fable                   # type 即档位，也兼作别名（引用 siliconflow:fable）
              model-name: zai-org/GLM-5.3
            - type: opus
              model-name: deepseek-ai/DeepSeek-V4
            - type: sonnet
              model-name: Qwen/Qwen3-72B-Instruct
            - type: haiku
              model-name: THUDM/GLM-Z1-9B-0414
```

`type` 按协议格式填写：`chat-completions`（OpenAI Chat Completions，含各类兼容厂商）、`responses`（OpenAI Responses API）、`anthropic-messages`（Anthropic Messages）、`gemini`、`ollama`。旧值 OPENAI/CLAUDE/CUSTOM 等仍可解析，写厂商名（如 deepseek）按 chat-completions 处理并告警。provider 级的 `temperature`、`max-tokens` 作为其下所有模型的默认值。

**默认模型**：推荐 `default-provider` + `default-model` 分离配置（default-model 只写该厂商下的模型名）；旧式合并写法 `default-model: openai:gpt-4o-mini` 仍兼容（只配 `default-model` 且未配 `default-provider` 时按旧式解析）。

```java
import com.agent.model.ModelRef;
import com.agent.model.ModelTier;

String a = agent.chat("你好").write();
String b = agent.chat("复杂推理").using("openai:strong").write();
String c = agent.chat("写作").using(ModelRef.of("openai", "strong")).write();
String d = agent.chat("翻译").using("openai:gpt-4o").write();     // 未在 models 中声明，按真实模型名直接引用
String e = agent.chat("改写").using(ModelTier.SONNET).write();    // 档位模型：turn 开启的 provider 下 type: sonnet 那条
```

**模型无需注册**：provider 配好端点与 key 之后，其下任意模型都可以按真实名直接引用，不必先在 `models` 里声明。模型是否存在由平台判定——平台回报不存在时，调用抛 `MODEL_NOT_FOUND` 并点名模型（如 `模型不存在: openai:gpt-4x`），不重试；只有 provider 本身没配置才在本地报错。`models` 只用于声明别名（`name` ≠ `model-name`）和模型级参数。

引用格式 `provider:别名或模型真实名`，按第一个 `:` 分割，模型名里可以再带冒号（如 `llama3:8b`）。DeepSeek、Moonshot、通义等 OpenAI 兼容厂商的 `type` 写 `CUSTOM`、`OPENAI` 或厂商名都可以。

#### 档位模型（turn）

模型档位是跨厂商统一的能力分层：`fable`（旗舰）/ `opus`（强）/ `sonnet`（均衡）/ `haiku`（轻量）。在任一 provider 上配 `turn: true` 并在其 `models` 下用 `type: <档位>` 声明模型后：

- 启动即校验：开启 `turn` 的 provider 至多一个，且四档必须齐全、不重复，缺失直接启动报错（错误信息点名缺失档位）；`turn` 默认 false、可以不写，不开启时 `type` 声明的模型只是普通别名模型。
- `default-model` 可省略：`default-provider` 开启 turn 时默认取 fable 档（连 `default-provider` 都不写、只存在唯一 turn 的 provider 时同样成立）；显式配置 `default-model`（如 `haiku`）始终优先。
- SDK 内部自动路由走档位：记忆整合用 `haiku`、真人门禁（未配 `gate.model` 时）用 `sonnet`；未开启 turn 时这些内部调用回落默认模型。
- 调用侧显式指定：`agent.chat(prompt, ModelTier.OPUS)`（未开启 turn 时回落默认模型）或 `conversation.using(ModelTier.OPUS)`（未开启 turn 时报错）。
- 档位模型与其他模型一样继承 provider 级默认参数，`type` 兼作别名（也可再写 `name` 覆盖别名）。

### 4.2 提示词模板、温度与思考模式

```java
String answer = agent.chat("你好")
        .systemTemplate("你是一名{role}，请用{lang}回答")
        .variable("role", "资深架构师")
        .variable("lang", "中文")
        .temperature(0.3)
        .maxTokens(2048)
        .write();
```

**思考模式**可以开启也可以关闭。取值分三级，单次调用优先：`.thinking(true/false)` → 模型配置 → 提供商配置；都没有指定时请求里不带开关，由平台决定。

```java
String a = agent.chat("复杂推理").thinking(true).write();     // 本次调用开启
String b = agent.chat("日常问答").thinking(false).write();    // 本次调用关闭
```

```yaml
spring:
  agent:
    providers:
      - siliconflow:
          type: chat-completions
          base-url: https://api.siliconflow.cn/v1
          api-key: ${SILICONFLOW_API_KEY}
          thinking: false            # 该提供商下所有模型默认关闭思考（含未声明的模型）
          models:
            - name: reasoner
              model-name: Qwen/Qwen3-235B-A22B
              thinking: true         # 模型级覆盖
```

提供商和模型的默认值对每一次模型交互生效，包括工作流、自主编排、门禁、记忆整理这些 SDK 内部的模型调用——它们无法逐次指定，只能靠默认值控制。

各协议的开关参数：

| 协议（`type`） | 开启 | 关闭 |
| --- | --- | --- |
| `chat-completions` | 见下方「OpenAI 兼容平台的开关参数」 | 见下方「OpenAI 兼容平台的开关参数」 |
| `responses` | `reasoning.effort = medium` | `reasoning.effort = none` |
| `anthropic-messages` | `thinking.type = adaptive` | `thinking.type = disabled` |
| `gemini` | `thinkingConfig.thinkingBudget = -1` | `thinkingConfig.thinkingBudget = 0` |
| `ollama` | `think = true` | `think = false` |

**OpenAI 兼容平台的开关参数**：各平台的开关参数名不一样，用提供商配置的 `thinking-param` 选择，缺省 `enable_thinking`：

| `thinking-param` | 开启 | 关闭 | 平台 |
| --- | --- | --- | --- |
| `enable_thinking`（缺省） | `"enable_thinking": true` | `"enable_thinking": false` | 硅基流动、通义千问（百炼）等 |
| `chat_template_kwargs` | `"chat_template_kwargs": {"enable_thinking": true}` | `"chat_template_kwargs": {"enable_thinking": false}` | vLLM、SGLang 自托管模型 |
| `thinking` | `"thinking": {"type": "enabled"}` | `"thinking": {"type": "disabled"}` | DeepSeek、智谱、Kimi、火山方舟 |
| `reasoning_effort` | `"reasoning_effort": "medium"` | `"reasoning_effort": "none"` | OpenAI、OpenRouter |

平台边界：

- 不是所有模型都能关闭思考（如 Gemini 2.5 Pro、Gemini 3 及以后、Claude Opus 5.5、智谱 GLM-5.4）。平台拒绝开关参数时（不认识该参数、该模型不支持这个取值），SDK 去掉开关直接重发，该模型的后续请求不再带开关，调用照常成功，不打印日志。
- Claude 开启思考时不接受采样参数，`temperature` / `top_p` / `top_k` 不再发送。
- 思考内容不进入输出：SDK 只取正文，思考增量只用于保活（不触发首包与空闲超时）。
- 按平台文档，DeepSeek 官方平台与 Claude 在思考模式下带 `tools` 的后续请求必须回传思考内容；SDK 不保留思考内容，这两个平台上带工具调用的多轮闭环需要关闭思考。

### 4.3 JSON 字段注解

`write(Class)` 的目标对象的字段需要标注 `@AgentJsonFormatFiled`，模型按注解字段生成 JSON。声明了字段但一个注解都没有的类，调用时直接抛 `IllegalStateException`，不会发出请求：

```java
import com.agent.contract.AgentJsonFormatFiled;

public class Weather {
    @AgentJsonFormatFiled(desc = "城市名称")
    private String city;

    @AgentJsonFormatFiled(desc = "观测日期", format = "yyyy-MM-dd")
    private LocalDate date;

    @AgentJsonFormatFiled(desc = "摄氏温度")
    private Double temp;
}

Weather w = agent.chat("北京今天天气").write(Weather.class);
// 请求中注入了 city/date/temp 的字段说明，date 要求 yyyy-MM-dd 格式
```

`desc` 必填，描述字段含义；`format` 可选，约束内容格式（时间、编号等）。Map、集合、基本类型等没有字段的目标不受此限制。

平台回报该模型不支持 JSON 输出模式（`response_format`）时，SDK 自动改为不再请求 JSON 输出模式、只由提示词约束 JSON 输出，同一次调用内重发成功；该模型的后续请求同样不再带 `response_format`。不打印日志。

### 4.4 RAG 与记忆的单次调用参数

在 `.chat` 与 `.write` 之间可以对单次调用单独设置 RAG 和记忆参数（前提是全局已装配对应拦截器）：

```java
import com.agent.memory.MemoryTier;

// RAG：最多召回 5 条、分数下限 0.6
String a = agent.chat("查知识库")
        .rag().maxResults(5).minScore(0.6)
        .write();

// 等价的 Consumer 写法
String b = agent.chat("查知识库")
        .rag(r -> r.maxResults(5).minScore(0.6))
        .write();

// 记忆：只查长期层、换命名空间、或本次不读写记忆
String c = agent.chat("回忆一下")
        .memory().tier(MemoryTier.LONG_TERM).namespace("user-42")
        .write();
String d = agent.chat("别记这次").memory(m -> m.enabled(false)).write();
```

RAG 的查询、检索、过滤、组装四个环节都可以通过继承 `RagInterceptor` 改写：

| 钩子 | 默认行为 | 常见改写 |
| --- | --- | --- |
| `buildQuery(request, ctx)` | 取最后一条 user 消息 | 拼接历史消息 |
| `retrieve(query, topK)` | RagStore 混合检索 | 换检索引擎 |
| `filter(hits, minScore)` | 按分数下限过滤 | 黑白名单、租户隔离 |
| `formatHits(hits)` | Markdown 列表 | 自定义注入模板 |

记忆拦截器可改写 `loadMemory`、`saveMemory`，见 4.6。

### 4.5 工具

**推荐用注解定义工具**（无需实现接口）：`@AgentTool` 标注方法声明工具（功能描述 + 输出说明），每个参数用 `@AgentToolParam` 标注（参数说明 + 是否必填）。Spring 下把工具类注册为 Bean 即自动收集；非 Spring 下经 `Agent.builder().tools(...)` 注册。

```java
import com.agent.contract.AgentTool;
import com.agent.contract.AgentToolParam;
import org.springframework.stereotype.Component;

@Component
public class WeatherService {

    @AgentTool(name = "weather",                     // 缺省用方法名
            description = "查询城市实时天气",           // 工具功能描述
            result = "返回JSON：{city,temperature,condition}")   // 出参说明
    public WeatherInfo query(
            @AgentToolParam(description = "城市名，如：北京") String city,       // 入参说明
            @AgentToolParam(name = "days", description = "预报天数",
                    required = false) Integer days) {
        ...
    }
}
```

工具加载规则：**任何模型交互默认自动加载全部注册工具，由模型自行选择调用**；指定工具时只加载指定项。此规则覆盖一切模型调用路径——普通对话、工作流流转节点、AI 门禁、裁判对抗、自主编排、记忆整理、JSON 纠偏等内部模型调用同样自动加载工具与技能（技能即 `use_skill` 工具，见 4.9）。

模型不支持工具调用时，直接请求模型：平台回报该模型不支持（如硅基流动的 `Function call is not supported for this model`，HTTP 400）后，SDK 按模型记住，同一次调用内改为不带工具直接请求（技能清单这类依赖工具的注入也不发生）；该模型的后续请求从组装起就不带工具。不需要任何配置，也不打印日志。

不支持工具调用的模型上用不了工具，也用不了技能（技能靠 `use_skill` 工具调用）；要用技能请换支持工具调用的模型。

```java
String result = agent.chat("北京今天天气怎么样").write();                  // 默认：自动加载全部工具
String only = agent.chat("北京天气如何").tools("weather").write();          // 指定：只加载 weather（未注册名直接报错）
```

**记忆 ID 形参**：工具方法的形参标注 `@AgentMemoryId` 即声明“要当前记忆 ID”，不标注就不使用。SDK 执行工具时把本次调用的记忆 ID 直接注入这个形参（与记忆读写同键）；它不是模型的入参，不出现在工具参数定义里，模型不需要生成：

```java
import com.agent.contract.AgentMemoryId;

@AgentTool(description = "查询当前用户的待办")
public List<Todo> todos(@AgentMemoryId String memoryId,
                        @AgentToolParam(description = "待办状态") String status) {
    return todoRepository.find(memoryId, status);   // memoryId 即当前记忆 ID
}
```

记忆 ID 默认取请求级 `sessionId`（`.memory().sessionId(...)`），未指定时为记忆命名空间；没有装配记忆时为 `null`。要指定取值（如按登录用户），继承 `MemoryInterceptor` 覆盖 `memoryId`，记忆读写与工具形参随之统一：

```java
@Component
public class MyMemoryInterceptor extends MemoryInterceptor {
    public MyMemoryInterceptor(MemoryStore store, MemoryConsolidator c) { super(store, c); }
    @Override protected String memoryId(InterceptorContext ctx) {
        return "user-" + UserHolder.currentUserId();
    }
}
```

规则细节：

- 每个参数**必须**标注 `@AgentToolParam`（缺入参说明时注册失败，启动即报错）；标注 `@AgentMemoryId` 的记忆 ID 形参除外，它由 SDK 注入，不需要 `@AgentToolParam`；
- 参数名取 `@AgentToolParam.name()`，缺省用反射参数名——宿主需以 `-parameters` 编译，否则必须显式指定 `name`；
- `@AgentTool.result`（出参说明）与功能描述一并提供给模型，用于解读返回结果；
- 返回值回填：`String` 原样、其余 JSON 序列化、`void` 固定“执行成功”；
- 参数自动转换（数字/枚举/POJO），schema 含 `required` 与类型校验，最多 8 轮闭环；
- 非 Spring：`Agent.builder().tools(new WeatherService())` 扫描注册；`Tool` 接口与 `agent.registerTool(tool)` 保留兼容。

### 4.6 拦截器定制

记忆、RAG、门禁三个内置拦截器都支持继承后改写对应方法，装配时机和顺序沿用默认：

```java
@Component
public class MyMemoryInterceptor extends MemoryInterceptor {
    public MyMemoryInterceptor(MemoryStore store, MemoryConsolidator c) { super(store, c); }
    @Override protected String loadMemory(String ns, String key, MemoryTier tier) {
        return mySource.get(ns, key, tier);
    }
}

@Component
public class MyRagInterceptor extends RagInterceptor {
    public MyRagInterceptor(RagStore store, int topK) { super(store, topK); }
    @Override protected List<RagHit> retrieve(String query, int topK) {
        return mySearch.search(query, topK);
    }
}

@Component
public class MyHumanizeInterceptor extends HumanizeInterceptor {
    public MyHumanizeInterceptor() { super(true, "openai:gate-model"); }
    @Override protected String humanize(String content, InterceptorContext ctx) {
        return myRewrite(content);
    }
}
```

与内置功能无关的拦截直接 `implements Interceptor`，`order()` 默认 0，需要控制顺序时再覆盖。内置 Bean 可被宿主同名 `@Bean` 覆盖。记忆拦截器还可覆盖 `memoryId` 指定记忆 ID 的取值（见 4.5 记忆 ID 形参）。

### 4.7 记忆

引入 `spring-boot-starter-data-redis` 后自动生效：

```yaml
spring:
  agent:
    memory:
      enabled: true
      database: 15
      reverse-optimize: true
```

- 临时记忆 3 天、短期 7 天，存 Redis；长期正文存宿主根目录 `.memory` 目录，Redis 只存索引。
- 查询顺序：内存热缓存、临时、短期、长期，命中即止。
- 记忆键默认按模型共享（同模型全部会话共用一条记忆线）；请求级 `.memory().sessionId("会话ID")` 可按会话隔离。记忆键即记忆 ID，可注入工具的记忆 ID 形参（见 4.5）。
- 轮次达到 `consolidation.min-rounds` 时在后台把临时、短期记忆整理为长期。
- 换存储实现 `MemoryStore` 注册为 Bean。

### 4.8 RAG

三个条件：引入 milvus-sdk、配置 embedding 模型、`rag.enabled: true`：

```yaml
spring:
  agent:
    embedding:
      provider: ollama
      model: nomic-embed-text
      dimensions: 768
    rag:
      enabled: true
      type: milvus
      top-k: 4
      milvus:
        host: localhost
        port: 19530
```

```java
@Autowired RagStore ragStore;
ragStore.index("doc-1", "要检索的文档内容……");
```

检索结果在请求前自动注入上下文。Milvus Java SDK 官方没有连接池，SDK 内置了一个（`rag.milvus.pool.max-size` 个 gRPC 客户端借还使用，`acquire-timeout-ms` 借用超时，故障实例自动替换）。

### 4.9 技能

技能的加载与使用是分开的：

- **加载**发生在项目启动时，全部技能一次读入，SDK 不内置任何技能：`skills.paths` 配置的文件或目录（目录扫描 `*.skill.md`）、宿主 `resources/skills/*.skill.md`、已注册技能（宿主 @Bean 或 SPI 注册）。
- **使用**发生在模型交互中，由模型按语义自行决定。每次交互把技能清单（标识、名称、一句说明）注入提示词并提供 `use_skill` 工具；模型判断当前请求需要某项技能时调用它，SDK 在此刻打印一行 INFO（logger `com.agent.skill.SkillTool`）：

```
使用技能：定价分析（pricing）
```

随后把技能说明全文（skill.md）或执行结果（已注册技能，模型给出的参数经 `args` 传入）返回给模型，模型据此继续作答。不使用技能的交互不打印任何日志；没有加载任何技能时不提供该工具、不注入清单。

技能说明全文不再每次整份注入，用到时才加载，因此依赖模型的工具调用能力。skill.md 的写法——首个标题是技能名称，其后第一段文字是清单里的一句说明，正文在使用时返回给模型：

```markdown
# 定价分析
根据竞品信息给出定价建议。

## 步骤
1. 列出竞品
2. 对比定价
3. 给出建议区间与理由
```

- 标识取文件名（去掉 `.skill.md`），在清单里显示为 `- pricing：定价分析——根据竞品信息给出定价建议`。
- `include-registry` 默认 true：已注册技能同样提供给模型；设为 false 时模型只能使用 skill.md 技能。
- 自主编排（4.10）里，拆解按语义选定的技能子任务在执行时同样打印 `使用技能：X`。
- 非 Spring 环境（Builder）配置 `.skillManager(...)` 时，已注册技能同样以 `use_skill` 提供给模型（见第 5 节）。
- 模型不支持工具调用时，技能在该模型上不可用：平台回报后 SDK 自动去掉工具并按模型记住（见 4.5），之后也不再注入技能清单。

### 4.10 工作流定义与执行分离（AgentGraph）

Spring 环境下直接注入使用（prototype Bean，每个注入点获得独立实例，互不影响）：

```java
@Autowired
private AgentGraph agentGraph;          // 本类专属的空白图

AgentGraph graph = agentGraph.start()                // 输入键默认 question
        .node()                                      // 流程节点：默认 agent 处理流转内容
        .end();                                      // 输出键默认 answer
String result = graph.execute().input("什么是密封接口").output();
```

多个 Agent Bean 时遵循 Spring 规则：有 `@Primary` 的 Agent 被绑定；多个且无主 Bean 时启动报错并提示——要么给某个 Agent 加 `@Primary`，要么放弃注入改为手动构造 `new AgentGraph(指定的Agent)`（非 Spring 环境同样用此构造）。

**主控制链路模型**：内容沿链路流转——`start()` 装载用户输入，`.node(...)` 流程节点把当前内容交给节点对应的 agent（`agent.chat(内容)`），agent 返回的内容继续随链路下抛，`end()` 收口输出最终内容。`node` 可指定节点 key（图内唯一，重复报错；缺省自动分配不重复的 `node-N`）与执行 agent（缺省用图默认 agent）。

```java
GraphNode hi = GraphNode.of("hi");                       // 分支用预定义流程节点（key + agent，agent 缺省用默认）
GraphNode lo = GraphNode.of("lo");

AgentGraph graph = new AgentGraph(agent)
        .start()                                                 // 固定节点：入口（装载用户输入）
        .node("search")                                          // 流程节点：自定义 key，默认 agent
        .node("summary", agent2)                                 // 流程节点：指定执行 agent
        .condition(c -> c.when(ctx -> score(ctx) > 60)           // 条件意图：与 node 同级，直接写在链上
                .then(hi).otherwise("summary"))                   // 分支：节点实例 或 主链已声明的 key
        .parallel(p -> p.branch(hi).branch(lo))                   // 并行意图
        .loop(l -> l.whileCtx(ctx -> ctx.current("round") < 3)   // 循环意图
                .body(hi))
        .human(h -> h.prompt("是否发布？")                         // 人工干预意图
                .approve(hi).reject(lo))
        .end();                                                  // 固定节点：出口（收口输出最终内容）
```

**意图节点包含流程节点**：七类意图与 `.node(...)` 同级，直接作为链上编排方法声明（`graph.condition(...)` / `parallel` / `loop` / `human` / `autopilot` / `aiGate` / `judgeAdversarial`）。意图内部的分支、循环体、并行臂都是流程节点——可传预定义 `GraphNode` 实例（同一实例多处引用复用同一绑定），也可按 key 引用主链已声明节点（字符串引用，复用同一绑定，不新建节点、不重复占 key；先声明后引用、先引用后声明均可，`end` 收口时解析）：

```java
GraphNode refine = GraphNode.of("refine", agent2);
graph.condition(c -> c.when(ctx -> need(ctx)).then(refine).otherwise("summary"));   // 实例 + key 引用混用
```

**输出规范与 Agent 单次调用完全一致**（四种终结方式互斥）：

```java
graph.execute().input("问题").output();                                // 字符串
graph.execute().input("问题").output(Report.class);                    // JSON（解析失败自动纠偏一次）
graph.execute().input("问题").output(AgentFileRef.of(".", "r.txt"));    // 文件：结果文本直接写入
graph.execute().input("问题")
        .stream().subscribe(e -> handle(e)).output();                  // 流式事件，阻塞至消费完毕
```

定义契约：必须以 `.start()` 开始、`.end()` 结尾（键名默认 `question` / `answer`，可传参自定义），中间随意编排；未 start 不能 end、未 end 不能 execute、end 后不能再改定义、执行缺输入抛异常。

失败契约：节点失败时链路中断——订阅方先收到带原因的 `StepFailed`，随后 `output()` 抛出该异常，后续节点不再执行（不会拿着上一步的旧内容继续跑，更不会把旧内容当作结果返回）；工作流取消同理，状态收于 `CANCELLED`。

**编排方法**：固定节点 `start()` / `end()`；链上编排动作与 `node` 同级——流程节点 `node(...)`，七类意图 `condition(...)` / `parallel(...)` / `loop(...)` / `human(...)` / `autopilot(...)` / `aiGate(...)` / `judgeAdversarial(...)`：

- `.node()` / `.node(key)` / `.node(agent)` / `.node(key, agent)` — 直接以 key 与 agent 声明流程节点
- `.node(subGraph)` / `.node(key, subGraph)` — 节点执行体为另一个 `AgentGraph`（凡能用 agent 的地方都能用 AgentGraph；子图全新上下文执行，输出继续下抛）
- `.node(GraphNode)` — 引用预定义流程节点（`GraphNode.of(key, agent)` / `of(key, subGraph)`，多处引用复用绑定）
- 七类意图直接写在链上；意图分支（then / otherwise / branch / body / approve / reject）传 `GraphNode` 实例或主链已声明节点的 key（字符串）

门禁与裁判意图（括号内声明模型，支持字符串 / `ModelRef`）：

```java
graph.aiGate(g -> g.gatekeeper("openai:strong").worker("anthropic:sonnet")
        .threshold(0.85).maxIterations(5));            // 门禁模型判定，未达标按反馈改进重试
graph.judgeAdversarial(j -> j.judge("openai:strong")
        .sideA("openai:fast").sideB("ollama:local").maxIterations(6));   // 裁判对比收敛
```

自主编排意图 `autopilot`（意图驱动的全自动执行：制定标准 → 拆解 → 子任务调度 → 核验推进 → 整合输出；输入可以是用户原始输入，也可以是上游节点返回的内容）：

```java
ModelRef xing4 = ModelRef.of("siliconflow", "XingChenAGI/Xing4.1-Preview");   // 无需注册，直接引用

AgentGraph graph = new AgentGraph(agent)
        .start("question")
        .autopilot(a -> a.model(xing4).input("question").output("answer"))
        .end("answer");

String result = graph.execute().input("question", "调研竞品并给出定价建议").output();
```

`result` 就是编排给出的**最终结果本身**（上例为竞品调研与定价建议的正文），不是进度报告。`autopilot` 与其他节点遵循同一输出规范，四种终结任选其一：

```java
graph.execute().input("question", "调研竞品并给出定价建议").output();               // 文本：不指定格式时的默认
graph.execute().input("question", "调研竞品并给出定价建议").output(Report.class);   // JSON：指定了才输出 JSON
graph.execute().input("question", "调研竞品并给出定价建议")
        .stream().subscribe(e -> handle(e)).output();                              // 流式：进度事件 + 最终结果逐 token
graph.execute().input("question", "调研竞品并给出定价建议")
        .output(AgentFileRef.of(".", "report.txt"));                                // 文件：结果文本直接写入文件
```

`autopilot` **完成与否由代码判定，模型无权声明主任务完成**：首轮把主任务解析为可核验的标准清单（写入 `autopilot.criteria` 可审计），此后子任务结果逐条核验，全部满足即完成；核验仅判定单条子任务结果是否满足单条标准，无整体裁量。

执行循环：

1. **拆解**——每轮依据未满足标准拆出下一批子任务（自动匹配技能 id 与参数），子任务可声明 `dependsOn`；
2. **调度**——无依赖的子任务**全部并行异步执行**（技能调用与模型推理均卸载 SDK IO 线程池），有依赖的在其依赖完成后执行，依赖的结果作为上游输入传给后续子任务（模型执行的子任务写进提示词，技能执行的子任务经 `upstream` 参数拿到）；依赖成环时逐个同步兜底；单个子任务失败不中断编排，失败原因回灌下一轮拆解；
3. **核验推进**——本轮有新证据的标准逐条核验，未满足标准回灌下一轮，直至全部满足；
4. **整合**——基于全部子任务结果整合出最终结果（工具与技能照常自动加载），token 以 `ModelEvent` 逐事件透传。

标准耗尽轮数（`.maxRounds(n)`，默认 8 轮防失控）或连续两轮拆不出子任务时仍未满足，同样整合输出，并要求结果对缺口如实说明、不得编造，`autopilot.completed` 记为 `false`。失败不伪装成结果：模型调用失败、结构化输出纠偏后仍不合法、工作流取消，节点即失败，`output()` 抛出异常。

上下文产物：`autopilot.criteria` 标准清单；`autopilot.completed` 是否全部满足；`autopilot.results` 各子任务结果；`autopilot.result.<子任务id>` 单条结果。流式终结可订阅 `Iteration` 事件（标准、每轮拆解、各子任务完成情况、核验进度，均为自然语言文本）与 `ModelEvent`（最终结果的 token）。

提示词约束：SDK 内置提示词（编排计划、标准核验、门禁、裁判、记忆整理、JSON 纠错）均为最小化指令，无口水话。喂给模型的数据（技能清单、标准、已执行子任务、参数、上游结果）一律普通文本，子任务结果与最终结果也要求模型输出普通文本；只有必须解析结构的标准、拆解、核验三个环节才要求模型输出 JSON。拆解只携带已完成子任务结果的 1000 字符预览，核验与整合使用完整结果（单条上限 20000 字符，防异常超大输出撑爆上下文）。

七类意图模式总览（分支传流程节点实例或主链已声明节点的 key）：

```java
graph.condition(c -> c.when(条件).then(节点或key).otherwise(节点或key));        // 条件
graph.parallel(p -> p.branch(节点或key).branch(节点或key));                     // 并行
graph.loop(l -> l.whileCtx(条件).body(节点或key).maxIterations(10));           // 循环
graph.human(h -> h.prompt("是否发布？").approve(节点或key).reject(节点或key));  // 人工干预
graph.aiGate(g -> g.gatekeeper(模型).worker(模型).threshold(0.85));            // AI 门禁
graph.judgeAdversarial(j -> j.judge(模型).sideA(模型).sideB(模型));            // 裁判对抗
graph.autopilot(a -> a.model(模型).input(键).output(键));                      // 自主编排
```



工作流内的模型调用走完整 Agent 链路，记忆、RAG、技能拦截器同样生效。详见 [doc/workflow-orchestration.md](./doc/workflow-orchestration.md)。

## 5. 非 Spring 环境

```java
import com.agent.Agent;
import com.agent.model.Provider;
import com.agent.model.ModelConfig;
import com.agent.model.ProviderType;

Agent agent = Agent.builder()
        .registerProvider(Provider.builder("openai", ProviderType.OPENAI)
                .baseUrl("https://api.openai.com/v1")
                .apiKey(System.getenv("OPENAI_API_KEY"))
                .build())
        .registerModel(ModelConfig.builder("mini", "openai", "gpt-4o-mini").build())
        .defaultModel("openai:mini")
        .build();

try {
    String answer = agent.chat("你好").write();
} finally {
    agent.close();
}
```

Builder 还支持 `.addInterceptor(...)`、`.tool(...)`、`.transport(...)`、`.resilience(...)`、`.memoryStore(...)`、`.ragStore(...)`、`.skillManager(...)`。Provider 有 `Provider.openai(key)`、`Provider.claude(key)`、`Provider.gemini(key)`、`Provider.ollama(baseUrl)` 四个快捷方法。`.registerModel(...)` 可以省略：只注册 provider 时，`provider:模型真实名` 直接引用（如 `.defaultModel("openai:gpt-4o")`），`registerModel` 只用于声明别名与模型级参数。

思考模式在 Java 里同样三级可配：`Provider.builder(...).thinking(false)`（提供商默认，直接引用的模型继承）、`.thinkingParam(ThinkingParam.CHAT_TEMPLATE_KWARGS)`（Chat Completions 各平台的开关参数）、`ModelConfig.builder(...).thinking(true)`（模型级覆盖）。

配置 `.skillManager(...)` 后，已注册技能自动以 `use_skill` 工具提供给模型。要同时提供 skill.md 技能，自己构造技能工具后注册为工具与拦截器：

```java
import com.agent.skill.SkillTool;

SkillTool skills = new SkillTool(
        List.of(SkillTool.Document.of("pricing.skill.md", Files.readString(Path.of("skills/pricing.skill.md")))),
        manager);                                   // manager 为已注册技能，可为 null

Agent agent = Agent.builder()
        .tool(skills)                               // use_skill：模型按语义调用
        .addInterceptor(skills)                     // 技能清单注入每一次模型交互
        .build();
```

## 6. 错误码

异常统一为 `AgentException`，带 `code` 与 `retryable`；事件流中为 `ChatEvent.ErrorEvent`：

| code | 含义 | 可重试 |
| --- | --- | --- |
| `CIRCUIT_OPEN` | 熔断开启 | 是 |
| `RATE_LIMITED` | 触发限流 | 是 |
| `IDLE_TIMEOUT` | 空闲超时 | 是 |
| `TIMEOUT` | 请求超时 | 是 |
| `TRANSPORT_ERROR` | 网络异常 | 是 |
| `JSON_OUTPUT_ERROR` | JSON 反序列化失败 | 是 |
| `BAD_REQUEST` | 请求非法 | 否 |
| `MODEL_NOT_FOUND` | 平台回报模型不存在（消息点名模型，如 `模型不存在: openai:gpt-4x`） | 否 |
| `MODEL_ERROR` | 模型侧错误 | 视情况 |

```java
try {
    agent.chat("...").write();
} catch (com.agent.contract.AgentException e) {
    System.err.println("code=" + e.code() + " retryable=" + e.retryable());
}
```

## 7. 配置说明

配置前缀 `spring.agent.*`，`application.yml`、`application.properties`、环境变量（`SPRING_AGENT_XXX`）三种写法等价。除标注必填的项，其余可省略。

### 7.1 application.yml 全量示例

```yaml
spring:
  data:                                    # 宿主自己的 Redis 连接（Spring Boot 标准配置，非 SDK 配置）
    redis:                                 # 启用记忆（memory.enabled=true）时必须有；未引入 Redis 依赖时整段删除
      host: 127.0.0.1                      # 必填，Redis 地址
      port: 6379                           # 可省，默认 6379
      password: secret                     # 可省，无密码时删除
      database: 0                          # 可省，默认 0；宿主程序用这个库，SDK 记忆用独立的 spring.agent.memory.database

  agent:                                   # ===== 以下全部为 SDK 配置；整段不配也能正常启动，调用时才校验 =====
    default-provider: openai               # 调用未用 .using(...) 指定时需要；默认厂商（与 default-model 分开写）
    default-model: my-model                # 可省：该厂商下的别名或模型真实名（旧式合并写法 openai:my-model 也兼容）；default-provider 开启 turn 时省略则默认用 fable 档

    # ---------- 提供商列表：每个元素是"provider 名: 配置"，至少配一个 ----------
    providers:
      - openai:                            # provider 名（自定义，供 default-model 和 .using 引用）
          type: chat-completions           # 可省，默认 chat-completions；协议格式：chat-completions / responses / anthropic-messages / gemini / ollama，写厂商名（如 deepseek）按 chat-completions 处理并告警
          base-url: https://api.openai.com/v1   # 必填，API 端点，不带路径
          api-key: ${OPENAI_API_KEY}       # 必填（ollama 本地模型除外）；建议环境变量注入
          timeout: 120s                    # 可省，默认 120s，单次请求超时
          max-retries: 0                   # 可省，默认 0，提供商级重试次数（容错层还有独立的 resilience 重试）
          temperature: 0.7                 # 可省，该提供商下所有模型的默认温度（含未声明的模型），模型级可覆盖
          max-tokens: 4096                 # 可省，该提供商下所有模型的默认最大 token（含未声明的模型），模型级可覆盖
          thinking: false                  # 可省，该提供商下所有模型的思考模式默认值（true 开启 / false 关闭），不配则由平台决定
          thinking-param: reasoning_effort # 可省，默认 enable_thinking；OpenAI 兼容各平台的开关参数不同：enable_thinking / chat_template_kwargs / thinking / reasoning_effort
          turn: false                      # 可省，默认 false；true 时开启档位轮换，models 必须齐全声明 fable/opus/sonnet/haiku 四档（type），供 SDK 自动路由，且可省略 default-model（默认用 fable 档）
          headers:                         # 可省，附加到每个请求的额外请求头
            X-Org: my-org                  # 示例：请求头名: 值
          models:                          # 可省；只用于声明别名与模型级参数。该平台的任意模型无需在此声明即可按真实名引用
            - gpt-4o-mini                  # 字符串形式，别名等于厂商真实模型名；引用方式 openai:gpt-4o-mini
            - gpt-4o                       # 未声明的模型同样可用，如 .using("openai:gpt-4.1")
            - name: my-model               # 对象形式：别名 ≠ 真实名时声明，引用方式 openai:my-model
              model-name: gpt-4o-mini      # 必填，厂商真实模型名
              temperature: 0.5             # 可省，模型级参数覆盖 provider 级
              max-tokens: 2048             # 可省
              stream: true                 # 可省，默认 true，是否以流式请求
              thinking: true               # 可省；模型级思考模式默认值，覆盖 provider 级
              extra:                       # 可省，厂商特定参数原样透传
                top_p: 0.9
              memory:
                database: 1                # 可省，模型级记忆库号，覆盖全局 memory.database
            # - type: sonnet               # 档位形式：type 即档位兼别名，turn 开启时供自动路由（四档须齐全）
            #   model-name: gpt-4o
      - anthropic:                         # 第二个提供商，按需增删
          type: anthropic-messages         # Anthropic Messages 协议
          base-url: https://api.anthropic.com/v1   # 必填
          api-key: ${ANTHROPIC_API_KEY}    # 必填
          models:
            - claude-sonnet-4-5
      - ollama:                            # 本地模型示例
          type: ollama                     # Ollama 原生 /api/chat 协议（NDJSON 流）
          base-url: http://localhost:11434 # 必填，本地 Ollama 地址
          models:                          # 无 api-key；模型别名可含冒号（如 llama3:8b）
            - llama3:8b                     # 引用方式 ollama:llama3:8b（别名含冒号按第一个冒号分割）
      - deepseek:                          # 第三方 OpenAI 兼容厂商示例
          type: chat-completions           # 也可直接写 deepseek，效果相同（会打告警日志）
          base-url: https://api.deepseek.com   # 必填
          api-key: ${DEEPSEEK_API_KEY}     # 必填
          thinking-param: thinking         # 可省；DeepSeek、智谱、Kimi、火山方舟的开关参数是 thinking，其余平台见 4.2

    # ---------- 记忆（整段可省略，全部有默认值；需引入 spring-boot-starter-data-redis） ----------
    memory:
      enabled: true                        # 可省，默认 true；false 时即使引入了 Redis 也不启用记忆
      database: 15                         # 可省，默认 15；SDK 记忆专用 Redis 库号，与宿主程序默认库隔离
      reverse-optimize: false              # 可省，默认 false；true 时用户输入与记忆冲突以用户为准
      consolidation:
        min-rounds: 100                    # 可省，默认 100；对话轮次达到后触发后台整合浓缩为长期记忆
      cache:
        ttl: 30m                           # 可省，默认 30m；热记忆 JVM 内存缓存时效
        max-size: 20MB                     # 可省，默认 20MB；热记忆上限，超限写回 Redis（容量单位大写）
      temporary:
        ttl: 3d                            # 可省，默认 3d；临时记忆 Redis 过期时间
      short-term:
        ttl: 7d                            # 可省，默认 7d；短期记忆 Redis 过期时间

    # ---------- 向量化（启用 RAG 时必配，否则整段可删） ----------
    embedding:
      provider: ollama                     # 可省，默认 ollama；向量化提供商：openai 或 ollama
      model: nomic-embed-text              # RAG 启用时必填，向量模型名
      dimensions: 768                      # 可省，默认 768；向量维度，需与模型一致

    # ---------- RAG（默认关闭；需引入 milvus-sdk-java） ----------
    rag:
      enabled: false                       # 可省，默认 false；true 才启用 RAG 检索注入
      type: milvus                         # 可省，默认 milvus；向量库类型
      top-k: 4                             # 可省，默认 4；每次检索召回条数（单次调用可用 .rag().maxResults(n) 覆盖）
      milvus:
        host: localhost                    # 可省，默认 localhost；Milvus 地址
        port: 19530                        # 可省，默认 19530；Milvus 端口
        collection: agent-memory           # 可省，默认 agent-memory；集合名，不存在时自动创建
        pool:
          max-size: 4                      # 可省，默认 4；连接池中 gRPC 客户端数量
          acquire-timeout-ms: 5000         # 可省，默认 5000；借用客户端超时（毫秒）

    # ---------- 真人门禁（去 AI 味，默认关闭） ----------
    gate:
      human-gate: false                    # 可省，默认 false；true 时输出先经门禁模型改写
      model: openai:my-gate                # 可省；门禁模型引用，不配时用 turn 开启的 sonnet 档（两者皆无时报错）

开启 `human-gate` 后，除门禁模型自身外的交互型输出先由门禁模型改写成更自然的口吻再返回；流式输出会先聚合再整体返回。门禁模型的输出不再二次门禁，避免递归。

    # ---------- 宿主技能（整段可省略） ----------
    skills:
      paths:                               # 可省；宿主 skill.md 路径列表，元素为文件或目录（目录扫描 *.skill.md）
        - /opt/my-app/skills
      include-registry: true               # 可省，默认 true；已注册技能（宿主 @Bean/SPI 注册）是否提供给模型按语义使用

    # ---------- Netty 传输（整段可省略，一般无需调整） ----------
    transport:
      worker-threads: 16                   # 可省，默认 CPU 核数*2；EventLoop 线程数
      max-connections-per-endpoint: 64     # 可省，默认 max(32, CPU 核数*8)；单端点连接池上限
      max-pending-acquires: 65536          # 可省，默认 65536；连接获取排队上限
      acquire-timeout-ms: 30000            # 可省，默认 30000；从池中获取连接的超时
      connect-timeout-ms: 10000            # 可省，默认 10000；TCP 建连超时
      request-timeout-ms: 600000           # 可省，默认 600000；非流式首响应超时（0 = 关闭）
      idle-timeout-sec: 120                # 可省，默认 120；流式读空闲检测（收到首字节后生效）

    # ---------- 容错（整段可省略） ----------
    resilience:
      enabled: true                        # 可省，默认 true；容错总开关
      retry-max-attempts: 3                # 可省，默认 3；可重试错误的最大重试次数
      retry-backoff: 100ms                 # 可省，默认 100ms；重试初始退避（指数增长加抖动）
      first-token-timeout: 10m             # 可省，默认 10m；首字节超时，覆盖大上下文 prefill 静默期（0 = 关闭）
      inter-event-idle: 2m                 # 可省，默认 2m；首事件后相邻事件间的空闲超时（触发 IDLE_TIMEOUT；0 = 关闭）
      request-timeout: 0s                  # 可省，默认 0（关闭）；整次请求总超时（触发 TIMEOUT），超大 token 场景按需开启
      breaker-enabled: true                # 可省，默认 true；熔断开关
      breaker-window-size: 20              # 可省，默认 20；熔断统计窗口请求数
      breaker-failure-rate-threshold: 50   # 可省，默认 50；窗口内失败率阈值（%），超过则熔断
      breaker-wait-duration: 10s           # 可省，默认 10s；熔断开启持续时间，过后进入半开探测
      rate-limit-permits-per-second: 0     # 可省，默认 0（关闭）；每模型每秒允许的请求数
      rate-limit-burst: 10                 # 可省，默认 10；限流突发容量
``````

### 7.2 配置项默认值

| 配置 | 默认 | 说明 |
| --- | --- | --- |
| `default-provider` | 无 | 默认厂商名；配置后 `default-model` 只写模型名 |
| `default-model` | 无 | 默认模型：配了 default-provider 时为纯模型名，否则为旧式 `provider:别名`；省略且存在开启 turn 的 provider 时默认取 fable 档（显式配置优先），否则调用时报错并提示配置 |
| `providers[].<name>.type` | chat-completions | chat-completions / responses / anthropic-messages / gemini / ollama；旧值与厂商名可解析 |
| `providers.<name>.base-url` | 无，必填 | 端点 |
| `providers.<name>.api-key` | 空 | OLLAMA 可省 |
| `providers.<name>.timeout` | 120s | 单次请求超时 |
| `providers.<name>.max-retries` | 0 | 提供商级重试 |
| `providers.<name>.thinking` | 空 | 思考模式默认值（true 开启 / false 关闭），其下模型继承；空则由平台决定 |
| `providers.<name>.thinking-param` | enable_thinking | OpenAI 兼容平台的开关参数：enable_thinking / chat_template_kwargs / thinking / reasoning_effort |
| `providers.<name>.turn` | false | 档位轮换开关：true 时 models 必须齐全声明四档（type: fable/opus/sonnet/haiku），供 SDK 自动路由；开启的 provider 至多一个 |
| `providers.<name>.headers` | 空 | 额外请求头 |
| `providers[].<name>.models[]` | 空 | 可省；声明别名与模型级参数，继承 provider 级默认。未声明的模型同样可按真实名直接引用 |
| `providers[].<name>.models[].type` | 空 | 模型档位（fable / opus / sonnet / haiku），兼作别名；无法识别的值启动报错 |
| `providers[].<name>.models[].name` | 空 | 本地别名（对象形式）；不写时字符串形式别名=真实名、type 形式别名=档位名 |
| `providers[].<name>.models[].model-name` | 无，对象形式必填 | 厂商真实名 |
| `providers[].<name>.models[].temperature` | 空 | 默认温度，覆盖 provider 级 |
| `providers[].<name>.models[].max-tokens` | 空 | 最大 token，覆盖 provider 级 |
| `providers[].<name>.models[].stream` | true | 默认流式请求 |
| `providers[].<name>.models[].thinking` | 空 | 模型级思考模式，覆盖 provider 级 |
| `providers[].<name>.models[].extra` | 空 | 厂商参数透传 |
| `providers[].<name>.models[].memory.database` | 空 | 覆盖全局记忆库 |
| `memory.enabled` | true | 记忆开关 |
| `memory.database` | 15 | 记忆隔离库 |
| `memory.reverse-optimize` | false | 冲突以用户输入为准 |
| `memory.consolidation.min-rounds` | 100 | 整理阈值 |
| `memory.cache.ttl` | 30m | 热缓存时效 |
| `memory.cache.max-size` | 20MB | 热缓存上限 |
| `memory.temporary.ttl` | 3d | 临时记忆过期 |
| `memory.short-term.ttl` | 7d | 短期记忆过期 |
| `embedding.provider` | ollama | openai 或 ollama |
| `embedding.model` | 无，RAG 时必填 | 向量模型名 |
| `embedding.dimensions` | 768 | 向量维度 |
| `rag.enabled` | false | RAG 开关 |
| `rag.type` | milvus | 向量库类型 |
| `rag.top-k` | 4 | 召回条数 |
| `rag.milvus.host/port/collection` | localhost / 19530 / agent-memory | Milvus 连接 |
| `rag.milvus.pool.max-size/acquire-timeout-ms` | 4 / 5000 | Milvus 连接池 |
| `gate.human-gate` | false | 门禁开关 |
| `gate.model` | 空 | 门禁模型；不配时用 turn 开启的 sonnet 档，两者皆无时报错 |
| `skills.paths` | 空 | 宿主 skill.md 路径（文件或目录），启动时全部加载 |
| `skills.include-registry` | true | 已注册技能是否提供给模型按语义使用 |
| `transport.*` | 见 7.1 | Netty 参数 |
| `resilience.*` | 见 7.1 | 容错参数 |

## 8. 约定与边界

- 命名沿用 `Agent` 体系，包根 `com.agent`。
- SDK 不内置 Key 和端点，配置全部来自宿主；所有 Bean 带 `@ConditionalOnMissingBean`，可覆盖。
- 输出链一律以 `.write` 结尾；默认阻塞，`.stream().subscribe(...).write()` 为流式。
- 输出形态只有四种：文本、JSON、流式、文件。任何节点（含自主编排）都只产出这四种形态的数据，不产出带标签标记的伪结构内容；节点进度走流式事件，不混进结果里。
- 不指定格式时永远默认普通文本：只有显式指定（`write(Class)` / `output(Class)`）才输出 JSON，显式指定流式或写文件才得到对应形态；写文件写入的是结果文本本身。SDK 内部的模型调用与喂给模型的数据同样默认普通文本。
- 模型免注册：provider 配置了端点与 key，其下任意模型都可直接按真实名引用；模型是否存在由平台判定，不存在时调用报 `MODEL_NOT_FOUND`。
- 技能加载与使用分离：启动时全部加载；模型交互中由模型按语义调用使用，使用的那一刻打印 `使用技能：X`，不用不打印。
- 模型能力由平台判定，SDK 不维护能力清单也不需要配置：平台回报模型不存在时调用报 `MODEL_NOT_FOUND`；平台回报模型不支持工具调用 / JSON 输出模式、或拒绝思考模式开关时，按模型记住并直接改为不带该项能力请求，调用照常成功，不打印日志。
- 思考模式三级取值：单次调用 `.thinking(...)` > 模型 > 提供商；都不指定时请求里不带开关。OpenAI 兼容平台的开关参数按提供商的 `thinking-param` 选择。
- 工具的记忆 ID 形参（`@AgentMemoryId`）由 SDK 注入，与记忆读写同键；记忆 ID 在 `MemoryInterceptor.memoryId` 中确定，可覆盖指定取值。
- 执行流程全局统一（见 2.3）：用户输入 → 意图解析 → 匹配/加载 Skill → Skill 初始化 → 提示词模板 → 模板 + 上下文 → 最终 Prompt → 调用大模型 → 输出；`chat` 单次调用由拦截器链隐式完成，AgentGraph 用 `autopilot` 意图节点自动编排执行。
- 线程模型全局统一：网络 IO 全程在 Netty EventLoop（纯非阻塞，SSE 帧零拷贝切分、背压由 request(n) 驱动）；协议 JSON 解析与事件组装、记忆 Redis 读写、RAG 检索、工具执行、模型阻塞等待全部在 SDK 专属 `SdkSchedulers` IO 线程池（与宿主线程池完全隔离，不使用虚拟线程）。三层互不占用：网络线程不会被业务解析占满，业务也不阻塞在网络上。可用系统属性 `agent.io.threads`、`agent.io.queue` 调整。
- 扩展点：Provider 走 `ProtocolAdapter`，拦截器走 `Interceptor` 或继承内置拦截器，存储走 `MemoryStore`、`RagStore`，向量化走 `EmbeddingModel`，技能走 `Skill`，工具走 `@AgentTool` 注解（`Tool` 接口保留兼容）。
- 并发设计上没有全局锁（非阻塞 DNS、无锁限流、独立 IO 线程池等），单进程支撑超大连接数仍需水平扩展，细节见 [doc/performance-tuning.md](./doc/performance-tuning.md)。

## 9. 深入阅读

| 文档 | 内容 |
| --- | --- |
| [doc/contract-specification.md](./doc/contract-specification.md) | 接口契约、SPI 签名、错误码 |
| [doc/architecture.md](./doc/architecture.md) | 分层与依赖方向 |
| [doc/design-revision.md](./doc/design-revision.md) | 架构决策记录 |
| [doc/module-index.md](./doc/module-index.md) | 模块、包、类索引 |
| [doc/workflow-orchestration.md](./doc/workflow-orchestration.md) | 工作流主控制链路与七类意图模式 |
| [doc/performance-tuning.md](./doc/performance-tuning.md) | 调优与并发治理 |
| [doc/sdk-packaging-release.md](./doc/sdk-packaging-release.md) | 打包与发布 |
| [doc/design-patterns.md](./doc/design-patterns.md) | 设计模式与对应类 |
