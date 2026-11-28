# LMili 中心协调器（Central Coordinator）

> 本文描述 LMili 的**中心协调架构**：内部组件如何被统一编排、如何互相强交互、
> 以及控制面资源如何被分配。实现位于
> `lmili-server/src/main/java/fun/bm/mili/lmili/coordinator/`，
> 插件侧契约位于 `lmili-api/src/main/java/fun/bm/mili/lmili/api/coordinator/`。

---

## 1. 为什么要做这件事

改造前的架构有**五个彼此不连通的生命周期机制**，以及**零服务定位能力**：

| 现象 | 根因 |
|---|---|
| `MiliOptimizations.init()` 是死代码 | 它启动的 5 个组件全部依赖 `Bukkit.getScheduler()`，而 **Folia 下该 API 直接抛 `UnsupportedOperationException`** —— 接上就炸，所以从未接线 |
| 控制面永远读到 `TPS = 20.0` | `TPSTracker` 依赖 `BukkitRunnable` 采样，同样在 Folia 下不可用；且它从未被初始化，恒返回初值 20.0 |
| `RuntimeModule` 契约形同虚设 | `registerModule()` **全仓零调用**，`onPolicyChange` 从未被触发 |
| MCA 格式用户没有控制面 | `MiliRuntime` 只在 `RegionFormatConfig.onLoaded`（OLinear 分支）里被创建 |
| 插件事件总线没有生产者 | `PluginEventBus.publish()` 在 server 侧零调用 |
| 组件之间只能静态硬耦合 | 全靠 `XxxHolder.get()` 静态单例，装配顺序一错就是 NPE |

> **最关键的发现**：`CraftScheduler.handle()` 在 Folia 下第一行就是
> `if (true) throw new UnsupportedOperationException();`
> （`paper-server/.../CraftScheduler.java:517`）。
> 这解释了为什么那 5 个组件是"死代码"而不是"忘了接"——
> **在 Folia 下用 Bukkit 全局调度器写周期任务，是不可能工作的。**

---

## 2. 架构总览

```
                    ┌──────────────────────────────────────┐
   插件 (plugin) ──▶│  LMili.coordinator()   [API 只读视图] │
                    └───────────────┬──────────────────────┘
                                    │ subscribe / query
                    ┌───────────────▼──────────────────────┐
                    │        MiliCoordinator（中枢）        │
                    │  ┌──────────┬─────────┬───────────┐   │
                    │  │ 组件注册 │ 能力表  │ 事件总线   │   │
                    │  │ 依赖拓扑 │ 强交互 │ →插件总线  │   │
                    │  └──────────┴─────────┴───────────┘   │
                    │  ┌──────────┬──────────────────────┐   │
                    │  │ 资源池   │ 健康聚合 / 配额分配  │   │
                    │  └──────────┴──────────────────────┘   │
                    └───────────────┬──────────────────────┘
                                    │ 依赖序启动 / 逆序停止
        ┌───────────────┬───────────┴──────────┬──────────────┐
        ▼               ▼                      ▼              ▼
   scheduler ──────▶ runtime ──────────▶ olinear-io   observability
   (提供能力:          (提供能力:           (提供能力:        (提供能力:
    scheduler)         runtime/policy)      io.probe)        observability)
```

### 2.1 组件依赖图（内置）

```
scheduler ──▶ runtime ──▶ olinear-io
                    └──────▶ observability
```

- **启动**：拓扑序（`scheduler` → `runtime` → `olinear-io` / `observability`）
- **停止**：逆拓扑序（先停消费者，再停生产者）

---

## 3. 核心概念

### 3.1 组件契约 `MiliComponent`

```java
public interface MiliComponent {
    String id();
    default Set<String> dependencies() { return Set.of(); }  // 依赖的组件 id
    default Set<String> requires()     { return Set.of(); }  // 前置能力
    default Set<String> provides()     { return Set.of(); }  // 提供的能力
    void onStart(CoordinatorContext ctx) throws Exception;
    default void onStop(CoordinatorContext ctx) {}
    default String healthDetail() { return null; }
}
```

### 3.2 能力机制（强交互的核心）

组件不再通过静态 Holder 互相调用，而是**显式声明**能力依赖：

```java
// 提供方
ctx.provide("scheduler", sharedScheduler);

// 消费方 —— 声明 + 取用
@Override public Set<String> requires() { return Set.of("scheduler"); }
@Override public void onStart(CoordinatorContext ctx) {
    final MiliScheduler scheduler = ctx.requireCapability("scheduler");
}
```

**好处**：
- 依赖关系变成**可校验的数据**，而不是散落的隐式约定；
- 缺失能力时**启动即失败**（fail-fast），而不是运行期 NPE；
- 覆盖能力可插拔（同名覆盖会记 WARN，便于诊断）。

### 3.3 故障隔离

单个组件启动失败**不影响**其它组件：

```
scheduler  ✓
runtime    ✓
olinear-io ✗ (missing required capability: io.probe)
observability ✓
```

失败组件标记 `FAILED`，其依赖者也会失败（fail-fast，避免半初始化状态运行）。

### 3.4 资源分配

```java
hub.createPool("olinear.io.workers", 6);   // 建立总量受限的资源池
final int granted = hub.allocate("olinear.io.workers", 4);
```

分配用 CAS 保证并发下**不超发**；池未创建时按申请量足额返回（按需使用）。

---

## 4. 接线点

| 时机 | 位置 | 动作 |
|---|---|---|
| 配置加载完成 | `ConfigManager.loadConfigFiles()` | `MiliCoordinatorBootstrap.install()` —— **注册**组件（不启动） |
| 调度器就绪 | `RegionTickBootstrap.init()` | `MiliCoordinatorBootstrap.start()` —— **按依赖序启动** |
| 关服 | `RegionTickBootstrap.shutdown()` | `MiliCoordinatorBootstrap.shutdown()` —— **逆序停止** |

全部幂等，可重复调用。

### 4.1 生命周期时序

```
Main.main()
  └─ ConfigManager.initConfigs()            [预加载配置]
DedicatedServer 构造
  └─ ConfigManager.loadConfigFiles()        [最终加载]
       └─ CoordinatorBootstrap.install()    [注册组件]
MinecraftServer 启动
  └─ RegionizedServer.init() → TickRegions.start()
       └─ RegionTickBootstrap.init()
            ├─ 共享 MiliScheduler 就绪
            └─ CoordinatorBootstrap.start() [依赖序启动]
                 scheduler → runtime → olinear-io / observability
MinecraftServer.stopServer()
  └─ TickRegions.shutdown()
       └─ RegionTickBootstrap.shutdown()
            └─ CoordinatorBootstrap.shutdown() [逆序停止]
                 observability / olinear-io → runtime → scheduler
```

---

## 5. 真实 TPS（不再有假值）

**信号源**：`MiliTickRegionScheduler` 在**全局 region** tick 完成时喂入采样器
（`handle.region == null` 即全局 tick）。只统计全局 tick，避免多 region 并行放大速率。

```java
// MiliTickRegionScheduler.TickTask.executeTask()
if (handle.region == null) {
    RealTpsSampler.onGlobalTick(0L);
}
```

采样器按**墙钟时间**计算窗口内实际 tick 速率：

```
TPS = 窗口内观测到的 tick 批次数 / 窗口实际经过的秒数
```

`TPSTracker.getTPS()` 现在读取该采样器，不再返回恒定的 20.0。
这让**压力判定、预算分配、实体限流**第一次读到真实数据。

---

## 6. OLinear 反馈环修复

此前 OLinear 的优先级/延期机制**从未生效**，原因有二：

1. **文件从未注册到桥**：`OptimizedLinearRegionFile` 只调 `flusher.addFile(this)`，
   绕过 bridge ⇒ bridge 的 `fileRegions` 永远为空 ⇒ `onDispatch` 永远 fail-open。
2. **优先级无区分度**：即便注册了，所有文件都是 `NORMAL`，
   而 `IO_PRESSURE` 映射后 `NORMAL → LOW`，仍不满足"≤ LOW 才延期"的条件。

**修复**：
- `FlusherObserver` 新增 `onFileAdded` / `onFileRemoved` 钩子，flusher 侧文件增删时通知桥；
- 桥用**文件稳定键**（master 路径哈希）建立映射 —— 注意 region 文件覆盖 32×32 区块，
  与 Folia region id **不在同一坐标系**，不能混用；
- 优先级改为**按脏龄动态推导**：距上次 sync ≥60s → `HIGH`（优先落盘），
  ≥15s → `NORMAL`，否则 → `LOW`（刚写过，IO 紧张时可安全延后）。

---

## 7. 插件侧用法

```java
Coordinator hub = LMili.coordinator();
if (hub == null || !hub.isAvailable()) {
    return;  // 降级
}

// 查询内部组件状态
hub.components().forEach(c ->
    logger.info("{} -> {} ({})", c.id(), c.state(), c.detail()));

// 订阅内部事件（强类型）
try (CoordinatorSubscription sub = hub.subscribe(
        "component.lifecycle",
        Coordinator.ComponentLifecycleEvent.class,
        evt -> logger.info("component {} -> {}", evt.componentId(), evt.state()))) {
    // ...
}
```

**保证**：
- 订阅回调**同步**执行于发布线程；抛异常被隔离，不影响其它订阅者；
- 协调器未装配时 `LMili.coordinator()` 返回 `null`（插件须空值检查）。

内部事件会**同时转发**到 `PluginEventBus`（以 `LMili.SYSTEM_OWNER_ID` 为发布者），
因此插件也可以用既有的 `PluginEventBus` 订阅。

---

## 8. 稳定性注意事项

| 主题 | 说明 |
|---|---|
| 线程模型 | `start()` / `stop()` 在调用线程上**串行**执行；组件内部后台线程须自行保证线程安全 |
| 组件异常 | 启动异常被隔离（该组件 FAILED）；停止异常仅记录（关服路径必须尽力完成） |
| 事件异常 | 单个订阅者异常被隔离并记录日志，不影响其它订阅者与发布者 |
| 依赖环 | 检测并记录 WARN，环内组件按 id 字典序追加，**不丢组件** |
| 关闭顺序 | 协调器保证"先停消费者、再停生产者"；共享调度器的关闭权归 `MiliTickRegionScheduler` 独占 |

---

## 9. 相关文件

| 文件 | 职责 |
|---|---|
| `coordinator/MiliCoordinator.java` | 中枢本体：注册/生命周期/能力/事件/资源池 |
| `coordinator/MiliComponent.java` | 组件契约 SPI |
| `coordinator/CoordinatorContext.java` | 组件上下文（能力/事件/分配） |
| `coordinator/ComponentRuntime.java` | 单组件运行时状态 |
| `coordinator/BuiltInComponents.java` | 内置组件注册（scheduler/runtime/olinear-io/observability） |
| `coordinator/MiliCoordinatorBootstrap.java` | 引导与接线点 |
| `coordinator/MiliCoordinatorHolder.java` | 单例持有 |
| `coordinator/CoordinatorBridge.java` | 适配为 API 契约 |
| `coordinator/OLinearRuntimeModule.java` | OLinear 策略响应模块 |
| `coordinator/SchedulerControlRuntimeModule.java` | 调度策略响应模块 |
| `coordinator/EntityControlRuntimeModule.java` | 实体策略响应模块 |
| `api/coordinator/Coordinator.java` | 插件侧契约 |
| `api/coordinator/ComponentState.java` | 组件状态枚举 |
| `api/coordinator/CoordinatorComponent.java` | 组件信息快照 |
| `api/coordinator/CoordinatorHealth.java` | 健康快照 |
| `api/coordinator/CoordinatorSubscription.java` | 订阅句柄 |
| `utils/performance/RealTpsSampler.java` | 真实 TPS 采样器 |
