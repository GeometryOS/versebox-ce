# Skyward 构建与镜像契约

[工程文档](README.md) · [客户端 CI](ROM-EMBED/05-APP-CI-AND-SIGNING.md)

## 输入

`:vm-recovery` 保存适配层、Cargo 锁文件、构建器和镜像校验器。上游固定为 [Skyward 0.3.1 的源码快照](https://github.com/kirklin/skyward/tree/c5e09f6eb644e75e051b309f98d6745ccbc97d81)。本地可用 `SKYWARD_SOURCE` 指向已解包源码。未指定时先核验构建目录中的源码，再复用归档，最后才下载固定提交。离线模式禁止下载。两种来源按相同规则对所需路径和内容求摘要，变更上游须一并审查源码摘要、依赖锁、字体及许可。

构建机需要 JDK 21、Python 3.9 以上、Rust 1.100.0、aarch64-linux-android 目标和 NDK 29.0.14206865。SDK 使用 ANDROID_HOME、ANDROID_SDK_ROOT 或 local.properties 的 sdk.dir。可用 VERSEBOX_PYTHON 指定解释器。Windows 使用本机 NDK 编 ARM64，Linux 原生行为测试可在 WSL 的独立 Cargo 输出目录运行。

```sh
rustup toolchain install 1.100.0 --profile minimal --target aarch64-linux-android
python3 vm-recovery/prepare.py --test
./gradlew :vm-recovery:test :app:verifyRecoveryAssets
```

第二条命令在 Linux 上执行。正常 APK 构建由 preBuild 触发准备和复核，无需手工复制镜像。独立调用 `:vm-recovery:recoveryFixture` 生成测试用的 `vm-recovery/build/files.img`，它直接进入文件页，不随 APK 分发。

## 镜像协议

| 项目 | 约定 |
| --- | --- |
| APK | `assets/recovery/skyward.img` 和 `skyward.sha256`，清单按行记录镜像、运行程序的 SHA-256 |
| 内置容器 | Android boot v3，4096 字节页，内核长度为零，gzip 压缩 newc |
| 导入解析 | boot v0–v4，原始或 gzip newc，输入和展开各限 256 MiB，最多 32768 条，选定资源合计不超过 64 MiB |
| 程序 | `system/bin/recovery` 是 ARM64 JNI 共享库，提供 Skyward 的 open、step、close |
| 资源 | `skyward/` 下的 MiSansVF、KirkMono、许可文件和 entry。入口限 home 或 files |
| 导入 | 接受同一受信程序摘要的兼容包。应用升级导致程序摘要变化时，旧导入包需要重新构建。手机 TWRP、OrangeFox 等镜像不能直接执行 |

## CI

`app-tests.yml` 的 recovery 作业运行所有 Rust 测试及 `:vm-recovery:test`。原生测试检查挂载与别名的一致性、跨实例隔离、日志导出、归档篡改、恢复前取消、保留媒体和面板超时后的真实画布。JVM 夹具检查页对齐、内核跳过、截断、非受信 ELF 拒绝、兼容导入和两种来源的派生恢复。新增 Rust 模块须进入 Gradle 输入和 CI 缓存键。测试中的拒绝用例不代表支持运行第三方镜像。

```mermaid
flowchart LR
    P[固定源码与 Cargo.lock] --> H[Linux 原生行为测试]
    H --> A[NDK 构建 ARM64 镜像]
    A --> J[JVM 真镜像导入和恢复测试]
    J --> T[tested-recovery]
    T --> D[Debug]
    T --> F[Release full / minimal]
    D --> V[最终 APK 内容校验]
    F --> V
```

recovery 作业只上传通过测试的镜像目录。消费作业下载到 `vm-recovery/build/assets/recovery` 并传入 `-PrecoveryFromTestJob=true`，保留 Gradle 校验。该参数只改变生产来源。最终通过 `tools/verify-app-apk.py` 从 APK 内重新解析容器并复核程序摘要、架构、JNI 名称、入口及字体。原生主机测试无法覆盖 Android 动态加载、设备显示和触控，须另做实体机验收。
