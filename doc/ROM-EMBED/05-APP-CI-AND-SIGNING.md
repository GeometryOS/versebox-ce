# app CI 与签名发布

根 app CI 共三个 workflow。分支 push 和 PR 通过 app-build 调用 app-tests 的 policy、android、recovery 三个作业，全部通过后依次执行 rom-stage、debug 和 audit。app-tests 只保留 `workflow_call` 与手动入口，避免重复监听。版本标签还会触发 app-release，发布前同样调用 app-tests。

| Workflow | 阶段 | 失败门禁 |
| --- | --- | --- |
| `app-tests.yml` | policy 运行策略库与文件传输测试，android 运行 UI 目录检查、宿主运行时和客户端测试，recovery 执行 Skyward 原生和镜像测试 | 测试非零或无报告即失败 |
| `app-build.yml` | push/PR：tests → rom-stage → debug → audit 四段依赖 | 任一 job 失败则后续不执行 |
| `app-release.yml` | tag `vX.Y.Z`：自足构建 full/minimal、验签、发布 | Secret 缺失、构建/验签/hash 错误均阻断 |

`app-tests.yml` 是客户端业务逻辑的必需 CI 入口。三个作业共用 `.github/actions/test-report`，报告名为 `app-test-results-policy`、`app-test-results-android` 和 `app-test-results-recovery`。JUnit 报告缺失、测试数为零或失败均阻断 workflow。镜像测试与消费关系见 [Skyward 构建与镜像契约](../RECOVERY.md)。

ROM 行为测试使用 Robolectric/JVM 夹具和临时目录，执行 `:vm-rom:test`、`:guest-runtime:testDebugUnitTest` 与 `:app:testDebugUnitTest`。覆盖详情字段分组、legacy 版本标记过滤、缺失元数据省略、ROM ZIP 导入、真实解包清单校验、RuntimeFiles.installData 从 ROM payload 补齐缺失或损坏的实例文件、RomRepository.rows 实际列表扫描和三项元信息、单台虚拟机只归属一行、解包体缺文件后的 ROM_REPAIR，以及解包目录不完整后的 ROM_REEXTRACT。每个操作日志须在记录详情归档中可读，重解包记录须早于后续 LAUNCH 收尾。夹具不接触维护者的 ROM、设备数据或 guest-runtime-a9/a10/a15 仓库。

## job 与外部依赖的边界

ROM staging 访问三个运行时仓库的 Release 资产，只有拿到令牌的作业才能执行。业务夹具使用本地输入。Recovery 在构建阶段单独获取固定公开源码和锁定依赖。

| job | 网络 | GITHUB_TOKEN | 说明 |
| --- | --- | --- | --- |
| app-build / policy、android | 不获取 ROM 或 Skyward | 不注入 | android 使用 `-x :app:stageRomAssets -x :app:verifyRomAssets -x :app:verifyRecoveryAssets` |
| app-tests / recovery | 公开源码和工具链 | 不注入 | 上传 tested-recovery 供 Debug、Release 使用 |
| app-build / rom-stage | GitHub API 与 Release 资产 | 必需，`contents: read` | 解析清单、逐文件校验 SHA-256、上传 staging |
| app-build / debug | 不使用 | 不注入 | 复用 artifact，`-x :app:stageRomAssets` 仍执行 verifyRomAssets 复核 |
| app-release | GitHub API 与 Release 资产 | 必需，`contents: write` | 构建 full 与 minimal 两个 APK 并发布 |

`:app:testDebugUnitTest` 的依赖链是 `preBuild → verifyRomAssets → stageRomAssets`。因此 `-x` 是单测 job 的契约，不是可选优化：漏掉它，tests job 会在无令牌的 runner 上请求 `https://api.github.com/repos/GeometryOS/VerseBox-guest-runtime-*/releases`，拿到 403 并把整条流水线打红。

令牌只由 Actions 注入（`GITHUB_TOKEN: ${{ secrets.GITHUB_TOKEN }}`）。禁止把令牌写进仓库、`app/rom-embed.env`、构建脚本常量或日志；`app/rom-embed.env` 只登记来源（仓库、版本、profile）。

## ROM staging 的失败判据

| 现象 | 判据 | 处理 |
| --- | --- | --- |
| `GitHub API 返回 403：未认证限流` | 令牌未注入且 `X-RateLimit-Remaining: 0` | 该 job 不应跑 staging，按上表把 staging 留给 rom-stage |
| `403：令牌的每小时额度已用尽` | 有令牌且额度为 0 | 等额度恢复；`_rom_cache` 内已有同版本产物时不会重复下载 |
| `403：令牌没有该仓库的读取权限` | 有令牌但额度非 0 | 补 `permissions: contents: read`；私有仓库还要在仓库设置里授权 |
| `404：仓库或 Release 不存在` | 状态码 404 | 核对 `rom-embed.env` 的仓库名与 Release 资产名 |
| 资产下载返回 403 或 400 | 重定向到对象存储后仍带 `Authorization` | 构建脚本按域决定是否携带该头，重定向由脚本自己跟随 |

## 异常退出恢复

现有 Android 测试 job 执行 RecordRecoveryTest，验证 SQLite 进行中记录跨进程恢复、失败归档发布后补交终态，以及备份临时区与实例数据的隔离。夹具在清理和发布两个检查点模拟退出，在同一沙箱内重放恢复。

## 启动事件门禁

`app-tests` 的 Android job 运行 `BootGateSequenceTest`。测试直接读取 [启动事件 XML](../../app/src/main/res/values/boot_priority.xml)，覆盖更新提示等待用户响应、响应后继续检查绑定、绑定缺失后导航、解包与修复结果、并发弹窗仲裁及不合法顺序。策略库的 `RomTextsTest` 验证 ROM 版本与完整内容标识的展示顺序。

## 隐私通道的构建与校验

Android 测试任务运行 `:guest-runtime:buildPrivacyBridge` 和 app 单元测试。Java 编译产物交给 SDK Build Tools 的 D8，最低 API 28，输出 `assets/versebox-privacy.jar`。APK 校验器检查其中的 DEX 入口，同时校验渲染器标记、双库一致性和原有编解码协议。测试任务跳过的 ROM、Recovery 和原生校验在正式组装时必须保留。

`:guest-runtime:testDebugUnitTest` 通过测试变体引入同一份桥接源码。[定位夹具](../../guest-runtime/src/test/kotlin/me/kanadex/geometryos/bridge/LocationDemandTest.kt)覆盖空闲与被动监听、请求合并、分来源释放、撤权、跨实例回调和续期中断。客体进程类不进入宿主生产类路径。真机验收还需核对空闲、使用及停止后的实际订阅。

[剪贴板夹具](../../guest-runtime/src/test/kotlin/me/kanadex/geometryos/bridge/ClipboardSyncTest.kt)用两份独立的系统剪贴板模拟双向通知、迟到的帧、撤权、敏感内容和实例交接。宿主与 D8 输入显式共用 [ClipboardSync.java](../../guest-runtime/src/main/java/me/kanadex/geometryos/privacy/ClipboardSync.java)。实机还须检查客体系统授权及两端实际粘贴结果，管道接通本身不能证明复制成功。

本机渲染器使用独立源码树。CI 在固定提交的干净副本上以 `--fuzz=0` 应用 `tools/renderer-profile.patch`，再使用原构建脚本。升级到已包含该逻辑的提交时同步移除补丁和应用步骤。此过程不改 ROM 版本、下载来源或校验清单。

## 本机复现

单测（离线，与 app-tests job 同参数）。Robolectric 的 Android SDK 镜像由根构建脚本的 `:stageRobolectricSdk` 预先解析到 `build/robolectric-sdk`，测试只读该目录，运行期不访问 Maven Central；构建期的解析走 `settings.gradle.kts` 里只接管 `org.robolectric` 的镜像：

    .\gradlew.bat --no-daemon --console=plain :log-audit:test :vm-display:test :vm-rom:test :guest-runtime:testDebugUnitTest :app:testDebugUnitTest -x :app:stageRomAssets -x :app:verifyRomAssets -PciSkipNativeVerify=true

staging（需要三份 dist/<romKey>/ 与本机令牌，来源见 [02-ROM-SOURCE-CONFIG](02-ROM-SOURCE-CONFIG.md)）：

    .\gradlew.bat --no-daemon --console=plain :app:stageRomAssets :app:verifyRomAssets -PverseboxRomStrict=true

### 依赖镜像与 429

Robolectric 的 `android-all-instrumented` 约 190 MB，只在构建期由 `:stageRobolectricSdk` 解析一次。`settings.gradle.kts` 在 `google()` 与 `mavenCentral()` 之前放了一个只接管 `org.robolectric` 的 Maven Central 镜像（`maven-central.storage-download.googleapis.com`）。原因是 Maven Central 对共享 runner 出口限流时返回 429，Gradle 对 429 不做跨仓库回退，后面的阿里云镜像根本不会被尝试。内容过滤把影响面限制在 `org.robolectric` 一组，其它依赖的解析顺序不变。

如果 CI 仍报 429，先看失败 URL：仍是 `repo.maven.apache.org` 说明内容过滤没有生效；是镜像地址则说明镜像侧也限流，下一步给 `:stageRobolectricSdk` 加显式重试，不要继续换仓库。成功判据是日志里出现 `Found locally available resource ... storage-download.googleapis.com`。

## 测试结果怎么读

| 位置 | 内容 | 来源 |
| --- | --- | --- |
| Job 日志 | 每条用例一行 `类名 > 方法 PASSED/FAILED`，失败附完整栈与原因 | 根 build.gradle.kts 的 testLogging |
| Job Summary | 每个模块的套件数、用例数、通过、失败、错误、跳过、耗时，以及失败用例清单 | 汇总步骤写入 GITHUB_STEP_SUMMARY |
| Checks 页 | 按套件展开的用例列表与行内注解 | dorny/test-reporter 读取 JUnit XML |
| artifact | `build/reports/tests/**` 的 HTML 报告，以及原始 XML | 上传步骤 |

JUnit XML 是给机器读的中间格式：浏览器打开只显示 "This XML file does not appear to have any style information"，因为 XML 没有附带样式表。这不是测试失败，也不是上传损坏。要读人话就看 Job Summary、Job 日志里逐条 PASSED 行，或下载 artifact 里的 HTML 报告。

testLogging 只在根 build.gradle.kts 配一次，五个模块共用；新模块不需要重复配置，也不会出现"有的模块有逐条输出、有的没有"。

本机验证：`:vm-display:test --rerun-tasks` 打印四行 `DisplayPolicyTest > 方法 PASSED`；用 app-test-results 的 18 个 XML 跑汇总脚本，得到 5 个模块共 94 项、13.2 s 的表格。Checks 步骤依赖 Actions 的 checks: write，本机无法验证。

JKS 不入库。若 Miuix GitHub Packages 依赖仍为私有包，还需在包仓库设置中授权 VerseBox 仓库读取；Actions job 使用 packages: read 与 GITHUB_TOKEN。将 JKS 原文件 Base64 编码后设置为仓库或环境级 Actions secret `ANDROID_KEYSTORE_BASE64`；同时设置 `ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS` 与 `ANDROID_KEY_PASSWORD`。secret 只能由 release job 读取。建议用 PowerShell 编码，不把明文或编码结果写入仓库：

```powershell
[Convert]::ToBase64String([IO.File]::ReadAllBytes('C:\secure\versebox-release.jks'))
```

把命令输出复制到 GitHub 仓库的 Settings > Secrets and variables > Actions > New repository secret，四个 secret 使用上表名称。Base64 不是加密；真正的保护来自 GitHub secret 存储与 Actions 日志脱敏。禁止 `echo` secret、启用 shell tracing 或上传解码后的文件。解码到 `$RUNNER_TEMP`，只供 Gradle 使用，构建后执行 `shred -u`（不可用时 `rm -f`），并设置 always cleanup。Release 输出只包含两个已验签 APK 和 `SHA256SUMS`。

本机没有维护者 JKS secret，因此只能验证 Gradle 的 debug 构建与 release 配置逻辑，不能声称完成签名 Release 实测。首次真实发布仍须由维护者推送后查看 Actions 运行结果。
