package com.agent.executor;

import com.agent.LogCapture;
import com.agent.contract.AgentException;
import com.agent.contract.ChatRequest;
import com.agent.contract.ErrorCodes;
import com.agent.contract.ToolSpec;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ModelLimitationsTest {

    private static final ChatRequest FULL = ChatRequest.builder()
            .tools(List.of(ToolSpec.of("use_skill", "使用技能", Map.of())))
            .responseFormat("json")
            .build();

    private final ModelLimitations limitations = new ModelLimitations();

    private static AgentException platformSays(String message) {
        return new AgentException(ErrorCodes.BAD_REQUEST, "HTTP 400: {\"message\":\"" + message + "\"}", false);
    }

    @Test
    void requestIsUntouchedUntilThePlatformReportsSomething() {
        assertThat(limitations.apply("siliconflow:r1", FULL)).isSameAs(FULL);
        // 与「模型不支持某项能力」无关的错误：不记录，照常上抛
        assertThat(limitations.record("siliconflow:r1", platformSays("Incorrect API key")))
                .isEqualTo(ModelLimitations.Unsupported.NONE);
        assertThat(limitations.record("siliconflow:r1", new IllegalStateException("boom")))
                .isEqualTo(ModelLimitations.Unsupported.NONE);
        assertThat(limitations.apply("siliconflow:r1", FULL)).isSameAs(FULL);
    }

    @Test
    void unsupportedFeaturesAreDroppedForThatModelOnlyAndNothingIsLogged() {
        try (LogCapture logs = new LogCapture(ModelLimitations.class)) {
            // 硅基流动回报原文：模型不支持工具调用
            assertThat(limitations.record("siliconflow:r1", platformSays("Function call is not supported for this model.")))
                    .isEqualTo(ModelLimitations.Unsupported.TOOLS);
            ChatRequest withoutTools = limitations.apply("siliconflow:r1", FULL);
            assertThat(withoutTools.tools()).isEmpty();
            assertThat(withoutTools.responseFormat()).isEqualTo("json");   // 另一项能力不受影响
            // 只影响这个模型：别的模型照常带工具
            assertThat(limitations.apply("siliconflow:x4", FULL)).isSameAs(FULL);

            // 同一模型随后又被回报不支持 JSON 输出模式：两项都去掉
            assertThat(limitations.record("siliconflow:r1",
                    platformSays("response_format json_object is not supported for this model")))
                    .isEqualTo(ModelLimitations.Unsupported.JSON_MODE);
            ChatRequest plain = limitations.apply("siliconflow:r1", FULL);
            assertThat(plain.tools()).isEmpty();
            assertThat(plain.responseFormat()).isNull();

            // 整个过程不打印任何日志：遇到不支持的就直接请求模型，不提示
            assertThat(logs.events()).isEmpty();
        }
    }

    @Test
    void rejectedThinkingSwitchIsDroppedForThatModelOnlyAndNothingIsLogged() {
        ChatRequest thinkingOff = ChatRequest.builder().thinking(false).build();
        try (LogCapture logs = new LogCapture(ModelLimitations.class)) {
            assertThat(limitations.apply("openai:gpt-x", thinkingOff)).isSameAs(thinkingOff);
            // OpenAI 回报原文：不认识 enable_thinking 参数
            assertThat(limitations.record("openai:gpt-x",
                    platformSays("Unrecognized request argument supplied: enable_thinking")))
                    .isEqualTo(ModelLimitations.Unsupported.THINKING);
            assertThat(limitations.apply("openai:gpt-x", thinkingOff).thinking()).isNull();
            // 只影响这个模型
            assertThat(limitations.apply("openai:gpt-4o", thinkingOff)).isSameAs(thinkingOff);
            assertThat(logs.events()).isEmpty();
        }
    }
}
