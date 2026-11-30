package com.caellab.aiplayer.llm;

import java.util.List;

public record LlmResponse(String text, List<ToolCall> toolCalls) {
}
