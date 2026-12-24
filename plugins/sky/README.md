# AetherSky V3 单服部署与验收

适用于 Java 25、Paper 26.3 或 Folia 26.3。每服仅启用一种玩法，每名玩家在同一时间只能正式加入一座活跃岛。临时协作可以跨岛。

## 安装

1. 先在独立测试服解压发行包。使用新的世界与数据目录，保留旧服完整备份。本版权限表要求记录父组，须使用全新的数据库和同包的视图、语言文件。旧版及早期 V3 试验库不受支持，不提供自动迁移。请勿覆盖原服数据目录。
2. 将发行包的 `plugins` 目录放到服务器根目录。同名插件只保留一份。最小组合为 `AetherLib.jar`、`AetherSky.jar`、`AetherSky-Skyblock.jar`。收费、金库和完整经济路由需要同包的 `AetherEconomy.jar`。缺少玩法时核心待机。
3. 完整启动服务器。Skyblock 在启动阶段注册主岛、下界和末地的空维度。请保留独立、安全的常规出生世界。用 `/asky status` 检查就绪，在非空岛世界的安全地面使用 `/asky setspawn` 设置撤离点。
4. 普通玩家输入 `/is` 进入蓝图画廊。已有岛时，在外回主家，在岛上打开总控台。`/is mode smart|go|menu` 修改入口偏好。

## 功能与入口

| 组件 | 玩家入口与职责 |
| --- | --- |
| AetherSky | `/is menu`、`/is homes`、`/is team`、`/is perms`、`/is settings`、`/is snapshots`。负责生命周期、保护、角色、协作、传送和快照 |
| Skyblock | `/is create classic`、`/is preview classic`、`/is reset`。初次使用时生成各维度的 `classic_*.aeth`，提供新手箱、树和基岩锚点 |
| Scanner | `/is upgrade`、`/is level`、`/is top`。按升级计算成长点和配额，扩容有 5 秒预览。节点及价格公式在 `AetherSky-Scanner/upgrades.yml` |
| Bank | `/is bank`、`/is bank history`、`/is bank share`。余额在经济账本，预算按 UTC 日期计算。容量、利息、每日维护费和税率在 `AetherSky-Bank/config.yml` |
| Warps | `/pwarp`、`/is warp`、`/is warp category <分类>`、`/is warp random`。木牌首行使用语言项 `addons.sign`，第二行填写本岛地标名。口令通过表单提交 |
| Biomes | `/is biome`。可选本区块、全岛或自定义范围。按涉及区块计费，维度过滤在 `AetherSky-Biomes/config.yml` |
| Decor | `/is decor`。管理岛内全息文本与导游 NPC |
| Maps | 将岛屿信息和边界提供给 BlueMap。网页展示需另装 BlueMap |
| Quests | 注册 `ISLAND` 作用域、成长等级、事件及领奖人策略。需任务端实现 `IslandQuestBridge.Provider`，任务内容由任务端提供 |

所有费用、限额和余额均按最小货币单位配置。税率使用百万分比，50000 表示 5%。交易前先确认费用。金库资金或角色当日支出额度不足时，消费路由会尝试玩家钱包。服主应在开放前核对这些设置。

## 语言与界面

- `/is language zh_cn` 和 `/is language en_us` 切换个人语言。服内共享信息使用默认简体中文。玩家输入的岛名、说明、地标和标语保留原文。
- 若已运行过较早的 V3 预览包，请先备份自定义布局，再合并或移走以下旧文件并重启，让插件生成新版布局。语言文件会自动补键，已有布局会保留。请更新核心的 `views/panels/advanced.yml`、Warps 的 `views/dialogs/waypoint.yml` 与 `plaza.yml`，以及 Decor 的 `views/dialogs/ornament.yml`。编辑提交需要携带 `{arg.version}`，旧版表单可能被拒绝。
- 在 `plugins/AetherSky/lang/<语言>/` 编辑 `messages.yml`、`errors.yml`、`menus.yml`、`actions.yml`、`permissions.yml`、`addons.yml`。保留参数编号，如 `{0}`。自定义角色显示名可添加到 `permissions.yml`，新升级节点显示名可添加到 `addons.yml`。
- 布局按插件分属 `views/panels/` 和 `views/dialogs/`。布局中的 `${...}` 来自该插件自己的 `lang/<语言>/views.yml`。请保留 `{arg.*}`、`{input.*}` 以及内部动作名。修改后重启并分别检查两种语言。

## 权限与管理

- `aethersky.use` 默认为所有玩家开放。手动快照还需 `aethersky.snapshot` 和岛主身份。`/is rollback` 要求岛主身份和独立的 `aethersky.rollback` 权限，默认仅 OP 有此权限。授予前请核查容器与玩家物品流转，防止重复取物。岛内角色、个人覆写和环境规则由 `/is perms` 管理，`/is role` 可选择成员并分配低于自己优先级的角色。
- `aethersky.admin` 允许管理指令。`aethersky.spy` 配合管理员权限使用 `/asky spy`。`aethersky.bypass` 允许绕过部分岛内拦截，仅授予可信管理员。飞行还受岛内权限、`aethersky.fly` 与升级策略约束。
- `/asky why <权限键>` 检查当前位置的判定。`/asky size [岛屿UUID] <边长区块数>` 只允许扩容。`/asky resets [在线玩家] [clear]` 管理重置计数。
- `/asky wand` 左右键选取两角，`/asky saveblueprint <标识>` 保存。将可信的 `.schem` 或 `.nbt` 放到 `plugins/AetherSky/blueprints/`，执行 `/asky import 文件名.schem`。文件主名使用小写英文字母、数字、下划线和短横线，长度 1–40，避开内置蓝图名。

### 配置角色权限和模板

1. 进入 /is perms 选择访客场景，预览访客锁、访客授权和环境变更，确认后一起生效。好友共建允许所有访客建造。变更预设、创建角色、编辑单项和修改模板均限岛主。授予 permissions 或 templates 只开放相应查看功能。
2. 从高级自定义进入角色权限，或使用 /is expert。左键角色查看权限，右键进入该角色的模板库。顶行选择分组，底栏支持搜索、只看显式设置、只看冲突和清空筛选。左键循环继承、允许、拒绝，右键冲突项查看限制来源。预览保存会列出受影响的子项。离开前请确认保存，撤销会清空当前草稿。
3. /is template 打开本岛模板库。选择新建、来源角色，再填写模板名。名称限 1–24 个字母、数字、下划线或连字符。选择已有模板可以查看权限和关联角色。选择角色后可绑定、复制或用该角色覆盖模板。绑定或复制会替换目标角色原有的本地设置，成员个人覆盖和角色优先级保留。
4. 绑定跟随同名模板的保存。只修改来源角色不会同步。绑定后可以单独添加例外，复制则完全独立。右键角色进入模板菜单可解绑并保留设置。删除模板只需输入 `/is template delete <模板名>`，确认后所有关联角色转为独立权限。确认请求 45 秒有效，限本人、本岛和预览版本，变更后应重新预览。
5. 保护接口的 BREAK 查询按目标方块实际材料判断。调用方须在目标区块所属线程且区块已加载时调用，无法安全读取则拒绝。/asky why 按传入的具体权限键解释，拆刷怪笼、信标、漏斗分别查 spawner、beacon、hopper。

### 成员角色与金库授权

- `/is team` 打开成员与访客面板。点击正式成员的头像，再从按优先级排列的角色中选择。打开列表不会变更职位。右键查看个人权限，Shift 点击请求移出。命令入口为 `/is role <成员> [角色]`。操作者的优先级须同时高于目标成员和新职位。
- `sky_bank:funds` 只面向正式成员。允许整个父组会同时开放存款、取款和支出。建议按需单独授予 `sky_bank:deposit`、`sky_bank:withdraw`、`sky_bank:spend`。新岛成员和管理者默认仅有存款权，临时协作者无金库权限。`aethersky.bank.vip` 默认仅 OP。
- `settings` 允许修改说明、欢迎语和公开状态。通过档案改名也必须具有 `rename`。
- 启动时会校验权限键与父组的对应关系。如果同一权限键被改挂到其他父组，空岛服务会停止加载，避免已有权限位改变含义。恢复时请使用同版核心、扩展与备份。

## 快照与恢复

默认配置在 `plugins/AetherSky/config.yml`，使用 SQLite，默认保留 5 份岛屿快照。重置和删除前先等待多维快照完成。快照记录已追踪区块的方块、方块实体、群系、家、维度信息和可持久化实体的 Paper 快照。还原实体会生成新 UUID，外部插件保存的旧引用可能失效。旧快照没有实体段，无法找回当时的实体。地面掉落物、投射物、玩家与临时显示不参与实体恢复。账本、成员关系、玩家物品栏和扩展数据库不随世界回滚。重置会保留成员、成长和金库，重建主家。软删除后可由管理员用 `/asky undelete <岛屿UUID>` 恢复。若原成员已正式加入其他岛，唯一约束会阻止冲突恢复。`/asky purge <岛屿UUID>` 会永久清除软删除记录，务必先核对备份。

`/asky backup` 生成 `plugins/AetherSky/backups/<UUID>.sky.gz`，覆盖核心表、权限编号、模板和已注册的扩展表。完整灾备还要在停服后同时保存世界目录、经济账本和全部插件目录，包含 `snapshots/`、`blueprints/` 及玩法模板。

恢复前先停服并保留当前完整副本。在隔离副本中使用相同版本、相同扩展和表映射，把备份文件放入 `backups/`，在同目录创建 UTF-8 文本 `restore.request`，内容仅为备份文件名。启动时先保留恢复前数据库副本，文件名记录在 `before-restore.txt`。校验失败会回滚数据库事务。核对岛屿位置、权限、箱子、家、余额和扩展数据后再开放。

## 源码与复验

核心的 `api` 定义契约，`domain` 处理状态、网格和权限算法，`app` 组合运行时。配置、经济、索引、语言、玩家数据和数据库分别放在独立包中。扩展各自位于 `addons/<名称>`，共享服务在 AetherLib。分发包在 `Aether/build/distributions/` 生成。

从工作区根目录执行以下命令。

```powershell
node scripts/gen-index.mjs Aether
node scripts/guard/self-test.mjs
node scripts/aether-guard.mjs --profile v3-strict --root Aether
.\Aether\gradlew.bat -p Aether verifyAll :lib:aether-host:build :plugins:economy:app:build :plugins:sky:app:build :plugins:sky:distribution --console=plain
.\Aether\gradlew.bat -p Aether :lib:aether-benchmarks:verifyJmhBudgets --console=plain
```

上线前用两名非管理员分别检查建岛、角色限制、锁岛、付费传送、升级、死亡重生和跨维度返回。在测试副本上演练回滚与软删除恢复。真实客户端的表单、实体显示、光照与边界体验，实际 BlueMap、CraftEngine、任务提供方以及目标数据库和峰值负载，均需在部署环境验收。
