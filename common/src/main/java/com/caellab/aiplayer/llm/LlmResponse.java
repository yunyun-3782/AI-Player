package com.caellab.aiplayer.llm;

import java.util.List;

/**
 * 模型的回复。reasoning 是思考模式下的思维链（OpenAI 格式的 reasoning_content），
 * 带 tools 的请求要求把它原样回传，不然上下文会断。
 */
public record LlmResponse(String text, List<ToolCall> toolCalls, String reasoning) {
    public LlmResponse(String text, List<ToolCall> toolCalls) {
        this(text, toolCalls, "");
    }
}
