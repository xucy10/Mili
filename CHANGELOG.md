# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### 两种产品身份（核心）

- **`chunk-parallel-mode` 模式开关**（`experiment.region_tick_pool`）：`serial` = region 内 tick 语义与 Folia 原版一致（更省线程的 Folia）；`parallel`（默认）= region 内 chunk 切片并行。行为契约见 `docs/FIDELITY_MATRIX.md`。

### P1/P4 统一运行时接入（完成装配）

- `UnifiedRuntime` 正式接入主链：新增 `UnifiedRuntimeHolder` 装配点与 `RegionSliceTask`（`RuntimeTask` 切片实现，状态机 + 终态回调）；platform 模式 slices 经 `UnifiedRuntime.submit()` 走 work-stealing worker 池
- 自适应切片接入每 region 成本预测：`calculateSlicePlan` / `recordSliceExecution` 形成 EWMA 学习闭环（region 销毁时同步清理预测器）
- P4 指标链接通：`RuntimeMetrics` 实例化并喂入 region tick 计时；经 `RuntimeMetricsAdapter` 暴露 worker 利用率/窃取统计（JMX `fun.bm.mili:type=SchedulerMetrics`）；`MetricsController.wireRuntimeMetrics` 接入控制面面板
- 长尾 Tick 诊断（§12）上线：`DiagnosticsHolder` 装配 `LongTailTickDiagnostics`（soft=50ms / hard=250ms），慢 tick 结构化事件可查询
- 修复 `UnifiedRuntime.shutdown()` 的 SLF4J `{:.1f}` 占位符错误（Python 风格格式串，末尾参数永远打不出）

### P2/P3 接入（跨区邮箱 / 冲突检测 / 实体依赖图）

- **跨区邮箱**：新增 `RegionMailboxManager`，`RegionMailbox`/`CrossRegionMessage` 接入真实路径 —— `CrossRegionHelper` 的两个溢出点（总队列满、目标 region 队列满）改投邮箱而非直接丢弃，目标 region owner 线程在 tick 边界补投递；同一事件最多补投 2 次（防无限弹跳），邮箱容量上限 1024
- **冲突检测**：新增 `ConflictDetectorHolder`，喂入真实信号 —— 迟到完成/失败（`RegionTickContext` LATE_GENERATION）、platform tick 超时（`ChunkTickDispatcher`）；被动记录，零行为影响
- **实体依赖图**：region 内实体按载具→乘客链拓扑排序后 tick（`entity-dependency-order`，默认开，仅同线程顺序重排）；Kahn 环（互相骑乘）兜底回填，不丢实体
- **Phase 引擎补齐**：`EntitySimulator.dependenciesSatisfied` 从恒真占位改为真实依赖门控（完成阶段记录 + 前置阶段校验）；跨线程 Phase 并行需 Folia 线程注册 + NMS patch，诚实标注边界

### Tick barrier 正确性

- 修复 `RegionTickWorker` / `ChunkTickDispatcher` 的 **double-arrive**：`catch(failSlice)` 后 `finally` 再 `arriveSlice` 会使同一 generation 被登记两次，barrier 在 slice 仍在执行时提前放行（下一 tick 与上一轮并发写 chunk）
- region 内并行丢弃 slice 时登记 barrier 到达（`RegionTickWorker.submit`），消除 4s 超时停顿；worker 关闭/退出时 drain 残留 slice；`submit` 增加关闭守卫
- 新增可观测计数：`slicesDropped`（溢出丢弃）/ `slicesAbandoned`（关闭放弃）

### 调度器 API

- `scheduleDelayed`（region 区域调度）延迟到期后才提交任务，并返回**可取消句柄**（`DelayedRegionSubmission`，两阶段取消）
- `PluginSchedulerImpl.schedule(Callable, delay, unit)` 走真实延迟路径（此前 delay 被忽略、立即执行）
- 周期任务 `active` 计数改为 per-handle 释放（此前实例字段共享，仅第一次 cancel 生效）
- `VirtualThreadPool` 新增 `schedule(Callable, delay, unit)` 与 `isShutdown()`

### 村民优化

- 修复补货单位错误：配置为毫秒却按游戏刻比较（默认 540000 被当作 7.5 小时）；换算为刻并加下限保护
- 间隔计时改用单调 `getGameTime()`（新增 PDC 键 `mili_last_restock_tick`），不再受 `/time set`、`advance_time=false`、睡眠跳时影响；跨天判定保留世界时钟

### 配置系统

- 修复 `beforeFinalLoad` 按 `@ConfigInfo` 字段数重复注册（每模块执行 N 次）的问题，改为模块级注册一次；`finalizeLoadConfig` 释放 `pendingBeforeFinalLoad`
- 修复 `/milibar toggle` 非 UUID 输入的未捕获异常与重复提示

### 文档与工具

- 新增 `docs/FIDELITY_MATRIX.md`（保真契约矩阵）与 `docs/BENCHMARK_METHODOLOGY.md`（基准测试方法论）
- 新增 `scripts/benchmark.py` 基准驱动（三变体编排 / 日志采样 / CSV+JSON 汇总）
- README 与实际对齐：补丁数（merged-v3 实为 30）、移除不存在的 `use-new-scheduler` 灰度开关描述、P0–P4 各层接入状态如实标注

## [26.2-R0.1] - 2026-08-20

### 第一个正式版本发布 🎉

Mili 是基于 Paper → Folia fork 链的 Minecraft 服务端核心，专注于在 Folia 区域多线程调度模型之上提供稳定性修复、bug 修复、通用性能优化以及更多 API。

### 核心架构

- **RegionTickPool 调度增强**: 将 Folia "每区域独占一线程" 的模型替换为共享 worker 池 + 优先级调度，显著减少大量空闲 region 时的 CPU 占用
  - Virtual Thread 后端：基于 JDK 25 虚拟线程，以同步风格编写异步逻辑
  - DAG 并行调度：非阻塞回调驱动，稀疏冲突图替代 O(n²) 矩阵
  - Work-Stealing 负载均衡：全局工作窃取，自动平衡各 region 负载
  - 阻塞操作隔离：专用平台线程池 + 信号量限流，防止 carrier pinning
  - 对象池复用：ThreadLocal 池实现热路径零分配
  - 渐进式迁移：通过桥接器灰度切换新旧调度路径

### Folia 稳定性修复

- **Region Balancer**: 共享线程池 + 优先级队列替代 Folia 每区域独占线程，动态负载均衡
- **Region Load Monitor**: 无锁滑动窗口统计区域 tick 耗时
- **Adaptive TPS Manager**: 根据实时负载动态调整 TPS
- **Cross-Region Helper**: 类型化跨区事件队列（实体伤害、方块通知等）
- **RegionTaskIdRegistry**: 全局 UUID 注册中心，防止跨区块任务 ID 碰撞导致崩溃
- **全局实体计数器**: 按区域聚合 mob 数量，避免 O(entities) 扫描
- **线程安全加固**: 全局 `catch(Exception)` → `catch(Throwable)` 修复，防止 OOM/StackOverflow 等 Error 导致调度器线程静默死亡

### Bug 修复

- 玩家重生位置修正
- 实体传送（跨区/末影珍珠/维度切换）一系列竞态修复
- 区域外寻路/拴绳/目标选择防护
- POI 更新延迟、区块重载检测、龙部件同步等修复
- RegionizedTaskQueue 并发引用修正
- RegionizedWorldData 空连接 NPE 修复
- 已移除实体仍添加效果问题修复
- /save-all 区域安全化

### 通用性能优化

来自 Gale / Lithium / Pufferfish / SparklyPaper / Kaiiju / Petal / Krypton / Leaves 等上游的通用优化：

- 噪声生成、AI 属性集合、大脑映射、准则映射等数据结构优化
- 实体移动零位移跳过、可变实体唤醒时长、canSee 检查优化
- 区块加载查找削减、投射物区块加载削减、寻路区域限制
- 网络与协议层优化、区块增量压缩
- 村民 lobotomize（发呆）优化、传感器工作削减
- 异步寻路、动态视距、实体数据脏追踪、CPU 亲和性、SIMD 优化

### API 扩展

- **Mili 调度器 API**: 挂起式调度器（Mili、Scheduler、EntityScheduler、EntityTaskContext），支持 awaitCrossRegion 跨区挂起
- **Tick Regions API**: 查询/操作 tick 区域的 API（ThreadedRegionizer、ThreadedRegion、TickRegionData、RegionStats）
- **ReplayMod 摄影师**: 创建 ReplayMod 摄影师实体进行录像
- **Bytebuf API**: 面向插件的自定义数据包读写 API
- **数据包事件**: PacketInEvent / PacketOutEvent 监听数据包收发
- **实体传送异步事件**: EntityTeleportAsyncEvent、PreEntityPortalEvent、PostEntityPortalEvent
- **传送门事件**: PortalLocateEvent、EndPlatformCreateEvent
- **玩家事件**: PostPlayerRespawnEvent、PlayerOperationLimitEvent
- **Waypoint API**: 实体路径点追踪与恢复 API

### 配置系统

- TOML 配置文件（纯 Java night-config 解析实现）
- 50+ 配置模块，分为 function / experiment / optimizations / fixes / misc 五大类别
- 运行时可通过 /lmiconfig 命令动态修改配置

### Maven 发布

API 坐标：`io.github.xucy10:lmili-api:26.2-R0.1`

```kotlin
repositories {
    mavenCentral()
}

dependencies {
    compileOnly("io.github.xucy10:lmili-api:26.2-R0.1")
}
```

### 环境要求

- JDK 25+
- Git 2.x（Windows 需启用长路径支持）

### 构建

```bash
git clone https://github.com/MiliMCL/LMili.git
cd LMili
./gradlew applyAllPatches --no-configuration-cache --no-build-cache
./gradlew :lmili-server:createPaperclipJar
```

[26.2-R0.1]: https://github.com/MiliMCL/LMili/releases/tag/26.2-R0.1
