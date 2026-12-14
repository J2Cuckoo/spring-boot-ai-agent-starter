package com.agent.model;

/**
 * Chat Completions 协议（OpenAI 及各类兼容平台）的思考模式开关参数：各平台的开关参数名与形态不同，按平台选择。
 * 其余协议的开关参数是固定的，不需要选择。
 */
public enum ThinkingParam {
    /** {@code enable_thinking: true/false}（通义千问、硅基流动等）。 */
    ENABLE_THINKING,
    /** {@code chat_template_kwargs: {enable_thinking: true/false}}（vLLM、SGLang 自托管模型）。 */
    CHAT_TEMPLATE_KWARGS,
    /** {@code thinking: {type: enabled/disabled}}（DeepSeek、智谱、Kimi、火山方舟等）。 */
    THINKING,
    /** {@code reasoning_effort: none/medium}（OpenAI、OpenRouter）。 */
    REASONING_EFFORT
}
