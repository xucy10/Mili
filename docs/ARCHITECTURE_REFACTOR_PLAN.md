# Mili 顶层架构重构方案（ver/26.2 · 生电 × 性能）

> 基线：分支 `ver/26.2` @ `ced3087e`（本地 = origin）。LMili 基座化实验线 `dev/lmili/mili26.2` 已封存（分支保留，不再作为主基座）。
> 目标：以 **Minecraft 生电玩法可用性** 与 **性能（TPS / MSPT / 内存 / 启动时间）** 为并列最高优先级，重构顶层架构。
> 本文档只做方案，不动代码；实施按第 3 节分批进行，每批独立可编译、可回滚。

## 0. 执行进度（2026-12-20）

| 批次 | 状态 | 说明 |
|---|---|---|
| 基线建立 | ✅ | `applyAllPatches` + `compileJava` 通过（修复 paperweight 版本清单缓存后） |
| 双包合并 | ✅ | luminol 98 类 + luminol-api 16 类并入 `fun.bm.mili.*`；配置域收敛 + 旧 toml 迁移；62 补丁 206 处引用同步 |
| Batch 0 | ✅ | 死代码清理（旧剔除实现 8 文件）、`scripts/check_build_refs.py` CI 护栏、历史文档时效声明 |
| Batch 1 | ✅ | `fun/bm/mili/executor/MiliExecutor`（io/compute/scheduled/dedicated），约 25 处自建线程收编 |
| Batch 3（生电） | 🟡 大部分 | `farm/FarmToggles` 门控；补丁 `0125`（挤压伤害/末影水晶/蜜蜂冷却）、`0127`（POI 重试延迟）→ TSM 6/7 项生效（TNT 一项在本基线无对象）；补丁 `0126`/`0128`/`0129`/`0130` 接通 TechMC 的漏斗降频、矿车 behaviour 跳过、物品合并距离、珍珠 owner 缓存、发射器/投掷器触发限速；余 4 项按稳定性例外保留预留 API（详见 [FARM_TOGGLES.md](FARM_TOGGLES.md)） |
| Batch 2 | ✅ | CIS 收编收尾：删除与自驱循环重复的 `onServerTick()`；`onRegionUnload` 标注为预留（Folia 26.2 无逐 region 卸载回调，停服由 `MiliSchedulerImpl.shutdown()` 统一清理）；确认 LagRemover 已是「全局扫描 + 区域派发」两段式 |
| Batch 4（死代码部分） | ✅ | 删除无调用者且违规的 `AsyncChunkProcessor`（自建线程 `world.getChunkAt`）、`lophine-patches/`、`TechnicalMCOptimizer` 死引用 |
| Batch 1 补漏 | ✅ | `SmartRegionManager`、`Recorder` 纳入统一执行器 |
| Batch 4（结构性） | ✅ | VillagerOptimizer 模块化（580→384 行，事件/补货拆出）；chunk 维护管线化（`ChunkPhase`/`ChunkPhaseContext` + 三阶段，单阶段失败隔离） |
| Batch 5 | 🟡 部分 | utils 包重组（42 类归入 performance/network/entity/region/player/portal/chunk/misc 八个子包）；`mili-api` 删除从未生成的 `folia-api` srcDir 死引用；CI 护栏扩展 srcDir 存在性检查 |

**验证状态（2026-12-20 收口）**：
- `:mili-server:compileJava --rerun-tasks` **BUILD SUCCESSFUL**；全部 **165** 个补丁 hunk 校验通过；CI 护栏（patchesDir + srcDir）全绿。
- **补丁链重放已闭环**：本机跑不了完整 `applyAllPatches`（vineflower 反编译 JVM native OOM），改用等价的反向回放校验——把当前生成树（= 正序应用后的最终态）倒序执行 `git apply -R`，全部干净回退即证明正序链可应用。结果：NMS **129/129**、框架 **24/24**、API **12/12**。
- 复现工具：[scripts/verify_patch_replay.py](../scripts/verify_patch_replay.py)，`python3 scripts/verify_patch_replay.py --preset all`（只读树的副本，不碰工作区；副本留在 `.tmp-replay/` 由使用者自行删除）。
- 剩余未验证：CI 实跑与真实服务端启动/联机（本机内存不足以起服）。

---

## 1. 现状盘点（全部经 file:line 核实）

### 1.1 模块与产物

| 模块 | 作用 | 备注 |
|---|---|---|
| `mili-api` | 对外 API：org.leavesmc.leaves 的 bot/photographer/bytebuf/event | 另有 12 个 api 补丁 |
| `mili-server` | 服务端核心：优化栈 + 生电功能 + 协议兼容 | 124 个 NMS 补丁、24 个框架补丁 |
| `mili-rust` | JNI 原生加速（实体剔除、frustum、TOML） | 符号与 `RustBridge.java` 一一对应，健康 |
| `folia-server` | Folia 上游 submodule（`.gitmodules` 唯一条目） | 指针 `57f643f1` |

### 1.2 运行时自举链（当前唯一生产入口）

```
ServerLevel.tick(...)                      [补丁 0111 挂钩]
 ├─ CrossRegionHelper.onRegionTick(data)   （配置门控）
 └─ FoliaSchedulerAdapter.onRegionTick(data)
      └─ 首个 region tick → MiliOptimizations.init(plugin)   （CAS 幂等）
```

- `MiliOptimizations.init`：`mili-server/src/main/java/fun/bm/mili/MiliOptimizations.java:77`
- 初始化顺序：scheduler(FoliaSchedulerAdapter:93) → LagRemover(:97) → VillagerOptimizer(:100) → MiliChunkSystem(:105) → ChunkRegionBridge(:111) → RegionBalancer/SmartRegionManager(:113-115) → NetworkOptimizer(:119) → TechnicalMCOptimizer(:124) → DynamicViewDistance(:132) → IoThreadKeepalive(:140)
- 每模块独立 `initModule` 兜底（:66），单模块失败不再拖垮全栈；shutdown 幂等且对称（:148-189）

### 1.3 子系统规模与状态

| 子系统 | 位置 | 规模 | 状态 |
|---|---|---|---|
| VillagerOptimizer | `fun/bm/mili/villager/` | 580 行，单类 Listener | 生效，未模块化 |
| MiliSchedulerImpl / scheduler 包 | `fun/bm/mili/scheduler/` | 562 行 + 29 类 | **半休眠**：EntityScheduler 零引用，仅 RegionBalancer/AsyncPathfinder/CrossRegionHelper 局部使用 |
| AsyncPathfinder | `utils/` | 437 行 | 仅配置 + 命令触及 |
| CrossRegionHelper | `utils/` | 460 行 | 生效（region tick 派发） |
| SmartRegionManager / RegionBalancer | `utils/` | 363 / 357 行 | 生效，静态单例 |
| IoThreadKeepalive | `network/` | 337 行 | 生效 |
| LagRemover | `utils/` | 334 行 | 生效；**全局线程遍历实体** |
| MiliChunkSystem | `chunk/` | 197 行 | 生效；自建线程池直接 `world.getChunkAt` |
| TechnicalMCOptimizer | `utils/` | 168 行 | **除 init/shutdown 日志外零引用（死代码）** |
| dev/tr7zw/entityculling、com/logisticscraft/occlusionculling | 顶层包 | 208 / 729 行 | **已被 Rust 版取代**，无外部引用 |
| lophine-patches | `mili-server/lophine-patches/` | 1 个补丁 | 游离，构建零引用 |

### 1.4 问题清单

**P0 — 线程模型与 Folia 区域语义摩擦**
- 自建线程散落 18 处：`ChunkRegionBridge:29`、`MiliMetrics:45`、`MiliChunkSystem:47`、`AutoBackupManager:54`、`AsyncKeepaliveManager:47`、`AdaptiveTPSManager:30`、`MemoryOptimizer:46`、`RegionTaskIdRegistry:78`、`SmartRegionManager:40`、`ServerI18nUtil:75`、`CrossRegionHelper:172`、`MiliSchedulerImpl:87`、`WorkerRuntime:106` 等。
- `LagRemover:270-296` 在全局线程遍历 `Bukkit.getWorlds()+getEntities()` 并移除实体（经 entity scheduler 派发，但遍历本身全局）。
- `AsyncChunkProcessor:83` 在自建 `Mili-ChunkWorker` 上直接 `world.getChunkAt`（preloadArea 无调用者）。

**P1 — 生电链路断裂**
- `TechnicalSurvivalModeConfig`（TSM）声明约 10 项原版行为开关，实际只有 3 处挂钩（刷怪计数 `NaturalSpawner.java:93`、漏斗冷却 `HopperBlockEntity.java:346,419`，均来自补丁 0118）。其余开关**有配置、无实现方**。
- `TechnicalMCOptimizer`（生电优化器）零引用，生电优化名存实亡。
- 红石兼容补丁分散在 `0103-0110`、`0117`，无统一行为契约文档（哪个行为被改、默认开没开、影响哪些机器）。

**P1 — 结构性**
- 静态上帝类：VillagerOptimizer(580)、MiliSchedulerImpl(562)、AsyncPathfinder(437)、CrossRegionHelper(460)。
- 双包并存：`fun.bm.mili.*`（~150 类）与 `me.earthme.luminol.*`（~206 类）；配置"一管理器两包"（`ConfigManager.java:23-26`），9 组跨包同名类。
- `mili-api/build.gradle.kts:111-114` srcDir 依赖 `../paper-api`、`../folia-api`、`../luminol-api`；前两者靠生成（`paper-api` 被 gitignore），链路脆弱。
- `mili-server/folia-patches` 幽灵目录（build.gradle.kts:76 引用但不存在；真实 NMS 补丁由 paperweight 派生的 minecraft patchDir 应用，注释已说明是故意惰性）。

**P2 — 治理**
- CI 无一致性护栏（`consistency.yml` 不存在）；`COMPONENT_COUPLING_PLAN.md` 是 2026-09-26 基线，部分结论已过时（其 P0-2.1 已被 build.gradle.kts 注释与 0111 补丁推翻）。

---

## 2. 目标架构

### 2.1 分层

```
┌─────────────────────────────────────────────────────────────┐
│ 补丁层                                                       │
│   minecraft-patches(124, NMS) / paper-patches(24, 框架) /     │
│   mili-api/paper-patches(12)                                │
├─────────────────────────────────────────────────────────────┤
│ API 层  mili-api                                            │
│   调度 / 协议(bytebuf·event) / bot·photographer / 事件        │
├─────────────────────────────────────────────────────────────┤
│ 核心运行时层（mili-server/core）                              │
│   bootstrap：唯一自举点（首 region tick）+ 生命周期/关闭钩子   │
│   runtime ：tick 预算与削峰 · 区域负载均衡 · 统一后台执行器     │
│   world   ：区块生命周期/热度 · 视距 · 跨区派发                │
├─────────────────────────────────────────────────────────────┤
│ 功能层                                                      │
│   生电：原版行为开关(TSM) · 红石兼容 · 农场治理(实体上限/漏斗/ │
│         刷怪) · 村民 · Carpet/协议兼容                        │
│   性能：LagRemover · 网络/keepalive · Rust 加速 · 剔除         │
├─────────────────────────────────────────────────────────────┤
│ 数据层：config(分域 TOML) · metrics                          │
└─────────────────────────────────────────────────────────────┘
```

### 2.2 五个架构决策

**D1 一个自举点**：保持 `MiliOptimizations.init` 在首个 region tick（已实现）。所有子系统必须经它启停；禁止再出现第二个隐藏入口。新增子系统 = 在 init/shutdown 里各加一行 + 独立 try-catch。

**D2 一个后台执行器（MiliExecutor）**：把 18 处自建线程收编为统一设施——统一命名（`Mili-*`）、统一异常处理、统一 shutdown  draining、可配置（平台单线程 / 虚拟线程 / 复用 region 线程）。规则：
- 区域相关操作一律经 `TickRegionScheduler` 派发，不允许在自建线程直接碰世界；
- 自建线程只做**无世界状态**的工作（压缩、IO、统计、网络）；
- 需要遍历世界的（LagRemover、区块扫描）改为「全局线程采样 → 逐 region 派发执行」两段式。

**D3 配置可证伪**：每个配置字段必须有读取方，每个生电开关必须有「生效探针」（日志或指标）。CI 静态检查：config 字段 ↔ 代码引用双向核对，杜绝"有开关无实现"。

**D4 生电与性能同构**：每个性能优化声明它保护的生电场景；每个生电功能声明它的性能开关。典型场景矩阵（验收用例）：

| 生电场景 | 依赖子系统 | 性能保护手段 |
|---|---|---|
| 刷怪塔 | Kaiiju 实体上限(0043)、刷怪计数(TSM)、LagRemover | 实体上限削峰、清理调度避开 tick |
| 村民交易站 | VillagerOptimizer、POI 延迟(0064) | lobotomize 降 AI 开销、周期任务预算 |
| 红石机器 | 0117 重构、0105/0106 更新顺序 | tick 预算内跳过低优先级随机刻 |
| 物品收集 | 漏斗冷却(TSM)、0069 睡眠方块 | 减少方块实体唤醒 |
| 经验农场 | 0086 刷怪附近玩家、实体挤压(0036) | 上限 + 剔除(Rust) |

**D5 死代码清零**：休眠/被取代的实现直接删除（TechnicalMCOptimizer、tr7zw+logisticscraft 旧剔除、lophine-patches、`mili-server/folia-patches` 幽灵引用），不保留"以防万一"的副本。删除前用全仓 grep + 补丁 grep 双重确认零引用。

### 2.3 包与目录规划

```
fun/bm/mili/
├── core/            # bootstrap、runtime、executor、tick 预算
├── world/           # chunk 管线、region 负载、视距、跨区
├── farm/            # 生电：TSM、农场治理（实体/漏斗/刷怪）、村民
├── redstone/        # 红石兼容契约（补丁索引 + 行为文档 + 开关）
├── net/             # 网络、keepalive
├── cull/            # Rust 剔除接线（替代 tr7zw/logisticscraft）
├── compat/          # Carpet/协议/假人适配
├── config/          # 分域配置（保留 fun.bm.mili.config，收敛 luminol 域）
└── util/            # 仅保留真正通用的小工具
```

`me.earthme.luminol.*`：冻结新增，存量按「被引用即迁移」逐步并入 `fun.bm.mili.*`；配置两域最终收敛为一域（迁移期保持双读）。

---

## 3. 分批实施计划

> 每批独立提交、独立验证；验证基线 = `applyAllPatches` + `compileJava`（低配机限 `-Xmx1400m --no-daemon`），如实机条件允许再加 paperclip 启动冒烟。

### Batch 0 — 止血与清理（低风险，先做）
- 删死代码：`TechnicalMCOptimizer`（+ 其 config）、`dev/tr7zw/entityculling`、`com/logisticscraft/occlusionculling`、`lophine-patches/`。
- 修 `mili-server/folia-patches` 幽灵引用（build.gradle.kts:76）：删除该 patchDir 注册或指向真实目录，保留"故意惰性"的注释说明。
- CI 新增一致性护栏：config 字段有读取方、补丁目录存在性、孤儿类检测。
- 文档口径：更新 `COMPONENT_COUPLING_PLAN.md` 为当前基线索引（或标注历史文档）。
- 验证：编译 + `applyAllPatches` 重放 + CI 脚本。

### Batch 1 — 统一执行器
- 新增 `core/MiliExecutor`（工厂 + 命名 + 异常Handler + shutdown drain）。
- 迁移清单（18 处）逐项改为 `MiliExecutor`；自建线程只保留无世界状态工作。
- `MiliOptimizations.shutdown` 增加 executor 关闭顺序（先停提交，再 drain）。
- 验证：编译 + 单测（executor 生命周期）+ 启动日志核对线程名。

### Batch 2 — tick 与区域运行时可观测/削峰
- LagRemover 两段化：全局采样 → 按 region 派发移除；清理避开 tick 峰值（预算）。
- `FoliaSchedulerAdapter` 补齐 onServerTick/onRegionUnload 的调用链或删除空壳（当前无调用者）。
- RegionBalancer/SmartRegionManager 收敛为单一 `RegionGovernor`（合并重复的 region 评分逻辑），补 tick/mspt 指标输出。
- 验证：编译 + 单元测试（评分/预算逻辑）+ 实机（可选）看 mspt 曲线。

### Batch 3 — 生电链路重做（本轮重点）
- TSM 重做：`TechnicalSurvivalModeConfig` 每个字段指定实现方与生效探针；无实现的字段要么补齐（优先刷怪/漏斗/蜜蜂/拥挤伤害），要么删除并记录原因。
- 农场治理归一：实体上限(Kaiiju)、实体挤压、刷怪计数、漏斗冷却归入 `farm/` 一个模块 + 一份文档契约。
- 红石兼容契约：为 0103-0110/0117 建 `redstone/` 索引，写明每个行为改动 + 默认状态 + 相关配置键。
- VillagerOptimizer 模块化（EventHandler / AIController / RestockProcessor，公共 API 不变）。
- 验证：编译 + 补丁重放 + 生电场景冒烟（有实机条件时）。

### Batch 4 — 性能模块收口
- MiliChunkSystem 管线化（ChunkPipeline/Phase），AsyncChunkProcessor 改为经 executor + 区域校验。
- 网络/keepalive、DynamicViewDistance、IoThreadKeepalive 接入统一指标。
- Rust 剔除链路核查（EntityCullHelper 接线完整性）。
- 验证：编译 + 微基准（剔除批量路径）+ 实机（可选）。

### Batch 5 — API 与构建链
- `mili-api` 上游 srcDir 链路修复（paper-api/folia-api 生成或改坐标）。
- 双包收敛第一批（高价值 luminol 类迁移）。
- 构建三件套（build.gradle.kts/.base/.patch）对齐检查纳入 CI。
- 验证：`publishYaml` 流程 + 编译。

---

## 4. 验证策略

- **本机约束**：8GB 低配机；Gradle 限堆 `-Xmx1400m --no-daemon --no-configuration-cache`；JDK temurin-25。重型构建前先查空闲内存。
- **每批必做**：`applyAllPatches` 全量重放 + `compileJava` + 补丁静态校验（`scripts/check_patch_hunks.py`）。
- **CI 护栏**（Batch 0 起）：补丁目录存在性、config↔代码双向核对、孤儿类检测、jar 内 `fun/bm/mili` 类计数冒烟（沿用现有 build.yml 手法）。
- **性能基线**：spark 剖面方法论（参考 dev 线 `BENCHMARK_METHODOLOGY.md` 思路），以「场景矩阵」用例采集 TPS/MSPT/内存；不在本机虚构数字。

---

## 5. 既有文档计划的适用性

| 文档 | 适用性 |
|---|---|
| `COMPONENT_COUPLING_PLAN.md` | 部分过时：P0-2.1 已被 build.gradle.kts 注释 + 0111 补丁解决；Phase 2 遗留（Folia 化）正是本方案 Batch 1/2 的内容 |
| dev 线 `REFACTOR_PLAN_Chunk_Pipeline.md` | 适用（对象 MiliChunkSystem 存在），思路并入 Batch 4 |
| dev 线 `REFACTOR_PLAN_Villager_Modular.md` | 适用，并入 Batch 3 |
| dev 线 `REFACTOR_PLAN_Utils_Reorg.md` | 适用，并入 Batch 4/5 包规划 |
| dev 线 `REFACTOR_PLAN_Dispatcher_Split.md` / `_Layer2_3.md` | **不适用**：对象是 LMili 的 RegionTickDispatcher/DAG/VirtualThreadScheduler，本分支无此架构 |

---

## 6. 开放问题（需拍板）

1. **luminol 双包**：建议「冻结新增 + 渐进迁移」（Batch 5 起步），不做一次性大合并。是否接受？
2. **CIS scheduler 包**（29 类，半休眠）：删除并让 RegionBalancer/CrossRegionHelper 直接走 Folia 调度，还是收编为正式运行时？建议前者。
3. **TSM 无实现开关**：补齐实现（生电优先）还是删除配置项？建议补齐核心 4-5 项，其余删除并记录。
4. **实机验证条件**：本机是否具备 paperclip 起服条件（内存/端口）？没有则以编译 + CI 为准，实机由你在部署端做。
