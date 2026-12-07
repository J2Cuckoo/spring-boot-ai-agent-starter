package com.agent;

import com.agent.pipeline.impl.SkillInjectInterceptor;
import com.agent.skill.DefaultSkillManager;
import com.agent.skill.Skill;
import com.agent.skill.SkillProgress;
import com.agent.skill.SkillResult;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 非 Spring（Builder）模式：技能清单同样自动注入每一次模型调用。 */
class AgentSkillAutoLoadTest {

    @Test
    void builderModeAutoInjectsRegisteredSkillRegistry() {
        DefaultSkillManager manager = new DefaultSkillManager();
        manager.register(new EchoSkill());
        Agent agent = Agent.builder().skillManager(manager).build();
        try {
            SkillInjectInterceptor inject = agent.pipeline().interceptors().stream()
                    .filter(SkillInjectInterceptor.class::isInstance)
                    .map(SkillInjectInterceptor.class::cast)
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Builder 模式未装配技能注入拦截器"));
            assertThat(inject.skillDocs())
                    .anySatisfy(doc -> assertThat(doc).contains("echo"));
            assertThat(inject.skillNames()).containsExactly("回显（echo）");
        } finally {
            agent.close();
        }
    }

    @Test
    void builderModeWithoutSkillManagerInjectsNothing() {
        Agent agent = Agent.builder().build();
        try {
            assertThat(agent.pipeline().interceptors())
                    .noneMatch(SkillInjectInterceptor.class::isInstance);
        } finally {
            agent.close();
        }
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
