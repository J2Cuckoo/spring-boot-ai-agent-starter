package com.agent.config;

import com.agent.Agent;
import com.agent.contract.AgentTool;
import com.agent.contract.AgentToolParam;
import com.agent.contract.Tool;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ToolAnnotationSpringTest {

    static class SearchToolService {

        @AgentTool(name = "web-search", description = "网页搜索",
                result = "返回JSON：{query,results}")
        public String search(@AgentToolParam(description = "搜索词") String query) {
            return "结果: " + query;
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class HostConfig {
        @Bean
        SearchToolService searchToolService() {
            return new SearchToolService();
        }
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(AgentAutoConfiguration.class, HostConfig.class))
            .withPropertyValues(
                    "spring.agent.default-model=openai:main",
                    "spring.agent.providers.openai.type=OPENAI",
                    "spring.agent.providers.openai.base-url=http://localhost:18080",
                    "spring.agent.providers.openai.api-key=test-key",
                    "spring.agent.models.main.provider=openai",
                    "spring.agent.models.main.model-name=gpt-test");

    @Test
    void annotatedBeanToolsAutoRegisteredAndAutoLoaded() {
        runner.run(ctx -> {
            assertThat(ctx).hasSingleBean(AnnotatedToolRegistry.class);

            // 注册表捕获到宿主 Bean 上的注解工具
            AnnotatedToolRegistry registry = ctx.getBean(AnnotatedToolRegistry.class);
            List<Tool> tools = registry.all();
            assertThat(tools).hasSize(1);
            assertThat(tools.get(0).name()).isEqualTo("web-search");
            assertThat(tools.get(0).description()).isEqualTo("网页搜索\n输出：返回JSON：{query,results}");

            // Agent 首次对话时经 toolSource 解析，默认自动加载
            Agent agent = ctx.getBean(Agent.class);
            assertThat(agent.chat("hi").toRequest(false, false).tools())
                    .extracting(t -> t.name())
                    .containsExactly("web-search");

            // 指定工具时只加载指定工具；执行闭环可用
            assertThat(agent.chat("hi").tools("web-search").toRequest(false, false).tools())
                    .extracting(t -> t.name())
                    .containsExactly("web-search");
            assertThat(agent.tools().execute(
                    new com.agent.contract.ToolCall("1", "web-search", Map.of("query", "AI"))))
                    .isEqualTo("结果: AI");
        });
    }

    @Test
    void beanWithoutAnnotationsLeavesRegistryEmpty() {
        ApplicationContextRunner plain = new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(AgentAutoConfiguration.class))
                .withPropertyValues(
                        "spring.agent.default-model=openai:main",
                        "spring.agent.providers.openai.type=OPENAI",
                        "spring.agent.providers.openai.base-url=http://localhost:18080",
                        "spring.agent.providers.openai.api-key=test-key",
                        "spring.agent.models.main.provider=openai",
                        "spring.agent.models.main.model-name=gpt-test");
        plain.run(ctx -> {
            assertThat(ctx).hasSingleBean(AnnotatedToolRegistry.class);
            assertThat(ctx.getBean(AnnotatedToolRegistry.class).all()).isEmpty();
            // 无注册工具时请求不带工具定义
            assertThat(ctx.getBean(Agent.class).chat("hi").toRequest(false, false).tools()).isEmpty();
        });
    }
}
