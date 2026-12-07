package com.agent.transport;

import com.agent.contract.AgentException;
import com.agent.contract.ErrorCodes;

import java.util.regex.Pattern;

/**
 * HTTP 错误响应归一化（流式与非流式共用）：429 → RATE_LIMITED，5xx → MODEL_ERROR，其余 4xx → BAD_REQUEST。
 * 平台回报模型不存在时归为 MODEL_NOT_FOUND（不重试），调用方无需自行解读响应体；
 * 平台回报「该模型不支持工具调用 / JSON 输出模式」时可据此识别，去掉对应能力重发即可
 * （见 {@link #isToolsUnsupported} / {@link #isJsonModeUnsupported}）。
 */
public final class HttpErrors {

    /** 错误详情进入异常消息的长度上限（字符）。 */
    private static final int MAX_DETAIL_CHARS = 512;

    /** 各平台回报「模型不存在」的常见错误码与措辞（OpenAI / DeepSeek / Anthropic / Gemini / Ollama / Moonshot / 智谱 等）。 */
    private static final Pattern MODEL_NOT_FOUND = Pattern.compile(
            "(?i)model_not_found|not_found_error"
                    + "|model.{0,40}(not[ _-]*(found|exist)|does[ _-]*not[ _-]*exist|不存在|未找到)"
                    + "|(not[ _-]*(found|exist)).{0,40}model"
                    + "|模型.{0,20}(不存在|未找到)");

    /** 平台回报「该模型不支持工具调用」的常见措辞（硅基流动：Function call is not supported for this model）。 */
    private static final Pattern TOOLS_UNSUPPORTED = Pattern.compile(
            "(?i)(function[\\s_-]*call(?:ing)?|tool[\\s_-]*(?:call(?:ing)?|use)?|tools|functions)"
                    + "[^.;\\n]{0,40}(not\\s*supported|unsupported|不支持)"
                    + "|不支持[^.;\\n]{0,20}(?:function|tool|工具|函数)");

    /** 平台回报「该模型不支持 JSON 输出模式」的常见措辞。 */
    private static final Pattern JSON_MODE_UNSUPPORTED = Pattern.compile(
            "(?i)(response[\\s_-]*format|json[\\s_-]*object|json[\\s_-]*mode)"
                    + "[^.;\\n]{0,60}(not\\s*supported|unsupported|不支持|not\\s*allowed|invalid)"
                    + "|不支持[^.;\\n]{0,20}(?:response[\\s_-]*format|json)");

    private HttpErrors() {
    }

    public static AgentException of(int status, String body) {
        String detail = body == null ? "" : body.trim();
        if (status >= 400 && status < 500 && status != 429 && MODEL_NOT_FOUND.matcher(detail).find()) {
            return new AgentException(ErrorCodes.MODEL_NOT_FOUND, clip(detail), false);
        }
        boolean retryable = status == 429 || status >= 500;
        String code = status == 429 ? ErrorCodes.RATE_LIMITED
                : status >= 500 ? ErrorCodes.MODEL_ERROR : ErrorCodes.BAD_REQUEST;
        return new AgentException(code, "HTTP " + status + ": " + clip(detail), retryable);
    }

    /** 平台是否回报「该模型不支持工具调用」（请求被 4xx 拒绝）：去掉 tools 后重发即可。 */
    public static boolean isToolsUnsupported(Throwable error) {
        return rejectedAs(error, TOOLS_UNSUPPORTED);
    }

    /** 平台是否回报「该模型不支持 JSON 输出模式」（请求被 4xx 拒绝）：去掉 response_format 后重发即可。 */
    public static boolean isJsonModeUnsupported(Throwable error) {
        return rejectedAs(error, JSON_MODE_UNSUPPORTED);
    }

    private static boolean rejectedAs(Throwable error, Pattern wording) {
        return error instanceof AgentException ae && ErrorCodes.BAD_REQUEST.equals(ae.code())
                && ae.getMessage() != null && wording.matcher(ae.getMessage()).find();
    }

    private static String clip(String s) {
        return s.length() <= MAX_DETAIL_CHARS ? s : s.substring(0, MAX_DETAIL_CHARS) + "…";
    }
}
