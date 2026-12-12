---
layout: home

hero:
  name: Mili（米粒）
  text: 基于 Folia 的高性能 Minecraft 服务端核心
  tagline: 面向生电服与技术服的性能优化与生态兼容。Minecraft 26.2 · JDK 25+ · Rust edition 2024 · GPL-3.0
  image:
    src: https://raw.githubusercontent.com/xucy10/Mili/master/public/image/Mili/mili-logo.png
    alt: Mili Logo
  actions:
    - theme: brand
      text: 快速开始
      link: /guide/getting-started
    - theme: alt
      text: 阅读 Wiki
      link: /WIKI
    - theme: alt
      text: GitHub
      link: https://github.com/xucy10/Mili

features:
  - title: Rust 原生加速
    details: 通过 JNI 桥接 Rust 编译的原生库，对高频计算路径做零拷贝批量加速：实体视锥剔除、TOML 配置读写，DirectByteBuffer 零拷贝，Rayon 并行。
  - title: 红石与生电兼容
    details: 更新抑制保护、红石忽略向上更新、即时方块更新器、旧方块移除行为、羊毛漏斗计数器——为生电机器保留原版行为。
  - title: Carpet / 协议兼容
    details: 50+ 条 Carpet/TIS/AMS 规则映射，TPS/mobcaps/counter HUD 同步；同时兼容 TISCM、XaeroMap、Jade、Syncmatica、Servux、REI 等客户端协议。
  - title: Folia 稳定性修复
    details: Region Balancer 共享线程池动态负载均衡、跨区事件队列、区域任务 ID 注册中心、线程安全加固，让区域多线程更稳。
  - title: 假玩家 / Bot 系统
    details: 从 Leaves 移植并适配 Folia：创建/管理/移除假玩家，常驻、背包操作与动作执行，配套完整的 Java 事件 API。
  - title: ReplayMod 摄影师
    details: 支持创建 ReplayMod 摄影师实体进行录像，提供 Photographer / PhotographerManager API。
---
