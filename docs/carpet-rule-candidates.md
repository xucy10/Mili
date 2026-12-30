# Carpet / TIS 生电规则移植候选清单

> 目标：为「移植更多 Carpet 生电功能」提供可拍板的候选池。
> 来源：TIS-Addition 官方文档 <https://carpet.tis.world/zh-Hans/docs/rules>（2026-12-26 抓取）。
> ⚠️ 官方页面单次抓取会被截断，本次完整覆盖了 **a–n** 段；**o–z** 段未逐条核对，且部分规则带版本生效条件（如 `fortressNetherBricksPackSpawningFix` 仅在 `[1.18.2, 1.21.5)`）。
> **实施任何一条前必须**：核对上游当前源码/版本条件 + 在 26.2 NMS 里确认挂点存在，再按补丁流程落地。避免重演「规则暴露但无对象」的情况。

已映射集合（约 50+ 条）见 [carpet-compat-status.md](carpet-compat-status.md)，本清单只列**尚未映射**的候选。

> **实施状态（2026-12-26）**：P0 与 P1 已全部处理完毕——9 条接线生效，`entityBrainMemoryUnfreedFix`
> 经核实上游已内置（改协议标志），`commandLifeTime` 为精简聚合版。详见
> [carpet-compat-status.md](carpet-compat-status.md) 第 7 节。下方 P0/P1 表格保留作为原始候选记录。

## P0 — 生电服刚需，低争议

| 规则 | 类型 | 作用 | 备注 |
|---|---|---|---|
| `entityBrainMemoryUnfreedFix` | boolean | 修复 MC-260605：生物移除后大脑记忆未释放导致的内存泄漏 | 大量生物流的生电服稳定性收益，纯修复 |
| `commandLifeTime` + `lifeTimeTrackerConsidersMobcap` | String + boolean | `/lifetime` 追踪生物存活时间，刷怪塔调试标配；后者控制是否忽略不占 mobcap 的生物 | 两条配套，文档默认开启 |
| `explosionNoEntityInfluence` | boolean | 爆炸不影响实体（伤害/加速） | 与已有 `explosionNoBlockDamage` 配套，保护 TNT 机器 |
| `leaderZombieSpawnWithMaxHealthDisabled` | boolean | 领头僵尸以默认 20 血生成（还原 <26.1） | **26.2 适用**，僵尸农场/袭击相关 |

## P1 — 机制与农场实用

| 规则 | 类型 | 作用 |
|---|---|---|
| `chunkTickSpeed` | int | 每 gt 每区块的区块刻频率（0=禁用）；影响作物、雷电、结冰 |
| `breedingCooldownDisabled` | boolean | 移除所有生物繁殖冷却 |
| `hopperXpCounters` | boolean | 漏斗计数器统计经验球（配套 `/xcounter`、经验农场） |
| `entityMomentumLoss` | boolean(false) | 关闭实体从磁盘载入时 >10m/gt 的轴向动量丢失 |
| `naturalSpawningUse13Heightmap` + `...Extra` | boolean | 自然刷怪改用 1.13 风格高度图，还原旧刷怪塔设计 |
| `minecartTakePassengerMinVelocity` | double | 矿车搭载乘客所需最低速度（0=像船一样） |
| `itemEntitySkipMovementDisabled` | boolean | 移除物品实体每 4gt 跳移动，恢复每 gt 运算 |

## P2 — 改变平衡或机制，需产品决策

| 规则 | 类型 | 作用 | 顾虑 |
|---|---|---|---|
| `dispenserNoItemCost` / `dropperNoItemCost` | boolean | 发射器/投掷器不消耗物品 | 复制向，影响生电服经济 |
| `moveableReinforcedDeepslate` | boolean | 强化深板岩可被活塞推动 | 末地门/黑曜石机制 |
| `flattenTriangularDistribution` | boolean(>=1.19) | 三角分布改均匀分布 | 影响所有随机机制 |
| `instantCommandBlock` | boolean | 命令方块瞬时执行 | 改变时序 |
| `entityPathNavigationStuckDetectionUseRealTimeReintroduced` | boolean(>=1.19.3) | 寻路卡住检测改用真实时间 | 实验性，可用于做「卡顿检测机」 |
| `fluidDestructionDisabled` | boolean | 流体不再冲毁方块 | 保护电路，但改变原版行为 |

## P3 — 命令 / 观测 / 网络（锦上添花）

`commandRaid`、`commandRemoveEntity`、`commandRaycast`、`commandRefresh`、`commandSleep`、
`enchantCommandNoRestriction`、`fillCommandModeEnhance`（softreplace）、
`fakePlayerNamePrefix` / `fakePlayerNameSuffix` / `fakePlayerRemoteSpawning`、
`entityTrackerDistance` / `entityTrackerInterval`、`blockEventPacketRange` / `explosionPacketRange`、
`mobcapsDisplayIgnoreMisc`、`HUDLoggerUpdateInterval`、`loggerMovement`、
`failSoftBlockStateParsing`（跨版本 schematic 容错，对 Syncmatica/Litematica 实用）。

## 建议实施顺序

1. 先做 P0 四条（改动小、语义清晰、无平衡争议）。
2. P1 按服主反馈挑选。
3. P2 需逐条确认是否愿意引入该行为变化。
4. P3 随时可补。

每条落地流程：确认挂点 → 改生成树 → 生成补丁 → `bash scripts/check_carpet_config_refs.sh` 必须通过 → 反向回放校验。
