package com.agent;

import com.agent.contract.ToolSpec;
import com.agent.skill.DefaultSkillManager;
import com.agent.skill.Skill;
import com.agent.skill.SkillProgress;
import com.agent.skill.SkillResult;
import com.agent.skill.SkillTool;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 非 Spring（Builder）模式：配置 skillManager 后，已注册技能同样以 use_skill 工具提供给模型按语义使用。 */
class AgentSkillAutoLoadTest {

    @Test
    void builderModeOffersRegisteredSkillsAsTool() {
        DefaultSkillManager manager = new DefaultSkillManager();
        manager.register(new EchoSkill());
        Agent agent = Agent.builder().skillManager(manager).build();
        try {
            // use_skill 工具已注册：模型按语义调用；技能清单同时注入每一次模型调用
            ToolSpec skillTool = agent.toolSpecs().stream()
                    .filter(spec -> spec.name().equals(SkillTool.NAME))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Builder 模式未提供 use_skill 工具"));
            assertThat(skillIds(skillTool)).containsExactly("echo");
            SkillTool catalog = agent.pipeline().interceptors().stream()
                    .filter(SkillTool.class::isInstance)
                    .map(SkillTool.class::cast)
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Builder 模式未装配技能清单注入"));
            assertThat(catalog.catalog()).endsWith("- echo：回显——测试用宿主技能\n");
        } finally {
            agent.close();
        }
    }

    @Test
    void builderModeWithoutSkillsAddsNothing() {
        Agent agent = Agent.builder().build();
        try {
            assertThat(agent.toolSpecs()).noneMatch(spec -> spec.name().equals(SkillTool.NAME));
            assertThat(agent.pipeline().interceptors()).noneMatch(SkillTool.class::isInstance);
        } finally {
            agent.close();
        }
    }

    /** use_skill 工具参数里 skill 标识的取值范围。 */
    @SuppressWarnings("unchecked")
    private static List<String> skillIds(ToolSpec tool) {
        Map<String, Object> properties = (Map<String, Object>) tool.parameters().get("properties");
        return (List<String>) ((Map<String, Object>) properties.get("skill")).get("enum");
    }

    static class EchoSkill implements Skill {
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
            return "测试用宿主技能";
        }

        @Override
        public SkillResult execute(Map<String, Object> args, SkillProgress progress) {
            return SkillResult.ok("ok");
        }
    }
}
