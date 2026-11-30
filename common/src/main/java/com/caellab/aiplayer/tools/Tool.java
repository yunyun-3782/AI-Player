package com.caellab.aiplayer.tools;

import com.google.gson.JsonObject;

import java.util.concurrent.CompletableFuture;

public interface Tool {
    ToolSpec spec();

    CompletableFuture<String> call(JsonObject args);
}
