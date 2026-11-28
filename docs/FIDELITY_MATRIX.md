# Region 内并行：保真契约矩阵（Fidelity Matrix）

> 本文档是 LMili 对用户的**行为契约**：`chunk-parallel-mode` 的两种取值分别在哪些场景下
> 与 Folia 原版语义一致、哪些场景存在可观察差异。所有条目都给出机制层面的原因，而不是承诺。
>
> 适用版本：26.2-R0.1 及以上；配置项：`lmili_config.toml → experiment.region_tick_pool.chunk-parallel-mode`

---

## 一、两种身份

| 模式 | 身份 | 一句话契约 |
|------|------|-----------|
| `serial` | **更省线程的 Folia** | region 内 tick 语义与 Folia 原版一致，只替换调度经济学（共享 worker 池 / 工作窃取 / 虚拟线程） |
| `parallel`（默认） | **region 内并行的服务端** | 在 `serial` 契约之上，允许 region 内多个 chunk 同时处于 tick 过程中，换取吞吐上限 |

两种模式都**不改变 region 之间并行**的 Folia 语义；全部差异都在单个 region 内部。

## 二、机制差异的根源

- **serial**：region 的全部 chunk 进入**同一个 slice**，按固定顺序逐个执行——
  与 Folia "region 内串行" 逐 chunk 顺序完全一致。
- **parallel**：region 的 chunk 被切成多个 slice（自适应大小，目标 2–4ms/slice），
  多个 slice 同时在不同线程执行。**不同 slice 中的 chunk 之间没有全局时序保证**；
  同一 slice 内的 chunk 仍然按序执行。

## 三、契约矩阵

图例：✅ 与 Folia 一致 · ⚠️ 可能出现可观察差异 · ❓ 理论上一致但强烈建议实测定案

| # | 场景 | serial | parallel | 机制说明 |
|---|------|:------:|:--------:|----------|
| 1 | 单 chunk 内的方块更新 / 红石电路 | ✅ | ✅ | chunk 内逻辑不拆分，两种模式都不变 |
| 2 | **跨 chunk 红石信号同步**（同 region） | ✅ | ⚠️ | 两个 chunk 可能同时 tick；信号到达顺序不再由 chunk 序唯一决定 |
| 3 | **跨 chunk 容器/漏斗物品流**（同 region） | ✅ | ⚠️ | 同上：两侧 chunk 可能并发读写同一批容器边界 |
| 4 | 同 chunk 实体 AI / 移动 / 碰撞 | ✅ | ✅ | 实体 tick 不经过 chunk 并行路径，仍在 region 维度调度 |
| 5 | **跨 chunk 实体交互**（同 region，如投射物命中邻 chunk） | ✅ | ⚠️ | 目标 chunk 可能正处于另一 slice 的 tick 中 |
| 6 | 跨 region 交互（实体传送 / 伤害 / 方块访问） | ✅ | ✅ | 两侧都沿用 Folia 的跨区消息/所有权机制，本开关不触及 |
| 7 | 计划刻（scheduled tick）顺序 | ✅ | ⚠️ | 同 chunk 内保序；跨 chunk 的计划刻触发顺序可能交错 |
| 8 | 世界保存 / 区块卸载时序 | ✅ | ✅ | 保存走 IO/flusher 路径，不依赖 chunk tick 顺序 |
| 9 | `Random` / 世界种子相关的生成结果 | ✅ | ⚠️ | 若算法依赖"邻 chunk 先行"的隐式顺序（罕见），结果可能不同 |
| 10 | 插件通过 Bukkit API 观察到的 tick 顺序 | ✅ | ⚠️ | 插件若假设"region 内 chunk 串行"（Folia 文档未承诺但事实成立），行为会变 |
| 11 | TPS / MSPT 表现 | 相同基线 | 通常更优 | parallel 的收益场景：单个 region 聚集 32+ chunk 的高密度主世界 |
| 12 | `async-catcher` 触发概率 | 无差异 | 无差异 | 两条路径都由 AsyncCatcherManager 引用计数保护 |

## 四、选择建议

| 服务器类型 | 推荐 | 理由 |
|-----------|------|------|
| 生电 / 红石机器阵列 / 技术服 | `serial` | 场景 2/3/7 是这类服务器的核心玩法，不值得为吞吐冒险 |
| 大型生存服（主世界高密度建筑） | `parallel` | 收益最大；场景 2/3 的差异对普通玩法几乎不可感知 |
| 空岛 / 小区域服 | 两者皆可 | chunk 数低于 `parallelism-threshold`(4) 时两种模式执行路径相同 |
| 插件重度依赖 tick 顺序 | `serial` | 场景 10：插件假设不可控，保真优先 |

## 五、serial 模式仍存在的差异（诚实声明）

`serial` 不等于"逐位复刻 Folia"，以下差异与 chunk 并行无关、但需要知晓：

1. **执行线程不同**：Folia 在 region 独占线程上执行 tick；LMili 在共享 worker 池的
   worker 线程上执行（`AsyncCatcherManager` 引用计数保证等价性）。
2. **chunk tick 之间可插入 DAG 节点**：依赖图调度的辅助节点可能穿插在 slice 执行之间，
   但不改变 chunk 之间的相对顺序。
3. **超时语义**：单 tick 超过 4s（`TICK_TIMEOUT_MS`）判超时进入 DRAINING——与 Folia
   watchdog 行为对齐，但触发时的诊断信息不同。

## 六、如何验证你关心的场景

不要只看本文档。用 `docs/BENCHMARK_METHODOLOGY.md` 的方法，把你的关键机器
（红石阵列 / 漏斗链）在 `serial` 与 `parallel` 下各跑 30 分钟，对比事件序号与输出。
契约的正确边界最终由实测划定，本文档只负责告诉你差异**可能**出现在哪里。
