# 核心特性

> 本页内容提炼自仓库 [README](https://github.com/xucy10/Mili/blob/master/README.md)「核心特性」一节，完整功能索引见 [Wiki](/WIKI)。

## Rust 原生加速（`mili-rust`）

通过 JNI 桥接 Rust 编译的原生库（`mili_optimizer.dll` / `.so`），对高频计算路径做零拷贝批量加速：

| 模块 | 功能 | 技术亮点 |
|------|------|----------|
| `config.rs` | TOML 配置文件读写 | `toml_edit` 保留注释与格式，JSON ↔ TOML 双向转换 |
| `entity_cull.rs` | 实体视锥剔除 | 6 平面 AABB frustum 测试，DirectByteBuffer 零拷贝，Rayon 并行 |
| `frustum.rs` | 视锥体构建与测试 | 从相机参数或投影矩阵构建，球体/AABB/点测试 |
| `jni_bridge.rs` | JNI 桥接层 | 批量处理 only，一次 JNI 调用处理全部实体 |

**零拷贝设计**：Java 侧将实体数据打包进 `DirectByteBuffer`，Rust 通过 `GetDirectBufferAddress` 直接读取内存地址，避免 JNI 边界的数据拷贝。每 tick 仅 M 次 JNI 调用（M = 观察者数量），而非 N×M 次（N = 实体数）。

**安全设计**：所有 JNI 入口用 `catch_unwind(AssertUnwindSafe(...))` 包装防止 panic 跨边界传播；`#[unsafe(no_mangle)]` 符合 edition 2024 规范；`overflow-checks=true` 防止算术溢出 UB。

## Folia 稳定性修复

- **Region Balancer**：共享线程池 + 优先级队列替代 Folia 每区域独占线程，动态负载均衡
- **Region Load Monitor**：无锁滑动窗口统计区域 tick 耗时
- **Adaptive TPS Manager**：根据实时负载动态调整 TPS
- **Cross-Region Helper**：类型化跨区事件队列（红石信号、实体伤害、方块通知等）
- **RegionTaskIdRegistry**：全局 UUID 注册中心，防止跨区块任务 ID 碰撞导致崩溃
- **全局实体计数器**：按区域聚合 mob 数量，避免 O(entities) 扫描
- **线程安全加固**：全局 `catch(Exception)` → `catch(Throwable)` 修复，防止 OOM/StackOverflow 等 Error 导致调度器线程静默死亡

## 红石与生电兼容

从 Leaves/Lophine 移植并适配 Folia 的红石/生电修复：

- **更新抑制（Update Suppression）**：捕获 `UpdateSuppressionException` 防止服务端崩溃，保留掉落物，不回滚已放置方块
- **红石忽略向上更新**：恢复 1.20.1/1.19 的红石粉/中继器/比较器行为
- **即时方块更新器**：`InstantNeighborUpdater` 替换 `CollectingNeighborUpdater`
- **旧方块移除行为**：恢复 1.21 之前的 `onRemove` 语义
- **羊毛漏斗计数器**：通过羊毛颜色实现 hopper counter + `/counter` 命令

## Carpet / 协议兼容

| 协议 | 说明 |
|------|------|
| **Carpet** | 50+ 条 Carpet/TIS/AMS 规则映射，TPS/mobcaps/counter HUD 同步 |
| **TISCM** | `tiscm:network/v1`，MSPT 广播、握手 |
| **XaeroMap** | Xaero 地图通道支持 |
| **Jade** | Jade 服务端数据提供 |
| **Syncmatica** | Litematic 同步 |
| **Servux** | Servux 客户端服务 |
| **REI** | Roughly Enough Items 服务端协议 |
| **BBOR** | Bounding Box Outline Reloaded |
| **AppleSkin** | 饥饿/饱和度同步 |
| **Alternative Block Placement** | Accurate/Carpet/Litematica 放置协议 |

每条规则的实现状态见 [Carpet / 协议兼容状态](/carpet-compat-status)。

## 假玩家 / Bot 系统

从 Leaves 移植并适配 Folia，支持创建/管理/移除假玩家，假玩家常驻、背包操作、动作执行（攻击、破坏、钓鱼、跳跃、移动等），配套完整的 Java 事件 API。

### `/bot gui` 图形管理

玩家可执行 `/bot gui` 打开 bot 管理界面，无需记忆命令参数：

- **主菜单**：以头颅卡片列出所有 bot（世界、坐标、血量、动作数），支持分页；底部为「上一页 / 创建新 bot / 下一页」。
- **创建**：点击「创建新 bot」后在聊天栏输入名字（4–16 位 `a-zA-Z0-9_`），服务端按与 `/bot create` 相同的规则校验（重名、黑名单、数量上限）后生成。
- **机器人面板**：返回、信息卡、全部动作按钮、停止全部动作、传送到该 bot、打开配置、保存并移除、移除该 bot、刷新。
- **存档**：主菜单「Load a saved bot」列出手动存档（`getManualSavedBotList`），点击即载入（重名在线会拦截）。
- **配置**：面板「Bot config」列出该 bot 的全部 per-bot 配置项（`affects_spawning`、`combat_mode`、`simulation_distance`、`skip_sleep` 等），lore 显示当前值，点击后在聊天栏输入新值写入；布尔/整数/浮点/枚举按当前类型解析。
- **动作**：无参动作点击即执行；`move` 打开方向选择页（前/后/左/右）；`rotation` 打开朝向预设页（面向你、东南西北、抬头低头）；`look` 直接让 bot 面向操作者。
- 由此 `/bot` 的全部子命令（list / create / remove / action / tp / save / load / config）都能在界面内完成。
- **线程模型**：所有涉及 bot 状态的操作都经该 bot 自身的实体调度器提交，GUI 点击线程不会跨区直接读写 bot。

权限沿用 `bukkit.command.bot` / `bukkit.command.bot.gui`。

## ReplayMod 摄影师

支持创建 ReplayMod 摄影师实体进行录像，提供 `Photographer` / `PhotographerManager` API。
