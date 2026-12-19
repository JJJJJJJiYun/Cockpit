# 项目约定

## 改动与发包前强制 Review 门禁

- **先 Review 再打包（硬门禁）**：任何代码改动、问题修复或上游融合完成后，必须先完成完整 Review（先逐行自查 → 跑针对性低内存单测 → 交由独立只读 Review 确认无阻塞项 GO），**未通过 Review 前严禁开始交叉编译 `.so` 或打包 APK**。
  - **独立 Review 路由优先级**：优先通过 T3 Code `delegate_task` 派发 **Astra（`codex` / `gpt-6.3-astra`）**；当 Astra 触发额度上限或不可用时，直接改派本端独立子 Agent（`antigravity` 同模型的独立 `delegate_task` 只读审查会话）完成同等严格度的逐行 Review，不得跳过门禁。

## 本地编译、安装与版本号

- 本地准备重新编译并安装 APK 时，同步更新仓库根 `version.properties`：显示版本 `versionName` 的末段和安装编号 `versionCode` 各递增一次。本地和 CI 始终读取这一份文件，不另设本地版本号。
- **同一批未提交改动只升级一次。** 编译前对照 `HEAD` 检查该文件，包括暂存区和未暂存的修改；两项版本值已经升级，就沿用当前版本。该批改动提交前，即使继续修改代码、修复编译错误、多次编译或覆盖安装，也不再加号。仅修改注释不算已经升级版本。
- 当前改动提交后，下一批需要编译安装的新改动再升级一次。仅修改文档、运行测试或 CI 重跑，不因此增加版本号。
- 编译验证通过后自动覆盖安装到已连接的 Cockpit 手机，保留应用数据和配对记录。手机未连接时明确说明安装未完成。
- **特供版 APK 唯一输出位置**：每次本地打完特供版 APK，只保留仓库根目录唯一一份 `Cockpit-BMW-M2-X10PM-<versionName>.apk`（清理旧版本与 `app/build/outputs/apk/*` 下的同名副本，避免误装旧包）。
- 发布时随代码一起提交版本文件；CI 不自行递增版本，也不覆盖已由其它提交使用的发布标签。
- 在本 8GB 内存主机上，Rust（`cargo` / `cargo-ndk`）与 Gradle/Kotlin 编译或单测必须串行执行，禁止同时并发，避免吃满 Swap 拖死编译；且单次执行必须加低内存限制：
  - Rust 检查/单测必须显式设置 `CARGO_BUILD_JOBS=1`、`CARGO_PROFILE_DEV_DEBUG=0`、`CARGO_PROFILE_TEST_DEBUG=0`（去掉测试二进制的 DWARF 调试符号并限制单任务并发，避免默认 `-C debuginfo=2` 吃掉 3GB+ 顶爆 Swap；不要强加 `-C codegen-units=1`，否则大 crate 单模块 LLVM 会抬高内存峰值）。
  - Gradle 编译/单测必须显式加 `--no-daemon --max-workers=1 -Dorg.gradle.jvmargs="-Xmx1024m"`（打包前保留 `ANDROID_USER_HOME=/home/bot/.local/android-home`）。
- 未经用户明确要求，不自行提交或推送代码。
