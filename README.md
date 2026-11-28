<p align="center">
  <img src="public/image/Mili/1787378660721.jpg" alt="LMili Logo" width="600">
</p>

<h1 align="center">LMili（米粒）</h1>

<p align="center">
  <strong>基于 Folia 的高性能 Minecraft 服务端核心：更纯粹的区域多线程体验，更多 API，更稳定</strong>
</p>

<p align="center">
  <a href="./README.md">中文</a> | <a href="./README_EN.md">English</a>
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Minecraft-26.2-green" alt="Minecraft 26.2">
  <img src="https://img.shields.io/badge/JDK-25+-orange" alt="JDK 25+">
  <img src="https://img.shields.io/badge/License-GPL--3.0-blue" alt="GPL-3.0">
</p>

---

## 项目简介

LMili 是一个基于 **Paper → Folia** fork 链的 Minecraft 服务端核心。项目目标是成为一个**纯粹的 Folia**：不引入生电/红石机制修改与客户端协议魔改，专注于在 Folia 区域多线程调度模型之上提供 **更多 API、稳定性修复与 bug 修复**，以及通用的性能优化。

**它同时提供两种可切换的产品身份**（`experiment.region_tick_pool.chunk-parallel-mode`）：

| 模式 | 身份 | 适合 |
|------|------|------|
| `serial` | 更省线程的 Folia（region 内 tick 语义与原版一致） | 红石 / 技术服 / 插件重度依赖时序 |
| `parallel`（默认） | region 内 chunk 并行 tick 的新服务端 | 高密度主世界的大型生存服 |

行为契约见 [保真契约矩阵](docs/FIDELITY_MATRIX.md)，性能验证方法见 [基准测试方法论](docs/BENCHMARK_METHODOLOGY.md)。

### 继承链

```
Minecraft（原版）
  └── Paper（服务端框架）
        └── Folia（区域多线程调度）
              └── LMili（本项目）
```

> LMili 现为直接基于 Folia 的服务端，包名 `fun.bm.mili.lmili`。

### Mili 与 LMili 的命名关系

本项目存在"Mili"与"LMili"两套命名，二者指向不同产品：

| 层面 | 名称 | 说明 |
|------|------|------|
| 品牌 / 产品名 | Mili | 用户面对的产品简称 |
| GitHub 仓库 | `MiliMCL/LMili` | 代码托管地址 |
| 服务端核心 JAR | `lmili-26.2-paperclip.jar` | 可运行的服务端产物 |
| Maven 发布坐标 | `io.github.xucy10:lmili-api:26.2-R0.1` | 插件开发引用坐标 |
| Gradle 模块 | `lmili-api` / `lmili-server` | 见 `settings.gradle.kts` |
| 公共 API 包 | `fun.bm.mili.api` | 插件开发 import 的包名 |
| 内部实现包 | `fun.bm.mili.lmili.*` | 服务端核心实现（调度器、配置等） |
| 配置文件 | `lmili_config.toml` | 服务端主配置文件 |

> **历史背景**：LMili 前身包含 Luminol 品牌代码。执行 rebrand 后，底层包名从 `me.earthme.luminol.*` 迁移至 `fun.bm.mili.lmili.*`。

---

## 插件开发文档

[插件开发文档](docs/LMili核心插件开发指南.md) · [统一调度 API](docs/UNIFIED_SCHEDULER_API.md) · [插件身份系统](docs/Plugin-Identity-System-zh.md)

---

## 核心特性

### 调度器：单一权威机制

LMili 的全部任务调度收敛于**唯一权威调度器** `MiliScheduler`（唯一实现 `MiliSchedulerImpl`，唯一持有者 `MiliSchedulerHolder`）——Folia 区域 tick 入口、DAG 节点路由、插件任务（`Mili.scheduler()` / Bukkit schedulers）、跨 region 转发都走同一条链：

- **唯一 work-stealing 协调器**：`WorkStealingCoordinator`（region 队列 + `ExecutionToken` 三因素所有权校验），region 独占执行
- **唯一 worker 池**：`execute/SchedulerWorker`（tick 模式下为 `MiliTickThread`），执行前强制 ownership 三因素验证
- **阻塞隔离**：`BlockingTaskIsolation` 专用平台线程池 + 信号量限流，防止 carrier pinning
- **受隔离的切片执行面**：region 内并行 chunk slice 由 `UnifiedRuntime`（`UnifiedRuntimeWorker` + `SliceWorkQueue`）承载——它**不是第二个调度器**，独立成池是为了避免「region tick 等 slice、slice 等 token」死锁；调度决策仍全部由权威调度器完成
- **上游委托壳**：Folia `TickRegionScheduler` 已掏空为纯委托（转调 `MiliTickRegionScheduler` → 权威调度器），无自有 worker；`LMiliRegionScheduler` 等三个 Bukkit 实现暂未接线（见代码内标注）

> 分析或排查调度行为时，直接读 `fun.bm.mili.lmili.thread.scheduler.SchedulingArchitecture`——它是调度架构的**单一权威说明**，其 `describe()` 输出当前进程的真实装配快照（谁在运行、线程名前缀、职责边界），供 `/lmili` 诊断、JMX 与 AI 分析消费。

### Parallel Simulation Runtime — 并行模拟运行时

从 Folia 并行 Tick 优化核心演进的并行模拟运行时。**P1（UnifiedRuntime）与 P4（RuntimeMetrics / 长尾诊断）已接入主链**，由 `RegionTickBootstrap` 装配、`experiment.region_tick_pool.use-unified-runtime` 控制（默认开启）。

#### P0: Tick Generation 生命周期（已接入）

- **状态机**：CREATED → RUNNING → DEADLINE_EXCEEDED → DRAINING → COMPLETED/CANCELLED
- **Generation ID 单调递增**：任务必须捕获创建时的 generation
- **Late Completion 隔离**：旧 generation 任务无法影响新 generation
- **超时 ≠ 任务停止**：cancel(true) 是 interrupt request 仅此而已
- **Draining 状态**：已进入 draining 的任务仍可完成，但新任务无法提交

#### P1: Unified Slice Runtime（已接入）

- **统一任务抽象** `RuntimeTask`：`RegionSliceTask` 为切片实现（状态机 + 终态回调），platform 模式经 `UnifiedRuntime.submit()` 走切片 worker 池
- **Work Stealing with SliceWorkQueue**：LIFO 本地执行 + FIFO 窃取
- **Deadline Scheduler**：`deadline = previousDeadline + tickIntervalNanos`，防止 Tick 漂移
- **Dynamic Slice Cost**：每 region 成本预测（EWMA）由实际 slice 执行时间持续校准
- **Adaptive Slicing**：目标 ~2-4ms estimated work per slice（非固定 chunks/slice）
- **Worker Utilization 可观测**：忙碌/空闲时间、窃取统计、队列深度追踪

#### P2: Dependency-aware Tick DAG（已接入）

- **Region 所有权系统**：每个对象必须有明确 Owner，非 Owner 线程不得直接修改 Region state（`RegionOwnership` 已被 TickDag 使用）
- **跨 Region 消息**：`RegionMailbox` 经 `RegionMailboxManager` 接入真实路径 —— `CrossRegionHelper` 的两个溢出点（总队列满 / 目标 region 队列满）改投邮箱而非丢弃，目标 region owner 线程在 tick 边界补投递；连续溢出超阈值才真正丢弃
- **并行冲突检测器**：`ConflictDetectorHolder` 装配并喂入真实信号 —— 迟到完成/失败、tick 超时，报告供 `/lmili debug` 与基准测试消费

#### P3: Entity Parallel Simulation（部分接入，安全边界内）

- **依赖图拓扑序**（已接入）：region 内实体按载具→乘客链拓扑排序后 tick（`entity-dependency-order`，同线程顺序重排；Kahn 环兜底回填）
- **Phase 引擎**：`EntitySimulator` 的依赖门控为真实实现；**跨线程 Phase 并行需要 Folia 线程注册与 NMS patch 支持**（实体 tick 依赖线程本地 region 数据），接入前不做宣称

#### P4: 运行时全指标（已接入）

- **RuntimeMetrics 全指标链**：TPS、MSPT、P50/P95/P99、Queue Size、Worker Utilization、Steal Count、Late Completion Count
- **真实 TPS 采样**：`RealTpsSampler` 由调度器**真实 tick 流**驱动（Folia 下无 Bukkit 全局调度器，传统采样恒返回 20.0 假值）
- **长尾 Tick 诊断**：soft=50ms / hard=250ms 预算，结构化事件（`/lmili debug longtail`）
- **出口**：控制面面板（`MetricsController.wireRuntimeMetrics`）+ JMX（`fun.bm.mili:type=SchedulerMetrics`）

### RegionTickPool — 独立 tick 调度增强

LMili 经典的架构创新。**完全移除 Folia 原有的 EDF 调度器**，用共享 worker 池 + 工作窃取替代"每区域独占一线程"。region 内并行模式由 `chunk-parallel-mode` 切换（serial / parallel，见保真契约矩阵）。

- **Virtual Thread 后端**：基于 JDK 25 虚拟线程，以同步风格编写异步逻辑
- **DAG 并行调度**：`DagExecutionEngine` 非阻塞回调驱动，`CompiledDag` 不可变编译后 DAG，`ConflictGraph` 稀疏冲突图替代 O(n²) 矩阵
- **真实 chunk tick 执行链**：`RegionTickExecutor` 注册表持有 DAG 执行体（`ModernDagTickExecutor`，无注册 system 时回退 `LMiliTickExecutor`），执行语义与上游串行路径对齐（单次 `tickChunk`，随机刻速率取 `tickRateManager`）
- **对象池复用**：`ExecutionContext` + `ObjectPool` ThreadLocal 池，热路径零分配

执行模式根据区域 chunk 数量自动选择：
- 小 region（chunk 数 < 阈值）：单线程同步执行（无调度开销）
- Virtual Thread 模式：chunks 拆分为 slices，每个 slice 一个 virtual thread 并行
- Platform Thread 模式：切片经 `UnifiedRuntime` work-stealing 池执行（region 亲和 + 窃取）

> 启用 RegionTickPool 后会自动禁用 RegionBalancer — 两者互不共存。

### Folia 稳定性修复

- **Region Load Monitor**：无锁滑动窗口统计区域 tick 耗时
- **真实 TPS 驱动的控制面**：压力判定 / 预算分配 / 实体限流读取 `RealTpsSampler` 的真实采样（见 P4）
- **Cross-Region Helper**：类型化跨区事件队列（实体伤害、方块通知等）
- **RegionTaskIdRegistry**：全局 UUID 注册中心，防止跨区块任务 ID 碰撞导致崩溃
- **全局实体计数器**：按区域聚合 mob 数量，避免 O(entities) 扫描
- **线程安全加固**：全局 `catch(Exception)` → `catch(Throwable)` 修复，防止 OOM/StackOverflow 等 Error 导致调度器线程静默死亡

### Bug 修复

大量针对 Folia 区域线程模型的修复，包括（但不限于）：

- 玩家重生位置修正、实体传送（跨区/末影珍珠/维度切换）一系列竞态修复
- 区域外寻路/拴绳/目标选择防护
- POI 更新延迟、区块重载检测、龙部件同步等修复
- RegionizedTaskQueue 并发引用修正
- `RegionizedWorldData` 空连接 NPE、已移除实体仍添加效果、`/save-all` 区域安全化

### 通用性能优化

来自 Gale / Lithium / Pufferfish / SparklyPaper / Kaiiju / Petal / Krypton / Leaves 等上游的通用优化（不涉及生电行为修改），例如：

- 噪声生成、AI 属性集合、大脑映射、准则映射等数据结构优化
- 实体移动零位移跳过、可变实体唤醒时长、canSee 检查优化
- 区块加载查找削减、投射物区块加载削减、寻路区域限制
- 网络与协议层优化、区块增量压缩
- 村民 lobotomize（发呆）优化、传感器工作削减
- 异步寻路、动态视距、实体数据脏追踪、CPU 亲和性、SIMD 优化

### API 扩展

在 Folia/Paper API 之上提供更多能力：

| API | 说明 |
|------|------|
| **统一调度 API** | region/位置感知调度（`Mili`、`Scheduler`、`EntityScheduler`、`UnifiedSchedulerAPI`）+ 插件延迟/周期任务（`Threading.scheduler`），全部汇入共享调度设施；配套安全门禁（`SchedulerSecurityManager`，审计模式）与插件线程监控 |
| **Tick Regions API** | 查询/操作 tick 区域的 API（`ThreadedRegionizer`、`ThreadedRegion`、`TickRegionData`、`RegionStats`） |
| **观测面** | 插件调度捕获（`PluginSchedulerCapture`）、指标注册表（`MetricsRegistry`）、长尾事件（`LongTailEvent`）、JMX（`JmxRegistrar`）、spark 桥（`SparkSamplerBridge`） |
| **ReplayMod 摄影师** | 创建 ReplayMod 摄影师实体进行录像，`Photographer` / `PhotographerManager` API |
| **Bytebuf API** | 面向插件的自定义数据包读写 API（Netty 风格，独立于 NMS） |
| **数据包事件** | `PacketInEvent` / `PacketOutEvent` 监听数据包收发，可取消 |
| **实体传送异步事件** | `EntityTeleportAsyncEvent`、`PreEntityPortalEvent`、`PostEntityPortalEvent`（传送完成后触发） |
| **传送门事件** | `PortalLocateEvent`（可修改目标）、`EndPlatformCreateEvent`（可取消，覆盖传送门与折跃门全部平台生成路径） |
| **玩家事件** | `PostPlayerRespawnEvent`、`PlayerOperationLimitEvent` |
| **Waypoint API** | 实体路径点追踪与恢复 API |
| **插件身份系统** | `PluginId` / `PluginIdentity` / 生命周期总线（`PluginLifecycleBus`）、插件事件总线（`PluginEventBus`）、i18n SPI（`LMili.i18n`） |

### 命令

| 命令 | 说明 |
|------|------|
| `/lmili control ...` | 运行时控制树（调度/预算/IO/压力面板，AdaptiveRuntime） |
| `/lmili config ...` / `/lmiconfig` | 配置查看与编辑 |
| `/lmibar ...` | 状态栏（TPS/Region/Memory Bar）开关 |
| `/tpsstability` | TPS 稳定器状态与开关（激活 `runtime/tps` 监控链） |
| `/miperf` / `/pluginid` / `/portal` / `/heatmap` | 性能采样 / 插件身份 / 传送门配对 / 热力图 |

---

## 快速开始

### 环境要求

| 依赖 | 版本 | 说明 |
|------|------|------|
| JDK | 25+ | 构建工具链（Mili 26.2 分支需要 Java 25，不是 JDK 21） |
| Git | 2.x | 需启用长路径支持（Windows） |

### 构建步骤

```bash
# 1. 克隆仓库
git clone https://github.com/MiliMCL/LMili
cd LMili

# 2. Windows 需启用长路径
git config --global core.longpaths true

# 3. 应用补丁（首次构建必须执行）
./gradlew applyAllPatches --no-configuration-cache --no-build-cache

# 4. 构建 Paperclip JAR
./gradlew :lmili-server:createPaperclipJar
```

构建产物位于 `lmili-server/build/libs/`：
- `lmili-26.2-paperclip.jar` — 可直接运行的 Paperclip JAR

### 运行测试

```bash
./gradlew :lmili-server:test :lmili-api:test
```

server 侧测试经 `*Test.class` / `*TestSuite.class` 双模式 include（JUnit Platform，`Slow` 标签默认排除）；api 侧 7 个身份系统测试常驻执行。

---

## API 使用

### Maven Central（正式版本）

**坐标：** `io.github.xucy10:lmili-api:26.2-R0.1`

#### Gradle (Kotlin DSL)

```kotlin
repositories {
    mavenCentral()
}

dependencies {
    compileOnly("io.github.xucy10:lmili-api:26.2-R0.1")
}
```

#### Gradle (Groovy)

```groovy
repositories {
    mavenCentral()
}

dependencies {
    compileOnly 'io.github.xucy10:lmili-api:26.2-R0.1'
}
```

#### Maven

```xml
<dependency>
    <groupId>io.github.xucy10</groupId>
    <artifactId>lmili-api</artifactId>
    <version>26.2-R0.1</version>
    <scope>provided</scope>
</dependency>
```

---

## 项目结构

```
Mili/
├── lmili-api/                  # Mili API 模块（插件开发者编译时依赖）
│   └── src/main/java/
│       ├── fun/bm/mili/api/         # 公共 API（统一调度、EntityScheduler、安全门禁）
│       ├── fun/bm/mili/lmili/api/   # 内部 API（区域查询、事件、身份系统、threading）
│       └── org/leavesmc/leaves/     # Bytebuf、Photographer、数据包事件
├── lmili-server/               # Mili 服务端核心（可运行产物）
│   ├── minecraft-patches/     # 补丁系统
│   │   └── merged-v3/         #   构建实际使用的合并补丁
│   ├── paper-patches/         # Paper API/Server 层补丁
│   └── src/main/java/fun/bm/mili/
│       ├── bridge/            #   区块-区域桥接（250ms 热度同步）
│       ├── chunk/             #   区块系统（异步处理、热度追踪、视距优化）
│       ├── command/           #   命令系统（/miperf、/portal、/heatmap、/tpsstability）
│       ├── config/            #   配置模块（TOML，纯 Java night-config 实现）
│       ├── metrics/           #   bStats 统计
│       ├── portal/            #   传送门管理（配对、原子写入、NPE 防护）
│       ├── utils/             #   工具类（并发数据结构、网络优化、内存管理）
│       ├── villager/          #   村民优化器（lobotomize + 智能补货）
│       └── lmili/             #   核心实现子树
│           ├── thread/        #     调度核心
│           │   ├── scheduler/   #     唯一权威调度器（MiliScheduler + SchedulingArchitecture）
│           │   │   ├── api/      #     公共接口（MiliScheduler、TaskHandle、RegionTask）
│           │   │   ├── execute/  #     执行组件（SchedulerWorker、WorkStealingCoordinator、BlockingTaskIsolation）
│           │   │   └── internal/ #     内部实现（ObjectPool、PerformanceMetrics、DiagnosticCollector）
│           │   ├── regiontick/  #     RegionTick 调度实现
│           │   │   ├── dag/       #     DAG 依赖图（SystemGraph、ConflictGraph、CompiledDag）
│           │   │   ├── executor/  #     执行器（DagExecutionEngine、ModernDagTickExecutor、LMiliTickExecutor）
│           │   │   └── suspend/   #     虚拟线程工厂
│           │   └── runtime/     #     切片执行与策略层（P0-P4）
│           │       ├── generation/ #   Tick Generation 生命周期
│           │       ├── ownership/  #   Region 所有权系统
│           │       ├── message/    #   跨 Region 消息与邮箱
│           │       ├── conflict/   #   并行冲突检测器
│           │       ├── metrics/    #   运行时指标收集
│           │       └── entity/     #   Entity 并行模拟
│           ├── runtime/       #     控制面（策略/预算/IO/压力状态机，无执行线程）
│           ├── coordinator/   #     中枢协调器（组件拓扑序启动 + 能力图）
│           ├── config/        #     ConfigManager + 50+ 配置模块
│           ├── observability/ #     观测面（Capture/JMX/Threading backend/长尾桥）
│           ├── commands/      #     /lmili 命令树（config/bar/control）
│           └── data/          #     区块存储格式（Linear V2）
├── folia-server/              # Folia 子模块（上游，不直接修改）
├── paper-server/              # Paper 服务器（补丁应用目标）
├── paper-api/                 # Paper API（补丁应用目标）
├── docs/                      # 文档
├── scripts/                   # 免 JVM 结构/符号检查器（8G 低内存主机）
├── build.gradle.kts           # 根构建脚本
└── gradle.properties          # 版本与上游 ref 配置
```

### 调度器架构（单一权威）

```
TickRegions.init()                                  ← Folia 启动
    └── new MiliTickRegionScheduler(tickThreads)
            └── MiliSchedulerHolder.getOrCreate()   ← 唯一权威调度器在此创建（单例）
                └── MiliSchedulerImpl
                      ├── WorkStealingCoordinator   ← 唯一 work-stealing（region 队列 + ExecutionToken）
                      ├── SchedulerWorker[]         ← 唯一权威 worker 池（tick 模式 = MiliTickThread）
                      ├── VirtualThreadPool         ← 延迟/阻塞辅助
                      └── BlockingTaskIsolation     ← 阻塞操作隔离

RegionTickBootstrap.init()                          ← TickRegions.start() 调用
    ├── RegionTickDispatcher.init()                 ← region 内 chunk/entity 切片调度
    │     └── ChunkTickDispatcher
    │           ├── serial / 虚拟线程 / platform 三模式
    │           └── RegionTickExecutor registry     ← slice 执行体（DAG → LMiliTickExecutor 回退）
    ├── MiliSchedulerHolder.get()                   ← 复用权威调度器（不新建）
    ├── dispatcher.attachScheduler(shared)          ← DAG 节点路由接入权威调度器
    ├── UnifiedRuntimeHolder.install()              ← 切片执行面（策略 + 度量 + 受隔离 worker 池）
    └── Mili.registerScheduler(adapter)             ← 公共 API 出口（Mili.scheduler()）

两条提交链：
  任务调度（权威）:  submit(RegionTask) → WorkStealingCoordinator → RegionQueue
                     → SchedulerWorker（ExecutionToken 三因素所有权校验）→ 执行
  切片执行（隔离）:  UnifiedRuntime.submit(RuntimeTask) → SliceWorkQueue（LIFO/窃取）
                     → UnifiedRuntimeWorker（不做调度决策，仅执行已切片工作）
```

> 全部组件角色、线程名前缀与运行时状态见 `SchedulingArchitecture.describe()`。

---

## 配置系统

Mili 提供 TOML 配置文件（纯 Java night-config 解析实现）：

| 文件 | 包路径 | 说明 |
|------|--------|------|
| `lmili_config.toml` | `fun.bm.mili.config.modules` | 主配置，涵盖功能开关、实验功能、修复与优化开关 |

配置分类：

| 类别 | 说明 | 代表模块 |
|------|------|----------|
| `function` | 游戏机制与实用功能 | `LanguageConfig`、`TpsBarConfig`、`RegionBarConfig`、`MembarConfig`、`ReplayAPIConfig`、`BytebufProtocolConfig`、`VillagerTradeConfig`、`TechnicalSurvivalModeConfig`、`RedStoneConfig`、`PlayerHeatmapConfig`、`PerformanceMonitorConfig`、`ContainerExpansionConfig`、`AsyncKeepaliveConfig`、`SecureSeedConfig`、`RegionFormatConfig`、`PortalRateLimiterConfig`、`TripwireBehaviorConfig` |
| `experiment` | 并发功能 | `RegionTickPoolConfig`、`RegionBalancerConfig`、`CrossRegionHelperConfig`、`GlobalEntitiesCounter`、`EntityDamageSourceTraceConfig`、`DisableEntityCatchConfig`、`DisableAsyncCatcherConfig` |
| `optimizations` | 性能优化 | `NetworkOptimizerConfig`、`ChunkSystemConfig`、`VillagerOptimizerConfig`、`AsyncPathfindingConfig`、`DynamicViewDistanceConfig`、`EntityDirtyTrackingConfig`、`EntityDensityHeatmapConfig`、`ChunkDeltaCompressionConfig`、`CrossDimensionTeleportQueueConfig`、`CpuAffinityConfig`、`SIMDConfig`、`LeavesSleepingBlockEntityConfig`、`ProjectileChunkReduceConfig`、`PetalReduceSensorWorkConfig`、`OptimizedDragonRespawnConfig`、`LobotomizeVillageConfig`、`KaiijuEntityLimiterConfig`、`GaleVariableEntityWakeupConfig`、`EntityGoalSelectorInactiveTickConfig`、`AsyncProtocolChangeConfig`、`TPSStabilityConfig` |
| `fixes` | 崩溃/行为修复 | `CollisionBehaviorConfig`、`PortalLinkFixConfig`、`VanillaRandomSourceConfig`、`UnsafeTeleportationConfig`、`PreventIncorrectTeleportAsyncConfig`、`PathfindingFixesConfig`、`POIRangeFixes`、`LongCommandSupportConfig`、`ItemMultitaskConfig`、`ForceCleanupEntityBrainMemoryConfig`、`FoliaEntityMovingFixConfig` |
| `misc` | 杂项 | `AutoUpdateConfig`、`BStatsConfig`、`ServerModNameConfig`、`FoliaWatchdogConfig`、`UsernameCheckConfig`、`SentryConfig`、`SavePortalTicketsConfig`、`PublickeyVerifyConfig`、`PaperPacketLimiterConfig`、`InorderChatConfig`、`DisableWarningConfig`、`OldMCConfig`、`LeavesPacketEventConfig`、`DisableCheckConfig` |
| `unsupported` | 不支持的配置 | `DisableCheckForFoliaSupported` |

---

## 补丁系统

LMili 使用 **Hyacinthusweight**（基于 paperweight）补丁系统管理多层 fork：

| 目录 | 数量 | 说明 |
|------|------|------|
| `minecraft-patches/merged-v3/` | 31 | **构建实际使用的补丁**（5 个功能域合并补丁 + 26 个定向修复补丁） |
| `minecraft-patches/sources/` / `resources/` | — | 补丁系统辅助目录 |

**5 个功能域合并补丁：**

| 补丁文件 | 功能域 |
|---------|--------|
| `01-rebrand-consolidated.patch` | 品牌重命名（Luminol → Mili） |
| `02-config-system-consolidated.patch` | 配置系统 |
| `03-entity-optimizations-consolidated.patch` | 实体优化与调度器替换 |
| `04-chunk-region-consolidated.patch` | 区块与区域 |
| `06-misc-consolidated.patch` | 杂项 |

**26 个定向修复补丁**（`07`–`33`，每个针对一类 Folia 区域线程模型缺陷）：传送竞态（玩家重生/末影珍珠/跨维度）、跨线程实体访问防护、区域外寻路/AI 防护、锁竞争、客户端不同步、村民传送异常、事件补齐（`33-fire-missing-events.patch`：`PostEntityPortalEvent` / `EndPlatformCreateEvent` 触发点）等。完整清单见 `minecraft-patches/merged-v3/` 目录。

### 补丁工作流

1. 在 `lmili-server/src/minecraft/java/` 中修改代码
2. 提交变更：`git commit -m "描述"`
3. 重建补丁：`./gradlew :lmili-server:rebuildAllServerPatches`
4. 提交补丁文件并推送

修改 `lmili-server/src/minecraft/java/` 下的生成文件会被 `applyAllPatches` 覆盖，必须通过补丁文件持久化。

详细流程见 [贡献指南](docs/CONTRIBUTING.md) 和 [补丁维护指南](docs/PATCH_MAINTENANCE_GUIDE.md)。

---

## 贡献

欢迎 Pull Requests 与 Issue！请先阅读：

- [贡献指南（中文）](docs/CONTRIBUTING.md) | [Contributing (EN)](docs/CONTRIBUTING_EN.md)
- 报告问题时请提供完整日志、环境信息与复现步骤

---

## 相关链接

| 项目 | 链接 |
|------|------|
| Folia（直接上游） | https://github.com/PaperMC/Folia |
| Paper | https://github.com/PaperMC/Paper |
| Luminol（多数代码移植出处） | https://github.com/LuminolMC/Luminol 已删库 |

---

## 社区

<!-- [Discord](https://discord.com/invite/BSa67dbvVf)  -->

QQ 群：（待添加）

## 感谢

感谢所有贡献者与赞助方对项目的持续支持。若项目对您有帮助，请在 GitHub 上给我们一个 star

## 许可证

本项目遵循 GPL-3.0 许可证。
