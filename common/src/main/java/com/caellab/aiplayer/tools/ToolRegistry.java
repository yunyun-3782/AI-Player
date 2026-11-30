package com.caellab.aiplayer.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * 工具表。内置 AI 和外部 Agent 共用同一套工具，避免两条通道行为不一致。
 */
public final class ToolRegistry {
    private final Map<String, Tool> tools = new LinkedHashMap<>();

    public ToolRegistry register(Tool tool) {
        tools.put(tool.spec().name, tool);
        return this;
    }

    public List<ToolSpec> specs() {
        List<ToolSpec> specs = new ArrayList<>();
        for (Tool tool : tools.values()) {
            specs.add(tool.spec());
        }
        return specs;
    }

    public JsonArray descriptors() {
        JsonArray array = new JsonArray();
        for (Tool tool : tools.values()) {
            array.add(tool.spec().descriptor());
        }
        return array;
    }

    public boolean isReadOnly(String name) {
        Tool tool = tools.get(name);
        return tool != null && tool.spec().readOnly;
    }

    public CompletableFuture<String> call(String name, JsonObject args) {
        Tool tool = tools.get(name);
        if (tool == null) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("未知工具: " + name));
        }
        try {
            return tool.call(args == null ? new JsonObject() : args);
        } catch (Throwable t) {
            return CompletableFuture.failedFuture(t);
        }
    }
}
