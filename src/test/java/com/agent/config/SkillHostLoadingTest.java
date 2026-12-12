package com.agent.config;

import com.agent.skill.DefaultSkillManager;
import com.agent.skill.Skill;
import com.agent.skill.SkillManager;
import com.agent.skill.SkillProgress;
import com.agent.skill.SkillResult;
import com.agent.skill.SkillTool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 技能在启动时全部加载（宿主配置路径的 skill.md 与已注册技能），以 use_skill 工具提供给模型按语义使用。
 */
class SkillHostLoadingTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(AgentAutoConfiguration.class))
            .withPropertyValues(
                    "spring.agent.default-model=openai:main",
                    "spring.agent.providers.openai.type=OPENAI",
                    "spring.agent.providers.openai.base-url=http://localhost:18080",
                    "spring.agent.providers.openai.api-key=k",
                    "spring.agent.models.main.provider=openai",
                    "spring.agent.models.main.model-name=gpt");

    @Test
    void loadsHostSkillMdFromConfiguredDirectory(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("host-tool.skill.md"), "# 宿主技能\n宿主自带的专属工具说明。");

        runner.withPropertyValues("spring.agent.skills.paths[0]=" + dir.toAbsolutePath())
                .run(ctx -> {
                    assertThat(ctx).hasSingleBean(SkillTool.class);
                    SkillTool skillTool = ctx.getBean(SkillTool.class);
                    // 启动时加载：清单里有该技能（标识取文件名，名称取首个标题，说明取首段）
                    assertThat(skillTool.catalog()).endsWith("- host-tool：宿主技能——宿主自带的专属工具说明。\n");
                    // 技能说明全文在模型使用时才加载
                    assertThat(skillTool.execute(Map.of("skill", "host-tool")))
                            .isEqualTo("已加载技能「宿主技能」，请按以下说明处理当前请求：\n\n# 宿主技能\n宿主自带的专属工具说明。");
                });
    }

    @Test
    void registeredSkillsAreOfferedToTheModel() {
        runner.withUserConfiguration(HostSkillConfig.class)
                .run(ctx -> {
                    SkillTool skillTool = ctx.getBean(SkillTool.class);
                    // include-registry 默认 true：已注册技能同样提供给模型，使用时执行
                    assertThat(skillTool.catalog()).endsWith("- greet：问候——测试用宿主技能\n");
                    assertThat(skillTool.execute(Map.of("skill", "greet"))).isEqualTo("hi");
                });
    }

    @Test
    void skillMdAndRegisteredSkillsAreBothLoaded(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("pricing.skill.md"), "# 定价\n定价技能说明。");

        runner.withUserConfiguration(HostSkillConfig.class)
                .withPropertyValues("spring.agent.skills.paths[0]=" + dir.toAbsolutePath())
                .run(ctx -> {
                    // 清单顺序：skill.md 在前，已注册技能在后
                    assertThat(ctx.getBean(SkillTool.class).catalog()).endsWith(
                            "- pricing：定价——定价技能说明。\n- greet：问候——测试用宿主技能\n");
                });
    }

    @Test
    void includeRegistryCanBeDisabled() {
        runner.withUserConfiguration(HostSkillConfig.class)
                .withPropertyValues("spring.agent.skills.include-registry=false")
                .run(ctx -> {
                    SkillTool skillTool = ctx.getBean(SkillTool.class);
                    // 关闭后已注册技能不提供给模型
                    assertThat(skillTool.isEmpty()).isTrue();
                    assertThat(skillTool.execute(Map.of("skill", "greet"))).startsWith("技能不存在：greet");
                });
    }

    @Test
    void loadsStandardSubdirectorySkillMdRecursively(@TempDir Path dir) throws Exception {
        Path sub = Files.createDirectories(dir.resolve("alpha-skill"));
        Files.writeString(sub.resolve("SKILL.md"), """
                ---
                name: alpha-skill
                description: 目录式标准技能文档。
                triggers:
                  - 触发词A
                ---
                正文规范。
                """);

        runner.withPropertyValues("spring.agent.skills.paths[0]=" + dir.toAbsolutePath())
                .run(ctx -> {
                    SkillTool skillTool = ctx.getBean(SkillTool.class);
                    assertThat(skillTool.skillIds()).contains("alpha-skill");
                    assertThat(skillTool.catalog())
                            .contains("- alpha-skill——目录式标准技能文档。（触发词：触发词A）");
                });
    }

    /** 宿主用自己的 SkillManager Bean 覆盖默认装配，注册测试技能。 */
    @Configuration(proxyBeanMethods = false)
    static class HostSkillConfig {
        @Bean
        SkillManager hostSkillManager() {
            DefaultSkillManager manager = new DefaultSkillManager();
            manager.register(new GreetSkill());
            return manager;
        }
    }

    static class GreetSkill implements Skill {
        @Override
        public String id() {
            return "greet";
        }

        @Override
        public String name() {
            return "问候";
        }

        @Override
        public String description() {
            return "测试用宿主技能";
        }

        @Override
        public SkillResult execute(Map<String, Object> args, SkillProgress progress) {
            return SkillResult.ok("hi");
        }
    }
}
