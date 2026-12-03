package com.caellab.aiplayer.mc.command;

import com.caellab.aiplayer.agent.AiAgent;
import com.caellab.aiplayer.bridge.BridgeServer;
import com.caellab.aiplayer.config.AiConfig;
import com.caellab.aiplayer.llm.Provider;
import com.caellab.aiplayer.llm.Providers;
import com.caellab.aiplayer.mc.AiPlayerMod;
import com.caellab.aiplayer.memory.MemoryStore;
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
                            .executes(context -> {
                            help(context.getSource());
                            return 1;
                        })
                        .then(Commands.literal("help")
                                .executes(context -> {
                                    help(context.getSource());
                                    return 1;
                                }))
                        .then(Commands.literal("spawn")
                                .requires(AiPlayerCommand::canUse)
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
                                .requires(AiPlayerCommand::canUse)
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
                                .requires(AiPlayerCommand::canUse)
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
                                .requires(AiPlayerCommand::canUse)
                                .executes(context -> {
                                    AiConfig config = AiConfig.get();
                                    say(context.getSource(), "图片输入：" + (config.vision ? "开" : "关")
                                            + "。切换预设模型会自动同步，纯文本模型请手动关掉");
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
                                .requires(AiPlayerCommand::canUse)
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
                        .then(Commands.literal("reflexes")
                                .requires(AiPlayerCommand::canUse)
                                .executes(context -> {
                                    AiConfig config = AiConfig.get();
                                    say(context.getSource(), "反射层：" + (config.reflexes ? "开" : "关")
                                            + "（被打还手、血少退开、苦力怕贴脸就跑、饿了吃东西）");
                                    return 1;
                                })
                                .then(Commands.literal("on").executes(context -> {
                                    AiConfig config = AiConfig.get();
                                    config.reflexes = true;
                                    config.save();
                                    say(context.getSource(), "反射层已开启");
                                    return 1;
                                }))
                                .then(Commands.literal("off").executes(context -> {
                                    AiConfig config = AiConfig.get();
                                    config.reflexes = false;
                                    config.save();
                                    say(context.getSource(), "反射层已关闭（危险时也会等模型判断）");
                                    return 1;
                                })))
                        .then(Commands.literal("perception")
                                .requires(AiPlayerCommand::canUse)
                                .executes(context -> {
                                    AiConfig config = AiConfig.get();
                                    say(context.getSource(), "周围感知：" + (config.perception ? "开" : "关")
                                            + "（怪靠近、玩家挨打/走动时主动告诉 AI）；任务续跑："
                                            + (config.taskLoop ? "开" : "关") + "。用 /aiplayer perception on|off 切换");
                                    return 1;
                                })
                                .then(Commands.literal("on").executes(context -> {
                                    AiConfig config = AiConfig.get();
                                    config.perception = true;
                                    config.save();
                                    say(context.getSource(), "周围感知已开启");
                                    return 1;
                                }))
                                .then(Commands.literal("off").executes(context -> {
                                    AiConfig config = AiConfig.get();
                                    config.perception = false;
                                    config.save();
                                    say(context.getSource(), "周围感知已关闭（怪靠近、玩家挨打不再主动汇报）");
                                    return 1;
                                })))
                        .then(Commands.literal("invulnerable")
                                .requires(AiPlayerCommand::canUse)
                                .executes(context -> {
                                    AiConfig config = AiConfig.get();
                                    String live = AiPlayerMod.BOT == null ? "还没有 AI 玩家"
                                            : AiPlayerMod.BOT.isInvulnerable() ? "当前实体：无敌" : "当前实体：会受伤";
                                    say(context.getSource(), "无敌：" + (config.invulnerable ? "开" : "关") + "，" + live
                                            + "。用 /aiplayer invulnerable on|off 切换");
                                    return 1;
                                })
                                .then(Commands.literal("on").executes(context -> {
                                    say(context.getSource(), AiPlayerMod.setInvulnerable(true));
                                    return 1;
                                }))
                                .then(Commands.literal("off").executes(context -> {
                                    say(context.getSource(), AiPlayerMod.setInvulnerable(false));
                                    return 1;
                                })))
                        .then(Commands.literal("respawn")
                                .executes(context -> {
                                    say(context.getSource(), AiPlayerMod.respawnInfo());
                                    return 1;
                                })
                                .then(Commands.literal("clear")
                                        .requires(AiPlayerCommand::canUse)
                                        .executes(context -> {
                                            say(context.getSource(), AiPlayerMod.clearRespawnPoint());
                                            return 1;
                                        })))
                        .then(Commands.literal("thinking")
                                .requires(AiPlayerCommand::canUse)
                                .executes(context -> {
                                    AiConfig config = AiConfig.get();
                                    say(context.getSource(), "思考模式：" + config.thinking + "（强度 " + config.reasoningEffort
                                            + "）。auto = 只有第一轮规划思考，on = 每轮都想，off = 全关（最快）");
                                    return 1;
                                })
                                .then(Commands.literal("auto").executes(context -> {
                                    AiConfig config = AiConfig.get();
                                    config.thinking = "auto";
                                    config.save();
                                    say(context.getSource(), "思考模式：auto（第一轮思考，执行和聊天不思考）");
                                    return 1;
                                }))
                                .then(Commands.literal("on").executes(context -> {
                                    AiConfig config = AiConfig.get();
                                    config.thinking = "on";
                                    config.save();
                                    say(context.getSource(), "思考模式：on（每轮都思考，最慢但最不容易犯傻）");
                                    return 1;
                                }))
                                .then(Commands.literal("off").executes(context -> {
                                    AiConfig config = AiConfig.get();
                                    config.thinking = "off";
                                    config.save();
                                    say(context.getSource(), "思考模式：off（不想了，最快）");
                                    return 1;
                                }))
                                .then(Commands.literal("effort")
                                        .executes(context -> {
                                            say(context.getSource(), "思考强度：" + AiConfig.get().reasoningEffort
                                                    + "（minimal / low / medium / high / max，越靠后想得越深）");
                                            return 1;
                                        })
                                        .then(Commands.argument("level", StringArgumentType.word())
                                                .suggests((context, builder) -> {
                                                    for (String level : new String[]{"minimal", "low", "medium", "high", "max"}) {
                                                        builder.suggest(level);
                                                    }
                                                    return builder.buildFuture();
                                                })
                                                .executes(context -> {
                                                    String level = StringArgumentType.getString(context, "level")
                                                            .toLowerCase(java.util.Locale.ROOT);
                                                    if (!level.equals("minimal") && !level.equals("low")
                                                            && !level.equals("medium") && !level.equals("high")
                                                            && !level.equals("max")) {
                                                        fail(context.getSource(), "档位只有 minimal / low / medium / high / max");
                                                        return 0;
                                                    }
                                                    AiConfig config = AiConfig.get();
                                                    config.reasoningEffort = level;
                                                    config.save();
                                                    say(context.getSource(), "思考强度：" + level
                                                            + "（各家映射到最接近的档位；不支持细分的会退回 low/high）");
                                                    return 1;
                                                }))))
                        .then(Commands.literal("key")
                                .requires(AiPlayerCommand::canUse)
                                .then(Commands.argument("key", StringArgumentType.greedyString())
                                        .executes(context -> {
                                            AiConfig config = AiConfig.get();
                                            config.setApiKey(StringArgumentType.getString(context, "key"));
                                            config.save();
                                            say(context.getSource(), "API Key 已保存（" + config.maskedKey() + "）");
                                            return 1;
                                        })))
                        .then(Commands.literal("provider")
                                .requires(AiPlayerCommand::canUse)
                                .executes(context -> {
                                    say(context.getSource(), "供应商预设（/aiplayer provider <id> 切换）：");
                                    for (Provider provider : Providers.ALL) {
                                        say(context.getSource(), provider.id() + " — " + provider.name()
                                                + (provider.models().isEmpty() ? "" : "，默认 " + provider.models().get(0).id()));
                                    }
                                    return 1;
                                })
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
                                                Provider.ModelInfo first = provider.models().get(0);
                                                config.model = first.id();
                                                config.vision = first.vision();
                                            }
                                            config.save();
                                            say(context.getSource(), "已切换供应商：" + provider.name()
                                                    + "，模型 " + config.model
                                                    + "（图片输入：" + (config.vision ? "开" : "关") + "）"
                                                    + "，Key " + config.maskedKey());
                                            return 1;
                                        })))
                        .then(Commands.literal("model")
                                .requires(AiPlayerCommand::canUse)
                                .executes(context -> {
                                    AiConfig config = AiConfig.get();
                                    Provider provider = Providers.find(config.provider);
                                    say(context.getSource(), "当前 " + (provider == null ? config.provider : provider.name())
                                            + "，模型 " + config.model
                                            + "（图片输入：" + (config.vision ? "开" : "关") + "）");
                                    if (provider != null) {
                                        for (Provider.ModelInfo info : provider.models()) {
                                            say(context.getSource(), (info.id().equals(config.model) ? "* " : "  ")
                                                    + info.id() + " — " + info.name() + "，" + info.note()
                                                    + (info.vision() ? "（支持图片）" : ""));
                                        }
                                    }
                                    say(context.getSource(), "换模型：/aiplayer model <id>，预设模型会自动同步图片开关");
                                    return 1;
                                })
                                .then(Commands.argument("model", StringArgumentType.greedyString())
                                        .executes(context -> {
                                            AiConfig config = AiConfig.get();
                                            config.model = StringArgumentType.getString(context, "model").trim();
                                            Provider.ModelInfo info = Providers.findModel(config.provider, config.model);
                                            if (info != null) {
                                                config.vision = info.vision();
                                            }
                                            config.save();
                                            say(context.getSource(), "模型已设为 " + config.model
                                                    + "（图片输入：" + (config.vision ? "开" : "关") + "）"
                                                    + (info == null ? "；预设里没这个 id，图片开关请用 /aiplayer vision 手动定" : ""));
                                            return 1;
                                        })))
                        .then(Commands.literal("baseurl")
                                .requires(AiPlayerCommand::canUse)
                                .then(Commands.argument("url", StringArgumentType.greedyString())
                                        .executes(context -> {
                                            AiConfig config = AiConfig.get();
                                            config.baseUrl = StringArgumentType.getString(context, "url").trim();
                                            config.save();
                                            say(context.getSource(), "Base URL 已设为 " + config.baseUrl);
                                            return 1;
                                        })))
                        .then(Commands.literal("status")
                                .requires(AiPlayerCommand::canUse)
                                .executes(context -> {
                                    say(context.getSource(), AiPlayerMod.settingsSummary());
                                    return 1;
                                }))
                        .then(Commands.literal("memory")
                                .requires(AiPlayerCommand::canUse)
                                .executes(context -> {
                                    say(context.getSource(), MemoryStore.ready()
                                            ? MemoryStore.get().stats()
                                            : "记忆系统没初始化");
                                    return 1;
                                })
                                .then(Commands.literal("list").executes(context -> {
                                    say(context.getSource(), MemoryStore.get().indexTextAll());
                                    return 1;
                                }))
                                .then(Commands.literal("read")
                                        .then(Commands.argument("name", StringArgumentType.word())
                                                .executes(context -> {
                                                    say(context.getSource(), MemoryStore.get().readAny(
                                                            StringArgumentType.getString(context, "name")));
                                                    return 1;
                                                })))
                                .then(Commands.literal("handover").executes(context ->
                                        writeHandover(context.getSource())))
                                .then(Commands.literal("clear")
                                        .executes(context -> clearMemory(context.getSource(), false))
                                        .then(Commands.literal("force").executes(context ->
                                                clearMemory(context.getSource(), true)))))
                        .then(Commands.literal("reset")
                                .requires(AiPlayerCommand::canUse)
                                .executes(context -> resetConversation(context.getSource(), false))
                                .then(Commands.literal("force").executes(context ->
                                        resetConversation(context.getSource(), true))))
                        .then(Commands.literal("profile")
                                .requires(AiPlayerCommand::canUse)
                                .executes(context -> {
                                    if (!MemoryStore.ready()) {
                                        fail(context.getSource(), "记忆系统没初始化");
                                        return 0;
                                    }
                                    say(context.getSource(), "档案：" + MemoryStore.get().profilePath()
                                            + "\n" + MemoryStore.get().readProfile());
                                    return 1;
                                }))
                        .then(Commands.literal("bridge")
                                .requires(AiPlayerCommand::canUse)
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

    /**
     * 单人/局域网（非专用服务器）所有命令直接可用，不管有没有 OP；
     * 专用服务器仍然只给 OP。之前一律要求权限 2，单人没开作弊时
     * spawn 节点会被 Brigadier 藏掉，报“错误的命令参数”。
     */
    private static boolean canUse(CommandSourceStack source) {
        MinecraftServer server = source.getServer();
        return server != null
                && (!server.isDedicatedServer()
                || source.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER));
    }

    private static int writeHandover(CommandSourceStack source) {
        AiAgent agent = AiPlayerMod.AGENT;
        if (agent == null || !MemoryStore.ready()) {
            fail(source, "AI 或记忆系统还没准备好");
            return 0;
        }
        long before = MemoryStore.get().handoverModified();
        say(source, "让 AI 先写交接文档，写完会告诉你…");
        agent.writeHandover("玩家要求写一份交接文档").whenComplete((text, error) -> {
            MinecraftServer server = source.getServer();
            if (server == null) {
                return;
            }
            server.execute(() -> {
                if (MemoryStore.get().handoverModified() > before) {
                    say(source, "交接文档已更新（" + MemoryStore.get().handoverChars()
                            + " 字）：" + MemoryStore.get().worldDirectory().resolve("handover.md"));
                } else {
                    fail(source, "交接文档没写成" + (error == null ? "" : "：" + error.getMessage())
                            + "。先确认 API Key 和模型可用");
                }
            });
        });
        return 1;
    }

    /** 清空长期记忆前先让 AI 写交接文档；写不成默认拒绝（force 强制）。 */
    private static int clearMemory(CommandSourceStack source, boolean force) {
        AiAgent agent = AiPlayerMod.AGENT;
        if (agent == null || !MemoryStore.ready()) {
            fail(source, "AI 或记忆系统还没准备好");
            return 0;
        }
        long before = MemoryStore.get().handoverModified();
        say(source, "先让 AI 写交接文档，写完再清空主题记忆…");
        agent.writeHandover("玩家执行了 /aiplayer memory clear，记忆即将清空").whenComplete((text, error) -> {
            MinecraftServer server = source.getServer();
            if (server == null) {
                return;
            }
            server.execute(() -> {
                boolean written = MemoryStore.get().handoverModified() > before;
                int chars = MemoryStore.get().handoverChars();
                int min = AiConfig.get().memory.handoverMinChars;
                if (written && chars >= min) {
                    say(source, MemoryStore.get().clear(MemoryStore.Scope.WORLD));
                    say(source, "交接文档保留在 " + MemoryStore.get().worldDirectory().resolve("handover.md")
                            + "（" + chars + " 字）");
                } else if (force) {
                    fail(source, "交接没写成或太短（" + chars + " 字），按 force 直接清空");
                    say(source, MemoryStore.get().clear(MemoryStore.Scope.WORLD));
                } else if (written) {
                    fail(source, "交接文档只有 " + chars + " 字，太短了（至少 " + min
                            + " 字）。让它再写详细点，或者用 /aiplayer memory clear force");
                } else {
                    fail(source, "交接文档没写成，先不清空；确认要硬清用 /aiplayer memory clear force");
                }
            });
        });
        return 1;
    }

    /** 清空短期对话前也先写交接；长期记忆文件不动。 */
    private static int resetConversation(CommandSourceStack source, boolean force) {
        AiAgent agent = AiPlayerMod.AGENT;
        if (agent == null || !MemoryStore.ready()) {
            fail(source, "AI 或记忆系统还没准备好");
            return 0;
        }
        long before = MemoryStore.get().handoverModified();
        say(source, "先写交接文档，再清空短期对话…");
        agent.writeHandover("玩家执行了 /aiplayer reset，短期对话即将清空").whenComplete((text, error) -> {
            MinecraftServer server = source.getServer();
            if (server == null) {
                return;
            }
            server.execute(() -> {
                boolean written = MemoryStore.get().handoverModified() > before;
                if (written || force) {
                    say(source, AiPlayerMod.resetConversation());
                    if (!written) {
                        say(source, "（交接没写成，按 force 硬清了）");
                    }
                } else {
                    fail(source, "交接文档没写成，先不清；确认要硬清用 /aiplayer reset force");
                }
            });
        });
        return 1;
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
        say(source, "AI Player —— 一个会自己玩的假玩家（默认不自动生成）");
        say(source, "/aiplayer spawn — 叫它出来");
        say(source, "/aiplayer say <话> — 跟它说话、让它做事");
        say(source, "/aiplayer status — 它现在在干嘛、用的什么模型");
        say(source, "/aiplayer memory — 它记住的东西（全局 + 本世界）");
        say(source, "/aiplayer reset — 清掉这次的短期对话（记忆还在）");
        say(source, "/aiplayer remove — 让它下线");
        say(source, "设置：key <Key> / provider / model / name / prompt / vision / autonomy / perception / reflexes / thinking / invulnerable / respawn");
        say(source, "外部 Agent：bridge token 拿 token，GET /prompt 看完整提示词，GET /memory 读记忆，POST /mcp 走 MCP");
    }

    private static void say(CommandSourceStack source, String message) {
        source.sendSuccess(() -> Component.literal(message), false);
    }

    private static void fail(CommandSourceStack source, String message) {
        source.sendFailure(Component.literal(message));
    }
}
