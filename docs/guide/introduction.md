# 简介

> 本页内容提炼自仓库 [README](https://github.com/xucy10/Mili/blob/master/README.md) 与 [Wiki](/WIKI)，细节以原文为准。

Mili 是一个基于 **Paper → Folia** fork 链的 Minecraft 服务端核心，专为 **生电服 / 技术服** 场景设计。它在 Folia 区域多线程调度模型之上，提供了红石兼容性修复、原版行为开关、Rust 原生加速优化和完整的 Carpet/Leaves 协议兼容层。

## 继承链

```
Minecraft（原版）
  └── Paper（服务端框架）
        └── Folia（区域多线程调度）
              └── Mili（本项目）
```

Mili 原为 Lophine/Luminol 的衍生分支，现已迁移为直接基于 Folia，将 Luminol 的优化源码内联合并。

## 版本与许可

| 项目 | 说明 |
|------|------|
| Minecraft | 26.2 |
| JDK | 25+（构建工具链，Mili 26.2 分支需要 Java 25，不是 JDK 21） |
| Rust | stable（edition 2024），可选，用于编译原生优化库 |
| 许可证 | GPL-3.0 |

## 下一步

- [快速开始](/guide/getting-started)：从源码构建 Mili
- [核心特性](/guide/features)：Rust 加速、红石兼容、协议兼容一览
- [配置系统](/guide/configuration)：两套 TOML 配置文件
- [Mili Wiki](/WIKI)：完整功能索引与配置速查表
