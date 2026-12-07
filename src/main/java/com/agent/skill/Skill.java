package com.agent.skill;

import java.util.Map;

/**
 * 技能 SPI。独立 jar 通过 {@code META-INF/services/com.agent.skill.Skill} 注册，
 * 也可经 {@code SkillRegistry.hotLoad(jarPath)} 热加载。
 */
public interface Skill {

    String id();

    String name();

    String description();

    /**
     * 执行技能。使用场景：模型在交互中按语义调用 use_skill 工具（模型给出的参数即 args）；
     * 自主编排（autopilot）执行技能子任务时，若该子任务声明了依赖，依赖子任务的结果经参数
     * {@code upstream}（子任务 id → 结果）一并传入。
     */
    SkillResult execute(Map<String, Object> args, SkillProgress progress);
}
