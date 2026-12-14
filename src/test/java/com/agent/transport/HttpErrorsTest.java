package com.agent.transport;

import com.agent.contract.AgentException;
import com.agent.contract.ErrorCodes;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class HttpErrorsTest {

    @Test
    void modelNotFoundRecognizedAcrossVendorWording() {
        String[] bodies = {
                // OpenAI
                "{\"error\":{\"message\":\"The model `gpt-x` does not exist or you do not have access to it.\",\"type\":\"invalid_request_error\",\"code\":\"model_not_found\"}}",
                // DeepSeek
                "{\"error\":{\"message\":\"Model Not Exist\",\"type\":\"invalid_request_error\"}}",
                // Anthropic
                "{\"type\":\"error\",\"error\":{\"type\":\"not_found_error\",\"message\":\"model: claude-x\"}}",
                // Gemini
                "{\"error\":{\"code\":404,\"message\":\"models/gemini-x is not found for API version v1beta\",\"status\":\"NOT_FOUND\"}}",
                // Ollama
                "{\"error\":\"model 'qwen-x' not found\"}",
                // Moonshot
                "{\"error\":{\"message\":\"Not found the model kimi-x or Permission denied\",\"type\":\"resource_not_found_error\"}}",
                // 硅基流动
                "{\"code\":20012,\"message\":\"Model does not exist\",\"data\":null}",
                // 智谱
                "{\"error\":{\"code\":\"1211\",\"message\":\"模型不存在，请检查模型代码。\"}}"};
        int[] statuses = {404, 400, 404, 404, 404, 404, 404, 404};
        for (int i = 0; i < bodies.length; i++) {
            AgentException e = HttpErrors.of(statuses[i], bodies[i]);
            assertThat(e.code()).as(bodies[i]).isEqualTo(ErrorCodes.MODEL_NOT_FOUND);
            assertThat(e.retryable()).as(bodies[i]).isFalse();
            assertThat(e.getMessage()).as(bodies[i]).isEqualTo(bodies[i]);
        }
    }

    @Test
    void otherErrorsKeepHttpSemantics() {
        // 鉴权失败 / 路径错误 / 功能不支持：不误判为模型不存在
        assertHttp(HttpErrors.of(401, "{\"error\":{\"message\":\"Incorrect API key\"}}"),
                ErrorCodes.BAD_REQUEST, false);
        assertHttp(HttpErrors.of(404, "{\"error\":{\"message\":\"Invalid URL (POST /chat/completions)\"}}"),
                ErrorCodes.BAD_REQUEST, false);
        assertHttp(HttpErrors.of(400, "{\"error\":{\"message\":\"This model is not supported for image input\"}}"),
                ErrorCodes.BAD_REQUEST, false);
        assertHttp(HttpErrors.of(429, "{\"error\":{\"message\":\"rate limited\"}}"), ErrorCodes.RATE_LIMITED, true);
        // 5xx 即使带同措辞也是服务端错误（可重试），不归为模型不存在
        assertHttp(HttpErrors.of(503, "model not found"), ErrorCodes.MODEL_ERROR, true);
    }

    @Test
    void unsupportedRequestFeaturesAreRecognized() {
        // 硅基流动：模型不支持工具调用（真实回报原文）
        AgentException noTools = HttpErrors.of(400,
                "{\"code\":20037,\"message\":\"Function call is not supported for this model.\",\"data\":null}");
        assertThat(HttpErrors.isToolsUnsupported(noTools)).isTrue();
        assertThat(HttpErrors.isJsonModeUnsupported(noTools)).isFalse();
        // 其他平台对同一情况的措辞
        for (String body : List.of(
                "{\"error\":{\"message\":\"Invalid parameter: functions is not supported for this model.\"}}",
                "{\"error\":{\"message\":\"当前模型不支持 Function Call\"}}",
                "{\"error\":{\"message\":\"tool calling is unsupported for this model\"}}")) {
            assertThat(HttpErrors.isToolsUnsupported(HttpErrors.of(400, body))).as(body).isTrue();
        }
        // 模型不支持 JSON 输出模式
        AgentException noJsonMode = HttpErrors.of(400,
                "{\"message\":\"response_format json_object is not supported for this model\"}");
        assertThat(HttpErrors.isJsonModeUnsupported(noJsonMode)).isTrue();
        assertThat(HttpErrors.isToolsUnsupported(noJsonMode)).isFalse();

        // 其余错误、非 4xx、非 SDK 异常都不算：错误照常上抛
        assertThat(HttpErrors.isToolsUnsupported(
                HttpErrors.of(401, "{\"error\":{\"message\":\"Incorrect API key\"}}"))).isFalse();
        assertThat(HttpErrors.isToolsUnsupported(
                HttpErrors.of(503, "Function call is not supported"))).isFalse();
        assertThat(HttpErrors.isToolsUnsupported(
                HttpErrors.of(400, "{\"error\":{\"message\":\"This model is not supported for image input\"}}"))).isFalse();
        assertThat(HttpErrors.isJsonModeUnsupported(
                new IllegalStateException("response_format is not supported"))).isFalse();
        assertThat(HttpErrors.isToolsUnsupported(null)).isFalse();
    }

    @Test
    void rejectedThinkingSwitchIsRecognized() {
        // OpenAI：不认识 enable_thinking 参数
        assertThinkingRejected("{\"error\":{\"message\":\"Unrecognized request argument supplied: enable_thinking\","
                + "\"type\":\"invalid_request_error\",\"param\":null,\"code\":null}}");
        // 该模型不支持这个 reasoning_effort 取值
        assertThinkingRejected("{\"error\":{\"message\":\"Invalid 'reasoning_effort': 'none' is not supported with this model.\","
                + "\"type\":\"invalid_request_error\",\"param\":\"reasoning_effort\",\"code\":\"unsupported_value\"}}");
        assertThinkingRejected("{\"error\":{\"message\":\"Unsupported value: 'reasoning_effort' does not support 'none' "
                + "with this model. Supported values are: 'low', 'medium', 'high'.\",\"type\":\"invalid_request_error\"}}");
        assertThinkingRejected("{\"error\":{\"message\":\"Unsupported parameter: 'reasoning_effort' is not supported "
                + "with this model.\",\"type\":\"invalid_request_error\"}}");
        // Claude：该模型不支持这种思考类型
        assertThinkingRejected("{\"type\":\"error\",\"error\":{\"type\":\"invalid_request_error\",\"message\":"
                + "\"\\\"thinking.type.enabled\\\" is not supported for this model. Use \\\"thinking.type.adaptive\\\" "
                + "and \\\"output_config.effort\\\" to control thinking behavior.\"}}");
        // 智谱：模型为强制思考，不能关闭
        assertThinkingRejected("{\"error\":{\"code\":\"1210\",\"message\":\"当前模型不支持关闭思考模式。\"}}");
        // Gemini：该模型不能关闭思考
        assertThinkingRejected("{\"error\":{\"code\":400,\"message\":\"* GenerateContentRequest.generation_config."
                + "thinking_config.thinking_budget: INVALID_ARGUMENT: Budget 0 is not supported for this model.\","
                + "\"status\":\"INVALID_ARGUMENT\"}}");
        // Ollama：模型不支持思考
        assertThinkingRejected("{\"error\":\"registry.ollama.ai/library/llama3:latest does not support thinking\"}");

        // 思考只是语境、被拒绝的是别的参数：不算
        for (String body : List.of(
                "{\"error\":{\"message\":\"Unsupported parameter: 'temperature' is not supported with thinking enabled.\"}}",
                "{\"error\":{\"message\":\"max_tokens: 1024 < thinking.budget_tokens: 4096, which is required.\"}}",
                // 通义千问：流式调用要求开启思考，这是使用约束，不是开关本身被拒绝
                "{\"error\":{\"message\":\"parameter.enable_thinking must be set to true for streaming call.\","
                        + "\"type\":\"invalid_request_error\",\"code\":\"invalid_parameter\"}}")) {
            assertThat(HttpErrors.isThinkingUnsupported(HttpErrors.of(400, body))).as(body).isFalse();
        }
        // 非 4xx、非 SDK 异常都不算
        assertThat(HttpErrors.isThinkingUnsupported(HttpErrors.of(503, "enable_thinking is not supported"))).isFalse();
        assertThat(HttpErrors.isThinkingUnsupported(new IllegalStateException("thinking is not supported"))).isFalse();
    }

    private static void assertThinkingRejected(String body) {
        AgentException e = HttpErrors.of(400, body);
        assertThat(HttpErrors.isThinkingUnsupported(e)).as(body).isTrue();
        assertThat(HttpErrors.isToolsUnsupported(e)).as(body).isFalse();
        assertThat(HttpErrors.isJsonModeUnsupported(e)).as(body).isFalse();
    }

    private static void assertHttp(AgentException e, String code, boolean retryable) {
        assertThat(e.code()).isEqualTo(code);
        assertThat(e.retryable()).isEqualTo(retryable);
        assertThat(e.getMessage()).startsWith("HTTP ");
    }
}
