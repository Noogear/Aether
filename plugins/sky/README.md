# AetherSky V3 单服部署与架构说明

适用于 Java 25、Paper 26.3 或 Folia 26.3。每服默认单一玩法、单人一座活跃正式岛（临时协作可跨岛）。

## 发行包模块（6 个官方扩展 + 内置软集成）

| 组件 | Jar / 归属 | 职责与玩家入口 |
| --- | --- | --- |
| AetherSky | `AetherSky.jar` | `/is`、`/is menu`、`/is homes`、`/is team`、`/is perms`、`/is settings`、`/is snapshots`、`/asky` 运维命令组。内置 `SkyMaps`（BlueMap，支持多维度/独立 `locale`/`hide-private`/公开地标 POI 钩子）与 `SkyQuests`（通过 `aether-gameplay` 的 `IslandQuestBridge` 桥接）软集成，均通过 `config.yml` `integrations.*` 控制 |
| Skyblock | `AetherSky-Skyblock.jar` | 经典三维度空岛玩法包（`/is create classic`、`/is preview classic`、`/is reset`、`/asky resets [玩家] [clear]`）。`config.yml` 开放 3 维度、默认蓝图价格/币种/图标与新手箱物品，提供主世界黑曜石安全回收与动态欢迎全息 |
| Growth | `AetherSky-Growth.jar` | 统一升级树、领地扩容、配额、飞行解锁与 `KeyedCoalescer` 防抖成长榜（`/is upgrade`、`/is level [玩家]`、`/is top`）。`upgrades.yml` 支持节点自带标题/描述与热重载，提供 4 态视觉、当前值→下级值 Lore 与右键 5 秒预览 |
| Bank | `AetherSky-Bank.jar` | 岛屿金库、每日预算、贡献榜与分红、经济路由（`/is bank`、`/is bank history`、`/is bank share`）。基于 `SharedDatabaseRegistry` 与 `SoftPluginBinder` 延迟绑定 `AetherEconomy`，支持动态配置热重载、岛主分红鉴权与冷缓存异步 VIP 判定 |
| Warps | `AetherSky-Warps.jar` | 地标广场（全部/热门/收藏标签页 + 异步版本缓存排序）、搜索/分类/收藏、在线玩家白名单选择器、口令限频、预付费原子扣费传送（失败原路冲正）、推广与 `/asky warp unpromote`、Brigadier `/pwarp` 子命令与 `[SkyWarp]`/`[空岛传送]` 双向木牌 |
| Biomes | `AetherSky-Biomes.jar` | 群系改造（分类标签页 + 搜索对话框、显式恢复默认群系、整岛预计费用、自定义选区魔杖+线框预览、黑名单、按群系定价与权限）。默认 `generateMissing = false`，避免生成虚空区块 |
| Decor | `AetherSky-Decor.jar` | 持久化全息与向导 NPC（`/is decor`），支持同世界传送与进服懒加载、Shift+右键世界内快捷编辑、导游地标/属岛传送，并在 `config.yml` 开放字数上限、外网皮肤开关与允许的导游动作 |

## 部署与运维

1. 将发行包 `plugins/` 下的 JAR 放入测试服 `plugins/` 目录。最小组合为 `AetherLib.jar`、`AetherSky.jar`、`AetherSky-Skyblock.jar`；经济与金库需要 `AetherEconomy.jar`。
2. 本版使用全新数据库 Schema（15 张核心表，含 `sky_player_stats`、`sky_pending_refunds` 与 `last_name_lower`），旧版及早期试验库不做兼容迁移。扩展通过 `aether-core` 的 `SharedDatabaseRegistry` 共享连接池与表加载顺序，`plugins:sky:api` 零泄漏 `com.aether.core.db.*`。
3. 全部配置均通过 `ConfigHandle` 管理（`SkyConfig` 基于 `YamlCodec.record(...)` 解码，支持 `MERGE_MISSING` 自动补键与 `${ENV_VAR}` 环境变量插值），使用 `/asky reload` 执行原子热重载；核心语言文件整合为单一 `lang/{zh_cn,en_us}/messages.yml` 并直连 `MessageCatalog`。
4. 管理命令支持控制台与玩家：`/asky status`、`/asky reload`、`/asky why [玩家] <权限键>`、`/asky size [岛/玩家] <区块>`、`/asky info [玩家]`、`/asky tp <玩家>`、`/asky listdeleted`、`/asky undelete <UUID>`、`/asky purge <UUID>`、`/asky backup [list]`（只读事务，不锁写线程）、`/asky restore <文件>`、`/asky reloadblueprints`、`/asky setspawn`、`/asky wand`、`/asky saveblueprint <标识>`、`/asky import <文件>`、`/asky warp unpromote <地标>`。
5. 完整灾备可通过 `/asky backup` 生成带 UTC 时间戳的归档（自动按 `storage.backup-retain` 裁剪），恢复时执行 `/asky restore <文件名>` 并重启服务器（带 nonce 防重放校验与恢复前自动安全快照 `before-restore.txt`）。

## 验证命令

```powershell
node scripts/gen-index.mjs Aether
node scripts/guard/self-test.mjs
node scripts/aether-guard.mjs --profile v3-strict --root Aether
.\Aether\gradlew.bat -p Aether verifyAll :lib:aether-host:build :plugins:economy:app:build :plugins:sky:app:build :plugins:sky:distribution --console=plain
.\Aether\gradlew.bat -p Aether :lib:aether-benchmarks:verifyJmhBudgets --console=plain
```
