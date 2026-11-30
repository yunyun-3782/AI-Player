# AI Player

Minecraft 里的 AI 玩家：内置模型调用，也能让外部 Agent 接管一个假玩家。

它用普通玩家的身份进入世界（原版 `ServerPlayer`，有重力、惯性、击退和摔落伤害），能听你说话，也会自己挖矿、采集、放方块、打怪、吃东西、看画面。模型通过 `/aiplayer` 命令或 `config/aiplayer.json` 配置，默认走 DeepSeek，也支持 OpenAI、Anthropic、Gemini、Kimi、GLM 等供应商。

支持 Minecraft **26.3**（Java 25）和 **1.20.1**（Java 17），需要 Fabric Loader 与 Fabric API。

## 能做什么

- 聊天：听玩家说话并按需求行动，任务没做完会自己接着做
- 生存：挖矿、连续采集、放置方块、攻击附近目标、吃东西、换装备、丢东西
- 感知：状态里带坐标、朝向、血量、饥饿、背包和周围实体；怪靠近或你挨打时会主动告诉它
- 反射：被打会还手、血少会退开、饿了会找东西吃，不用等模型判断
- 视觉：`capture_screenshot` 截当前画面，给支持图片输入的模型看
- 计划：`run_plan` 一次执行多步脚本（走、挖、放、打、等）
- 外部接管：本地 HTTP、WebSocket、MCP 通道，别的 Agent 也能调用同一套工具

## 安装

1. 装好 Fabric Loader，把 [Fabric API](https://modrinth.com/mod/fabric-api) 和本模组的 jar 放进 `mods/`
2. 启动游戏，进入世界后会自动生成一个叫 `AI` 的假玩家；没有就 `/aiplayer spawn`
3. 配置模型：

```text
/aiplayer key <你的 API Key>
/aiplayer provider deepseek
/aiplayer model deepseek-flash
```

也可以直接改 `config/aiplayer.json`。Key 明文保存在本地，不会上传到别处。

## 命令

| 命令 | 作用 |
| --- | --- |
| `/aiplayer spawn` / `remove` | 生成 / 移除假玩家 |
| `/aiplayer say <内容>` | 让 AI 说话 |
| `/aiplayer key` / `provider` / `model` / `baseurl` | 模型配置 |
| `/aiplayer vision on\|off` | 是否允许截图给模型看 |
| `/aiplayer autonomy on\|off` | 没人说话时是否自己行动 |
| `/aiplayer perception on\|off` | 是否主动报告周围情况 |
| `/aiplayer invulnerable on\|off` | 假玩家是否无敌（默认关） |
| `/aiplayer thinking auto\|on\|off` | 思考模式（DeepSeek 系） |
| `/aiplayer prompt <内容>` / `reset` | 自定义系统提示词 |
| `/aiplayer status` | 查看当前配置与状态 |
| `/aiplayer bridge token` / `restart` | 外部通道的 token / 重启通道 |

## 外部 Agent 通道

默认监听 `127.0.0.1:8765`：

- `http://127.0.0.1:8765/tools`：HTTP 调工具
- `ws://127.0.0.1:8765/ws`：WebSocket
- `http://127.0.0.1:8765/mcp`：MCP

token 用 `/aiplayer bridge token` 查看。通道只监听本机，别把端口直接暴露到公网。

## 已知限制

- 行为靠模型判断，复杂任务会失败、会走错路；模型调用花的是你自己的额度
- 截图会发给模型供应商，纯文本模型请在配置里关掉 `vision`
- 寻路用的是原版玩家物理，复杂地形仍可能卡住，卡住时会自己重算路径

## 许可证

本项目采用 **CaelLab BY-SA Code License, Version 3**（或任何更新版本）授权：可以自由使用、修改、分发，分发时保留署名，并以同一许可证开源衍生作品。完整条款见 [LICENSE](LICENSE)，原文在 <https://www.caellab.com/license/cbs-v3.txt>。

Copyright (c) 2026 Yunyun(云云) By 虚舟实验室(CaelLab)

## 反馈

- 联系方式：<https://caellab.org/who-we-are/contact/>
- 代码问题：到 [Issues](https://github.com/yunyun-3782/AI-Player/issues) 提

AI Player 是第三方模组，与 Mojang Studios、Microsoft 没有关联；使用需要正版 Minecraft。
