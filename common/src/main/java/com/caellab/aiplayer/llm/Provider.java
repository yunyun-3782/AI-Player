package com.caellab.aiplayer.llm;

import java.util.List;

/**
 * 供应商配置。差异是数据，不是调用处的分支（照 XCE 的做法）。
 */
public record Provider(String id, String name, String wire, String baseUrl, String keyUrl, List<ModelInfo> models) {
    public record ModelInfo(String id, String name, String note, boolean vision) {
    }
}
