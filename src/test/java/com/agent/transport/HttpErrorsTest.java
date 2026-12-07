package com.agent.transport;

import com.agent.contract.AgentException;
import com.agent.contract.ErrorCodes;
import org.junit.jupiter.api.Test;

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

    private static void assertHttp(AgentException e, String code, boolean retryable) {
        assertThat(e.code()).isEqualTo(code);
        assertThat(e.retryable()).isEqualTo(retryable);
        assertThat(e.getMessage()).startsWith("HTTP ");
    }
}
