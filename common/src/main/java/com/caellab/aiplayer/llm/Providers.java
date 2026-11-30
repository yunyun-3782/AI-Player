package com.caellab.aiplayer.llm;

import java.util.ArrayList;
import java.util.List;

/**
 * 内置供应商预设。模型 id 会随各家发版变化，GUI/命令里可以随时手改。
 * 表里的 id 对齐 2026-11 各家官方文档，切换供应商或模型时会自动同步“是否支持图片”。
 */
public final class Providers {
    public static final List<Provider> ALL = List.of(
            new Provider("deepseek", "DeepSeek", "openai", "https://api.deepseek.com",
                    "https://platform.deepseek.com/api_keys",
                    List.of(
                            new Provider.ModelInfo("deepseek-flash", "DeepSeek V4.1 Flash", "便宜、支持图片和工具调用", true),
                            new Provider.ModelInfo("deepseek-v4-pro", "DeepSeek V4 Pro", "旗舰，纯文本", false)
                    )),
            new Provider("openai", "OpenAI", "openai", "https://api.openai.com/v1",
                    "https://platform.openai.com/api-keys",
                    List.of(
                            new Provider.ModelInfo("gpt-6.2-astra", "GPT-6.2 Astra", "最新旗舰，最强推理", true),
                            new Provider.ModelInfo("gpt-6.2-sol", "GPT-6.2 Sol", "主力模型，均衡", true),
                            new Provider.ModelInfo("gpt-6-luna", "GPT-6 Luna", "快而便宜，适合挂机", true)
                    )),
            new Provider("anthropic", "Anthropic", "anthropic", "https://api.anthropic.com",
                    "https://console.anthropic.com/settings/keys",
                    List.of(
                            new Provider.ModelInfo("claude-opus-5-5", "Claude Opus 5.5", "旗舰，长程 agent", true),
                            new Provider.ModelInfo("claude-sonnet-5-5", "Claude Sonnet 5.5", "均衡，更快更便宜", true),
                            new Provider.ModelInfo("claude-haiku-5-5", "Claude Haiku 5.5", "最快最便宜", true),
                            new Provider.ModelInfo("claude-fable-5-2", "Claude Fable 5.2", "最强，价格也最高", true)
                    )),
            new Provider("gemini", "Google Gemini", "openai", "https://generativelanguage.googleapis.com/v1beta/openai",
                    "https://aistudio.google.com/apikey",
                    List.of(
                            new Provider.ModelInfo("gemini-4-neon", "Gemini 4 Neon", "最新，1M 上下文，多模态", true),
                            new Provider.ModelInfo("gemini-4-carbon", "Gemini 4 Carbon", "长程 agent / 安全", true),
                            new Provider.ModelInfo("gemini-4-hydrogen", "Gemini 4 Hydrogen", "快速日常", true),
                            new Provider.ModelInfo("gemini-4-argon", "Gemini 4 Argon", "上一代旗舰", true)
                    )),
            new Provider("kimi", "Moonshot Kimi", "openai", "https://api.moonshot.ai/v1",
                    "https://platform.kimi.ai/console/api-keys",
                    List.of(
                            new Provider.ModelInfo("kimi-k3.1-pro", "Kimi K3.1 Pro", "旗舰，多模态", true),
                            new Provider.ModelInfo("kimi-k3.1-pro-highspeed", "Kimi K3.1 Pro Highspeed", "2~3 倍速", true)
                    )),
            new Provider("glm", "智谱 GLM", "openai", "https://open.bigmodel.cn/api/paas/v4",
                    "https://open.bigmodel.cn/usercenter/apikeys",
                    List.of(
                            new Provider.ModelInfo("glm-5.4", "GLM-5.4", "旗舰，支持视觉", true),
                            new Provider.ModelInfo("glm-5.3", "GLM-5.3", "上一代旗舰", false),
                            new Provider.ModelInfo("glm-5.3-flash", "GLM-5.3-Flash", "快而便宜", false),
                            new Provider.ModelInfo("glm-4.7-flash", "GLM-4.7-Flash", "免费", false)
                    )),
            new Provider("dashscope", "阿里云百炼", "openai", "https://dashscope.aliyuncs.com/compatible-mode/v1",
                    "https://bailian.console.aliyun.com/",
                    List.of(
                            new Provider.ModelInfo("qwen4-max", "Qwen4-Max", "旗舰，多模态", true),
                            new Provider.ModelInfo("qwen3.8-max", "Qwen3.8-Max", "上一代旗舰", true),
                            new Provider.ModelInfo("qwen3.8-flash", "Qwen3.8-Flash", "快而便宜，支持图片", true)
                    )),
            new Provider("xai", "xAI", "openai", "https://api.x.ai/v1",
                    "https://console.x.ai/",
                    List.of(
                            new Provider.ModelInfo("grok-4.7", "Grok 4.7", "旗舰，多模态", true),
                            new Provider.ModelInfo("grok-4.5", "Grok 4.5", "上一代", true)
                    )),
            new Provider("mistral", "Mistral", "openai", "https://api.mistral.ai/v1",
                    "https://console.mistral.ai/api-keys",
                    List.of(
                            new Provider.ModelInfo("mistral-large-4", "Mistral Large 4", "旗舰，多模态", true),
                            new Provider.ModelInfo("mistral-large-latest", "Mistral Large Latest", "跟随最新 Large", true),
                            new Provider.ModelInfo("devstral-latest", "Devstral Latest", "偏代码/工具调用", false)
                    )),
            new Provider("groq", "Groq", "openai", "https://api.groq.com/openai/v1",
                    "https://console.groq.com/keys",
                    List.of(
                            new Provider.ModelInfo("openai/gpt-oss-120b", "GPT-OSS 120B", "开源旗舰，速度极快", false),
                            new Provider.ModelInfo("openai/gpt-oss-20b", "GPT-OSS 20B", "极快、便宜", false),
                            new Provider.ModelInfo("meta-llama/llama-4-maverick-17b-128e-instruct",
                                    "Llama 4 Maverick", "开源多模态", true)
                    )),
            new Provider("siliconflow", "硅基流动", "openai", "https://api.siliconflow.cn/v1",
                    "https://cloud.siliconflow.cn/account/ak",
                    List.of(
                            new Provider.ModelInfo("deepseek-ai/DeepSeek-V4-Pro", "DeepSeek V4 Pro", "国内直连", false),
                            new Provider.ModelInfo("deepseek-ai/DeepSeek-V4.1-Flash", "DeepSeek V4.1 Flash", "支持图片", true),
                            new Provider.ModelInfo("moonshotai/Kimi-K3.1-Pro", "Kimi K3.1 Pro", "多模态", true)
                    )),
            new Provider("openrouter", "OpenRouter", "openai", "https://openrouter.ai/api/v1",
                    "https://openrouter.ai/keys",
                    List.of(
                            new Provider.ModelInfo("openai/gpt-6.2-astra", "GPT-6.2 Astra", "聚合通道", true),
                            new Provider.ModelInfo("anthropic/claude-opus-5.5", "Claude Opus 5.5", "聚合通道", true),
                            new Provider.ModelInfo("google/gemini-4-neon", "Gemini 4 Neon", "聚合通道", true),
                            new Provider.ModelInfo("deepseek/deepseek-v4.1-flash", "DeepSeek V4.1 Flash", "聚合通道", true),
                            new Provider.ModelInfo("moonshotai/kimi-k3.1-pro", "Kimi K3.1 Pro", "聚合通道", true),
                            new Provider.ModelInfo("mistralai/mistral-large-4-0", "Mistral Large 4", "聚合通道", true)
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

    public static Provider.ModelInfo findModel(String providerId, String modelId) {
        Provider provider = find(providerId);
        if (provider == null || modelId == null) {
            return null;
        }
        for (Provider.ModelInfo info : provider.models()) {
            if (info.id().equals(modelId)) {
                return info;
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
