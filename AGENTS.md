# 项目约定

## 本地编译、安装与版本号

- 本地准备重新编译并安装 APK 时，同步更新仓库根 `version.properties`：显示版本 `versionName` 的末段和安装编号 `versionCode` 各递增一次。本地和 CI 始终读取这一份文件，不另设本地版本号。
- **同一批未提交改动只升级一次。** 编译前对照 `HEAD` 检查该文件，包括暂存区和未暂存的修改；两项版本值已经升级，就沿用当前版本。该批改动提交前，即使继续修改代码、修复编译错误、多次编译或覆盖安装，也不再加号。仅修改注释不算已经升级版本。
- 当前改动提交后，下一批需要编译安装的新改动再升级一次。仅修改文档、运行测试或 CI 重跑，不因此增加版本号。
- 编译验证通过后自动覆盖安装到已连接的 HyperCar 手机，保留应用数据和配对记录。手机未连接时明确说明安装未完成。
- 发布时随代码一起提交版本文件；CI 不自行递增版本，也不覆盖已由其它提交使用的发布标签。
- 在本 8GB 内存主机上，Rust（`cargo` / `cargo-ndk`）与 Gradle/Kotlin 编译或单测必须串行执行，禁止同时并发，避免吃满 Swap 拖死编译；且单次执行必须加低内存限制：
  - Rust 检查/单测必须显式设置 `CARGO_BUILD_JOBS=1`、`CARGO_PROFILE_DEV_DEBUG=0`、`CARGO_PROFILE_TEST_DEBUG=0`（去掉测试二进制的 DWARF 调试符号并限制单任务并发，避免默认 `-C debuginfo=2` 吃掉 3GB+ 顶爆 Swap；不要强加 `-C codegen-units=1`，否则大 crate 单模块 LLVM 会抬高内存峰值）。
  - Gradle 编译/单测必须显式加 `--no-daemon --max-workers=1 -Dorg.gradle.jvmargs="-Xmx1024m"`（打包前保留 `ANDROID_USER_HOME=/home/bot/.local/android-home`）。
- 未经用户明确要求，不自行提交或推送代码。
