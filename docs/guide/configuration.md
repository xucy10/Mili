# 配置系统

> 本页内容提炼自仓库 [README](https://github.com/xucy10/Mili/blob/master/README.md)「配置系统」一节，完整配置项速查表见 [Wiki](/WIKI#_12-配置速查表)。

Mili 提供两套 TOML 配置文件：

| 文件 | 包路径 | 说明 |
|------|--------|------|
| `mili_config.toml` | `fun.bm.mili.config.modules` | 主配置，涵盖游戏机制、实验功能、修复开关 |
| `mili_carpet_config.toml` | `fun.bm.mili.carpet.config.modules` | Carpet 兼容规则映射 |

## 配置分类

| 类别 | 说明 | 代表模块 |
|------|------|----------|
| `function` | 游戏机制与实用功能 | `LanguageConfig`、`FakeplayerConfig`、`ContainerExpansionConfig` |
| `experiment` | 实验性性能/并发功能 | `RegionBalancerConfig`、`CrossRegionHelperConfig` |
| `optimizations` | 性能优化 | `NetworkOptimizerConfig`、`MmapRegionStorageConfig` |
| `fixes` | 崩溃修复 | `UpdateSuppressionCrashFixConfig` |
| `misc` | 杂项 | `AutoUpdateConfig`、`BStatsConfig` |
| `carpet` | Carpet 规则映射 | `CoreConfig`、`GeneralCompatConfig` |

Carpet 规则的逐项实现状态见 [Carpet / 协议兼容状态](/carpet-compat-status)。
