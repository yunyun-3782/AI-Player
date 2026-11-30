package com.caellab.aiplayer.llm;

import java.util.ArrayList;
import java.util.List;

/**
 * 内置供应商目录，默认值对齐 XCE 的模型表。模型 id 会过期，GUI/命令里可以随时手改。
 */
public final class Providers {
    public static final List<Provider> ALL = List.of(
            new Provider("deepseek", "DeepSeek", "openai", "https://api.deepseek.com",
                    "https://platform.deepseek.com/api_keys",
                    List.of(
                            new Provider.ModelInfo("deepseek-chat", "DeepSeek Chat", "通用对话/工具调用"),
                            new Provider.ModelInfo("deepseek-reasoner", "DeepSeek Reasoner", "推理更强，更慢")
                    )),
            new Provider("glm", "智谱 GLM", "openai", "https://open.bigmodel.cn/api/paas/v4",
                    "https://open.bigmodel.cn/usercenter/apikeys",
                    List.of(
                            new Provider.ModelInfo("glm-4.6", "GLM-4.6", "旗舰"),
                            new Provider.ModelInfo("glm-4.5-air", "GLM-4.5-Air", "轻量"),
                            new Provider.ModelInfo("glm-4.5-flash", "GLM-4.5-Flash", "免费")
                    )),
            new Provider("kimi", "Moonshot Kimi", "openai", "https://api.moonshot.cn/v1",
                    "https://platform.moonshot.cn/console/api-keys",
                    List.of(
                            new Provider.ModelInfo("kimi-k3", "Kimi K3", "旗舰"),
                            new Provider.ModelInfo("kimi-k2.7-code", "Kimi K2.7 Code", "写代码"),
                            new Provider.ModelInfo("kimi-k2.6", "Kimi K2.6", "通用")
                    )),
            new Provider("dashscope", "阿里云百炼", "openai", "https://dashscope.aliyuncs.com/compatible-mode/v1",
                    "https://bailian.console.aliyun.com/",
                    List.of(
                            new Provider.ModelInfo("qwen3.8-max", "Qwen3.8-Max", "旗舰"),
                            new Provider.ModelInfo("qwen3.7-plus", "Qwen3.7-Plus", "均衡"),
                            new Provider.ModelInfo("qwen3.7-flash", "Qwen3.7-Flash", "快而便宜")
                    )),
            new Provider("siliconflow", "硅基流动", "openai", "https://api.siliconflow.cn/v1",
                    "https://cloud.siliconflow.cn/account/ak",
                    List.of()),
            new Provider("openrouter", "OpenRouter", "openai", "https://openrouter.ai/api/v1",
                    "https://openrouter.ai/keys",
                    List.of(
                            new Provider.ModelInfo("deepseek/deepseek-v4.1-flash", "DeepSeek V4.1 Flash", "聚合通道")
                    )),
            new Provider("anthropic", "Anthropic", "anthropic", "https://api.anthropic.com",
                    "https://console.anthropic.com/settings/keys",
                    List.of(
                            new Provider.ModelInfo("claude-sonnet-4-5", "Claude Sonnet 4.5", "官方")
                    )),
            new Provider("openai", "OpenAI", "openai", "https://api.openai.com/v1",
                    "https://platform.openai.com/api-keys",
                    List.of(
                            new Provider.ModelInfo("gpt-5", "GPT-5", "官方")
                    )),
            new Provider("custom", "自定义（OpenAI 兼容）", "openai", "http://127.0.0.1:11434/v1",
                    "",
                    List.of())
    );

    private Providers() {
    }

    public static Provider find(String id) {
        for (Provider provider : ALL) {
            if (provider.id().equals(id)) {
                return provider;
            }
        }
        return null;
    }

    public static List<String> ids() {
        List<String> ids = new ArrayList<>();
        for (Provider provider : ALL) {
            ids.add(provider.id());
        }
        return ids;
    }
}
