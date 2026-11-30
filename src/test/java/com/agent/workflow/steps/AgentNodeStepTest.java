package com.agent.workflow.steps;

import com.agent.Agent;
import com.agent.workflow.WorkflowContext;
import com.agent.workflow.WorkflowEvent;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class AgentNodeStepTest {

    private final Agent agent = Agent.builder().build();

    @Test
    void agentNodeProcessesFlowContentAndFlowsDown() {
        WorkflowContext ctx = new WorkflowContext();
        ctx.flow("你好");

        AgentNodeStep step = new AgentNodeStep(agent, "n1", in -> "回应:" + in);
        // 生命周期事件（StepCompleted）由 SequentialStep.wrap 统一补发：按真实链路断言
        List<WorkflowEvent> events = SequentialStep.wrap(step, ctx)
                .collectList().block(java.time.Duration.ofSeconds(5));

        assertThat(ctx.get("output.n1")).isEqualTo("回应:你好");
        assertThat(ctx.flow()).isEqualTo("回应:你好");
        assertThat(ctx.messages()).containsExactly("[n1] 回应:你好");
        assertThat(events).anyMatch(e -> e instanceof WorkflowEvent.StepCompleted sc
                && "回应:你好".equals(sc.output()));
    }

    @Test
    void chainedAgentNodesPassContentAlong() {
        WorkflowContext ctx = new WorkflowContext();
        ctx.flow("你好");

        new AgentNodeStep(agent, "s1", in -> "A(" + in + ")").execute(ctx).blockLast();
        new AgentNodeStep(agent, "s2", in -> "B(" + in + ")").execute(ctx).blockLast();

        assertThat(ctx.get("output.s1")).isEqualTo("A(你好)");
        assertThat(ctx.get("output.s2")).isEqualTo("B(A(你好))");
        assertThat(ctx.flow()).isEqualTo("B(A(你好))");
    }
}
