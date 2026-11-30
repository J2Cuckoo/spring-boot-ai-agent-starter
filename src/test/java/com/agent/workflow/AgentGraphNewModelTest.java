package com.agent.workflow;

import com.agent.Agent;
import com.agent.output.AgentFileRef;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AgentGraphNewModelTest {

    private final Agent agent = Agent.builder().build();
    private final Agent agent2 = Agent.builder().build();

    /** 回显节点：模拟 agent 处理——把流转内容替换为固定值并继续下抛。 */
    private static GraphNode echo(String name, String value) {
        return GraphNode.step(name, new WorkflowStep() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public reactor.core.publisher.Flux<WorkflowEvent> execute(WorkflowContext ctx) {
                ctx.put("output." + name(), value);
                ctx.flow(value);
                return reactor.core.publisher.Flux.empty();
            }
        });
    }

    @Test
    void sequentialChainFlowsContentToEnd() {
        AgentGraph graph = new AgentGraph(agent)
                .start("q")
                .node(echo("first", "1"))
                .node(echo("second", "2"))
                .node(echo("third", "3"))
                .end("output.third");

        String seqOut = graph.execute().input("q", "输入").output();
        assertThat(seqOut).isEqualTo("3");
        WorkflowContext ctx = graph.runContext(Map.of("q", "输入"));
        assertThat(ctx.flow()).isEqualTo("3");
        assertThat(ctx.get("output.first")).isEqualTo("1");
        assertThat(ctx.get("output.second")).isEqualTo("2");
    }

    @Test
    void defaultStartAndEndKeys() {
        AgentGraph graph = new AgentGraph(agent)
                .start()
                .node(echo("a", "处理结果"))
                .end();

        assertThat(graph.inputKey()).isEqualTo("question");
        assertThat(graph.outputKey()).isEqualTo("answer");
        String defOut = graph.execute().input("你好").output();
        assertThat(defOut).isEqualTo("处理结果");
        WorkflowContext ctx = graph.runContext(Map.of("question", "你好"));
        assertThat(ctx.get("answer")).isEqualTo("处理结果");   // 最终内容记录于默认输出键
    }

    @Test
    void nodeAcceptsKeyAndAgentDirectly() {
        // 四种 node 形态（仅定义，不触发模型调用）+ 引用预定义节点
        AgentGraph graph = new AgentGraph(agent)
                .start()
                .node()
                .node("byKey")
                .node(agent2)
                .node("byKeyAgent", agent2)
                .node(echo("last", "收尾"))
                .end("output.last");
        String nodeOut = graph.execute().input("你好").output();
        assertThat(nodeOut).isEqualTo("收尾");
    }

    @Test
    void predefinedNodeReferenceReusable() {
        GraphNode shared = echo("shared", "复用");
        AgentGraph graph = new AgentGraph(agent)
                .start("q")
                .node(shared)
                .node(shared)                 // 同一模板二次挂载：各自绑定，不冲突
                .end("output.shared");
        String reuseOut = graph.execute().input("q", "x").output();
        assertThat(reuseOut).isEqualTo("复用");
    }

    @Test
    void autoKeyOccupiesUniqueSlot() {
        // 未指定 key 的节点占用自动 key（node-1 起递增）：随后显式声明同名 key 必然冲突报错
        assertThatThrownBy(() -> new AgentGraph(agent)
                .start()
                .node()
                .node("node-1"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("节点 key 重复: node-1");
    }

    @Test
    void duplicateCustomKeyFailsFast() {
        assertThatThrownBy(() -> new AgentGraph(agent)
                .start()
                .node(echo("dup", "1"))
                .node(echo("dup", "2")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("节点 key 重复: dup");
    }

    @Test
    void conditionIntentRoutesToMatchedBranch() {
        AgentGraph graph = new AgentGraph(agent)
                .start("score")
                .node(GraphNode.condition(c -> c
                        .when(ctx -> (int) ctx.get("score") >= 60)
                        .then(echo("pass", "通过"))
                        .otherwise(echo("fail", "补考"))))
                .end();   // 输出 = 链路流转内容（命中分支的处理结果）

        String passOut = graph.execute().input("score", 80).output();
        assertThat(passOut).isEqualTo("通过");
        String failOut = graph.execute().input("score", 30).output();
        assertThat(failOut).isEqualTo("补考");
    }

    @Test
    void conditionIntentWithoutOtherwiseKeepsFlowUnchanged() {
        AgentGraph graph = new AgentGraph(agent)
                .start("score")
                .node(GraphNode.condition(c -> c
                        .when(ctx -> (int) ctx.get("score") < 0)
                        .then(echo("never", "不可能"))))
                .end();
        Object out = graph.execute().input("score", 50).output();
        assertThat(out).isEqualTo(50);   // 缺省 otherwise：流转内容保持输入原样
    }

    @Test
    void parallelIntentAggregatesFlow() {
        AgentGraph graph = new AgentGraph(agent)
                .start("q")
                .node(GraphNode.parallel(p -> p
                        .branch(echo("first", "甲"))
                        .branch(echo("second", "乙"))))
                .end();

        Object out = graph.execute().input("q", "x").output();
        assertThat(out).isEqualTo(List.of("甲", "乙"));   // 汇聚结果作为流转内容
        WorkflowContext ctx = graph.runContext(Map.of("q", "x"));
        assertThat(ctx.get("output.first")).isEqualTo("甲");
        assertThat(ctx.get("output.second")).isEqualTo("乙");
    }

    @Test
    void loopIntentRunsBodyUntilConditionBreaks() {
        AgentGraph graph = new AgentGraph(agent)
                .start("q")
                .node(GraphNode.loop(l -> l
                        .whileCtx(ctx -> ctx.current("round") < 3)
                        .body(GraphNode.step("tick", new WorkflowStep() {
                            @Override
                            public String name() {
                                return "tick";
                            }

                            @Override
                            public reactor.core.publisher.Flux<WorkflowEvent> execute(WorkflowContext ctx) {
                                ctx.bump("round");
                                ctx.put("output.tick", "第" + ctx.current("round") + "轮");
                                ctx.flow("第" + ctx.current("round") + "轮");
                                return reactor.core.publisher.Flux.empty();
                            }
                        }))))
                .end();

        String loopOut = graph.execute().input("q", "x").output();
        assertThat(loopOut).isEqualTo("第3轮");
    }

    @Test
    void humanIntentDefinitionValidated() {
        assertThatThrownBy(() -> new AgentGraph(agent)
                .start("q").node(GraphNode.human(h -> h.prompt("确认？").approve(echo("ok", "y")))).end("out"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("缺少驳回分支");
    }

    @Test
    void intentDefinitionValidatedPrecisely() {
        assertThatThrownBy(() -> new AgentGraph(agent)
                .start("q").node(GraphNode.condition(c -> c.then(echo("t", "x")))).end("out"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("缺少条件");
        assertThatThrownBy(() -> new AgentGraph(agent)
                .start("q").node(GraphNode.autopilot(a -> a.output("out"))).end("out"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("缺少输入键");
        assertThatThrownBy(() -> new AgentGraph(agent)
                .start("q").node(GraphNode.parallel(p -> p)).end("out"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("至少需要一个分支");
    }

    @Test
    void aiGateAndJudgeAdversarialIntentsDefine() {
        // 仅定义（不执行，避免真实模型调用），验证意图节点可接入主链路
        AgentGraph graph = new AgentGraph(agent)
                .start("q")
                .node(GraphNode.aiGate(g -> g.gatekeeper("openai:strong").worker("openai:fast")
                        .threshold(0.9).maxIterations(3)))
                .node(GraphNode.judgeAdversarial(j -> j.judge("openai:strong")
                        .sideA("openai:fast").sideB("ollama:local").maxIterations(4)))
                .end("output.aiGate-1");
        assertThat(graph.execute()).isNotNull();
    }

    @Test
    void typedJsonOutputParsesWithoutModelCall() {
        record Report(String title, int score) {
        }
        AgentGraph graph = new AgentGraph(agent)
                .start()
                .node(echo("json", "{\"title\":\"报告\",\"score\":95}"))
                .end();

        Report report = graph.execute().input("x").output(Report.class);
        assertThat(report.title()).isEqualTo("报告");
        assertThat(report.score()).isEqualTo(95);
    }

    @Test
    void fileOutputWritesResponseEnvelope() throws Exception {
        Path dir = Files.createTempDirectory("graph-out");
        AgentGraph graph = new AgentGraph(agent)
                .start()
                .node(echo("final", "最终结论"))
                .end();

        var file = graph.execute().input("x")
                .output(AgentFileRef.of(dir.toString(), "result.json"));
        assertThat(Files.exists(Path.of(file.absolutePath()))).isTrue();
        com.fasterxml.jackson.databind.JsonNode envelope =
                com.agent.serialize.JacksonConfig.mapper().readTree(Files.readString(Path.of(file.absolutePath())));
        assertThat(envelope.path("format").asText()).isEqualTo("text");
        assertThat(envelope.path("content").asText()).isEqualTo("最终结论");
    }

    @Test
    void streamTerminationDeliversEventsAndOutput() {
        AgentGraph graph = new AgentGraph(agent)
                .start()
                .node(echo("s", "流式结论"))
                .end();

        List<WorkflowEvent> events = new CopyOnWriteArrayList<>();
        String streamOut = graph.execute().input("x")
                .stream()
                .subscribe(events::add)
                .output();
        assertThat(streamOut).isEqualTo("流式结论");
        assertThat(events).anyMatch(e -> e instanceof WorkflowEvent.StepStarted);
        assertThat(events).anyMatch(e -> e instanceof WorkflowEvent.StepCompleted);
    }
}
