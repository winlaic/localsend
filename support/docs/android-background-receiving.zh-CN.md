# LocalSend 在 Android 16 / 17 上的后台发现与接收

2026-12-29 · 技术调研与选型建议 · 基线 [LocalSend 1.19.2+67 · 0ec50e58](https://github.com/localsend/localsend/tree/0ec50e5829e8cdb3e8b53379b25edccbdb42f47d)

[项目现状](#baseline) · [平台机制](#android) · [开源实现](#projects) · [ADB 限制](#adb-controls) · [国内 ROM](#rom-guide) · [实现方案](#design) · [真机验证](#tests)

## 1. 建议先做什么

**LocalSend 已经在传输期间启用前台服务，缺口在等待别人发现、发起请求和用户确认的阶段。** 界面脱离时应用还会主动释放网络 isolate。即使用户把三项系统设置全部打开，也无法替应用重建这条接收链路。

建议做一个默认关闭、由用户主动开启、通知里随时能停止的「后台接收」模式。首版目标是锁屏或划走界面后，另一台设备仍能发现手机，用户可以在通知中确认，文件能正确落盘。开机恢复单独选择，电池优化、自启动和任务锁按需引导。

| 优先级 | 建议 | 要解决的问题 |
| --- | --- | --- |
| P0 | 前台显式开启局域网接收，验证 `connectedDevice` 前台服务，后台与界面共用一套接收运行时 | 界面销毁后，发现、HTTP、接收决策和存储仍能工作 |
| P0 | 按需持有 `MulticastLock`，切网时重新绑定，保留按 IP、收藏地址直连 | 进程还活着，其他设备却搜不到 |
| P0 | 常驻状态通知、独立来件通知、可停止和超时处理，支持从系统快捷开关恢复 | 对方能连接，用户却没有机会确认 |
| P1 | 有条件的系统重建、开机及更新后恢复，按故障提供省电与厂商设置向导 | 进程被回收、重启或一键清理后失联 |
| P2 | 按真机数据调节锁策略，研究已配对设备的低功耗唤醒 | 降低长时间待机损耗，改善部分 ROM 的可达性 |
| 不采用 | 全天 CPU 锁、定时拉活、双进程互拉、依赖 ADB / Root / Shizuku、伪装其他服务类型 | 仍无法保证可达，还会扩大权限、耗电和维护成本 |

**发布边界。** Android 明确支持通过 `connectedDevice` 与本地设备传输数据。让任意陌生设备在没有已连接对端时无限期发现本机，官方没有给出同样明确的合规结论。先做用户明确开启、时限可见的接收窗口，验证实际设备交互与分发政策。建议原型默认 30 分钟，允许主动延长。持续模式和跨重启恢复等验证通过再开放。30 分钟是产品建议，系统没有规定这个时长。[Android 数据传输选型](https://developer.android.com/develop/background-work/background-tasks/data-transfer-options)与 [Play 前台服务申报示例](https://support.google.com/googleplay/android-developer/answer/13392821?hl=en)

**证据范围。** 已检查本地代码、锁定版本的插件源码、AOSP、官方文档、厂商支持资料和相关项目。当前连接的手机是 API 30，本机已有模拟器镜像为 API 35。未在 API 36/37 或目标国内 ROM 上复现、测耗电或验证成功率。下文区分源码能确定的行为、平台限制及建议试验，未修改应用或手机设置。只讨论能运行该 APK 的 Android 系统，厂商菜单需要按机型和版本复核。

<a id="baseline"></a>

## 2. 现在具体断在哪里

### 2.1 从打开到退出的调用链

| 时点 | 当前代码和影响 |
| --- | --- |
| 启动 | [Gradle](../../app/android/app/build.gradle) 配置 `compileSdk 36 / targetSdk 37`。[preInit / postInit](../../app/lib/config/init.dart) 初始化 Rust、Refena 和子 isolate，首页初始化后才请求局域网权限、启动 HTTP 服务和发现。权限拒绝会提示，随后仍尝试启动。后台冷启动不能照搬这条路径。 |
| 等待发现 | [发现服务](../../packages/localsend_isolates/lib/src/task/discovery/discovery.dart) 在启动时发公告，收到其他设备公告时由 [Rust discovery](../../packages/core/src/discovery/mod.rs) 发起 HTTP(S) 注册。主清单中没有独立的待机服务，项目中未找到主动获取 Wi-Fi 组播锁的实现。 |
| 收到请求 | [ReceiveController](../../app/lib/provider/network/server/controller/receive_controller.dart) 的 `onPrepareUpload` 通过 `Routerino.context` 进入接收页，快速保存也会先打开进度页。拒绝、发送方撤回和完成等分支同样要检查导航依赖。无界面时只让 socket 存活，不能完成接收。 |
| 已经传输 | [接收决策](../../app/lib/provider/network/server/controller/receive_controller.dart#L590) 与 [发送循环](../../app/lib/provider/network/send_provider.dart#L482) 调用 `TransferNotification.start`。[传输通知](../../packages/localsend_isolates/lib/util/transfer_notification.dart) 首次传输启动、最后一笔结束停止。[前台服务封装](../../packages/localsend_isolates/lib/util/foreground_service.dart) 用 `dataSync`，启用 CPU 和 Wi-Fi 锁，关闭开机和包更新自启，没有传后台 Dart 回调。后台快速保存临时启动服务还可能被拒绝。 |
| 回到前台 | [main.dart](../../app/lib/main.dart#L67) 在 Android 恢复时调 [ensureRunning](../../app/lib/provider/network/server/server_provider.dart#L385)，只探测 IPv4 回环 TCP。该处强制重绑组播仅针对 iOS。[本机 IP 监听](../../app/lib/provider/local_ip_provider.dart) 更新地址，不能证明组播已绑定新网卡。发现流异常结束已有延迟重试，初始绑定失败、组播不可用及无错误的断流还需分别处理。 |
| 界面脱离 | [detached 分支](../../app/lib/main.dart#L79) 派发 [IsolateDisposeAction](../../packages/localsend_isolates/lib/src/isolate/parent/parent_isolate_provider.dart#L99)，明确 kill 发现、上传、HTTP 服务三个 Dart isolate。即使 Rust 任务短暂残留，原事件与决策链也已断开。[Flutter 生命周期](https://api.flutter.dev/flutter/dart-ui/AppLifecycleState.html) 允许跳过回调，不能推断每次划走都会经过此分支。 |
| 快捷入口 | [QuickTileService](../../app/android/app/src/main/kotlin/org/localsend/localsend_app/QuickTileService.kt) 使用 [独立进程](../../app/android/app/src/main/AndroidManifest.xml)，点击会打开应用。它没有接收状态，也不持有接收服务。 |

**插件能尝试恢复服务。** [依赖锁定文件](../../pubspec.lock#L491) 对应 `flutter_foreground_task 9.2.2`。[插件清单](https://github.com/Dev-hwang/flutter_foreground_task/blob/b3d3d308724276565c473758ba08515230d7a03f/android/src/main/AndroidManifest.xml) 自带开机、更新和重启接收器。[原生服务](https://github.com/Dev-hwang/flutter_foreground_task/blob/b3d3d308724276565c473758ba08515230d7a03f/android/src/main/kotlin/com/pravera/flutter_foreground_task/service/ForegroundService.kt) 的[自动重启选项](https://github.com/Dev-hwang/flutter_foreground_task/blob/b3d3d308724276565c473758ba08515230d7a03f/lib/models/foreground_task_options.dart#L12) 默认开启，服务有条件返回 `START_STICKY`，处理 `onTaskRemoved`、`onDestroy` 和 `onTimeout`。[重启接收器](https://github.com/Dev-hwang/flutter_foreground_task/blob/b3d3d308724276565c473758ba08515230d7a03f/android/src/main/kotlin/com/pravera/flutter_foreground_task/service/RestartReceiver.kt) 在 Android 12+ 会检查电池优化豁免。[插件执行入口](https://github.com/Dev-hwang/flutter_foreground_task/blob/b3d3d308724276565c473758ba08515230d7a03f/android/src/main/kotlin/com/pravera/flutter_foreground_task/service/ForegroundTask.kt#L63) 需要非空回调才会执行相应 Dart 代码。即使服务和通知恢复，也不会凭空重建 LocalSend 的发现、HTTP 和 Refena。直接改 `autoRunOnBoot` 还会受到 `dataSync` 开机限制。

### 2.2 先定义“退出”和“能收到”

| 用户操作或系统事件 | 预期与处理 |
| --- | --- |
| Home、切应用、锁屏 | 可能仍有 Activity，随后可能进入缓存、冻结或设备休眠。单独记录，不视为主动停止。 |
| 返回键、关闭 Activity、划掉最近任务 | 实际生命周期取决于任务栈与 ROM。标准 [stopWithTask](https://developer.android.com/guide/topics/manifest/service-element) 默认 false，已启动服务可以继续。显式告知用户“关闭界面后仍接收”，提供停止按钮。 |
| 最近任务一键清理 | ROM 可能杀进程。任务加锁主要改善这一类清理，不能承诺挡住所有系统回收。 |
| 系统内存回收、崩溃 | 服务可尝试恢复**等待接收**，原 TCP、内存中的令牌、待决请求和文件描述符不可直接恢复。避免崩溃循环。 |
| Android 13+「活动应用」点停止 | 整个应用退出，无停止回调，已排的任务和闹钟仍可能执行。尊重停止，后续任务不能据旧开关自动复活。[系统停止规则](https://developer.android.com/develop/background-work/services/fgs/handle-user-stopping) |
| 应用详情「强行停止」 | 包进入 stopped 状态，Android 15+ 还会取消 PendingIntent。等待用户再次操作。解除停止也可能收到 `BOOT_COMPLETED`，要防止误判成重启。[Android 15 行为变化](https://developer.android.com/about/versions/15/behavior-changes-all) |
| 重启、覆盖更新 | 和普通回收分开。仅在用户另行启用持久恢复、凭据可用、权限及网络策略通过时恢复。限时窗口默认到此结束。 |

**端到端成功**需要另一台设备新发公告后看到本机，能发起受保护的请求，接收方能及时决定，文件完整写入。通知还在、进程有 PID、回环端口能连、发送方缓存里仍有头像，都不能单独证明这一点。

<a id="android"></a>

## 3. Android 16 / 17 的限制分几层

### 3.1 服务类型和启动资格

设备版本和应用 targetSdk 都影响规则。当前仓库 target 37，因此 Android 16 上也要遵守已经生效的 Android 12 至 15 限制。升级 compileSdk 在后续真正使用 API 37 符号时单独评估。

| 机制 | 能提供什么 | 对 LocalSend 的决定 |
| --- | --- | --- |
| `connectedDevice` 前台服务（FGS） | 官方列出的用途包括通过网络与外部设备交互、同网设备间传输。当前没有 `dataSync` 那项 6 小时配额，也不在 Android 15 的开机禁启类型表里。[类型和前置条件](https://developer.android.com/develop/background-work/services/fgs/service-types#connected-device) · [禁启表](https://developer.android.com/about/versions/15/behavior-changes-15) | 优先用于实际局域网收发和有明确用户意图的接收窗口。声明 `FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_CONNECTED_DEVICE`，服务类型和运行时类型一致。为实际收组播声明 `CHANGE_WIFI_MULTICAST_STATE`，也满足该类型的一项前置条件。无需为凑条件申请蓝牙或定位。 |
| `dataSync` FGS | 对 target ≥35，在 Android 15+ 后台同类型全应用累计 24 小时 6 小时，回到前台重置。超时回调后仅有数秒停止，配额耗尽再启会被拒绝。禁止从开机广播启动。[超时规则](https://developer.android.com/develop/background-work/services/fgs/timeout) | 现版用于传输，不能直接延长成全天接收。若迁移期保留，仅在符合条件的实际传输使用，验证 `onTimeout` 停止和通知清理。不要在待机时同时激活此类型。 |
| `shortService`、`specialUse`、`systemExempted` | 短任务约 3 分钟，不支持 sticky。特殊用途需证明通用类型均不匹配并在 manifest 描述具体子类型。系统豁免仅限特定资格。[服务类型清单](https://developer.android.com/develop/background-work/services/fgs/service-types) | 不将其作为绕过时限的后备类型。若纯监听用途无法得到认可，Play 版保留前台发现、明确对端的交互和正常传输。 |
| `START_STICKY` / `START_REDELIVER_INTENT` | 系统可能重建仍处于 started 的服务。前者可能收到空 Intent，后者会重投旧请求。系统恢复 sticky FGS 和应用自己从后台新启动的条件不同。[Service 契约](https://developer.android.com/reference/android/app/Service#START_STICKY) | 对仍有效的接收模式用 sticky，重读用户意愿和截止时间。禁止重放“接受文件”等旧决定。停止或到期后明确 `stopSelf`，不承诺恢复时延。 |
| Activity、快捷开关、通知、小组件 | 用户交互可提供启动机会。`TileService` 是系统按需绑定的控制入口。[启动豁免](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start) · [快捷开关](https://developer.android.com/develop/ui/views/quicksettings-tiles) | 首次授权在可见界面完成。以后用快捷开关启动，受限时退到可见确认页。不要等后台收到 UDP 或上传请求才尝试新建 FGS。 |
| 开机 / 包更新 | `RECEIVE_BOOT_COMPLETED` 配合 `BOOT_COMPLETED`、`MY_PACKAGE_REPLACED` 可作为特定启动入口。手动限制后台的应用可能收不到及时的开机广播，厂商还会再过滤。[后台限制](https://developer.android.com/topic/performance/background-optimization) · [直接启动](https://developer.android.com/privacy-and-security/direct-boot) | 单独授权恢复。正常开机等待首次解锁，避免 `LOCKED_BOOT_COMPLETED` 下读取用户证书、SAF 和偏好。核对合并清单，保证插件和自有接收器不会重复启动。 |
| JobScheduler / WorkManager、UIDT | Android 16 起，即使有 FGS 或用户放宽用电限制，常规及加急任务仍受配额影响。周期工作最短 15 分钟且不保证准点。用户发起的数据传输任务 UIDT 有专门条件。[配额](https://developer.android.com/topic/performance/power/power-details) · [周期工作](https://developer.android.com/develop/background-work/services/alarms) · [UIDT](https://developer.android.com/develop/background-work/background-tasks/uidt) | 可做清理或用户明确触发的大文件任务，无法一直在端口等任意来件。UIDT 也不适合仅由远端发起的发现请求。 |

[系统启动流程](https://developer.android.com/develop/background-work/services/fgs/launch)要求快速提升服务。原生端先发布“正在准备接收”，再异步初始化 Flutter 和 Rust。处理 `ForegroundServiceStartNotAllowedException`、`SecurityException`、初始化超时和端口冲突，失败时撤下就绪状态。前台服务只提高进程重要性，不能禁止系统回收。

[Google Play 政策](https://support.google.com/googleplay/android-developer/answer/16559646?hl=en)要求用途与核心功能相关、用户主动或可感知、可以停止、不能无损推迟且只运行必要时长。申报时展示用户开启、与实际外部设备连接、来件决策、收发及停止流程。**满足 manifest 权限检查不等于 Play 已认可长期待机。** 自用、直装和 F-Droid 也受 Android 平台和厂商限制。

### 3.2 进程、CPU、网络和组播是四件事

| 层面 | 约束 | 建议 |
| --- | --- | --- |
| 缓存进程 | AOSP 的 [Cached Apps Freezer](https://source.android.com/docs/core/perf/cached-apps-freezer) 能暂停进程所有线程。Android 14+ 在该应用所有进程均被冻结时还可终止活动 TCP 连接。即使 PID 仍在也可能没有任何响应。 | 真正执行接收的进程持有合法前台服务。不要只在另一个进程放一条通知。 |
| 内存 | [低内存回收](https://developer.android.com/topic/performance/issues/lmk) 与 [Android 17 的应用内存上限](https://developer.android.com/about/versions/17/behavior-changes-all) 是不同机制。后者随设备 RAM 和可见性变化，有些设备不启用。 | 单实例、流式写盘，控制大文件列表、缩略图、队列、历史和日志的内存。对比待机和峰值内存，区分回收原因。 |
| Doze / App Standby | [Doze](https://developer.android.com/training/monitoring-device-state/doze-standby) 可暂停网络、忽略普通唤醒锁、推迟作业。有效 FGS 能改善应用待机分层，但设备级 Doze 仍须单独验证。电池优化部分豁免能让应用在 Doze 使用网络和部分唤醒锁，不能解除所有限制。 | 需要长时间锁屏可达时再解释豁免。用 `isIgnoringBatteryOptimizations`、`isBackgroundRestricted` 分开检查。优先打开 `ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS`。直接申请 `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` 须另行确认核心功能受损及政策适用性。 |
| 低功耗待机、系统省电、流量节省 | 开启 [Low Power Standby](https://developer.android.com/reference/android/os/PowerManager#isLowPowerStandbyEnabled()) 时，非交互且不在维护窗口的非豁免应用即使有 FGS，网络和唤醒锁也可能失效。部分 ROM 另有睡眠断网。[流量节省](https://developer.android.com/develop/connectivity/network-ops/data-saver) 还与计费网络相关。 | 分开显示已知状态，如 `isLowPowerStandbyEnabled`、可用时的 `isExemptFromLowPowerStandby`、省电模式及网络是否受限。不要用一个“已无限制”概括。 |
| CPU 部分唤醒锁 | `PARTIAL_WAKE_LOCK` 让 CPU 在熄屏后继续运行，不保持界面、不恢复进程，也不能保证网络。 | 只在实际传输、必要的短时提交和收尾使用，带超时和异常释放，按传输进展续期。等待人工决定时不长期持有。[唤醒锁建议](https://developer.android.com/develop/background-work/background-tasks/awake/wakelock/best-practices) |
| Wi-Fi 性能锁 | 现插件使用 `WIFI_MODE_FULL_HIGH_PERF`。API 34 起该模式已弃用，按 [WifiManager 文档](https://developer.android.com/reference/android/net/wifi/WifiManager#WIFI_MODE_FULL_HIGH_PERF) 映射至低延迟锁，受已连 AP、亮屏、应用在前台等条件限制。 | 不把 `allowWifiLock` 当作熄屏保网措施。对传输测吞吐和功耗再决定是否保留。 |
| Wi-Fi 组播过滤 | [MulticastLock](https://developer.android.com/reference/android/net/wifi/WifiManager.MulticastLock) 让 Wi-Fi 栈接收本可能被过滤的组播，额外流量会耗电。它无法解决 AP 隔离、路由器过滤、系统断网或 CPU 深睡。 | 仅在有合适 Wi-Fi 且用户要求持续可发现时持有。启动发现前获取，停用、切网、到期或初始化失败时释放。传输中若不再需要发现也可释放。不能只在接收方点击“扫描”时持有，否则容易错过远端发来的公告。 |
| 局域网权限 | Android 16 采用可选测试机制，曾临时使用 `NEARBY_WIFI_DEVICES`。Android 17 且 target ≥37 时，`ACCESS_LOCAL_NETWORK` 覆盖 TCP 入站和出站、UDP 单播、组播和广播，包括 Rust socket。[官方权限矩阵](https://developer.android.com/privacy-and-security/local-network-permission) | 复用 [MainActivity 的权限入口](../../app/android/app/src/main/kotlin/org/localsend/localsend_app/MainActivity.kt#L134)。在开启、冷恢复和重新进入应用时复核。拒绝或撤销时停止宣称“可接收”，后台不得自行弹权限框。 |

[Android vitals](https://developer.android.com/google/play/vitals/excessive-wakelock) 对非豁免的后台或前台服务部分唤醒锁，按 24 小时累计达到 2 小时判定过量。28 天内超过 5% 的会话受影响时，可能降低 Play 可见性。这是质量指标，与服务的 6 小时限制不同。组播锁也要独立计量能耗。

### 3.3 其他自启动、唤醒和守护办法

| 方案 | 适用范围与取舍 |
| --- | --- |
| 网络回调、带 PendingIntent 的网络请求 | [ConnectivityManager](https://developer.android.com/reference/android/net/ConnectivityManager) 可监听符合条件的网络出现、消失和地址变化，部分 PendingIntent 注册能在进程不在时通知应用。网络出现不等于有来件，也不自动具备启动 FGS 的资格。静态注册 `CONNECTIVITY_ACTION` 对当前 target 不可用。优先用于运行中的服务重绑。 |
| CompanionDeviceManager、BLE 过滤扫描 | [伴生设备配对](https://developer.android.com/develop/connectivity/bluetooth/companion-device-pairing) 和 [BLE 后台扫描](https://developer.android.com/develop/connectivity/bluetooth/ble/background) 能为真正关联的设备提供在场回调、匹配广播后唤醒等能力，部分场景可申请关联设备后台启动权限。要新增配对、广播、权限和跨端协议。同一 Wi-Fi 上的任意电脑不会自动变成 Android 伴生设备。只在固定设备配对产品中研究。 |
| mDNS / NSD、Wi-Fi Direct、Wi-Fi Aware、NFC | 可以另建发现、近场触发或建链方案。[NSD](https://developer.android.com/reference/android/net/nsd/NsdManager) 的系统发现与选择器只覆盖相应服务，不能接管当前自定义 UDP 加 HTTPS 协议。可研究主动碰一碰或扫码打开接收，不能保证任意旧客户端唤醒已死进程。 |
| FCM 高优先级消息、厂商推送 | 可为真实、用户可见的远端事件提供短时工作机会，高优先级可能被降级。[Doze 与 FCM](https://developer.android.com/training/monitoring-device-state/doze-standby) · [后台启动豁免](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start) 需要额外信令、设备寻址和联网，国内 GMS 可用性不统一，无法覆盖离线局域网。 |
| 精确闹钟、允许空闲时触发的闹钟、定时任务 | [闹钟](https://developer.android.com/develop/background-work/services/alarms) 有权限、用途和频率要求。适合用户指定的准时动作。周期重启会有空窗，不能拿闹钟、心跳、WebSocket 或轮询替代本地接收。时限到期用单调时钟校验并拒绝过期请求，不索取精确闹钟权限。 |
| 进程内健康检查、Binder 死亡通知 | 适合已经运行的宿主发现某个组件退出，触发限次恢复。监听者与服务同死时不会工作，跨进程也不能抵抗强行停止。LocalSend 已有监听错误及回环探测，应补齐网络切换和失败状态。 |
| 双进程互保、原生守护子进程、定时广播、不可见 Activity、静音音频、悬浮窗 | 无法形成可靠的 Android 生命周期契约。伪造前台用途或干扰用户停止还涉及商店政策。Android 15 起仅有悬浮窗权限也不足以满足相应的后台启动豁免。不采用。 |
| 无障碍、通知监听器、输入法、常开 VPN、设备所有者、系统应用、Root | 各有独立授权与用途。普通文件接收无须这些能力。专用企业受管设备可另评估设备策略和厂商白名单，不能作为普通零售手机方案。Android 长期未使用应用还可能被[休眠和回收权限](https://developer.android.com/topic/performance/app-hibernation)，下一次开启须重新检查。 |

<a id="projects"></a>

## 4. 其他项目已经做到了什么

### LocalSend 上游已有高度相关的尝试

- [PR #3471](https://github.com/localsend/localsend/pull/3471) 在调研时仍开放，GitHub 返回 `mergeable_state=dirty`。其 [Android 首个提交](https://github.com/localsend/localsend/commit/23941648356dd2f40b20a806cc01bb0e5007a5e7) 实现快捷开关、接收服务和无界面入口。查看的 [ReceivingService](https://github.com/localsend/localsend/blob/8d6d0e66d2c23b32a9edd86749e297d5a365477c/app/android/app/src/main/kotlin/org/localsend/localsend_app/ReceivingService.kt) 有 `connectedDevice`、`START_STICKY`、三类通知和 `receiverMain`，界面接管前尝试关闭后台引擎。作者称开发时手测过 Android 16，最终变基版本未重新上真机。值得复用交互和测试思路，不能据此推定熄屏整夜、切网、并发接管或国内机型已通过。
- [PR #3251](https://github.com/localsend/localsend/pull/3251) 曾提出开机接收器、周期 WorkManager 和 WebSocket，已关闭。即使有外部连接，原协议仍要求本地 UDP 和 HTTP(S) 处于可用状态。无需引入服务器依赖。

### 四个项目的可借鉴部分

| 工程与核对版本 | 实际机制 | 对本项目的启发 |
| --- | --- | --- |
| [Termux e61a5b](https://github.com/termux/termux-app/blob/e61a5bec9cb0a4b69476c35d08381a3ab94c6c4d/app/src/main/java/com/termux/app/TermuxService.java#L305) 和 [Termux:Boot a8493b](https://github.com/termux/termux-boot/blob/a8493bd6ba016bc370af34aa65fcbe065cc00ced/app/src/main/java/com/termux/boot/BootReceiver.java) | 会话服务前台运行，返回 `START_NOT_STICKY`。用户切换 wake lock 时同时取 CPU 部分锁和 Wi-Fi 高性能锁，关闭或销毁时释放。Boot 插件扫描启动脚本并交 JobScheduler，由 [BootJobService](https://github.com/termux/termux-boot/blob/a8493bd6ba016bc370af34aa65fcbe065cc00ced/app/src/main/java/com/termux/boot/BootJobService.java) 请求执行。该 [Termux 分支 target 为 28](https://github.com/termux/termux-app/blob/e61a5bec9cb0a4b69476c35d08381a3ab94c6c4d/gradle.properties)。 | 借鉴明确开启、状态可见、随时释放。不要把旧 target 的启动条件或长时间无超时持锁照搬到 target 37。 |
| [Shizuku 主线 b844bc](https://github.com/RikkaApps/Shizuku/blob/b844bc491f1790c72328e1a8e5b2349f8978f0ea/manager/src/main/jni/starter.cpp) 与 [thedjchi 分支 15ade0](https://github.com/thedjchi/Shizuku/blob/15ade0e40042dc72f0e502d50b4cb16e3a19095e/manager/src/main/java/moe/shizuku/manager/service/WatchdogService.kt) | 主线由 shell 或 Root 拉起独立服务，[开机代码](https://github.com/RikkaApps/Shizuku/blob/b844bc491f1790c72328e1a8e5b2349f8978f0ea/manager/src/main/java/moe/shizuku/manager/receiver/BootCompleteReceiver.kt) 检查上次启动方式、Root 或特权配置。分支明确有 `specialUse` 前台 watchdog，用 [Binder 状态机](https://github.com/thedjchi/Shizuku/blob/15ade0e40042dc72f0e502d50b4cb16e3a19095e/manager/src/main/java/moe/shizuku/manager/utils/ShizukuStateMachine.kt) 区分正常停止和崩溃，进入 `CRASHED` 才请求重启。 | 借鉴事件驱动和主动停止优先。watchdog 本身也要存活。无需为普通 APK 增加 shell 服务、无线调试或特权授权。 |
| [KDE Connect Android 510489](https://github.com/KDE/kdeconnect-android/blob/510489b78851d8e404c9ffc42094bd578861116c/src/main/java/org/kde/kdeconnect/BackgroundService.kt) | `connectedDevice`、sticky、前台通知、非蜂窝网络监听。[启动广播](https://github.com/KDE/kdeconnect-android/blob/510489b78851d8e404c9ffc42094bd578861116c/src/main/java/org/kde/kdeconnect/KdeConnectBroadcastReceiver.kt) 处理重启和更新，检查 `wasForceStopped`。[局域网实现](https://github.com/KDE/kdeconnect-android/blob/510489b78851d8e404c9ffc42094bd578861116c/src/main/java/org/kde/kdeconnect/backends/lan/LanLinkProvider.kt) 在网络变化时重新公告。 | 最接近的服务生命周期参考。但它有配对语义，使用 UDP 广播，不能替代 LocalSend 的组播测试。 |
| [Syncthing Android fork fc574d](https://github.com/researchxxl/syncthing-android/blob/fc574dbf56161b00ea523295bdeaadf2ae3bd22a/app/src/main/java/com/nutomic/syncthingandroid/service/RunConditionMonitor.java) | [开机接收器](https://github.com/researchxxl/syncthing-android/blob/fc574dbf56161b00ea523295bdeaadf2ae3bd22a/app/src/main/java/com/nutomic/syncthingandroid/receiver/BootReceiver.java) 先查偏好，运行条件包含充电、电量、计费网络和网络白名单。[清单](https://github.com/researchxxl/syncthing-android/blob/fc574dbf56161b00ea523295bdeaadf2ae3bd22a/app/src/main/AndroidManifest.xml) 声明 `specialUse`。 | 借鉴条件化运行，长时间接收可优先提供“仅充电时”。避免首版为读取 SSID 额外索取敏感权限。该项目的服务类型不能直接证明 LocalSend 也适用。 |

<a id="adb-controls"></a>

## 5. 你记得的 ADB 限制，最可能是「停止限制子进程」

**最符合 Termux 线索的是 Phantom Process Killer。** Android 16 AOSP 的[简体中文资源](https://github.com/aosp-mirror/platform_packages_apps_settings/blob/0fb38ed81e9b49d5da4be8f50d9d69865c1192e8/res/values-zh-rCN/strings.xml#L5500-L5501)把开关命名为「停止限制子进程」，说明是「停止限制应用子进程的系统资源用量」。[开发者选项控制器](https://github.com/aosp-mirror/platform_packages_apps_settings/blob/0fb38ed81e9b49d5da4be8f50d9d69865c1192e8/src/com/android/settings/development/PhantomProcessPreferenceController.java#L53-L82) 会把开关值取反后写入监控标志。部分系统有这个 UI，另一些 ROM 会隐藏。因此记得要用 ADB 很合理，但在 Android 16 上并非一律只能用 ADB。

- **管什么。** Termux 启动 shell、编译器、Linux 工具等，会产生 Android 未按普通应用组件管理的子进程。Android 16 AOSP [默认上限为 32](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android16-release/services/core/java/com/android/server/am/ActivityManagerConstants.java#243)，可被设备配置覆盖。[裁剪逻辑](https://github.com/aosp-mirror/platform_frameworks_base/blob/android16-release/services/core/java/com/android/server/am/PhantomProcessList.java#L407-L447) 比较的是系统所跟踪的这类进程总数，不能解读为每个应用最多开 32 个线程。
- **不管什么。** [Android 16 的 ActivityManagerService](https://github.com/aosp-mirror/platform_frameworks_base/blob/android16-release/services/core/java/com/android/server/am/ActivityManagerService.java#L15192-L15279) 单独检查普通应用进程 CPU 使用，再按监控标志检查 phantom 子进程。关掉它不会取消常规进程的资源检查、Doze、缓存冻结或内存回收。
- **为什么不用于 LocalSend。** 现有 Dart isolate、FRB 加载的 Rust 库和 Tokio 工作线程均在应用进程中。Android 管理的 `:quick_tile_service` 也不是 Termux 那类子进程。修改这个全局开关无法补回已释放的 isolate，也无法放行被过滤的组播包。

### 5.1 先只读确认

以下命令供测试机排查，本次没有执行任何设置写入。输出 `null` 或空值表示该层可能没有显式覆盖，不能直接判断功能已关闭。

```sh
adb shell settings get global settings_enable_monitor_phantom_procs
adb shell getprop persist.sys.fflag.override.settings_enable_monitor_phantom_procs
adb shell device_config get activity_manager max_phantom_processes
```

按 [Android 16 FeatureFlagUtils](https://github.com/aosp-mirror/platform_frameworks_base/blob/android16-release/core/java/android/util/FeatureFlagUtils.java#L243-L277)，有 Context 的读取优先查 `Settings.Global`，其次是持久属性，再用默认值 `true`。`false` 表示关闭监控。旧教程的 `adb shell settings put global settings_enable_monitor_phantom_procs false` 修改的是整机设置。开发者选项写的是另一层，已有全局覆盖时拨动 UI 未必改变实际结果。若历史操作前全局值为 `null`，恢复方法是 `adb shell settings delete global settings_enable_monitor_phantom_procs`，若原本有值则恢复原值。此处用于辨认历史命令，**不推荐为 LocalSend 执行**，也不建议把进程上限改成极大值或关闭全局配置同步。Android 17 和各 ROM 应按实际构建复核这些内部键。

### 5.2 如果记忆中的命令不同

| 记得的命令或现象 | 实际控制项 | 对本项目的意义 |
| --- | --- | --- |
| `device_config … activity_manager_native_boot use_freezer`，开发者选项「暂停执行已缓存的应用」 | [缓存冻结](https://source.android.com/docs/core/perf/cached-apps-freezer)，影响进入 cached 状态的整个应用进程 | PID 仍在但不响应时值得排查。用 `adb shell device_config get activity_manager_native_boot use_freezer` 和 `dumpsys activity` 的 `Apps frozen` 交叉确认。不要要求用户全局关闭。 |
| `dumpsys deviceidle disable`、`deviceidle whitelist +包名` | [设备空闲控制器](https://android.googlesource.com/platform/frameworks/base/+/235845d/services/core/java/com/android/server/DeviceIdleController.java) 的整机禁用和单应用白名单是两种操作 | 仅锁屏较久失败时优先查它。用 `adb shell dumpsys deviceidle whitelist` 对照应用内检测。正常产品走单应用系统设置。 |
| `RUN_ANY_IN_BACKGROUND`、`RUN_IN_BACKGROUND`、`am set-standby-bucket` | [后台执行限制与待机分桶](https://developer.android.com/topic/performance/power/test-power) | 可能影响开机广播、前台服务和任务配额。`allow` 不能解锁厂商自启动或令应用永驻。 |
| `am memory-limiter` | [Android 17 内存限制器](https://developer.android.com/about/versions/17/behavior-changes-all)，支持 `status`、按 UID 忽略和按 PID 调试上限 | 只在支持的设备查 `adb shell am memory-limiter status`。37.0 / 37.1 查 `REASON_OTHER` 与描述 `MemoryLimiter:AnonSwap`，37.2 起查 `REASON_MEMORY_LIMITER`。优先解决实际内存占用。 |
| `max_cached_processes`、开发者选项「后台进程限制」或「不保留活动」 | 缓存进程数量、界面销毁策略 | 可用于制造测试压力。“不保留活动”只能验证 Activity 重建，无法等价模拟完整进程死亡。恢复开发者选项的系统默认即可。 |

<a id="rom-guide"></a>

## 6. 国内 ROM 的引导应按故障出现

**第一次开启**只解释局域网可见范围、通知用途和停止方式。先用另一台设备做一次前台基准，随后锁屏再试。用户需要跨重启自动接收时，再提供厂商自启动引导。只有发生锁屏断联或一键清理失效时，才优先显示对应设置。

| 现象 | 优先检查 | 此时不必先做 |
| --- | --- | --- |
| 亮屏前台也连不上 | Android 17 局域网权限、WLAN 联网控制、同网段、访客隔离、HTTPS 和端口 | 关闭省电或开启自启 |
| 同一时间按 IP 能发，列表里找不到 | 组播收包、网卡绑定、AP 组播过滤、对端能否收到反向注册 | 关闭子进程监控 |
| Home 后可用，划走马上失效 | 是否仍有接收服务、Flutter 是否 detached、接收决策是否依赖界面 | 归因于 Doze |
| 只在一键清理后失效 | 最近任务加锁、系统管家清理策略、退出记录 | 要求所有人解除电池优化 |
| 熄屏一段时间后收不到，点亮即恢复 | 断电测试 Doze、单应用后台用电、休眠断网、低功耗待机、组播过滤 | 反复重启进程 |
| 重启解锁后不恢复 | 恢复偏好、包停止状态、后台受限、开机广播到达记录、ROM 自启动、凭据和目录是否可用 | 仅给最近任务加锁 |
| 对端卡在等待，手机无提醒 | 来件通知权限及通道、勿扰、锁屏隐私、待决事件与通知动作 | 增加唤醒锁 |

### 6.1 按品牌提供可搜索的设置词

下表是帮助文案的依据。厂商地区、手机版本和安全中心版本会改变菜单。标为旧版或海外资料的条目仅作搜索提示，不应在 Android 16 国行版硬编码完整路径。

| 系统 | 优先找的选项 | 证据和限制 |
| --- | --- | --- |
| 小米、Redmi，HyperOS / MIUI | 「应用智能省电」选「无限制」，检查「自启动」或「后台自启动」。一键清理场景找「后台锁定」或手机管家加速里的锁定应用。 | 小米开发者文档分别说明[自启动](https://dev.mi.com/xiaomihyperos/documentation/detail?pId=1624)和 [Powerkeeper](https://dev.mi.com/xiaomihyperos/documentation/detail?pId=1628)。[Redmi 官方说明](https://www.mi.com/global/support/faq/details/KA-524985/)明确任务锁针对一键清理。 |
| OPPO、一加国行，ColorOS | 找「应用耗电管理」「允许后台活动」或相近选项。若存在单独自启动开关，再检查它。最近任务卡片菜单查看小锁。 | [OPPO 后台用电说明](https://support.oppo.com/en/answer/?aid=2167255)和 [ColorOS 16 手册第 28 页](https://sgp-sow-cms.oppo.com/oppo-api/officialWebsiteEquipmentUserManual/v1/getFile?id=2009145735005122563#page=28) 来自海外站。一加国行菜单需实机复核。 |
| realme UI | 「电池」内找应用电池管理和允许后台活动。 | [realme UI 6 / 7 官方指引](https://www.realme.com/ph/support/kw/doc/2068409)，海外版。 |
| vivo、iQOO，OriginOS | 搜「自启动」「后台耗电管理」「允许后台高耗电」，最近任务卡片查锁定。 | [vivo 客服资料](https://kefu.vivo.com.cn/robot/imgmsgData/799ea11757694d8686c8003e5864c190/index_1.html) 为旧版，未确认 OriginOS 6 同名同路径。 |
| 荣耀 MagicOS | 「应用启动管理」关闭自动管理，按需打开允许后台活动、自启动。厂商另列关联启动，只有跨应用拉起需求时再排查。检查任务锁和 WLAN 联网。 | [后台运行](https://www.honor.com/cn/support/content/zh-cn00428704/)与[消息延迟](https://www.honor.com/cn/support/content/zh-cn00685514/) |
| 华为 EMUI、可运行 APK 的旧系统 | 「启动管理」、多任务锁、WLAN 联网和「休眠时始终保持网络连接」。后者可能是全局选项，须解释代价。 | [华为支持](https://consumer.huawei.com/cn/support/content/zh-cn00458250/)标注 HarmonyOS 4.x 及以下，只作历史对照，不纳入 Android 16 验收。 |
| 三星 One UI、原生 Android | 三星查「后台使用限制」及深度休眠列表，必要时放入从不休眠。原生先看应用电池是否受限。 | [三星官方说明](https://www.samsung.com/ca/support/mobile-devices/galaxy-phone-sleeping-apps/) · [Android 后台限制](https://developer.android.com/topic/performance/background-optimization) |

### 6.2 能检测和不能检测的状态

标准 API 能读通知总开关、单通道重要性、局域网权限、后台受限状态和 Doze 豁免。厂商自启与最近任务锁没有可依赖的跨厂商公开读取接口，显示「需手动确认」，切勿把「打开过设置页」记为已授权。后台任务锁与需要密码的隐私应用锁是两件事。

默认跳到 `ACTION_APPLICATION_DETAILS_SETTINGS`，通知问题可直达通知或通道设置。只对有文档且通过当前 ROM 验证的入口做增强，如[小米适配 FAQ](https://dev.mi.com/docs/appsmarket/technical_docs/adaptation_FAQ/)给出的 `miui.intent.action.OP_AUTO_START`。解析不到或抛出异常时回到应用详情并给出搜索词。返回后重新读取标准状态，提供“再测一次”，拒绝后不循环弹窗。

<a id="design"></a>

## 7. 建议的实现

### 7.1 一套接收运行时，多个控制入口

建议在应用主进程增加非导出的 Android `ReceivingService`，用 Kotlin 管理前台服务、通知、锁和网络回调。**同一进程只允许一个所有者启动发现和 HTTP。** 先验证由 Application 级对象持有可复用的 FlutterEngine 和 Refena 容器，Activity 只负责附着或脱离，服务按需延长运行时寿命。没有 Activity 的冷启动必须能初始化同一个接收入口。不能复用的 UI 插件应拆出去。

```text
可见界面 / 快捷开关 / 通知 / 合格的恢复事件
                   ↓
Android ReceivingService  ── 前台通知、网络回调、按需锁、停止
                   ↓
一个 FlutterEngine + Refena 容器  ←→  Activity 挂接与脱离
                   ↓
      parentIsolateProvider 的现有 actions
             ↙                  ↘
      发现 isolate             服务 isolate
           ↓                       ↓
    Rust UDP 与注册         Rust HTTPS、决策和文件写入
```

选择这个结构有直接的代码依据。[FRB HTTP 服务](../../packages/localsend_isolates/rust/src/api/server.rs#L219) 和 [FRB 发现服务](../../packages/localsend_isolates/rust/src/api/discovery.rs#L256) 都有进程内全局实例，新启动会先停掉之前的实例。两个 FlutterEngine 分别执行原初始化，可能让传输中的服务被接管。若共享引擎与 UI 插件不兼容，备选为**固定一个无界面引擎独占网络**，UI 通过命令与状态订阅接入。不要在每次打开界面时迁移正在等待或传输的会话。[FlutterActivity 引擎生命周期](https://api.flutter.dev/javadoc/io/flutter/embedding/android/FlutterActivity.html)

| 修改点 | 原型必须满足的条件 |
| --- | --- |
| `config/init.dart`、`main.dart` | 抽出无 `BuildContext` 的初始化。分离权限弹窗、路由、刷新率、分享入口。已开启待机或仍在传输时，Activity 的 `detached` 只解绑 UI。等没有界面、接收意愿和在途工作后，再显式停止 Rust 服务与发现并释放 isolate。 |
| `MainActivity.kt`、Android MethodChannel | 把 [SAF 建目录、创建文件、打开描述符](../../packages/localsend_isolates/lib/src/task/server/file_saver.dart#L43) 和媒体扫描改由引擎级插件用 Application Context 处理。选目录、申请权限仍交 Activity。验证持久 URI 授权、外置卡、重启后证书可读性、相册缓存转存和授权撤销。 |
| `QuickTileService.kt` | 现有 `:quick_tile_service` 与主进程不共享内存。原型优先移回主进程，或通过显式 IPC 查询状态。只返回服务确认的真实状态，点击失败回到可见页，锁屏敏感操作先解锁。 |
| `ForegroundService` 与 `TransferNotification` | 待机意愿与传输计数分开，停止最后一个会话不能误停待机。后台接收开启时，由同一服务管理局域网收发及通知。未开启时保留普通传输保护。迁移时禁止重复起两个服务、重复拿锁或让插件按旧状态重启。 |
| `serverProvider` 和发现 | 保持现有「先同步 `SyncState`、再启动服务」顺序。确认 HTTP 启动成功才启用可接收公告。通过 [IsolateDiscoveryRestartAction](../../packages/localsend_isolates/lib/src/isolate/parent/actions.dart#L174) 重绑，避免把 isolate 调度塞到 `src/task` 里。 |

### 7.2 从启动到恢复

1. **开启**。可见页确认网络、目录与通知可用。用户选择本次时长，记录模式和截止时刻。启动服务后显示准备中，收到 HTTP 和发现两侧状态再显示「可接收」或「仅可通过地址连接」。时间到后不接受新请求，已有传输继续到结束。用户显式点击“全部停止”时说明会中断传输，按原协议取消。
2. **切网**。订阅 [NetworkCallback](https://developer.android.com/develop/connectivity/network-ops/reading-network-state)，跟踪 Wi-Fi、以太网、地址与路由变化，兼顾热点、VPN 及无互联网的局域网。不要以公网验证通过作为必要条件。事件合并后刷新本机地址，检查 HTTP，按新接口重新加入组播并公告。区分绑定失败、无网络、仅组播异常和真正的服务崩溃。HTTP 正常时避免无谓重启导致会话失效。
3. **失去网络**。释放不需要的锁，立即移除可接收状态。临时切换允许短暂等待。长时间无可用网络时停止服务并保留可恢复入口，无法合法后台重启时提示用户点击。不要在后台持续扫子网或每几秒发心跳。
4. **进程重建**。在空 Intent 下检查是否仍在有效期、是否被用户停止、权限是否完整、网络是否符合条件。只重建等待接收的环境。清除失效通知，标记被中断的记录，不重放接受结果。仅对可恢复故障有限次退避重试，连续失败停止并显示可理解的原因。
5. **开机或升级**。持久模式才参与。检查用户已解锁、`ApplicationStartInfo.wasForceStopped()`、近期 `ApplicationExitInfo`、恢复偏好和用户停止标记。[`REASON_USER_REQUESTED`](https://developer.android.com/reference/android/app/ApplicationExitInfo#REASON_USER_REQUESTED) 也可能由移除最近任务触发，不能唯一判定停止入口。无法区分时保守等待用户点按。没有可用网络就延后提示，禁止为绕开启动限制拉起 Activity。
6. **停止**。先撤销接收意愿，停止对公告作答，撤下来件通知并释放待决请求。取消网络回调、锁和重试，停止服务。若用户仍在前台，明确区分“停止后台接收”和“关闭所有接收”。禁止延迟回调、旧闹钟或旧通知反向开启。

### 7.3 后台能决定，也能安全拒绝

- **通知分层。** 低打扰的服务状态和“停止”，独立的来件通知和“查看 / 接受 / 拒绝”，另设完成通知。Android 13+ 即使拒绝 `POST_NOTIFICATIONS` 也能启动 FGS，但通知栏里可能看不到来件。建议把可用的来件通道设为手动后台接收的产品前提，缺失时退回前台处理。勿扰和锁屏隐藏另行解释。[通知权限](https://developer.android.com/develop/ui/views/notifications/notification-permission)
- **后台不强弹页面。** 拆出无 UI 的接收决策逻辑，界面旁听状态。点击查看用直接指向 Activity 的 PendingIntent，接受或拒绝使用显式、不可变、仅本应用接收的动作。锁屏默认隐藏文件名、内容和缩略图，接受需解锁。避免全屏来电通知和后台自动拉起页面。[后台界面启动规则](https://developer.android.com/guide/components/activities/secure-bal)
- **把决定绑定到请求。** [Dart 服务 isolate](../../packages/localsend_isolates/lib/src/isolate/child/server_isolate.dart#L576) 目前以文件 ID 列表或 null 回答，[Rust bridge](../../packages/localsend_isolates/rust/src/api/server.rs#L485) 取出当前唯一的待决 responder。通知动作可能晚到，应从通知到 Dart、直至 Rust 一路传递预期 `sessionId`，包括拒绝。Rust 在同一把锁下比对会话再取走 responder。Dart 侧也须在修改接收会话前检查标识，避免过期动作覆盖新会话的写入配置。通知另带本次运行标识，动作唯一且幂等。A 撤回后到达的旧按钮绝不能决定 B。
- **设置等待期限。** [核心的 prepare-upload](../../packages/core/src/http/server/v2.rs#L308) 使用一次性决策通道，等待决定或发送端取消。只有一个上传槽。通知失败、用户未决超时、撤回、断连或网络切换导致会话终止时，按原事件链拒绝或取消，撤下对应通知。旧消息不能占住后续请求。
- **限制暴露面。** 后台默认手动确认，先不扩展到网页上传和剪贴板。若另行启用无人值守接收，建议只允许 HTTPS 下已验证证书的收藏设备，读取 [event.senderFingerprint](../../app/lib/provider/network/server/controller/receive_controller.dart#L89)。明文自报指纹、匿名浏览器和别名都不能据此免确认。保留 PIN、容量与路径检查，限制通知频率。
- **注意接口边界。** [HTTP 服务](../../packages/core/src/http/server/mod.rs#L230) 监听 IPv4 和可用的 IPv6 通配地址，发现的接口过滤不能证明 HTTP 也受限。若产品承诺“仅指定局域网”，需在监听地址或入站连接上实施并验证相同策略，切网与 VPN 期间也要生效。

<a id="tests"></a>

## 8. 复现与验收计划

以下是下一阶段的实验设计，尚无实测数据。任何修复前先在同一台目标手机、同一版本和同一路由器上复现。记录失败在哪一步，再改一个变量复测。

### 8.1 让“搜不到”可复现

1. 两台设备连同一局域网，关闭 AP 客户端隔离，记录手机型号、Android API / ROM 版本、LocalSend 构建、权限、电源与网络条件。前台先完成一次新发现、手动确认和文件校验。另用无互联网 Wi-Fi 重复。
2. 固定接收手机不动，每轮只改变一个状态。发送端避免命中历史设备、收藏和子网扫描结果。用[分阶段发现实现](../../packages/core/src/discovery/mod.rs#L337)的日志区分公告、已知地址和子网扫描。只看最终列表可能掩盖组播故障。
3. 在授权的测试网络上用对端日志或抓包分段记录。默认 IPv4 组为 `224.0.0.167`，IPv6 为 `ff12::fd3a:e420`，默认 UDP / TCP 端口均为 `53317`，自定义配置以实际为准。[默认常量](../../packages/localsend_isolates/lib/constants.dart) · [IPv6 绑定](../../packages/localsend_isolates/rust/src/api/discovery.rs#L268)
4. 测两个方向。发送端发 UDP 公告，手机收到后向发送端发 `/api/localsend/v2/register`。发送端随后向手机发 `prepare-upload`，手机显示通知，用户确认，上传、写盘并比对文件。另测手机主动公告和发送端按 IP 直连。用正常 LocalSend 客户端校验 TLS，普通 TCP 探针只测端口。
5. 以「现版 → 仅前台服务和独立接收运行时 → 加组播锁 → 加单应用电池豁免 → 加厂商自启动 → 加任务锁」分组。每次只改一项并记录原值。自启动用重启验证，任务锁用一键清理验证。组播锁的对照实验要在同一 AP 上重复。
6. 长时测试保持手机不充电、不接调试器、不频繁轮询。持续向手机探测会改变休眠条件。用独立静置轮次在 5 分钟、30 分钟、2 小时和整夜时首次探测。窗口应覆盖测试时点，另测过期后确实拒绝新请求。

### 8.2 最小真机矩阵

| 维度 | 覆盖项 | 核心判断 |
| --- | --- | --- |
| 系统 | API 36、37 的原生或近原生对照，加国行 HyperOS、ColorOS / 一加、OriginOS、MagicOS，补测 realme 和 One UI | 默认设置与逐项授权均保留记录。模拟器适合测生命周期和权限，不能替代真机 Wi-Fi 与厂商省电策略 |
| 生命周期 | Home、返回、划走、清全部、锁屏、强制 Doze、自然过夜、系统杀进程、主动停止、强行停止、重启解锁、包更新 | 恢复不重复启动，主动停止后不会被旧动作唤回。分别记录服务、进程、引擎、TCP、组播和通知 |
| 网络 | 无公网 Wi-Fi、漫游、切 AP、飞行模式往返、热点、双栈、VPN、组播被拦、AP 隔离 | 区分可直连、可发现、不可达。可用网络恢复后重新公告，不能错误宣称可用 |
| 来件 | 待确认时开关界面，A 撤回后点旧通知，B 到达，重复点击，通知被关，PIN 错误，收藏与匿名来源，传输中来电或切网 | 无过期动作、无越权自动接受、无重复确认或永久占槽 |
| 存储与功耗 | 默认目录、SAF、SD 卡、相册、撤销授权、空间不足，大文件与大量小文件，接收同时发送 | 文件校验一致，历史仅一条，失败可解释。停止后锁全部释放。记录内存峰值、唤醒锁时长、待机耗电增量和温度 |

### 8.3 排查命令

只读示例以正式包名为准，调试包加 `.debug`。多台设备时在 `adb` 后加 `-s 设备序列号`。不同 ROM 可能省略部分字段，脚本不要解析为硬性授权结果。

```sh
adb shell pidof org.localsend.localsend_app
adb shell dumpsys activity services org.localsend.localsend_app
adb shell dumpsys activity exit-info org.localsend.localsend_app
adb shell am get-standby-bucket org.localsend.localsend_app
adb shell cmd appops get org.localsend.localsend_app RUN_ANY_IN_BACKGROUND
adb shell dumpsys deviceidle whitelist
adb shell dumpsys deviceidle get deep
adb shell dumpsys power
adb shell dumpsys meminfo org.localsend.localsend_app
adb shell dumpsys batterystats org.localsend.localsend_app
```

以下仅供专用测试机模拟 Doze，会临时改变设备状态。熄屏后执行前两条，另一台手机发起真实传输。无论成功失败都执行最后两条恢复。模拟 Doze 无法替代自然静置和 OEM 清理测试。[Android 官方测试方法](https://developer.android.com/training/monitoring-device-state/doze-standby#testing_doze)

```sh
adb shell dumpsys battery unplug
adb shell dumpsys deviceidle force-idle
# 在对端测试公告、直连和文件接收
adb shell dumpsys deviceidle unforce
adb shell dumpsys battery reset
```

区分 `adb shell cmd activity stop-app org.localsend.localsend_app`（活动应用停止）与 `adb shell am force-stop org.localsend.localsend_app`（强行停止）。两者都会中断应用，仅在无真实传输的测试机做。测试普通系统回收时使用可控的调试进程终止或内存压力并核对退出原因，不拿 force-stop 代替。

### 8.4 何时值得上线

- **正确性先行。** 任何一次旧通知误接、主动停止后擅自恢复、停用后仍可后台上传、错误设备免确认、文件损坏或凭据泄露均阻断发布。
- **按场景给数字。** 建议每类短场景至少 20 轮。分别记录 10 秒内新发现成功次数、已知 IP 直连成功次数、请求到通知时延、确认后完整写盘率、切网恢复时延和失败阶段。给出分母、机型和配置，不用跨机型平均值掩盖某一 ROM 全部失败。整夜测试单列轮次，不能用短测推断。
- **做耗电对照。** 同一设备同一网络，对比关闭、仅监听、监听加组播锁、再加电池豁免。每组至少三晚，记录每小时电量变化、CPU 唤醒时长、进程内存和首次探测结果。待机阶段由 LocalSend 自持的长时间 CPU 锁目标为零。数据不足时只开放限时模式。
- **先验证最难的链路。** 首个原型只做一台 API 36 / 37 手机在无 Activity 下接收，包含从通知确认后写入 SAF、打开界面不中断，以及切网恢复。通过后再做开机、厂商引导和长期模式。若某机型仅在深睡时不可达，明确写明条件并保留一键开启接收的入口。

## 9. winlaic-dev 实现记录

### 构建与使用

- 这是一个本地测试版本。应用名为 **LocalSend · Winlaic**，包名为 `org.localsend.localsend_app.winlaic`。与官方版分开存储身份、收藏、保存位置和授权。两者默认监听相同的 53317 端口，测试前请先关闭另一实例的服务器，或在设置中换端口。
- 进入 **设置 → 接收 → 后台接收**。首次使用需允许通知，Android 17 及以上还需允许本地网络。可选「仅接收 30 分钟」或「持续后台接收」。持续模式下可单独打开「开机自启」。首次解锁后才可读到应用数据。
- 通过通知或系统快捷开关可以停止。停止会清除开机自启选项，已有传输会先完成。临时模式不跨重启。系统的强行停止、活动应用面板停止、设备休眠和厂商进程管理都可能影响可达性。
- 系统可以查询通知、局域网、电池优化豁免和后台限制。厂商的自启动与最近任务锁定需要手动核对。若厂商入口无法调用，会回退到应用详情。页面提供小米、华为、荣耀、OPPO、一加、realme、vivo、iQOO、魅族、三星以及通用路径。

### 与上游的关系

参考 [PR #3471](https://github.com/localsend/localsend/pull/3471) 的 [8d6d0e66](https://github.com/localsend/localsend/commit/8d6d0e66) 版本。沿用前台服务、系统快捷开关、接收通知与开机广播的交互思路。本分支独立实现下列部分。

- **单实例接收**。界面与服务共用一个 FlutterEngine、同一套 Dart 隔离线程和 Rust 服务器。开机恢复走无界面初始化，首次打开时再挂载界面。文件系统通道使用应用上下文，目录选择等需要界面的操作仍由 Activity 处理。
- **可控的资源占用**。接收服务声明为 `connectedDevice`，网络变化后重建发现监听。初版仅 Wi-Fi 在线时申请组播锁，构建 693 起改为随接收服务申请和释放。传输期间申请有超时的部分唤醒锁。单次前台传输仍可使用已有的 `dataSync` 服务。没有额外守护进程，也不改动设备全局 ADB 配置。
- **接收决策**。后台请求放在通知中，90 秒无人响应则拒绝。消息需打开应用查看。普通快速保存和网页自动接收不提供后台免确认权限。仅在启用收藏设备快速保存、使用 HTTPS 并由客户端证书证明收藏身份时自动接收文件。每个操作携带会话 ID，原生层、Dart 和 Rust 都核对当前请求。
- **验证范围**。以下结果仅针对本地测试包。公开分发前仍须完成本报告第 8 节中的设备和耗电验证，并评估持续等待场景的前台服务用途声明。

### 验证记录

2026-12-30 在独立 Android 16 AOSP ARM64 模拟器（API 36）上验证。APK 为本地密钥签名的 Release 1.19.2，按 ABI 拆分后版本号为 673，目标 SDK 37。使用 Flutter 3.41.9、项目 Gradle Wrapper、JDK 17、NDK 28.2.13676358，按仓库锁文件解析 Dart 依赖。构建时通过临时 Gradle 初始化脚本让子项目使用根工程的 Android Gradle Plugin 8.12.1 和 Kotlin 2.2.21，脚本未写入工程配置。

| 验证项 | 观察结果 |
| --- | --- |
| 移除界面任务 | 在模拟器内用系统任务管理命令移除 LocalSend 任务，确认 Activity 不在任务列表。接收服务仍运行，HTTPS 设备信息可读。 |
| 重启后首次解锁 | 系统日志记录 `BOOT_COMPLETED` 启动 `connectedDevice` 服务，未打开界面即可回应设备注册和接收请求。 |
| 设备发现与重连 | 在模拟器内向默认组播组发送公告，收到 `POST /api/localsend/v2/register` 回连。重连模拟器 Wi-Fi 后确认组播锁重新持有。 |
| 文件接收 | 经 ADB 端口转发进行带客户端证书的 HTTPS 传输。直接从通知接收，以及从通知进入界面再确认，均将 262144 字节写入下载目录。两条路径的 SHA-256 均与发送端一致。 |
| 拒绝和停止 | 拒绝后发送端收到 403，无文件落盘。点击常驻通知中的停止后，连接失败且 Wi-Fi 组播锁已释放。传输期间的部分唤醒锁有对应释放记录。 |
| 自动检查 | 应用 173 项、隔离层 32 项测试通过，两处 Flutter 静态检查均通过。APK 签名与 16 KiB zipalign 检查通过。 |
| 应用通知主动停止后重启 | 系统启动了广播接收进程，未启动接收服务。两次检查均无 HTTPS 连接、无组播回连，系统未列出正在运行的服务。 |

**停止语义的边界**。Android「活动应用」中的停止会终止当前进程。测试中，通过 `cmd activity stop-app` 可以立即中止接收，退出原因为 `USER REQUESTED / STOP APP`。紧接着重启模拟器，系统未保留该退出记录，应用先前获得的开机自启授权仍然生效。代码会检查系统可用的退出原因及强行停止标志，但无法从已经丢失的系统记录判断用户意图。要同时关闭后续开机接收，请用 LocalSend 通知中的「停止接收」或应用内开关。Android 设置中的「强行停止」又是不同的操作。

**还需要真机验证**。组播公告使用模拟器本机回环，文件传输走 ADB 端口转发。未覆盖真实路由器转发、厂商权限页可达性、数小时锁屏与深度休眠、SAF 目录跨重启授权、30 分钟自然到期和 Android 17 运行时权限。当前结果不能证明这些条件下的到达率。

## 10. 电池优化入口更新（ARM64 构建 683）

从 **设置 → 接收 → 后台接收 → 电池优化** 进入。无需等待系统记录耗电。只有用户点按「申请不优化」时才会针对当前安装包发起请求，拒绝后不会连续弹窗。未授权时仍能正常使用接收功能。

1. **直接申请**。使用 [ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS](https://developer.android.com/reference/android/provider/Settings#ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS) 并传入应用包名。该权限用于本地分发的 Winlaic 构建。若要发布到 Google Play，需另行检查[电源管理豁免的适用条件](https://developer.android.com/training/monitoring-device-state/doze-standby#exemption)。
2. **系统电池优化列表**。直接申请入口不可用时尝试打开系统列表。用户也可以单独进入该列表管理授权。
3. **后台耗电管理**。按厂商尝试打开对应设置页，失败时退回应用信息。即使系统能够打开空列表，也可返回选择此项。厂商后台运行开关和 Android 系统电池豁免分别管理。
4. **ADB 命令**。如果系统页面隐藏了应用，展开后可分别复制下列命令。页面使用实际安装包名。命令需要用户在已授权手机的电脑上执行，应用不运行 shell，也不依赖 Shizuku。

```sh
# 加入白名单
adb shell cmd deviceidle whitelist +org.localsend.localsend_app.winlaic
# 查询，true 表示已豁免
adb shell cmd deviceidle whitelist =org.localsend.localsend_app.winlaic
# 撤销
adb shell cmd deviceidle whitelist -org.localsend.localsend_app.winlaic
```

从系统界面返回后，应用用 [isIgnoringBatteryOptimizations](https://developer.android.com/reference/android/os/PowerManager#isIgnoringBatteryOptimizations(java.lang.String)) 读取实际状态。使用 ADB 后点「重新检测」即可。系统豁免不会自动授予厂商自启动权限或锁定最近任务。

**验证范围**。Android 16 AOSP 模拟器在应用详情显示无耗电记录时，按包名的申请仍可唤起系统授权框。拒绝后显示未豁免，允许后显示已设为不优化。模拟器上验证了系统列表和应用详情回退。ADB 加入、查询及撤销均与页面重新检测结果一致。Flutter 应用测试共 176 项通过，含 320 逻辑像素宽度下的三条复制操作。厂商组件仅作为候选入口，尚未在各家定制系统上验证。

## 11. 持续监听与切换网络（ARM64 构建 693）

在 683 版中，移动数据和 VPN 下的通知会显示“等待连接 Wi-Fi 或以太网”。此时 IPv4 和 IPv6 通配端口仍在监听，向模拟器的 VPN 地址发起 HTTPS 注册也能成功。原因是 Android 端把只匹配 Wi-Fi 和以太网、排除 VPN 的回调当作就绪条件，其他接口变化也无法通过该回调触发设备发现刷新。

693 版改为由接收服务的启动结果决定通知和设置页状态。开启后即使暂时离线也保持监听。网络变化只用于刷新本机地址、检查服务和重新绑定设备发现，正常的 HTTP 监听不会因切网被主动重启。无需指定网络类型或通过互联网验证。Android 11 及以上通过 [clearCapabilities](https://developer.android.com/reference/android/net/NetworkRequest.Builder#clearCapabilities()) 清除默认过滤条件，更早版本逐项移除默认能力限制。Wi-Fi 组播锁随接收服务申请和释放，申请失败不影响直接按 IP 接收。

**回归验证**。在 Android 15 ARM64 模拟器上从 683 版覆盖升级到 693 版，断网时从快捷开关启动接收，依次切换移动数据、测试 VPN、Wi-Fi、离线和移动数据，接收进程保持不变。向模拟器的 VPN 接口地址发送 256 KiB 文件，从通知接受后，落盘文件与发送端的 SHA-256 一致。单独启用 Wi-Fi 或移动数据时，本机组播公告均触发注册回连。手动停止后端口关闭，组播锁释放。

**验证边界**。测试使用模拟器内的接口地址和本机组播回环，未验证跨运营商或特定 VPN 的端到端转发。监听状态只表明本机服务就绪。若两端单播可达但网络不转发组播，可以手动输入对方的 IP 地址。

## 12. 锁屏接收请求（ARM64 构建 894）

在有 PIN 的 Android 15 模拟器上，693 版收到文件请求时，系统记录显示接收请求通知的优先级为高，通知自身却标记为 `VISIBILITY_SECRET`。即使允许锁屏显示详情，锁屏上也看不到这条请求。解锁后，同一条通知出现在通知栏。

894 版保留原有的“接收请求”渠道，改用 [VISIBILITY_PRIVATE 和 setPublicVersion](https://developer.android.com/develop/ui/compose/notifications/create-notification#lockscreenNotification)。由系统根据用户的锁屏隐私偏好选择通知内容。无需在应用里重复设置。

| 系统设置 | 锁屏回归检查 |
| --- | --- |
| 显示详情 | 能看到发送者和文件数量。消息仅显示查看提示。 |
| 隐藏敏感内容 | 仅提示有新的传输请求，不包含发送者、文件信息、消息正文或操作按钮。 |
| 不显示锁屏通知 | 锁屏不显示请求。解锁后在请求超时前仍能查看。 |

**验证方法**。将应用退到后台，锁屏后从另一端发起请求，在 90 秒内点亮屏幕查看提醒，解锁后检查通知并接收或拒绝。对每种隐私设置重复。Android 12 及以上使用 [setAuthenticationRequired](https://developer.android.com/reference/android/app/Notification.Action.Builder#setAuthenticationRequired(boolean)) 保护“全部接收”。较早版本在安全锁屏时不提供直接接收按钮，并在处理按钮事件时重新检查锁定状态。锁屏展示和息屏自动亮屏是两项不同的系统行为，应用不会强制亮屏。

**894 版验证结果**。在同一台 Android 15 ARM64 模拟器上从 693 版覆盖安装，保留已有通知渠道。锁屏后发送一个 256 KiB 文件，在请求待确认时切换上述三种设置，观察到通知随系统选择显示详情、隐藏详情或完全隐藏。锁屏点击“全部接收”后先出现 PIN 验证，解锁前文件未落盘，解锁后接收文件的 SHA-256 与发送端一致。解锁状态下再次发起请求，系统正常显示横幅。未覆盖各厂商真机和 Android 12 以下系统。
