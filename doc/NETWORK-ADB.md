# 网络 ADB 构建与验证

## 构建输入

宿主仓库的 `guest-runtime/adb` 持有[上游来源和适配说明](../guest-runtime/adb/README.md)。构建需要 Python 3、NDK 29.0.14206865。Gradle 的 `:guest-runtime:buildNetworkAdbd` 在合并原生库之前运行。Windows 可通过 VERSEBOX_PYTHON 指定解释器。三个 ARM64 PIE 以 libverse-adbd-28.so、libverse-adbd-29.so、libverse-adbd-35.so 的名称进入 APK。客体 ROM 的 resident 库仍由 [ROM-EMBED](ROM-EMBED/README.md) 独立提供。

## 必需测试

app-tests 的 android 作业先用 Linux clang++ 编译同源服务，再把绝对路径和 SDK 客户端交给 JVM 测试。单测不下载 ROM。协议测试只连接回环地址，按序列号执行命令，核对本机 SDK 公钥指纹。不要对物理设备执行夹具。

```bash
set -euo pipefail
python3 -B guest-runtime/adb/build.py --linux-test . guest-runtime/build/network-adb/linux
export VERSEBOX_TEST_ADBD="$PWD/guest-runtime/build/network-adb/linux/adbd"
export VERSEBOX_TEST_ADB="$ANDROID_HOME/platform-tools/adb"
./gradlew --console=plain :app:verifyClientUi :guest-runtime:buildNetworkAdbd :guest-runtime:testDebugUnitTest :app:testDebugUnitTest \
  -x :app:verifyRecoveryAssets -x :app:stageRomAssets -x :app:verifyRomAssets -PciSkipNativeVerify=true
```

| 门禁 | 判据 |
| --- | --- |
| NetworkAdbTest | 输入边界、草稿离页提交、并发查重、占用与权限拒绝、自动启动、切换失败与恢复、任务数、分屏唯一投递、ROM 答复归属和公钥隔离。回环测试使用实际 SDK 连接，并在 Robolectric 中触发通知按钮，验证单次授权、过期动作失效、前台记忆与撤销 |
| NetworkAdbProtocolTest | 未授权不能执行命令。验证 shell 退出码、exec 二进制输出隔离、嵌套目录内 131073 字节文件往返、短文件覆盖、不可写目标、forward 经抽象套接字与 reverse 双向往返、撤销后重新请求授权 |
| build.py | 对各 API 和 Linux 的 SYNC 目标文件检查未定义符号，禁止同步过程额外请求修改文件或目录属主。Linux 夹具需有 nm，Android 目标使用 NDK 的 llvm-nm |
| verifyClientUi | 页面声明位置和客户端中点分隔符 |
| RuntimeFilesRecoveryTest | 核对 Android 10 的媒体组件组合、Android 15 缺少 OMX 的软件编码配置、ROM 显式属性优先、实例恢复及重复启动。对照其他 API 和未匹配的媒体配置 |
| tools/verify-app-apk.py | 最终安装包包含三个 ARM64 动态执行文件及既有启动依赖 |
| tools/versebox-adb.py --self-test | 校验地址、实例、点选设备、重复发布、授权等待及端口切换。离线夹具不连接真实设备 |

Linux 夹具验证协议。实体机需分别验证 Android 9、10、15 的客体身份、文件隔离、授权、转发、远程画面与停机清理，并在两套 UI 上复核输入、列表和菜单。测试不触发远端发布。

## 电脑端重连

1. 在可信局域网完成一次正常连接。在网络 ADB 页点击对应电脑右侧箭头，选择「复制电脑端重连命令」。首次拒绝的设备需先解除拒绝。
2. 电脑需安装 Python 3 和 Android SDK Platform-Tools。在 VerseBox 根目录执行复制的命令，保持进程运行。脚本通过 PATH、ANDROID_SDK_ROOT、ANDROID_HOME 或 Windows 的默认 SDK 目录寻找 adb。Ctrl+C 退出。
3. 下次启动局域网监听时，工具从 `adb mdns services` 读取新的 `_adb._tcp` 记录。点击已保存电脑可发出单独的重连请求。仅在手机地址、实例和目标匹配时运行 `adb connect`。遇到正在授权的传输不重复发起。拒绝后不会因同一条记录反复尝试。
4. 手机 IP 改变后重新复制命令。若 `adb mdns check` 不可用、路由器隔离终端或多播被阻止，使用面板的「复制连接命令」直接连接。来源端口不能用于回拨。传统 ADB 连接未加密，服务发现仅用于定位，使用前应核对指纹。

标准 SDK 默认自动连接的是已配对的 TLS 服务，传统 TCP 监听不会自动取得此能力。参见 [ADB 手册](https://android.googlesource.com/platform/packages/modules/adb/+/refs/heads/main/docs/user/adb.1.md)及 [ADB Wi-Fi 架构](https://android.googlesource.com/platform/packages/modules/adb/+/refs/heads/main/docs/dev/adb_wifi.md)。

### 点击已保存的电脑后没有连上

| 现象 | 处理 |
| --- | --- |
| 等待电脑发起连接，20 秒后超时 | 在目标电脑运行详情页复制的重连命令并保持窗口开启。只需连接一次时可直接执行面板里的 `adb connect` 命令 |
| 工具已运行，仍然超时 | 对照当前手机地址，在目标电脑运行 `adb mdns services`。局域网监听应有本实例的 `all` 记录，点击后还会短暂出现包含电脑标识的新记录。检查地址、实例、电脑标识和多播可达性 |
| 工具提示 Waiting for authorization in VerseBox | 从前台弹窗、可用设备或通知核对请求。授权后工具按 SDK 传输状态报告 Connected。首次 `adb connect` 可能先返回 failed to authenticate |
| 手机断开后马上又收到请求 | SDK 可能重试原传输。需结束当前会话时在电脑执行 `adb disconnect IP:端口`，只指定当前实例。需要长期阻止时在设备详情中拒绝该电脑 |

关闭重连工具不会主动断开现有传输。下次重启监听或点已保存设备时，需要电脑再次接收请求。

## Android Studio 远程显示

网络 ADB 共用传输实现，按客体 `frameworkSdk` 交付可执行文件。Studio 代理在客体中调用 MediaCodec，新增运行时需要分别验收传输和编码。回环测试不覆盖客体图形栈。

| 观察点 | 检查路径 |
| --- | --- |
| Android 10 的 VP8 编码报 22 | 对照 `framework-media-omx.log` 的 0×0 和 `framework-media-codec.log` 的 1×1。检查完整媒体组的 project-a10 OMX、redroid10 Codec2 服务及 CCodec 插件 |
| Android 15 在创建输入面时退出 | 核对调用位置及媒体服务清单。检查精简配置是否有 media-codec 且无 media-omx |

以上两种配置由 `DesktopProfile` 选择进程内输入面。核对实例启动记录中的 `Codec2 local input surface` 和 `debug.stagefright.c2inputsurface`。ROM 显式值优先。其他配置保持镜像默认值。

若 Android 10 已取到输入帧，随后报告编码组件死亡，核对实例的 `vm/framework-media-codec.log`。末行 `ubsan: mul-overflow` 有两类已修原因：一类是 VP8 微秒时间戳换算，另一类出现在连续出帧后的长帧间隔，VBR 缓冲换算和速率控制的整数乘积溢出。两类都由 Android 10 ROM 的派生源码修正。核对安装清单和实例内 `libvpx.so` 的哈希。该仓库的 `python3 vendor/media/prepare-vpx.py --test` 覆盖高时间戳、920×2044、10 Mbps、170 帧和编码 165 帧后 1.5 秒的帧间隔，宿主回环测试无法替代这一项。

使用已授权实例的实际地址打开 Running Devices。按时间核对 idea.log 的同步、代理启动、套接字连接和首帧。若 sync-send 失败，检查具体文件和 errno，勿直接归因于编码器。若文件已传入，继续比对客体代理的退出码和错误输出。验收需确认画面持续更新且输入回到同一实例。另用 adb exec-out screencap -p 验证 PNG 签名及结束块，避免将二进制输出正常等同于实时串流正常。
