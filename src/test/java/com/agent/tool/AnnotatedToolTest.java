package com.agent.tool;

import com.agent.Agent;
import com.agent.contract.AgentTool;
import com.agent.contract.AgentToolParam;
import com.agent.contract.ToolSpec;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AnnotatedToolTest {

    enum City {
        BEIJING, SHANGHAI
    }

    record Weather(String city, int temperature, String condition) {
    }

    static class WeatherService {

        @AgentTool(name = "weather", description = "查询城市实时天气",
                result = "返回JSON：{city,temperature,condition}")
        public Weather query(@AgentToolParam(description = "城市名，如：北京") String city,
                             @AgentToolParam(name = "days", description = "预报天数", required = false) Integer days,
                             @AgentToolParam(description = "目标城市枚举") City target) {
            return new Weather(city + "-" + target + "-" + days, 25, "晴");
        }

        @AgentTool(description = "两数相加")
        public int add(@AgentToolParam(description = "加数a") int a,
                       @AgentToolParam(description = "加数b") long b) {
            return (int) (a + b);
        }

        @AgentTool(description = "无返回值工具")
        public void noop(@AgentToolParam(description = "任意标记") String tag) {
        }

        @AgentTool(description = "原文返回")
        public String echo(@AgentToolParam(description = "内容") String content) {
            return content;
        }
    }

    /** 参数未全部标注说明。 */
    static class MissingParamDoc {
        @AgentTool(description = "参数未标注说明")
        public String bad(@AgentToolParam(description = "ok") String a, String b) {
            return "";
        }
    }

    /** 描述为空。 */
    static class BlankDescription {
        @AgentTool(description = " ")
        public String bad(@AgentToolParam(description = "x") String a) {
            return "";
        }
    }

    /** 显式参数名（不依赖 -parameters 编译）。 */
    static class NamedParam {
        @AgentTool(description = "显式参数名")
        public String call(@AgentToolParam(name = "q", description = "查询词") String anything) {
            return anything;
        }
    }

    /** 带记忆 ID 形参的工具：该形参由 SDK 注入，不需要 @AgentToolParam。 */
    static class TodoService {
        @AgentTool(description = "查询当前用户的待办")
        public String todos(@com.agent.contract.AgentMemoryId String memoryId,
                            @AgentToolParam(description = "待办状态") String status) {
            return status + "@" + memoryId;
        }
    }

    private static com.agent.contract.Tool byName(String name) {
        return ToolAnnotations.scan(new WeatherService()).stream()
                .filter(t -> t.name().equals(name))
                .findFirst()
                .orElseThrow();
    }

    @Test
    void scanBuildsSpecsWithDescriptionAndSchema() {
        List<com.agent.contract.Tool> tools = ToolAnnotations.scan(new WeatherService());
        assertThat(tools).hasSize(4);

        com.agent.contract.Tool weather = byName("weather");
        assertThat(weather.description()).isEqualTo("查询城市实时天气\n输出：返回JSON：{city,temperature,condition}");

        JsonNode schema = com.agent.serialize.JacksonConfig.mapper().valueToTree(weather.parameters());
        // 必填 = 未标 required=false 的参数；days 为可选
        List<String> required = new ArrayList<>();
        schema.path("required").forEach(n -> required.add(n.asText()));
        assertThat(required).containsExactly("city", "target");
        assertThat(schema.path("properties").path("city").path("type").asText()).isEqualTo("string");
        assertThat(schema.path("properties").path("city").path("description").asText()).isEqualTo("城市名，如：北京");
        assertThat(schema.path("properties").path("days").path("type").asText()).isEqualTo("integer");
        List<String> enumValues = new ArrayList<>();
        schema.path("properties").path("target").path("enum").forEach(n -> enumValues.add(n.asText()));
        assertThat(enumValues).containsExactly("BEIJING", "SHANGHAI");
    }

    @Test
    void executeConvertsArgumentsAndSerializesResult() {
        String out = byName("weather").execute(Map.of("city", "北京", "days", Integer.valueOf(3), "target", "SHANGHAI"));
        assertThat(out).contains("\"city\":\"北京-SHANGHAI-3\"").contains("\"temperature\":25");

        // 数字参数自动转换（2.0 → int、Long）
        assertThat(byName("add").execute(Map.of("a", Double.valueOf(2.0), "b", Integer.valueOf(40)))).isEqualTo("42");
        assertThat(byName("echo").execute(Map.of("content", "原样"))).isEqualTo("原样");
        assertThat(byName("noop").execute(Map.of("tag", "x"))).isEqualTo("执行成功");
    }

    @Test
    void missingDescriptionOrParamAnnotationFailsFast() {
        assertThatThrownBy(() -> ToolAnnotations.scan(new MissingParamDoc()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("缺少 @AgentToolParam");
        assertThatThrownBy(() -> ToolAnnotations.scan(new BlankDescription()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("description 不能为空");
    }

    @Test
    void explicitParamNameOverridesReflection() {
        com.agent.contract.Tool tool = ToolAnnotations.scan(new NamedParam()).get(0);
        @SuppressWarnings("unchecked")
        Map<String, Object> properties = (Map<String, Object>) tool.spec().parameters().get("properties");
        assertThat(properties).containsKey("q");
        // 显式参数名即模型生成的参数键
        assertThat(tool.execute(Map.of("q", "关键词"))).isEqualTo("关键词");
    }

    @Test
    void agentBuilderScansAnnotatedBeansAndAutoLoads() {
        Agent agent = Agent.builder()
                .tools(new WeatherService())
                .build();
        List<ToolSpec> specs = agent.toolSpecs();
        assertThat(specs).extracting(ToolSpec::name)
                .containsExactlyInAnyOrder("weather", "add", "noop", "echo");

        // 对话默认自动加载全部工具；指定名称时只加载指定工具
        List<ToolSpec> inRequest = agent.chat("hi").toRequest(false, false).tools();
        assertThat(inRequest).extracting(ToolSpec::name)
                .containsExactlyInAnyOrder("weather", "add", "noop", "echo");
        assertThat(agent.chat("hi").tools("add").toRequest(false, false).tools())
                .extracting(ToolSpec::name).containsExactly("add");

        // 未注册名称精确报错并给出可用列表
        assertThatThrownBy(() -> agent.chat("hi").tools("nope"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("未注册工具: nope").hasMessageContaining("weather");

        // 执行闭环：executor 已登记处理器
        assertThat(agent.tools().execute(
                new com.agent.contract.ToolCall("1", "add", Map.of("a", Integer.valueOf(1), "b", Integer.valueOf(2))))).isEqualTo("3");
    }

    @Test
    void memoryIdParameterIsInjectedBySdkAndHiddenFromTheModel() {
        com.agent.contract.Tool tool = ToolAnnotations.scan(new TodoService()).get(0);

        // 记忆 ID 形参不是模型生成的入参：不出现在参数定义里，也不必填
        JsonNode schema = com.agent.serialize.JacksonConfig.mapper().valueToTree(tool.parameters());
        assertThat(schema.path("properties").has("memoryId")).isFalse();
        assertThat(schema.path("properties").has("status")).isTrue();
        assertThat(schema.path("required").toString()).isEqualTo("[\"status\"]");

        // 执行时取 SDK 注入的记忆 ID，不从模型参数里取；没有记忆时为 null
        assertThat(tool.execute(Map.of("status", "open"), "s-42")).isEqualTo("open@s-42");
        assertThat(tool.execute(Map.of("status", "open", "memoryId", "模型编造的值"), "s-42")).isEqualTo("open@s-42");
        assertThat(tool.execute(Map.of("status", "open"))).isEqualTo("open@null");
    }

    @Test
    void lazyToolSourceResolvesOnFirstRequest() {
        Agent agent = Agent.builder().build();
        agent.registerToolSource(() -> ToolAnnotations.scan(new WeatherService()));
        assertThat(agent.toolSpecs()).extracting(ToolSpec::name).contains("weather");
        // 源已消费，重复调用不再重复注册
        assertThat(agent.toolSpecs()).hasSameSizeAs(agent.toolSpecs());
    }
}
