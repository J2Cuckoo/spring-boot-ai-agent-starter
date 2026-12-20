package com.agent.model;

import java.util.Locale;

/**
 * 模型档位：fable（旗舰）/ opus（强）/ sonnet（均衡）/ haiku（轻量）。
 *
 * <p>任一 provider 配置 {@code turn: true} 后，其 models 下用 {@code type: <档位>}
 * 声明的四档模型供 SDK 自动路由（记忆整合走 haiku、真人门禁走 sonnet），
 * 也可在调用侧显式指定：{@code agent.chat(prompt, ModelTier.SONNET)} 或
 * {@code conversation.using(ModelTier.HAIKU)}。</p>
 */
public enum ModelTier {

    FABLE,
    OPUS,
    SONNET,
    HAIKU;

    /** 配置值解析（大小写不敏感）；无法识别时抛错并列出可选档位。 */
    public static ModelTier parse(String raw) {
        if (raw != null) {
            String key = raw.trim().toLowerCase(Locale.ROOT);
            for (ModelTier tier : values()) {
                if (tier.name().toLowerCase(Locale.ROOT).equals(key)) {
                    return tier;
                }
            }
        }
        throw new IllegalArgumentException("无法识别的模型档位 type: " + raw
                + "（可选: fable / opus / sonnet / haiku）");
    }
}
