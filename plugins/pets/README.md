# AetherPets

[默认配置](app/src/main/resources/config.yml) · [服务契约](api/src/main/java/com/aether/pets/api/PetService.java) · [活动宠物](api/src/main/java/com/aether/pets/api/ActivePet.java) · [动作扩展](api/src/main/java/com/aether/pets/api/PetAction.java)

## 持久化

安装同一次构建的 AetherLib、AetherPets 和 AetherEconomy。停服备份配置与数据库，使用新配置启动。Pets 默认创建三张独立业务表。原表保留，不自动查询、导入或迁移。Economy 的账户与历史继续使用原账本。

```yaml
database:
  type: sqlite
  file: "data/pets.db"
  tables:
    users: aether_pet_profiles
    equipment: aether_pet_loadouts
    operations: aether_pet_transfers
```

| 配置 | 记录 |
| --- | --- |
| `users` | 玩家偏好、选择、模式和昵称 |
| `equipment` | 玩家 UUID、完整宠物 ID、槽位、物品、材质和实扣凭据 |
| `operations` | 操作 ID、物品、归属状态、异常来源及管理员裁决 |

SQLite、MariaDB、PostgreSQL 共用以上三个键。表名长度 1 至 38，首字符为英文字母，后续可用英文字母、数字和下划线。禁止大小写折叠后重名、未知键、`sqlite_` 前缀及共享迁移表 `aether_schema_migrations`。同库隔离时同时设置三张独立表名。只修改一张会继续共用另外两张。每组表由单一服务器写入，启动恢复会冻结未确认操作。

数据库配置、表名或命令注册变更需要重启。表名只是引用，改名不会复制原记录。上线前确认选择了正确的数据库，使用新表时玩家从默认值开始。

## 装备核对

默认 `COSMETIC` 不扣物品。启用 `PHYSICAL` 后，实际扣除过的每件物品按穿戴时的记录返还。关闭穿戴或切换创造模式不改变已取得的权益。下表使用默认别名。

| 命令 | 用途 |
| --- | --- |
| `/pet equip clear [槽位]` | 卸下当前宠物指定槽位或全部装备。非法槽位拒绝执行。 |
| `/pet equip recover <宠物ID>` | 按完整存档键卸装，包括已删模板、撤权模板和非当前宠物。 |
| `/pet equip claim` | 领取待返还实物。背包满时保留权益，每次最多处理 50 条。 |
| `/pet admin equip recover <在线玩家> <宠物ID>` | 管理员在目标玩家线程代为卸装。 |
| `/pet admin transfers list [页码]` | 查看操作摘要，冻结优先，每页 50 条。处理期间列表可能移动，裁决前按 ID 复核。 |
| `/pet admin transfers detail <操作UUID>` | 查看玩家、槽位、物品、状态和裁决记录。 |
| `/pet admin transfers refund <操作UUID>` | 已核实物品未归还，转为待领取。 |
| `/pet admin transfers settle <操作UUID>` | 已核实物品在玩家手中或已完成，结案，不再发放。 |

背包和数据库无法跨进程原子提交。遇到 `FROZEN` 时，先核实操作前后背包、装备和审计记录。未确定归属前保持冻结。每次裁决只接受一次状态转换。

## 扩展和线程

- 从共享服务中心取得 `PetService`。选择及启用状态变更返回 `CompletableFuture<Boolean>`。读取 `ActivePet.snapshot()` 和播放动作都等待异步结果，禁止在实体线程或分片内阻塞等待。
- `PetAction.Factory` 每次创建独立实例。动作在主人所属分片推进。调用方以 `STARTED` 判断启动成功，并处理拒绝、取消、过期和失败。操作背包、玩家或世界前必须切回对应线程。
- 通过 `registerAppearance`、`registerAction`、`registerInteraction` 安装扩展，注册句柄交由插件资源作用域回收。外观工厂仅在内容编译时运行，变更注册后重新加载内容。
- 显式个人模式优先于模板设置，其次使用全局默认。选宠即显示，清空昵称隐藏名牌。`/pet action test <实体类型>` 默认预览该物种专属动作，支持指定动作或 `all`。
- 本地变量始终注册，外部占位符导出由配置控制。无效配置不会替换上次可用的内容。
