package com.caellab.aiplayer.mc.command;

import com.caellab.aiplayer.bridge.BridgeServer;
import com.caellab.aiplayer.config.AiConfig;
import com.caellab.aiplayer.llm.Provider;
import com.caellab.aiplayer.llm.Providers;
import com.caellab.aiplayer.mc.AiPlayerMod;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permissions;

public final class AiPlayerCommand {
    private AiPlayerCommand() {
    }

    public static void register() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                dispatcher.register(Commands.literal("aiplayer")
                        .then(Commands.literal("help")
                                .executes(context -> {
                                    help(context.getSource());
                                    return 1;
                                }))
                        .then(Commands.literal("spawn")
                                .requires(AiPlayerCommand::isGameMaster)
                                .executes(context -> spawn(context.getSource())))
                        .then(Commands.literal("remove")
                                .executes(context -> {
                                    say(context.getSource(), AiPlayerMod.removeBot());
                                    return 1;
                                }))
                        .then(Commands.literal("say")
                                .then(Commands.argument("text", StringArgumentType.greedyString())
                                        .executes(context -> {
                                            if (AiPlayerMod.BOT == null) {
                                                fail(context.getSource(), "AI 玩家还没生成，先 /aiplayer spawn");
                                                return 0;
                                            }
                                            AiPlayerMod.wake();
                                            AiPlayerMod.ask(StringArgumentType.getString(context, "text"));
                                            return 1;
                                        })))
                        .then(Commands.literal("name")
                                .requires(AiPlayerCommand::isGameMaster)
                                .then(Commands.argument("name", StringArgumentType.word())
                                        .executes(context -> {
                                            String name = StringArgumentType.getString(context, "name").trim();
                                            if (name.isEmpty() || name.length() > 16) {
                                                fail(context.getSource(), "名字要 1~16 个字符");
                                                return 0;
                                            }
                                            AiConfig config = AiConfig.get();
                                            config.botName = name;
                                            config.save();
                                            say(context.getSource(), AiPlayerMod.renameBot(name));
                                            return 1;
                                        })))
                        .then(Commands.literal("prompt")
                                .requires(AiPlayerCommand::isGameMaster)
                                .executes(context -> {
                                    AiConfig config = AiConfig.get();
                                    String custom = config.systemPrompt == null ? "" : config.systemPrompt.trim();
                                    if (custom.isEmpty()) {
                                        say(context.getSource(), "当前用内置提示词。用 /aiplayer prompt <文字> 自定义，"
                                                + "支持 {bot} 和 {state} 占位符；/aiplayer prompt reset 恢复默认");
                                    } else {
                                        say(context.getSource(), "当前自定义提示词（" + custom.length() + " 字）："
                                                + (custom.length() > 120 ? custom.substring(0, 120) + "…" : custom));
                                    }
                                    return 1;
                                })
                                .then(Commands.literal("reset").executes(context -> {
                                    AiConfig config = AiConfig.get();
                                    config.systemPrompt = "";
                                    config.save();
                                    say(context.getSource(), "已恢复内置提示词");
                                    return 1;
                                }))
                                .then(Commands.argument("text", StringArgumentType.greedyString())
                                        .executes(context -> {
                                            AiConfig config = AiConfig.get();
                                            config.systemPrompt = StringArgumentType.getString(context, "text").trim();
                                            config.save();
                                            say(context.getSource(), "自定义提示词已保存（" + config.systemPrompt.length()
                                                    + " 字），下次说话生效");
                                            return 1;
                                        })))
                        .then(Commands.literal("vision")
                                .requires(AiPlayerCommand::isGameMaster)
                                .executes(context -> {
                                    AiConfig config = AiConfig.get();
                                    say(context.getSource(), "图片输入：" + (config.vision ? "开" : "关")
                                            + "。只有支持图片的模型才该打开（DeepSeek 文本模型保持关闭）");
                                    return 1;
                                })
                                .then(Commands.literal("on").executes(context -> {
                                    AiConfig config = AiConfig.get();
                                    config.vision = true;
                                    config.save();
                                    say(context.getSource(), "图片输入已打开（截图工具可用，模型必须支持图片）");
                                    return 1;
                                }))
                                .then(Commands.literal("off").executes(context -> {
                                    AiConfig config = AiConfig.get();
                                    config.vision = false;
                                    config.save();
                                    say(context.getSource(), "图片输入已关闭（截图工具会拒绝执行）");
                                    return 1;
                                })))
                        .then(Commands.literal("autonomy")
                                .requires(AiPlayerCommand::isGameMaster)
                                .executes(context -> {
                                    AiConfig config = AiConfig.get();
                                    say(context.getSource(), "自主行动：" + (config.autonomy ? "开" : "关")
                                            + "，间隔 " + config.autonomyIntervalSeconds + " 秒"
                                            + "。用 /aiplayer autonomy on|off 切换");
                                    return 1;
                                })
                                .then(Commands.literal("on").executes(context -> {
                                    AiConfig config = AiConfig.get();
                                    config.autonomy = true;
                                    config.save();
                                    say(context.getSource(), "自主行动已开启（每 " + config.autonomyIntervalSeconds + " 秒）");
                                    return 1;
                                }))
                                .then(Commands.literal("off").executes(context -> {
                                    AiConfig config = AiConfig.get();
                                    config.autonomy = false;
                                    config.save();
                                    say(context.getSource(), "自主行动已关闭");
                                    return 1;
                                })))
                        .then(Commands.literal("key")
                                .requires(AiPlayerCommand::isGameMaster)
                                .then(Commands.argument("key", StringArgumentType.greedyString())
                                        .executes(context -> {
                                            AiConfig config = AiConfig.get();
                                            config.setApiKey(StringArgumentType.getString(context, "key"));
                                            config.save();
                                            say(context.getSource(), "API Key 已保存（" + config.maskedKey() + "）");
                                            return 1;
                                        })))
                        .then(Commands.literal("provider")
                                .requires(AiPlayerCommand::isGameMaster)
                                .then(Commands.argument("id", StringArgumentType.word())
                                        .suggests((context, builder) -> {
                                            for (String id : Providers.ids()) {
                                                builder.suggest(id);
                                            }
                                            return builder.buildFuture();
                                        })
                                        .executes(context -> {
                                            String id = StringArgumentType.getString(context, "id");
                                            Provider provider = Providers.find(id);
                                            if (provider == null) {
                                                fail(context.getSource(), "没有这个供应商，可选：" + String.join("、", Providers.ids()));
                                                return 0;
                                            }
                                            AiConfig config = AiConfig.get();
                                            config.provider = provider.id();
                                            config.wire = provider.wire();
                                            config.baseUrl = provider.baseUrl();
                                            if (!provider.models().isEmpty()) {
                                                config.model = provider.models().get(0).id();
                                            }
                                            config.save();
                                            say(context.getSource(), "已切换供应商：" + provider.name()
                                                    + "，模型 " + config.model + "，Key " + config.maskedKey());
                                            return 1;
                                        })))
                        .then(Commands.literal("model")
                                .requires(AiPlayerCommand::isGameMaster)
                                .then(Commands.argument("model", StringArgumentType.greedyString())
                                        .executes(context -> {
                                            AiConfig config = AiConfig.get();
                                            config.model = StringArgumentType.getString(context, "model").trim();
                                            config.save();
                                            say(context.getSource(), "模型已设为 " + config.model);
                                            return 1;
                                        })))
                        .then(Commands.literal("baseurl")
                                .requires(AiPlayerCommand::isGameMaster)
                                .then(Commands.argument("url", StringArgumentType.greedyString())
                                        .executes(context -> {
                                            AiConfig config = AiConfig.get();
                                            config.baseUrl = StringArgumentType.getString(context, "url").trim();
                                            config.save();
                                            say(context.getSource(), "Base URL 已设为 " + config.baseUrl);
                                            return 1;
                                        })))
                        .then(Commands.literal("status")
                                .requires(AiPlayerCommand::isGameMaster)
                                .executes(context -> {
                                    say(context.getSource(), AiPlayerMod.settingsSummary());
                                    return 1;
                                }))
                        .then(Commands.literal("bridge")
                                .requires(AiPlayerCommand::isGameMaster)
                                .then(Commands.literal("token")
                                        .executes(context -> {
                                            AiConfig config = AiConfig.get();
                                            say(context.getSource(), "外部通道 token：" + config.ensureBridgeToken());
                                            return 1;
                                        }))
                                .then(Commands.literal("restart")
                                        .executes(context -> {
                                            BridgeServer bridge = AiPlayerMod.BRIDGE;
                                            if (bridge != null) {
                                                bridge.stop();
                                                bridge.start();
                                            }
                                            say(context.getSource(), "外部通道已重启");
                                            return 1;
                                        })))
                ));
    }

    private static boolean isGameMaster(CommandSourceStack source) {
        return source.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER);
    }

    private static int spawn(CommandSourceStack source) {
        MinecraftServer server = source.getServer();
        ServerPlayer player = source.getPlayer();
        ServerLevel level = player != null ? player.level() : server.overworld();
        BlockPos base = player != null ? player.blockPosition() : level.getRespawnData().pos();
        say(source, AiPlayerMod.spawnBot(server, level, base));
        return 1;
    }

    private static void help(CommandSourceStack source) {
        say(source, "AI Player 帮助（/aiplayer ...）");
        say(source, "help — 显示这份帮助");
        say(source, "spawn — 在附近地表生成 AI 玩家（默认离你 6~16 格，不会叠在你身上）");
        say(source, "remove — 收回 AI 玩家（所有玩家都能用）");
        say(source, "say <文字> — 让 AI 玩家做事或说话");
        say(source, "name <名字> — 给 AI 玩家改名（1~16 字，在线立即生效）");
        say(source, "prompt [文字|reset] — 自定义系统提示词（支持 {bot}、{state}）");
        say(source, "vision on|off — 模型是否支持图片输入（DeepSeek 文本模型请关）");
        say(source, "status — 查看模型、Bot、外部通道状态（管理员）");
        say(source, "autonomy on|off — 自主行动开关（管理员）");
        say(source, "key <Key> / provider <id> / model <名> / baseurl <URL> — 模型配置（管理员）");
        say(source, "bridge token|restart — 外部通道 token / 重启（管理员）");
        say(source, "外部接入：POST /ask {text}、POST /mcp（MCP）、GET /tools、POST /call、WS /ws");
        say(source, "可用能力：截图、移动、挖掘、放置、攻击、背包、装备、进食、丢弃、使用物品、观察实体、idle 休眠…");
        say(source, "配置文件 config/aiplayer.json：autoSpawn / invulnerable / autonomy / vision / systemPrompt / botName");
    }

    private static void say(CommandSourceStack source, String message) {
        source.sendSuccess(() -> Component.literal(message), false);
    }

    private static void fail(CommandSourceStack source, String message) {
        source.sendFailure(Component.literal(message));
    }
}
