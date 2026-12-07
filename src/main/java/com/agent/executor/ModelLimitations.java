package com.agent.executor;

import com.agent.contract.ChatRequest;
import com.agent.transport.HttpErrors;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 平台明确回报「某模型不支持某项请求能力」时按模型记住，之后的请求不再附带该项能力，直接请求模型。
 * 不需要预先配置，也不维护模型能力清单：模型支持什么由平台说了算，遇到不支持的就去掉，全程不打印日志。
 * <p>覆盖两项可选的请求能力：工具调用（{@code tools}）与 JSON 输出模式（{@code response_format}）。</p>
 */
public final class ModelLimitations {

    /** 平台回报不支持的请求能力。 */
    public enum Unsupported { NONE, TOOLS, JSON_MODE }

    private final Set<String> noTools = ConcurrentHashMap.newKeySet();
    private final Set<String> noJsonMode = ConcurrentHashMap.newKeySet();

    /** 去掉该模型已知不支持的请求能力；都支持时原样返回。 */
    public ChatRequest apply(String modelRef, ChatRequest request) {
        boolean stripTools = !request.tools().isEmpty() && noTools.contains(modelRef);
        boolean stripJsonMode = request.responseFormat() != null && noJsonMode.contains(modelRef);
        if (!stripTools && !stripJsonMode) {
            return request;
        }
        ChatRequest.Builder builder = request.toBuilder();
        if (stripTools) {
            builder.tools(List.of());
        }
        if (stripJsonMode) {
            builder.responseFormat(null);
        }
        return builder.build();
    }

    /**
     * 平台是否因「该模型不支持某项请求能力」拒绝了这次请求：是则按模型记住并返回该项能力，
     * 调用方据此去掉它直接重发；其余错误返回 {@link Unsupported#NONE}，照常上抛。
     */
    public Unsupported record(String modelRef, Throwable error) {
        if (HttpErrors.isToolsUnsupported(error)) {
            noTools.add(modelRef);
            return Unsupported.TOOLS;
        }
        if (HttpErrors.isJsonModeUnsupported(error)) {
            noJsonMode.add(modelRef);
            return Unsupported.JSON_MODE;
        }
        return Unsupported.NONE;
    }
}
