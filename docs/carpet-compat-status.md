## Carpet / 协议兼容状态

本文档汇总 Mili 当前实现或映射的 Carpet 规则与 TIS/AMS 扩展。用作快速兼容性参考。

> 最近一次全量核对：2026-12-26（分支 `ver/26.2`）。核对方式见文末「核对方法」，结论均基于代码检索而非记忆。
> 本轮已接线 `farmlandTrampledDisabled` / `preventEndSpikeRespawn`（改动在源码仓库提交后由 `rebuildMinecraftFeaturePatches` 导出为 feature 补丁，编号随每次 rebuild 变化），清理 4 处冗余死转发，并新增 CI 护栏 `scripts/check_carpet_config_refs.sh`。

状态标记：
- **Mapped**：行为已由 Mili 现有实现接管，开关可改变行为
- **Equivalent**：行为在运行时**始终存在**（上游/Paper/Moonrise 已默认生效），规则只是兼容声明，开关不改变行为
- **Pending**：配置项与协议广播**已暴露**，但尚无任何行为实现（缺口）
- **Removed**：有意不提供该行为（本轮核对后无此类条目）

---

### Carpet 核心规则

| 规则 | 状态 | 说明 |
|------|------|------|
| `language` | Mapped | 转发到 `LanguageConfig.lang`，由 `MiliI18n` / `ServerI18nUtil` 消费 |
| `commandTick` | Equivalent | `/tick` 命令由补丁无条件提供（含权限/冻结子开关）；`commandTick` 本身无行为消费者 |
| `creativeNoClip` | Mapped | 转发到 `CreativeFlyNoClipConfig.enabled`（3 处挂点） |
| `placementRotationFix` | Mapped | `BlockInput` 放置方向改用身体主旋转（此前文档误标 Removed） |
| `explosionNoBlockDamage` | Mapped | `ServerExplosion` 路径（此前文档误标 Removed） |
| `xpNoCooldown` | Mapped | `ExperienceOrb` / `Player.takeXpDelay`（4 处挂点，此前文档误标 Removed） |
| `commandFunction` | Mapped | 转发到 `CommandConfig.function`（`/function` 命令注册开关） |
| `commandScoreboard` | Mapped | 转发到 `CommandConfig.scoreboard` |
| `commandSaveAll` | Mapped | `SaveAllUtil` 区域安全 `/save-all` |

### Carpet TIS 扩展

| 规则 | 状态 | 说明 |
|------|------|------|
| `yeetUpdateSuppressionCrash` | Mapped | 与 AMS 项合并到 `mergedUpdateSuppressionCrashEnabled()`，NMS 侧 21 处引用 |
| `amsUpdateSuppressionCrashFix` | Mapped | 同上（两者任一开启即生效） |
| `instantBlockUpdaterReintroduced` | Mapped | 转发到 `RedStoneConfig.instantBlockUpdater` → `RegionizedWorldData.neighborUpdater` |
| `dustTrapdoorReintroduced` | Mapped | 补丁直读 `GeneralCompatConfig.dustTrapdoorReintroduced`（8 处） |
| `shulkerBoxCCEReintroduced` | Mapped | 转发到 `RedStoneConfig.cce` → `ShulkerBoxBlock` |
| `optimizedDragonRespawn` | Mapped | `EnderDragonFight.findExitPortal` 重定向 + 另一处挂点 |
| `totallyNoBlockUpdate` | Mapped | `Level` / `LevelChunk` 邻居与形状更新短路（此前文档误标 Removed） |
| `tntDupingFix` | Mapped | 活塞/ TNT 路径开关（此前文档误标 Removed） |
| `microTiming` | Equivalent | Folia/Moonrise 内置区域性能分析器，规则仅为兼容标志 |
| `fastRedstoneDust` | Mapped | `RedStoneWireBlock` 等 Alternate Current 后端（15 处引用） |
| `lagFreeSpawning` | Mapped | `NaturalSpawner` + `LagFreeSpawningCompatHelper`（刷怪塔关键路径） |
| `observerNoDetection` | Mapped | `ObserverBlock` 检测脉冲开关 |
| `interactionUpdates` | Mapped | 玩家交互产生的方块更新抑制（`InteractionUpdateCompatHelper` + 配置） |
| `antiSpamDisabled` | Mapped | 聊天/创造丢弃刷屏限制旁路 |
| `blockPlacementIgnoreEntity` | Mapped | 创造放置跳过实体碰撞检查 |
| `creativeOpenContainerForcibly` | Mapped | 强制开启被阻挡的箱子/末影箱/潜影盒 |
| `creativeNoItemCooldown` | Mapped | `ServerItemCooldowns` 跳过创造冷却 |
| `powerfulExpMending` | Mapped | 经验修复扩展到全物品栏 |
| `clientSettingsLostOnRespawnFix` | Mapped | 重生后恢复客户端设置 |
| `sensibleEnderman` | Mapped | 末影人仅拾取南瓜/西瓜 |
| `entityInstantDeathRemoval` | Mapped | 死亡实体移除延迟 20 → 1 刻 |
| `shulkerGolem` | Mapped | 雕刻南瓜在潜影盒上召唤潜影贝 |
| `yeetOutOfOrderChatKick` | Mapped | 忽略乱序安全聊天链检查 |
| `tntPrimerMomentumRemoved` | Mapped | 移除新点燃 TNT 的水平动量 |
| `tntIgnoreRedstoneSignal` | Mapped | 自动点燃判定忽略红石信号 |
| `tntFuseDuration` | Mapped | 经 `normalizedTntFuseDuration()` 覆盖引信时长 |
| `tickCommandPermission` | Mapped | 经 `normalizedTickCommandPermission()` 覆盖 `/tick` 权限等级 |
| `tickFreezeCommandToggleable` | Mapped | `/tick freeze` 可切换回运行 |
| `simpleInGameCalculator` | Mapped | `CarpetCalculatorCompatHelper.handleChat` |
| `syncServerMsptMetricsData` | Mapped | TISCM 通道广播 MSPT |
| `tiscmNetworkProtocol` | Mapped | `tiscm:network/v1` 握手/广播 |
| `optimizedTNTHighPriority` | Equivalent | 服务端爆炸路径优化始终携带，规则仅为兼容标志 |

### Carpet Org / AMS 扩展

| 规则 | 状态 | 说明 |
|------|------|------|
| `hopperNoItemCost` | Mapped | `HopperBlockEntity` 羊毛漏斗技巧（此前文档误标 Removed） |
| `creativeOneHitKill` | Mapped | `Player` 一击必杀路径（此前文档误标 Removed） |
| `fakePlayerAutoReplenishmentFormShulkerBox` | Mapped | 假玩家从潜影盒补充 |
| `betterCraftableBoneBlock` | Mapped | 兼容配方，`RecipeManager.reinjectCompatRecipes()` 热重载注入 |
| `betterCraftableDispenser` | Mapped | 同上 |
| `carpetAlwaysSetDefault` | Equivalent | 加载器预写默认值的兼容标志，无运行时行为 |
| `ctrlQCraftingFix` | Equivalent | 上游菜单已修复，规则仅为兼容标志 |
| `farmlandTrampledDisabled` | Mapped | `FarmlandBlock#fallOn` 实体踩踏路径早返回；干旱/无法存活路径不受影响 |
| `preventEndSpikeRespawn` | Mapped | `DragonRespawnStage.SUMMONING_PILLARS` 跳过柱子重建 |
| `optimizedFastEntityMovement` | Equivalent | Moonrise/Paper 始终启用，规则仅为兼容标志 |
| `optimizedHardHitBoxEntityCollision` | Equivalent | 同上 |

### Mili 扩展规则

| 规则 | 状态 | 说明 |
|------|------|------|
| `commandBot` | Mapped | 启用假人命令 |
| `commandPlayer` | Mapped | Carpet 风格假人命令入口 |
| `fakePlayerResident` | Mapped | 转发到 `FakeplayerConfig.canResident` |
| `openFakePlayerInventory` | Mapped | 转发到 `FakeplayerConfig.canOpenInventory` |
| `fakePlayerLimit` | Mapped | 对应 `FakeplayerConfig.limit` |
| `fakePlayerPrefix` | Mapped | 对应 `FakeplayerConfig.prefix` |
| `fakePlayerTicksLikeRealPlayer` | Mapped | 假人 tick 模式（网络/实体列表） |
| `fakePlayerAutoReplaceTool` / `fakePlayerAutoFish` / `fakePlayerReloadAction` | Mapped | 假人动作系统 |

### 客户端协议兼容

| 协议 | 状态 | 实现 |
|------|------|------|
| Carpet HUD | Mapped | `CarpetLoggerProtocol`：TPS/mobcaps/counter，defaultLoggers 订阅 |
| TISCM | Mapped | `fun/bm/mili/protocol/tiscm/`，`tiscm:network/v1` MSPT 广播 |
| XaeroMap | Mapped | `XaeroMapProtocol` |
| Jade | Mapped | `org/leavesmc/leaves/protocol/jade/` |
| Syncmatica | Mapped | `LitematicaEasyPlaceProtocol` + `syncmatica/` |
| Servux | Mapped | `servux/`（含 `PacketSplitter`） |
| REI | Mapped | `rei/` |
| BBOR | Mapped | `BBORProtocol` |
| AppleSkin | Mapped | `AppleSkinProtocol` |
| Alternative Block Placement | Mapped | `CarpetAlternativeBlockPlacement` + `CarpetAlternativeBlockPlacement` 配置 |

---

### 4. 已补齐的缺口（2026-12-26）

两条曾经「只广播、无实现」的规则已接线，配置现在真实生效：

| 规则 | 行为 | 挂点 | 补丁 |
|---|---|---|---|
| `farmlandTrampledDisabled` | 实体踩踏不再把耕地变成泥土；干旱/无法存活路径不受影响 | `FarmlandBlock#fallOn` → `turnToDirt(entity, ...)` 之前早返回 | feature 补丁（提交导出） |
| `preventEndSpikeRespawn` | 龙复活跳过黑曜石柱的清除+重建；水晶光束与复活流程照常推进 | `DragonRespawnStage.SUMMONING_PILLARS` 的 endOfBeam 分支早返回 | feature 补丁（提交导出） |

### 5. 冗余转发（已清理，2026-12-26）

`CarpetCompatSync.applyGeneralRules()` 曾把若干规则赋值给**没有读取方**的历史目标字段；真正的实现在 NMS 补丁里直读 `GeneralCompatConfig`。这些死转发已删除，并在原处注明去向，避免读者误以为旧配置键有效：

| 已删除的赋值 | 原目标字段 | 真正的实现 |
|---|---|---|
| `ams/yeetUpdateSuppressionCrashFix = ...` | `UpdateSuppressionCrashFixConfig.enabled` | NMS 直读 `mergedUpdateSuppressionCrashEnabled()` |
| `dustTrapdoorReintroduced = ...` | `experiment.RedStoneConfig.redstoneIgnoreUpwardsUpdate` | 补丁直读 `GeneralCompatConfig`（8 处） |
| `commandTick = ...` | `CommandConfig.tick` | `/tick` 由补丁无条件注册；规则转入协议白名单 |
| `optimizedDragonRespawn = ...` | `OptimizedDragonRespawnConfig.optimizedRespawn` | `EnderDragonFight` 补丁直读 |

保留的有效转发：`language`→`LanguageConfig.lang`、`creativeNoClip`→`CreativeFlyNoClipConfig.enabled`、`shulkerBoxCCEReintroduced`→`RedStoneConfig.cce`、`instantBlockUpdaterReintroduced`→`RedStoneConfig.instantBlockUpdater`，以及 counter / fake-player 两组。

---

### 6. 核对方法

```bash
# 某条规则是否有实现挂点（示例：farmlandTrampledDisabled）
grep -rn --include=*.java --include=*.patch "farmlandTrampledDisabled" mili-server

# 统计某个配置类的字段被全仓引用次数（含 main/java、生成树、补丁）
grep -rho "GeneralCompatConfig\.[A-Za-z_][A-Za-z0-9_]*" \
  mili-server/src/main/java mili-server/src/minecraft/java \
  mili-server/minecraft-patches mili-server/paper-patches | sort | uniq -c | sort -k2
```

- 规则值变更由 `CarpetCompatSync.apply()` 统一处理：写配置 → 注册协议规则（`registerProtocolRules`）→ 按需重注入兼容配方。
- 协议规则表每次 `apply()` 前 `clear()`，因此配置重载后客户端拿到的始终是最新值。
- CI 护栏：每个配置字段必须有真实读取方，或列入 `scripts/carpet_protocol_only_allowlist.txt`：

```bash
bash scripts/check_carpet_config_refs.sh
```

---

### 7. 2026-12-26 P0/P1 批次（已落地并通过回放校验）

P0+P1 候选全部处理完毕：9 条接线生效，1 条经核实为「上游已内置」改作协议标志。补丁：
P0/P1 批次与 `/bot gui` 一并落在同一个源码提交里，由 rebuild 导出为单个 feature 补丁（末位编号随 rebuild 变化）；`/lifetime`
与 `/xcounter` 及其余辅助类位于框架层，无 NMS 补丁。

| 规则 | 作用 | 挂点 / 实现 |
|---|---|---|
| `explosionNoEntityInfluence` | 爆炸不影响任何实体 | `ServerExplosion#hurtEntities()` 早返回 |
| `leaderZombieSpawnWithMaxHealthDisabled` | 领头僵尸不再获得最大生命加成/回血（保留增援概率与破门） | `Zombie` 的 leader 分支条件化（26.1+ 适用） |
| `breedingCooldownDisabled` | 移除繁殖冷却 | `AgeableMob#setAge` 正年龄归零（覆盖动物/狐狸/海龟/村民） |
| `entityMomentumLoss` | false 时载入不丢弃 >10m/gt 动量 | `Entity` NBT 读取处条件化 |
| `itemEntitySkipMovementDisabled` | 物品实体恢复每 gt 运算移动 | `ItemEntity` 跳帧条件取反 |
| `minecartTakePassengerMinVelocity` | 矿车载客最低速度阈值（0=总能载，NaN=永不载） | 新版 `NewMinecartBehavior#pickupEntities` 与旧版 `OldMinecartBehavior#pushAndPickupEntities` 统一走 `GeneralCompatConfig#minecartCanTakePassenger` |
| `naturalSpawningUse13Heightmap` + `Extra` | 自然刷怪 Y 上限改用 1.13「最高遮光方块」，Extra 忽略活塞/粘液块/蜂蜜块 | `NaturalSpawner#getRandomPosWithin` 调 `NaturalSpawningUse13HeightmapCompatHelper` |
| `chunkTickSpeed` | 区块刻频率倍率（0 禁用雷电/冰霜/随机刻） | `ServerChunkCache` 的 tickSpeed 缩放 + 雷电循环次数 |
| `hopperXpCounters` | 羊毛漏斗吸收经验球并统计 | `HopperBlockEntity` 计数分支 + `XpCounter` + `/xcounter` + `xcounter` logger |
| `commandLifeTime` + `lifeTimeTrackerConsidersMobcap` | 存活时间追踪与 `/lifetime` 摘要 | `LifeTimeTracker`（监听 `EntityRemoveEvent`，读实体自身 `tickCount` 聚合，内存只随实体类型数增长） |

**与上游的已知差异**（如实记录）：

- `entityBrainMemoryUnfreedFix`：查证 26.2 上游 `LivingEntity#remove()` 已调用 `brain.clearMemories()`
  （1.19.4-pre3 起的原生修复），本基线无可接对象，因此仅保留协议标志（见允许清单）。
- `commandLifeTime` 为**精简聚合版**：只输出按实体类型的 count/平均/最大/最小，没有移植 TIS 的
  分位数分布、进行中的逐实体跟踪与 lifetime logger。如需完整语义可后续单独排期。

**运行时注册**：`/lifetime`、`/xcounter` 命令与存活时间监听器统一由
`GeneralCompatConfig#ensureRuntimeHooks()` 幂等注册——配置加载可能早于 PluginManager，故
`MiliOptimizations.init()` 会再兜底一次（与 IoThreadKeepalive 同款处理）；`/lifetime` 取实体
句柄用 `CraftEntity#getHandle()`，不依赖仓库内无先例的 API。

**验证**：补丁链全量反向+正向回放（135/135）干净，重放结果与工作树逐文件一致；配置护栏
（`scripts/check_carpet_config_refs.sh`）阴/阳双向验证通过，并已接入 CI。新增 main/java 类引用
的外部 API（`RootNode`/`CommandContext#getSender`/`hasPermission`、`EntityRemoveEvent`、
`CraftEntity#getHandle`、`MinecraftServer.getServer()`、`overworld().getGameTime()`）均已在仓库既有
代码中有相同用法。**未验证**：本机磁盘不足，无法跑 `compileJava` 与实机启动。
