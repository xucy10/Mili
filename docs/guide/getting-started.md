# 快速开始

> 本页内容提炼自仓库 [README](https://github.com/xucy10/Mili/blob/master/README.md)「快速开始」一节。

## 环境要求

| 依赖 | 版本 | 说明 |
|------|------|------|
| JDK | 25+ | 构建工具链（Mili 26.2 分支需要 Java 25，不是 JDK 21） |
| Rust | stable (edition 2024) | 可选，用于编译原生优化库 |
| Git | 2.x | 需启用长路径支持（Windows） |

::: warning Rust 原生库的系统要求
因 Rust 库原因，最低系统版本有要求：如 Debian 12，Ubuntu 可能需要 22 或 24，Windows 可能需要 Server 2022 或 22H2。原生库缺失时自动回退纯 Java。
:::

## 构建步骤

```bash
# 1. 克隆仓库
git clone https://github.com/xucy10/Mili.git
cd Mili

# 2. Windows 需启用长路径
git config --global core.longpaths true

# 3. 应用补丁（首次构建必须执行）
./gradlew applyAllPatches --no-configuration-cache --no-build-cache

# 4. 注入 Kotlin 支持
python scripts/inject_kotlin.py

# 5. 编译 Rust 原生库（可选，缺失时自动回退纯 Java）
./gradlew :mili-rust:stageRustBinary

# 6. 构建 Paperclip JAR
./gradlew :mili-server:createMojmapPaperclipJar
```

构建产物位于 `mili-server/build/libs/`：

- `mili-paperclip-26.2-R0.1-SNAPSHOT.jar` — 可直接运行的 Paperclip JAR
- `mili_optimizer.dll` / `.so` / `.dylib` — Rust 原生优化库（打包进 JAR）

## Rust 单独编译与测试

```bash
cd mili-rust/src/rust
cargo build --release    # 编译
cargo clippy --release   # 代码检查（0 warning）
cargo test --release     # 运行单元测试（28 个）
```

## 参与开发

补丁工作流与开发规范见[贡献指南](/CONTRIBUTING)。
