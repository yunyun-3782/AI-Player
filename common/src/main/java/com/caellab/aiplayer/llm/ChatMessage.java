package com.caellab.aiplayer.llm;

import java.util.List;

/**
 * 统一的一段对话记录。请求时再按 wire 翻译成 OpenAI / Anthropic 的形状。
 * images 里是 PNG 的 base64（不带 data URL 前缀），只有 user 消息会用到。
 */
public final class ChatMessage {
    public enum Role {
        USER, ASSISTANT, TOOL
    }

    public final Role role;
    public final String text;
    public final List<ToolCall> toolCalls;
    public final String toolCallId;
    public final String toolName;
    public final List<String> images;
    /** 思考模式的思维链。带 tools 的请求必须把它原样回传。 */
    public final String reasoning;

    private ChatMessage(Role role, String text, List<ToolCall> toolCalls, String toolCallId, String toolName,
                        List<String> images, String reasoning) {
        this.role = role;
        this.text = text == null ? "" : text;
        this.toolCalls = toolCalls == null ? List.of() : toolCalls;
        this.toolCallId = toolCallId;
        this.toolName = toolName;
        this.images = images == null ? List.of() : List.copyOf(images);
        this.reasoning = reasoning == null ? "" : reasoning;
    }

    public static ChatMessage user(String text) {
        return new ChatMessage(Role.USER, text, List.of(), null, null, List.of(), null);
    }

    /** 带图片的用户消息。images 为 PNG base64，不带 data: 前缀。 */
    public static ChatMessage userWithImages(String text, List<String> images) {
        return new ChatMessage(Role.USER, text, List.of(), null, null, images, null);
    }

    public static ChatMessage assistant(String text, List<ToolCall> toolCalls) {
        return new ChatMessage(Role.ASSISTANT, text, toolCalls, null, null, List.of(), null);
    }

    public static ChatMessage assistant(String text, List<ToolCall> toolCalls, String reasoning) {
        return new ChatMessage(Role.ASSISTANT, text, toolCalls, null, null, List.of(), reasoning);
    }

    public static ChatMessage tool(String callId, String name, String content) {
        return new ChatMessage(Role.TOOL, content, List.of(), callId, name, List.of(), null);
    }
}
