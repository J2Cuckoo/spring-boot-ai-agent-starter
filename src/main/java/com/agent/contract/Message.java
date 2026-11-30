package com.agent.contract;

import java.util.ArrayList;
import java.util.List;

/**
 * 统一消息：system / user / assistant / tool。
 */
public record Message(Role role, String content, String toolCallId, List<ToolCall> toolCalls) {

    public enum Role { SYSTEM, USER, ASSISTANT, TOOL }

    public Message {
        toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
    }

    public static Message system(String content) {
        return new Message(Role.SYSTEM, content, null, null);
    }

    public static Message user(String content) {
        return new Message(Role.USER, content, null, null);
    }

    public static Message assistant(String content) {
        return new Message(Role.ASSISTANT, content, null, null);
    }

    public static Message assistantWithTools(String content, List<ToolCall> calls) {
        return new Message(Role.ASSISTANT, content, null, calls);
    }

    public static Message tool(String toolCallId, String content) {
        return new Message(Role.TOOL, content, toolCallId, null);
    }

    /** 把注入文本合并进消息列表：首条为 SYSTEM 时前置拼接（注入文本在前），否则新增 SYSTEM 消息。 */
    public static List<Message> prependSystem(List<Message> messages, String injected) {
        List<Message> out = new ArrayList<>(messages);
        if (!out.isEmpty() && out.get(0).role() == Role.SYSTEM) {
            Message sys = out.get(0);
            out.set(0, Message.system(sys.content() == null ? injected : injected + sys.content()));
        } else {
            out.add(0, Message.system(injected));
        }
        return out;
    }
}
