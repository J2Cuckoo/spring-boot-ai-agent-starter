package com.agent;

import com.agent.contract.AgentException;
import com.agent.contract.ChatEvent;
import com.agent.model.ModelRef;
import com.agent.model.Provider;
import com.agent.model.ProviderType;
import com.agent.serialize.JacksonConfig;
import com.agent.skill.DefaultSkillManager;
import com.agent.skill.Skill;
import com.agent.skill.SkillProgress;
import com.agent.skill.SkillResult;
import com.agent.skill.SkillTool;
import com.agent.workflow.AgentGraph;
import com.agent.workflow.WorkflowEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 自主编排端到端：本地平台按环节脚本化应答，走真实 Agent 链路。
 * 模型免注册引用；标准 / 拆解 / 核验请求 JSON 模式；节点输出为整合后的最终结果并逐 token 流出；
 * 平台拒绝模型时调用方直接拿到失败，而不是一段文本报告。
 */
@Timeout(60)
class AgentAutopilotTest {

    private static final String MODEL = "XingChenAGI/Xing4.1-Preview";
    private static final String TASK = "调研竞品并给出定价建议";
    private static final String SUBTASK_RESULT = "竞品 A 定价 99 元，竞品 B 定价 88 元";
    private static final String ANSWER = SUBTASK_RESULT + "；建议定价 89 元。";

    /** 平台脚本：标准两条，拆成「列出竞品与定价」与其依赖的「给出定价建议」，核验全部通过。 */
    private static LocalPlatform platform() throws InterruptedException {
        return LocalPlatform.start((streaming, body) -> {
            if (body.contains("依据任务制定完成标准")) {
                return LocalPlatform.Reply.chat("{\"criteria\":[\"列出主要竞品及其定价\",\"给出定价建议\"]}");
            }
            if (body.contains("拆解主任务为子任务")) {
                return LocalPlatform.Reply.chat("{\"subtasks\":["
                        + "{\"id\":\"t1-1\",\"title\":\"列出竞品与定价\",\"skill\":\"\",\"args\":{},\"goals\":[1],\"dependsOn\":[]},"
                        + "{\"id\":\"t1-2\",\"title\":\"给出定价建议\",\"skill\":\"\",\"args\":{},\"goals\":[2],\"dependsOn\":[\"t1-1\"]}]}");
            }
            if (body.contains("逐条判定标准是否被满足")) {
                return LocalPlatform.Reply.chat("{\"checks\":[{\"goal\":1,\"satisfied\":true},{\"goal\":2,\"satisfied\":true}]}");
            }
            if (body.contains("执行子任务，只输出结果")) {
                return LocalPlatform.Reply.chat(SUBTASK_RESULT);
            }
            if (body.contains("依据子任务结果完成主任务")) {
                return LocalPlatform.Reply.sse(SUBTASK_RESULT + "；", "建议定价 89 元。");
            }
            return LocalPlatform.Reply.chat("ok");
        });
    }

    /** 只配置 provider，不注册任何模型。 */
    private static Agent agent(LocalPlatform platform) {
        return Agent.builder()
                .registerProvider(Provider.builder("siliconflow", ProviderType.OPENAI_CHAT_COMPLETIONS)
                        .baseUrl(platform.baseUrl())
                        .apiKey("k")
                        .build())
                .build();
    }

    private static String model(String requestBody) throws IOException {
        return JacksonConfig.text(JacksonConfig.mapper().readTree(requestBody).path("model"), "");
    }

    private static boolean requestsJsonMode(String requestBody) throws IOException {
        return "json_object".equals(JacksonConfig.text(JacksonConfig.mapper().readTree(requestBody)
                .path("response_format").path("type"), ""));
    }

    @Test
    void autopilotOutputsFinalResultWithUnregisteredModel() throws InterruptedException {
        try (LocalPlatform platform = platform()) {
            Agent agent = agent(platform);
            try {
                ModelRef xing4 = ModelRef.of("siliconflow", MODEL);
                AgentGraph graph = new AgentGraph(agent)
                        .start("question")
                        .autopilot(a -> a.model(xing4).input("question").output("answer"))
                        .end("answer");

                String result = graph.execute().input("question", TASK).output();

                // 输出是整合后的最终结果本身（纯文本），不是进度报告
                assertThat(result).isEqualTo(ANSWER);
                // 模型未注册：全部请求都打到直接引用的模型上
                assertThat(agent.config().registry().all()).isEmpty();
                assertThat(platform.requests()).isNotEmpty()
                        .allSatisfy(body -> assertThat(model(body)).isEqualTo(MODEL));
            } finally {
                agent.close();
            }
        }
    }

    @Test
    void autopilotStreamsProgressThenFinalTokens() throws InterruptedException {
        try (LocalPlatform platform = platform()) {
            Agent agent = agent(platform);
            try {
                AgentGraph graph = new AgentGraph(agent)
                        .start("question")
                        .autopilot(a -> a.model(ModelRef.of("siliconflow", MODEL)).input("question").output("answer"))
                        .end("answer");
                List<WorkflowEvent> events = new CopyOnWriteArrayList<>();
                List<Throwable> errors = new CopyOnWriteArrayList<>();

                String result = graph.execute().input("question", TASK)
                        .stream().subscribe(events::add, errors::add, () -> {
                        }).output();

                assertThat(result).isEqualTo(ANSWER);
                assertThat(errors).isEmpty();
                // 进度：标准 → 拆解 → 各子任务 → 核验 → 结论，均为自然语言文本
                assertThat(events.stream().filter(e -> e instanceof WorkflowEvent.Iteration)
                        .map(e -> ((WorkflowEvent.Iteration) e).summary()).toList())
                        .hasSize(6)
                        .noneMatch(s -> s.contains("["))
                        .containsExactly(
                                "完成标准 2 条：列出主要竞品及其定价；给出定价建议",
                                "第 1 轮拆解出 2 个子任务：列出竞品与定价、给出定价建议",
                                "子任务「列出竞品与定价」完成：" + SUBTASK_RESULT,
                                "子任务「给出定价建议」完成：" + SUBTASK_RESULT,
                                "第 1 轮核验完成，标准满足 2/2",
                                "编排完成：标准满足 2/2，共执行 2 个子任务");
                // 随后逐 token 流出最终结果
                assertThat(events.stream().filter(e -> e instanceof WorkflowEvent.ModelEvent)
                        .map(e -> ((WorkflowEvent.ModelEvent) e).event())
                        .filter(e -> e instanceof ChatEvent.TokenEvent)
                        .map(e -> ((ChatEvent.TokenEvent) e).delta())
                        .collect(Collectors.joining()))
                        .isEqualTo(ANSWER);
            } finally {
                agent.close();
            }
        }
    }

    @Test
    void structuredStagesRequestJsonModeAndDependentSubtaskGetsUpstreamResult() throws InterruptedException {
        try (LocalPlatform platform = platform()) {
            Agent agent = agent(platform);
            try {
                AgentGraph graph = new AgentGraph(agent)
                        .start("question")
                        .autopilot(a -> a.model(ModelRef.of("siliconflow", MODEL)).input("question").output("answer"))
                        .end("answer");
                graph.execute().input("question", TASK).output();

                List<String> requests = platform.requests();
                // 标准 / 拆解 / 核验三个环节请求 JSON 模式；子任务执行为文本
                assertThat(requests.stream().filter(body -> requestsJson(body)).count()).isEqualTo(3);
                List<String> executions = requests.stream()
                        .filter(body -> body.contains("执行子任务，只输出结果")).toList();
                assertThat(executions).hasSize(2).noneMatch(AgentAutopilotTest::requestsJson);
                // 整合走流式文本，不请求 JSON 模式
                // 整合走流式文本：要求模型输出普通文本，不请求 JSON 模式；子任务结果以普通文本呈现
                assertThat(requests.stream().filter(body -> body.contains("依据子任务结果完成主任务")).toList())
                        .singleElement().asString()
                        .contains("\"stream\":true")
                        .contains("普通文本，不要输出 JSON")
                        .doesNotContain("response_format")
                        .contains("子任务结果：\\nt1-1 列出竞品与定价：完成\\n" + SUBTASK_RESULT
                                + "\\n\\nt1-2 给出定价建议：完成\\n" + SUBTASK_RESULT);
                // 有依赖的子任务在提示词里以普通文本拿到上游结果，不被包成 JSON
                assertThat(requests.stream().filter(body -> body.contains("子任务：给出定价建议")).toList())
                        .singleElement().asString()
                        .contains("上游结果：\\nt1-1 列出竞品与定价：完成\\n" + SUBTASK_RESULT)
                        .doesNotContain("\"status\":");
            } finally {
                agent.close();
            }
        }
    }

    @Test
    void platformRejectingModelFailsTheCallInsteadOfReturningReport() throws InterruptedException {
        try (LocalPlatform platform = LocalPlatform.start((streaming, body) -> LocalPlatform.Reply.notFound(
                "{\"code\":20012,\"message\":\"Model does not exist\",\"data\":null}"))) {
            Agent agent = agent(platform);
            try {
                AgentGraph graph = new AgentGraph(agent)
                        .start("question")
                        .autopilot(a -> a.model(ModelRef.of("siliconflow", "ghost/model"))
                                .input("question").output("answer"))
                        .end("answer");

                assertThatThrownBy(() -> graph.execute().input("question", TASK).output())
                        .isInstanceOf(AgentException.class)
                        .hasMessageContaining("完成标准解析失败")
                        .hasMessageContaining("模型不存在: siliconflow:ghost/model");
                // 只发起一次请求（不重试）；没有产出任何文本结果
                assertThat(platform.requests()).hasSize(1);
            } finally {
                agent.close();
            }
        }
    }

    @Test
    void skillChosenBySemanticsIsLoggedWhenUsed() throws InterruptedException {
        // 拆解按语义把子任务交给已注册技能 echo；标准、拆解、核验三个模型交互都不使用技能
        try (LocalPlatform platform = LocalPlatform.start((streaming, body) -> {
            if (body.contains("依据任务制定完成标准")) {
                return LocalPlatform.Reply.chat("{\"criteria\":[\"拿到回声结果\"]}");
            }
            if (body.contains("拆解主任务为子任务")) {
                return LocalPlatform.Reply.chat("{\"subtasks\":[{\"id\":\"t1-1\",\"title\":\"回声\",\"skill\":\"echo\","
                        + "\"args\":{\"text\":\"你好\"},\"goals\":[1],\"dependsOn\":[]}]}");
            }
            if (body.contains("逐条判定标准是否被满足")) {
                return LocalPlatform.Reply.chat("{\"checks\":[{\"goal\":1,\"satisfied\":true}]}");
            }
            return LocalPlatform.Reply.sse("回声结论");
        })) {
            EchoSkill echo = new EchoSkill();
            DefaultSkillManager manager = new DefaultSkillManager();
            manager.register(echo);
            Agent agent = Agent.builder()
                    .registerProvider(Provider.builder("siliconflow", ProviderType.OPENAI_CHAT_COMPLETIONS)
                            .baseUrl(platform.baseUrl())
                            .apiKey("k")
                            .build())
                    .skillManager(manager)
                    .build();
            try (LogCapture logs = new LogCapture(SkillTool.class)) {
                AgentGraph graph = new AgentGraph(agent)
                        .start("question")
                        .autopilot(a -> a.model(ModelRef.of("siliconflow", MODEL)).input("question").output("answer"))
                        .end("answer");

                String result = graph.execute().input("question", "请回声一下").output();

                assertThat(result).isEqualTo("回声结论");

                // 执行技能子任务的那一刻打印，且只打印这一次；其余模型交互没有使用技能，不打印
                assertThat(logs.messages()).containsExactly("used skill :echo");
                assertThat(echo.argsSeen).containsExactly(Map.of("text", "你好"));
                // 技能工具在编排内部的每一次模型交互中都可用，模型可自行按语义调用
                assertThat(platform.requests()).isNotEmpty()
                        .allSatisfy(body -> assertThat(body).contains("\"name\":\"use_skill\""));
            } finally {
                agent.close();
            }
        }
    }

    private static boolean requestsJson(String body) {
        try {
            return requestsJsonMode(body);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static final class EchoSkill implements Skill {

        final List<Map<String, Object>> argsSeen = new CopyOnWriteArrayList<>();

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
            argsSeen.add(args);
            return SkillResult.ok("回声结果");
        }
    }
}
