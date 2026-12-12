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
        // 四种 node 形态（仅定义）：缺省 key / 自定义 key / 指定 agent / key + agent，再接预定义节点
        AgentGraph graph = new AgentGraph(agent)
                .start()
                .node()
                .node("byKey")
                .node(agent2)
                .node("byKeyAgent", agent2)
                .node(echo("last", "收尾"))
                .end("output.last");
        assertThat(graph.outputKey()).isEqualTo("output.last");
        assertThat(graph.execute()).isNotNull();

        // 节点未配置模型：执行即失败并给出指引，不会跳过失败节点、把后续内容当作结果返回
        assertThatThrownBy(() -> graph.execute().input("你好").output())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.agent.default-model");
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
                .condition(c -> c
                        .when(ctx -> ((Integer) ctx.get("score")).intValue() >= 60)
                        .then(echo("pass", "通过"))
                        .otherwise(echo("fail", "补考")))
                .end();   // 输出 = 链路流转内容（命中分支的处理结果）

        String passOut = graph.execute().input("score", Integer.valueOf(80)).output();
        assertThat(passOut).isEqualTo("通过");
        String failOut = graph.execute().input("score", Integer.valueOf(30)).output();
        assertThat(failOut).isEqualTo("补考");
    }

    @Test
    void conditionIntentBranchMayReferenceDeclaredKey() {
        // 分支按 key 引用主链已声明节点（先声明后引用）：引用复用同一绑定，不新建节点
        AgentGraph graph = new AgentGraph(agent)
                .start("score")
                .node(echo("pass", "通过"))
                .node(echo("fail", "补考"))
                .condition(c -> c
                        .when(ctx -> ((Integer) ctx.get("score")).intValue() >= 60)
                        .then("pass").otherwise("fail"))
                .end();

        String passOut = graph.execute().input("score", Integer.valueOf(80)).output();
        String failOut = graph.execute().input("score", Integer.valueOf(30)).output();
        assertThat(passOut).isEqualTo("通过");
        assertThat(failOut).isEqualTo("补考");
    }

    @Test
    void conditionIntentBranchMayReferenceKeyDeclaredLater() {
        // 前向引用：end() 收口时统一解析，分支引用的节点声明在意图之后也能绑定
        AgentGraph graph = new AgentGraph(agent)
                .start("score")
                .condition(c -> c
                        .when(ctx -> ((Integer) ctx.get("score")).intValue() >= 60)
                        .then("bonus")                       // 前向引用
                        .otherwise(echo("mark", "低分")))
                .node(echo("bonus", "奖励"))
                .end();

        WorkflowContext lowCtx = graph.runContext(Map.of("score", Integer.valueOf(30)));
        assertThat(lowCtx.get("output.mark")).isEqualTo("低分");   // 未命中 then，走 otherwise
        String highOut = graph.execute().input("score", Integer.valueOf(80)).output();
        assertThat(highOut).isEqualTo("奖励");
    }

    @Test
    void branchKeyMustBeDeclared() {
        // 引用的 key 未在图内声明：end() 收口时报错
        assertThatThrownBy(() -> new AgentGraph(agent)
                .start("score")
                .condition(c -> c.when(ctx -> true).then("ghost"))
                .end())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("未声明");
    }

    @Test
    void conditionIntentWithoutOtherwiseKeepsFlowUnchanged() {
        AgentGraph graph = new AgentGraph(agent)
                .start("score")
                .condition(c -> c
                        .when(ctx -> ((Integer) ctx.get("score")).intValue() < 0)
                        .then(echo("never", "不可能")))
                .end();
        Object out = graph.execute().input("score", Integer.valueOf(50)).output();
        assertThat(out).isEqualTo(Integer.valueOf(50));   // 缺省 otherwise：流转内容保持输入原样
    }

    @Test
    void parallelIntentAggregatesFlow() {
        AgentGraph graph = new AgentGraph(agent)
                .start("q")
                .parallel(p -> p
                        .branch(echo("first", "甲"))
                        .branch(echo("second", "乙")))
                .end();

        Object out = graph.execute().input("q", "x").output();
        assertThat(out).isEqualTo(List.of("甲", "乙"));   // 汇聚结果作为流转内容
        WorkflowContext ctx = graph.runContext(Map.of("q", "x"));
        assertThat(ctx.get("output.first")).isEqualTo("甲");
        assertThat(ctx.get("output.second")).isEqualTo("乙");
    }

    @Test
    void parallelIntentAcceptsNodeAndKeyBranches() {
        // 并行分支混用：节点实例 + 已声明 key 引用（按声明顺序汇聚）
        AgentGraph graph = new AgentGraph(agent)
                .start("q")
                .node(echo("zh", "乙"))
                .parallel(p -> p.branch(echo("en", "甲")).branch("zh"))
                .end();

        Object out = graph.execute().input("q", "x").output();
        assertThat(out).isEqualTo(List.of("甲", "乙"));
    }

    @Test
    void loopIntentRunsBodyUntilConditionBreaks() {
        AgentGraph graph = new AgentGraph(agent)
                .start("q")
                .loop(l -> l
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
                        })))
                .end();

        String loopOut = graph.execute().input("q", "x").output();
        assertThat(loopOut).isEqualTo("第3轮");
    }

    @Test
    void humanIntentDefinitionValidated() {
        assertThatThrownBy(() -> new AgentGraph(agent)
                .start("q").human(h -> h.prompt("确认？").approve(echo("ok", "y"))).end("out"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("缺少驳回分支");
    }

    @Test
    void intentDefinitionValidatedPrecisely() {
        assertThatThrownBy(() -> new AgentGraph(agent)
                .start("q").condition(c -> c.then(echo("t", "x"))).end("out"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("缺少条件");
        assertThatThrownBy(() -> new AgentGraph(agent)
                .start("q").autopilot(a -> a.output("out")).end("out"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("缺少输入键");
        assertThatThrownBy(() -> new AgentGraph(agent)
                .start("q").parallel(p -> p).end("out"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("至少需要一个分支");
        assertThatThrownBy(() -> new AgentGraph(agent)
                .start("q").condition(c -> c.when(ctx -> true).then("  ")).end("out"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("节点 key 不能为空");
    }

    @Test
    void aiGateAndJudgeAdversarialIntentsDefine() {
        // 仅定义（不执行，避免真实模型调用），验证意图节点可接入主链路
        AgentGraph graph = new AgentGraph(agent)
                .start("q")
                .aiGate(g -> g.gatekeeper("openai:strong").worker("openai:fast")
                        .threshold(0.9).maxIterations(3))
                .judgeAdversarial(j -> j.judge("openai:strong")
                        .sideA("openai:fast").sideB("ollama:local").maxIterations(4))
                .end("output.aiGate-1");
        assertThat(graph.execute()).isNotNull();
    }

    @Test
    void agentGraphNodeExecutesSubgraph() {
        // 凡能用 agent 的节点位都能用 AgentGraph：子图全新上下文执行，输出继续下抛
        AgentGraph sub = new AgentGraph(agent)
                .start("q")
                .node(echo("inner", "子图结果"))
                .end("answer");

        AgentGraph graph = new AgentGraph(agent)
                .start("q")
                .node("sub", sub)
                .end();

        String out = graph.execute().input("q", "你好").output();
        assertThat(out).isEqualTo("子图结果");
    }

    @Test
    void subgraphNodeViaFactoryFeedsIntentBranch() {
        AgentGraph sub = new AgentGraph(agent).start().node(echo("s", "分支子图")).end();
        GraphNode subNode = GraphNode.of("sub", sub);
        AgentGraph graph = new AgentGraph(agent)
                .start("q")
                .condition(c -> c.when(ctx -> true).then(subNode))
                .end();

        String out = graph.execute().input("q", "x").output();
        assertThat(out).isEqualTo("分支子图");
    }

    @Test
    void subgraphDefaultExecutorRejectsIntents() {
        AgentGraph sub = new AgentGraph(agent).start().node(echo("s", "x")).end();
        assertThatThrownBy(() -> new AgentGraph(sub)
                .start().condition(c -> c.when(ctx -> true).then(echo("t", "y"))).end())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("意图节点需要图默认 Agent");
    }

    @Test
    void childContextSharesVarsButIsolatesFlow() {
        WorkflowContext ctx = new WorkflowContext();
        ctx.put("k", "v");
        ctx.flow("主链内容");
        WorkflowContext branch = ctx.child();
        assertThat(branch.get("k")).isEqualTo("v");          // 变量共享
        assertThat(branch.flow()).isEqualTo("主链内容");
        branch.flow("分支内容");
        assertThat(ctx.flow()).isEqualTo("主链内容");         // 分支 flow 不回灌主链
        ctx.put("k2", "v2");
        assertThat(branch.get("k2")).isEqualTo("v2");
    }

    @Test
    void humanSignalsQueueInWaitOrder() {
        WorkflowContext ctx = new WorkflowContext();
        java.util.concurrent.CompletableFuture<WorkflowContext.HumanSignal> a = ctx.awaitHumanSignal();
        java.util.concurrent.CompletableFuture<WorkflowContext.HumanSignal> b = ctx.awaitHumanSignal();
        assertThat(ctx.sendHumanSignal(true, "p1")).isTrue();
        assertThat(a.join().approved()).isTrue();
        assertThat(ctx.sendHumanSignal(false, "p2")).isTrue();
        assertThat(b.join().approved()).isFalse();
        assertThat(ctx.sendHumanSignal(true, "p3")).isFalse();   // 无等待点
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
    void fileOutputWritesTheResultAsPlainText() throws Exception {
        Path dir = Files.createTempDirectory("graph-out");
        AgentGraph graph = new AgentGraph(agent)
                .start()
                .node(echo("final", "最终结论"))
                .end();

        // 只指定了写文件、没有指定 JSON：文件里就是结果文本本身，不包任何 JSON 结构
        var file = graph.execute().input("x")
                .output(AgentFileRef.of(dir.toString(), "result.txt"));
        Path path = Path.of(file.absolutePath());
        assertThat(Files.exists(path)).isTrue();
        assertThat(Files.readString(path)).isEqualTo("最终结论");
        assertThat(file.sm3()).isEqualTo(com.agent.util.Sm3Utils.sm3Hex("最终结论".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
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

    @Test
    void nodeFailureFailsExecutionInsteadOfContinuingWithStaleContent() {
        WorkflowStep failing = new WorkflowStep() {
            @Override
            public String name() {
                return "bad";
            }

            @Override
            public reactor.core.publisher.Flux<WorkflowEvent> execute(WorkflowContext ctx) {
                return reactor.core.publisher.Flux.error(new IllegalStateException("节点失败"));
            }
        };
        AgentGraph graph = new AgentGraph(agent)
                .start("q")
                .node(GraphNode.step("bad", failing))
                .node(echo("after", "不应执行"))
                .end("answer");

        WorkflowContext ctx = new WorkflowContext();
        ctx.put("q", "输入");
        List<WorkflowEvent> events = new CopyOnWriteArrayList<>();
        assertThatThrownBy(() -> new WorkflowOrchestrator().run(graph.stepEntry(), ctx)
                .doOnNext(events::add).blockLast(java.time.Duration.ofSeconds(5)))
                .hasMessageContaining("节点失败");
        // 订阅方先收到带原因的 StepFailed；链路中断，后续节点不会拿着旧内容继续执行
        assertThat(events).anyMatch(e -> e instanceof WorkflowEvent.StepFailed f && "bad".equals(f.step()));
        assertThat(events).noneMatch(e -> e instanceof WorkflowEvent.StepStarted s && "after".equals(s.step()));
        assertThat(ctx.get("output.after")).isNull();
        assertThat(ctx.stateMachine().state()).isEqualTo(WorkflowStateMachine.State.FAILED);

        // 调用方视角：阻塞与流式终结都抛出失败，不会把上一步的旧内容当作结果返回
        assertThatThrownBy(() -> graph.execute().input("q", "输入").output())
                .hasMessageContaining("节点失败");
        List<Throwable> errors = new CopyOnWriteArrayList<>();
        assertThatThrownBy(() -> graph.execute().input("q", "输入")
                .stream().subscribe(e -> {
                }, errors::add, () -> {
                }).output())
                .hasMessageContaining("节点失败");
        assertThat(errors).hasSize(1);
    }

    @Test
    void cancelledWorkflowEndsCancelled() {
        WorkflowStep canceller = new WorkflowStep() {
            @Override
            public String name() {
                return "tick";
            }

            @Override
            public reactor.core.publisher.Flux<WorkflowEvent> execute(WorkflowContext ctx) {
                ctx.cancel();
                return reactor.core.publisher.Flux.empty();
            }
        };
        AgentGraph graph = new AgentGraph(agent)
                .start("q")
                .loop(l -> l.whileCtx(c -> true).body(GraphNode.step("tick", canceller)).maxIterations(5))
                .node(echo("after", "不应执行"))
                .end("answer");

        // 执行中取消：循环作为节点失败上抛，状态收于 CANCELLED，后续节点不再执行
        WorkflowContext ctx = new WorkflowContext();
        ctx.put("q", "输入");
        assertThatThrownBy(() -> new WorkflowOrchestrator().run(graph.stepEntry(), ctx)
                .blockLast(java.time.Duration.ofSeconds(5)))
                .hasMessageContaining("工作流已取消");
        assertThat(ctx.stateMachine().state()).isEqualTo(WorkflowStateMachine.State.CANCELLED);
        assertThat(ctx.get("output.after")).isNull();

        // 开始前已取消：首个节点即失败
        WorkflowContext preCancelled = new WorkflowContext();
        preCancelled.put("q", "输入");
        preCancelled.cancel();
        assertThatThrownBy(() -> new WorkflowOrchestrator().run(graph.stepEntry(), preCancelled)
                .blockLast(java.time.Duration.ofSeconds(5)))
                .hasMessageContaining("工作流已取消");
        assertThat(preCancelled.stateMachine().state()).isEqualTo(WorkflowStateMachine.State.CANCELLED);
    }
}
