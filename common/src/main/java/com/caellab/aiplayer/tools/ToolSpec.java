package com.caellab.aiplayer.tools;

import com.google.gson.JsonObject;

/**
 * 一个工具的说明书。参数是 JSON Schema，两种模型协议都能直接用。
 */
public final class ToolSpec {
    public final String name;
    public final String description;
    public final JsonObject parameters;
    public final boolean readOnly;

    public ToolSpec(String name, String description, JsonObject parameters, boolean readOnly) {
        this.name = name;
        this.description = description;
        this.parameters = parameters;
        this.readOnly = readOnly;
    }

    public JsonObject toOpenAiTool() {
        JsonObject function = new JsonObject();
        function.addProperty("name", name);
        function.addProperty("description", description);
        function.add("parameters", parameters);

        JsonObject tool = new JsonObject();
        tool.addProperty("type", "function");
        tool.add("function", function);
        return tool;
    }

    public JsonObject toAnthropicTool() {
        JsonObject tool = new JsonObject();
        tool.addProperty("name", name);
        tool.addProperty("description", description);
        tool.add("input_schema", parameters);
        return tool;
    }

    /** 外部桥用的描述：只发名字、说明、参数结构和是否只读。 */
    public JsonObject descriptor() {
        JsonObject json = new JsonObject();
        json.addProperty("name", name);
        json.addProperty("description", description);
        json.add("inputSchema", parameters);
        json.addProperty("readOnly", readOnly);
        return json;
    }
}
