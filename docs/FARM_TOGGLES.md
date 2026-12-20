# Mili 生电（技术性生存）行为契约

> 面向生电服/技术服：本文档定义「生电开关」每一项**实际改变了什么**、默认状态、以及在哪里生效。
> 所有 NMS 挂钩统一走 `fun.bm.mili.farm.FarmToggles`，补丁只调用它，不直接读配置类。

---

## 1. TSM 总开关

配置：`mili_config.toml` → `[function.technical-survival-mode]`

| 键 | 默认 | 说明 |
|---|---|---|
| `enabled` | `false` | 总开关：启用后绕过下列 Paper 限制，恢复对机器友好的原版行为 |
| `disable-entity-cramming-damage` | `true` | TSM 启用时是否禁用挤压伤害；若你的经验农场依赖挤压伤害，设为 `false` |

---

## 2. 已接线项

| 行为 | NMS 挂点 | 接线方式 | 补丁 |
|---|---|---|---|
| 怪物生成计数 | `NaturalSpawner` | 忽略 `entities.spawning.countAllMobsForSpawning` 限制 | `0118` |
| 漏斗满仓冷却 | `HopperBlockEntity`（两处） | 忽略 `hopper.cooldownWhenFull` | `0118` |
| 实体挤压伤害 | `LivingEntity#pushEntities` 附近 | TSM 且子开关开启时跳过 cramming 伤害 | `0125` |
| 末影水晶无敌修复 | `EndCrystal#aiStep` 前的修复块 | TSM 启用时不执行 `fixInvulnerableEndCrystalExploit`（保留可利用的无敌水晶） | `0125` |
| 蜜蜂释放失败冷却 | `BeehiveBlockEntity#tick` | TSM 启用时忽略 `cooldownFailedBeehiveReleases` | `0125` |
| 卡住实体 POI 重试延迟 | `AcquirePoi` 的重试计时 | TSM 启用时忽略 `entities.behavior.stuckEntityPoiRetryDelay`（卡住后立即重试寻路） | `0127` |

**语义约定**：除挤压伤害（显式子开关）外，其余各项统一为「TSM 启用 = 该 Paper 限制失效」。
若你的服需要其中某项保持 Paper 行为，把对应行从补丁中移除即可，或反馈给我们加子开关。

---

## 3. 未接线项（已知缺口）

| 行为 | 状态 | 说明 |
|---|---|---|
| TNT 每刻最大刻数 | **确认不存在** | 26.2 NMS 全量检索后，Paper 与本分支在 TNT 路径只有 `fixes.tntEntityHeightNerf`（高度 nerf）和 `fixes.preventTntFromMovingInWater`（水中推动修复），没有"每刻最大刻数"这类限制读取点。TSM 配置注释里的这一条在本基线下没有可绕过的对象 |

其余各项均已接线（见第 2 节），TSM 的 7 项中 6 项生效。

---

## 4. 生电优化器（`optimizations.technical-mc-optimizer`）

`TechnicalMCOptimizer` 提供一组针对大型机器的开关。接线状态：

| 开关 | 状态 | 挂点 / 说明 |
|---|---|---|
| `hopper-tick-rate` | **已接**（`0126`） | `HopperBlockEntity.pushItemsTick` 开头按速率跳过 |
| `dispenser-tick-rate` | **已接**（`0130`） | `DispenserBlock#dispenseFrom` / `DropperBlock#dispenseFrom` 入口按速率跳过（发射器/投掷器无周期 tick，触发路径即挂点） |
| `minecart-tick-optimization` | **已接**（`0128`） | `AbstractMinecart#tick`：空载且无乘客时跳过 behaviour tick（物理仍在） |
| `item-entity-merge-optimization` / `max-item-merge-distance` | **已接**（`0128`） | `ItemEntity#mergeWithNeighbours` 增加配置距离判定；关闭时返回 true，原版合并不变 |
| `pearl-cannon-optimization` / `pearl-owner-refresh-ticks` | **已接**（`0129`） | `ThrownEnderpearl` owner 解析缓存（默认 5 tick 刷新一次） |
| `string-duper-optimization` | 预留 API | 查证：`LeashFenceKnotEntity` **没有 tick**（方法仅 `defineSynchedData`/`recalculateBoundingBox`/`shouldRenderAtSqrDistance`/`dropItem`/`interact`/`notifyLeasheeRemoved`），没有任何每 tick 开销可跳过；接任何"跳过"都无对象可跳 |
| `chunk-tick-entity-limit` | 预留 API | 消费点是 `ServerLevel.java:947` 的 `forEachTickingEntity(...)`——它是**区域级**遍历，而配置语义是**区块级**限额，粒度不匹配；按区块计数需在热路径加 Map，开销抵消收益 |
| `piston-update-batch` | 预留 API | `batchPistonUpdate` 的契约是"返回 true = 调用方跳过本次处理"，即**丢弃一次活塞动作**；没有"合并不丢失"的实现路径，必然影响机器时序 |
| `dragon-killer-optimization` | 预留 API | 查证：`EnderDragon#aiStep` 中唯一实体扫描位于 `random.nextInt(10) == 0` 块内（`EnderDragon.java:391`），本已降频；其余为每 tick 必要逻辑，无可安全缓存的重复计算 |

其余四项（string / chunkLimit / piston / dragon）的**方法实现与配置全部保留**，仅未接 NMS 挂点；`enabled=false`（默认）时均无任何影响。以上均为逐项查证后的结论：不存在"既保持行为不变又有收益"的实现方式，因此不接。

---

## 5. 与性能的边界

- 生电开关只影响**机器行为**，不引入新的线程或调度路径。
- 性能侧由 RegionBalancer/SmartRegionManager、LagRemover、实体上限（Kaiiju）、Rust 剔除负责；两者通过 `ARCHITECTURE_REFACTOR_PLAN.md` 的场景矩阵对应（刷怪塔↔实体上限、村民站↔lobotomize、红石机器↔更新顺序）。
