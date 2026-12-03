# AI Player

Minecraft 里的 AI 玩家：内置模型调用，也能让外部 Agent 接管一个假玩家。

它用普通玩家的身份进入世界（原版 `ServerPlayer`，有重力、惯性、击退和摔落伤害），能听你说话，也会自己挖矿、采集、放方块、打怪、吃东西、看画面。模型通过 `/aiplayer` 命令或 `config/aiplayer.json` 配置，默认走 DeepSeek，也支持 OpenAI、Anthropic、Gemini、Kimi、GLM 等供应商。

支持 Minecraft **26.3**（Java 25）和 **1.20.1**（Java 17），需要 Fabric Loader 与 Fabric API。

## 能做什么

- 聊天：听玩家说话并按需求行动，任务没做完会自己接着做
- 生存：挖矿、连续采集、放置方块、攻击附近目标、吃东西、换装备、丢东西、逃跑、垫柱子
- 感知：状态里带坐标、朝向、血量、饥饿、背包摘要、装备、周围实体；怪靠近或你挨打时会主动告诉它
- 反射：被打会还手、血少会退开、苦力怕贴脸优先跑开、饿了会找东西吃，不用等模型；玩家说话时最多等约 4 秒，正在挖的那一格会挖完再回人，不会在最后一刻清掉裂纹
- 暂停兼容：AI 在场时打开菜单、切窗口不会暂停世界，它会继续做手上的事（`keepRunningWhenPaused` 可关）
- 视觉：`capture_screenshot` 截当前画面，给支持图片输入的模型看
- 计划：`run_plan` 一次执行多步脚本（走、挖、放、打、合成、垫柱、睡觉、等）
- 长期记忆：分「全局」和「本世界」两级，自己写主题记忆、流水账、技能库和交接文档；`profile.md` 是跨存档的自我认识
- 状态跟着存档：任务、记忆、时间线、重生点、上次的位置和背包都存在存档里，重开世界接着上次做
- 时间线：每条对话和工具结果都带真实时间戳，事件时间线可查聊天、受伤、死亡、重生、任务
- 背包可见：每轮状态里带背包摘要、选中格、护甲和主手；容器内容可以直接读取和存取
- 外部接管：本地 HTTP、WebSocket、MCP 通道，别的 Agent 也能调用同一套工具

## 安装

1. 装好 Fabric Loader，把 [Fabric API](https://modrinth.com/mod/fabric-api) 和本模组的 jar 放进 `mods/`
2. 进世界后默认不会自动生成。想加一个 AI 同伴：`/aiplayer spawn`（新世界第一次进来会提示一次）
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
| `/aiplayer help` | 一页看完常用命令（直接输 `/aiplayer` 也行） |
| `/aiplayer spawn` / `remove` | 生成 / 移除假玩家（默认不自动生成） |
| `/aiplayer say <内容>` | 让 AI 说话 |
| `/aiplayer key` / `provider` / `model` / `baseurl` | 模型配置 |
| `/aiplayer vision on\|off` | 是否允许截图给模型看 |
| `/aiplayer autonomy on\|off` | 没人说话时是否自己行动 |
| `/aiplayer perception on\|off` | 是否主动报告周围情况 |
| `/aiplayer invulnerable on\|off` | 假玩家是否无敌（默认关） |
| `/aiplayer thinking auto\|on\|off` | 思考模式（DeepSeek 系；auto 只有玩家直接下指令的第一轮思考，自主行动和任务续跑不思考） |
| `/aiplayer reflexes on\|off` | 反射层：挨打还手、血少退开、苦力怕贴脸跑、饿了吃 |
| `/aiplayer prompt <内容>` / `reset` | 自定义系统提示词 |
| `/aiplayer status` | 查看当前配置与状态 |
| `/aiplayer memory [list\|read <名字>\|handover\|clear [force]]` | 查看 / 读 / 写交接 / 清空本世界的长期记忆 |
| `/aiplayer reset [force]` | 清空短期对话（先写交接，长期记忆不动） |
| `/aiplayer profile` | 查看 AI 自己维护的档案 |
| `/aiplayer bridge token` / `restart` | 外部通道的 token / 重启通道 |

## 长期记忆

记忆分两级，AI 自己决定写哪一级（`memory_write` 的 `scope` 参数）：

```text
config/aiplayer/            全局，跨存档
  profile.md                AI 自己的档案：性格、说话方式、和玩家的关系、长期目标
  memory/
    MEMORY.md               自动生成的索引，别手改
    *.md                    跨世界通用的事实、经验、约定

<存档>/aiplayer/            本世界，跟着存档走
  state.json                任务、休眠、时间线、重生点、上次的位置/背包
  memory/
    MEMORY.md               自动生成的索引
    handover.md             交接文档：清空记忆前把"当前人生"写在这里
    journal/YYYY-MM-DD.md   按天的流水账（自动写）
    *.md                    这个存档的地点、玩家、经历、技能
  waypoints.json            记过的地点（家、矿洞、箱子……）
```

- 默认写本世界——坐标、玩家、经历换存档就不成立了；性格和通用经验才写全局
- AI 用 `memory_write` / `memory_append` / `memory_search` / `memory_delete` 自己整理，`profile_write` 改全局档案
- 短期对话超预算被裁掉时，旧消息先归档进本世界的 `journal`，并提醒 AI 把重要内容整理成主题记忆
- `/aiplayer memory clear` 会先让 AI 写 `handover.md`，写成功才清空本世界的主题记忆；`force` 才硬清；全局记忆要清就手动删 `config/aiplayer/memory/`
- `handover.md` 不会自动塞进请求；每次只带 `profile.md` 和记忆索引，正文要用 `handover_read` / `memory_read` 读
- 把跑成功的 `run_plan` 脚本用 `skill_save` 存成技能，下次 `skill_run` 直接复用
- 从旧版本升级时，原来放在 `config/aiplayer/` 的交接文档、流水账和路点会在第一次进世界时自动搬进当前存档

## 工具

一共 60 多个，按用途分：状态与时间线（`get_status`、`get_timeline`、`get_chat_history`）、背包与装备（`get_inventory`、`get_equipment`、`count_item`、`equip_best_armor`）、移动与寻路（`move_to`、`go_to_player`、`waypoint_goto`、`flee`、`pillar_up`）、采集与建造（`mine_block`、`collect_block`、`place_block`、`dig_down`、`craft`）、容器（`container_read` / `take` / `put`）、生存（`eat`、`sleep`、`use_block`、`use_item`）、战斗（`attack_nearby`、`flee`）、记忆与档案（`memory_*`、`profile_*`、`handover_*`、`skill_*`）、任务（`set_task`、`finish_task`）、截图。完整列表可以从 `/tools` 或 MCP 的 `tools/list` 拿。

## 外部 Agent 通道

默认监听 `127.0.0.1:8765`：

- `GET /prompt`：内置模型现在用的完整系统提示词 + 工具清单 + 操作说明 + 当前状态
- `GET /memory`：长期记忆索引；`?scope=world|global` 选范围，`?name=<名字>` 读单个文件
- `GET /status`：当前状态、任务、记忆摘要
- `GET /tools`：工具清单（JSON Schema）
- `POST /call` / `POST /ask`：直接调工具 / 让内置模型自己理解并行动
- `POST /mcp`：MCP（`tools/list`、`tools/call`，以及 `prompt://system`、`memory://global/index`、`memory://world/<名字>` 等 resources）
- `ws://127.0.0.1:8765/ws`：WebSocket

token 用 `/aiplayer bridge token` 查看。通道只监听本机，别把端口直接暴露到公网。

## 已知限制

- 行为靠模型判断，复杂任务会失败、会走错路；模型调用花的是你自己的额度
- 记忆索引会拼进每次请求，正文按需读；主题写太多索引会变长，也会变慢
- 截图会发给模型供应商，纯文本模型请在配置里关掉 `vision`
- 寻路用的是原版玩家物理，复杂地形仍可能卡住，卡住时会自己重算路径
- 3x3 合成需要附近 5 格内有看得见的工作台（2x2 的木板/木棍/工作台直接合）；容器操作要求伸手够得着、视线不被挡
- 死亡后 5 秒自动重生（不想要就用 `/aiplayer remove`），掉落物留在死亡地点；重生点会避开 12 格内的敌对生物
- 默认不自动生成 AI（`autoSpawn=false`）；新世界第一次进会给一条 `/aiplayer spawn` 的提示
- 玩家聊天时如果它正在挖矿/采集/寻路，客户端最多等约 4 秒就会让位先回话；正在挖的方块会挖完再停，寻路/采集停在当前一步，不会在最后一刻清掉裂纹
- 模型请求默认 90 秒超时（`requestTimeoutSeconds` 可调），思考模式建议保持 `auto`，否则第一句可能等很久

## 许可证

本项目采用 **CaelLab BY-SA Code License, Version 3**（或任何更新版本）授权：可以自由使用、修改、分发，分发时保留署名，并以同一许可证开源衍生作品。完整条款见 [LICENSE](LICENSE)，原文在 <https://www.caellab.com/license/cbs-v3.txt>。

Copyright (c) 2026 Yunyun(云云) By 虚舟实验室(CaelLab)

## 反馈

- 联系方式：<https://caellab.org/who-we-are/contact/>
- 代码问题：到 [Issues](https://github.com/yunyun-3782/AI-Player/issues) 提

AI Player 是第三方模组，与 Mojang Studios、Microsoft 没有关联；使用需要正版 Minecraft。
