# LMili 基准测试方法论（Benchmark Methodology）

> 目的：让"换掉 Folia 调度器"这个核心赌注**可证伪**。
> 此前项目所有性能数字均为理论推导（见 PERFORMANCE_ANALYSIS.md 的自我声明），
> 本文档定义一套可重复、可对比、可被 CI 执行的实测方法。
>
> 执行脚本：`scripts/benchmark.py`（驱动服务端启动、预热、采样与汇总）

---

## 一、对比对象与矩阵

| 构建变体 | 说明 | 获取方式 |
|---------|------|---------|
| **Folia 基线** | 上游 Folia `foliaRef` 对应 commit 构建 | `foliaRef=57f643f...`（gradle.properties） |
| **LMili serial** | `chunk-parallel-mode = serial` | 验证"调度经济学"收益，排除 chunk 并行干扰 |
| **LMili parallel** | `chunk-parallel-mode = parallel`（默认） | 验证完整赌注 |

三个变体 × 同一世界 × 同一负载谱 = 一次完整实验。**少跑任何一个变体，结论都不成立。**

## 二、控制变量清单（每次实验必须锁定）

| 变量 | 要求 |
|------|------|
| 硬件 | 同一台机器；记录 CPU 型号 / 核数 / 内存 / JDK 版本（25+） |
| JVM 参数 | 与服务器生产 flags 一致（Aikar flags 等），三组完全相同 |
| 世界 | 同一存档副本（预生成 5km × 5km，`/forceload` 固定活动区块） |
| 玩家模拟 | 使用 bot（如 `gibtick`/自研 bot）固定坐标与行为脚本，不用真人 |
| 插件集 | 固定同一组插件及版本；LMili 侧插件走 `Mili.scheduler()` 的需有 Folia 等价写法 |
| clock | 固定 `advance_time=true`，白天锁定（村民/光照路径稳定） |
| 预热 | 服务器启动后空跑 **10 分钟**再开始采样（JIT / 连接池 / 区块缓存） |
| 采样时长 | 每变体 ≥ **30 分钟**；重复 3 次取中位数 |

## 三、指标定义

### 主指标（决定结论）

| 指标 | 采集方式 | 判定 |
|------|---------|------|
| **MSPT P50 / P95 / P99 / max** | `spark ticker` 或 LMili `RuntimeMetrics`（P4 链已接入，`/lmili debug metrics`） | LMili serial/parallel 的 P99 ≤ Folia 基线 P99 才算赢 |
| **稳定 TPS** | 同上 | 20.00 之外的偏离时长占比 |
| **线程经济学** | `jstack` 采样或 JVM `ThreadMXBean`：tick 相关平台线程数 × 空闲率 | LMili 的核心卖点：空闲 region 不占线程 |
| **空闲 CPU** | 全部 bot 下线后 10 分钟的进程 CPU% | 验证"大量低负载 region"场景的成本优势 |

### 辅助指标（解释差异用）

| 指标 | 来源 |
|------|------|
| 窃取成功/失败率 | `RuntimeMetricsAdapter`（JMX `fun.bm.mili:type=SchedulerMetrics`） |
| worker 利用率 | 同上 |
| 长尾 tick 事件数 | `DiagnosticsHolder`（soft=50ms / hard=250ms），`/lmili debug longtail` |
| 超时次数（4s barrier） | `[RegionTickPool] timed out` 日志计数 |
| 丢弃 slice 数 | `RegionTickWorker.getSlicesDropped()` |

### 负载谱（每变体跑同一组场景）

| 场景 | 时长 | 目的 |
|------|------|------|
| S1 空载 | 10 min | 空闲成本基线 |
| S2 单 region 高密度（100 玩家挤主世界中心） | 15 min | parallel 的收益上限 |
| S3 均匀散布（100 玩家分布 5km） | 15 min | "大量小 region"——线程经济学主战场 |
| S4 实体压力（村民/动物各 5000，集中在 3 个 region） | 10 min | 实体调度路径 |
| S5 区块压力（bot 高速飞行，持续加载新 chunk） | 10 min | IO/生成路径与 flusher 竞争 |

## 四、结果呈现规范

- 一律报**中位数 + P95 区间**（3 次重复），不报单次最优值。
- 任何"提升 X%"必须给出对应的原始 CSV（脚本输出 `result/*.csv`）。
- 论断格式固定：`变体A 对 比变体B，场景 S n，指标 M：中位数 x → y（±z%），样本 3×时长`。
- **禁止**把理论推导写进结论；PERFORMANCE_ANALYSIS.md 的推导只用于解释机制，不用于宣称收益。

## 五、判定标准（预注册，防事后挑数据）

| 结论 | 判定条件 |
|------|---------|
| "调度经济学成立" | LMili serial 在 S3 的空闲 CPU 与线程数低于 Folia，且 MSPT P99 不劣于 Folia 的 +2% |
| "region 内并行成立" | LMili parallel 在 S2 的 MSPT P99 优于 Folia ≥ 10%，且 S3 不劣于 Folia −2% |
| "两个身份都成立" | 以上两条同时满足 |
| 赌注失败 | 任一主指标显著劣化（P99 劣化 > 5%）——此时按 FIDELITY_MATRIX.md 重新定位产品 |

## 六、CI 集成

- `scripts/benchmark.py --quick` 模式（每场景 3 分钟）供 PR 冒烟，防止性能悬崖合入。
- 完整 30 分钟模式由定期 workflow（每周或 release 前）执行，结果写入 `result/` 并归档。
- 本机（8GB 内存）**不要**跑完整实验——世界生成 + 三个服务端实例会打满内存；
  完整实验请在 16GB+ 的 CI runner 或专用测试机上执行。
