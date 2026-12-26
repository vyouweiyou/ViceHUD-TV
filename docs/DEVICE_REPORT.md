# Redmi 显示器设备报告

检查日期为 2026-12-09（Asia/Shanghai）。

## 当前证据

用户确认 ADB 在线设备为目标 Redmi G Pro 32U 2026。Windows 本机 ADB 版本为 1.0.41，platform-tools 37.0.1。以下信息来自正常 ADB 接口的只读查询，报告省略连接标识。

| 检查项 | 结果 | 证据 |
| --- | --- | --- |
| 系统标识 | Xiaomi `MiTV-MFFU1`，产品代号 `beekeeper`，固件 `OS3.0.120.0.UFFMAMN` | 设备定向 `getprop` |
| Android/API | Android 14，API 34 | `ro.build.version.release`、`ro.build.version.sdk` |
| CPU ABI | `arm64-v8a`、`armeabi-v7a`、`armeabi`。有原生库时优先打包 `arm64-v8a` | `ro.product.cpu.abilist*` |
| 内存 | MemTotal 2,846,756 kB（约 2.71 GiB），MemAvailable 1,289,068 kB（约 1.23 GiB，随负载变化） | `/proc/meminfo` |
| 用户数据存储 | `df -h /data` 报告 23G 总量、3.0G 已用、20G 可用 | `df -h /data` |
| Android 显示 | 1920×1080，320 dpi，单一枚举模式约 60 Hz。原型从这个 Android 界面尺寸校准坐标 | `wm size`、`wm density`、`dumpsys display` |
| HDMI 会话 | MediaTek TV 输入服务枚举两个 HDMI 口，HDMI 1 已被 TV 输入服务占用，当前焦点为厂商 `ExternalSourceActivity` | `dumpsys tv_input`、`dumpsys window` |
| 普通 APK 安装路径 | 当前主用户 0 无生效的用户限制，已有 3 个第三方包。带 APK MIME 和 content URI 的 intent 能解析到 `com.android.packageinstaller/.InstallStart`，未知来源授权页面解析到 TV Settings 的 `ExternalSourcesActivity`。实际安装留到原型 | 包管理器、`dumpsys user` |
| 标准悬浮授权 | 标准悬浮设置 action 能解析，带包 URI 的 intent 同样匹配 `com.android.tv.settings/.device.apps.specialaccess.SystemAlertActivity`。用户 0 的 allow 查询返回空。设置界面操作和窗口准入留到原型 | `cmd package resolve-activity`、`cmd appops query-op` |
| 音频设备 | AudioPolicy 报告 9 个可用输入端口及一个可用输出 Speaker。输入含内置麦克风、`HDMI In`、`Line In`、`tv_monitor` loopback、`Remote Submix In` 等。查询时存在从 `HDMI In` 设备端口直接到扬声器设备端口的 AudioPatch | `dumpsys media.audio_policy` |
| WebView | 系统 provider 已启用，`com.android.webview` 116.0.5845.195 | `dumpsys webviewupdate` |

Android 的 1080p 模式只描述 Android 应用看到的界面。当前远程会话跳过面板结果，PS5 输入实际时序、HDR、MEMC、普通悬浮窗的 HDMI 层级以及操作体验留到实机对照。只读检查期间未切源、安装 APK、录音或更改设备设置与权限。

## HDMI 悬浮窗实测

2026-12-09，固件 `OS3.0.120.0.UFFMAMN`。测试 APK 0.1.0 已通过 ADB 安装，用户通过系统设置授予悬浮窗权限。应用前台启动测试后，WindowManager 记录了字幕悬浮窗。用户切到 PS5 的 HDMI 输入后，面板上的字幕消失。

| 测试 | 字幕服务获准启动 | HDMI Activity 启动 | 字幕 APK 被系统强制停止 |
| --- | --- | --- | --- |
| 第一次 | 19:29:42.025 | 19:29:49.763 | 19:29:50.602 |
| 第二次 | 19:31:02.546 | 19:31:09.321 | 19:31:09.408 |

两次都在 90 秒截止前结束。ActivityManager 记录 `Force stopping local.gamesubtv.probe`，进程退出历史为 `FORCE STOP`。同一系统线程的 `MitvWindowManager` 在两次都记录 GameSub-TV 持有悬浮窗并因此被结束。查验时前台焦点为 HDMI 的 `ExternalSourceActivity`，字幕服务已退出，悬浮窗授权仍为 `allow`。这定位到厂商窗口管理的清理路径，触发条件的适用范围尚未完全确定。4K HDR、MEMC 和输入的 HUD 开关对照未完成。

### HDMI 上的系统提示对照

用户确认耳机提示能在 HDMI 上显示。窗口采样在 19:36:52.932 捕获新出现的 `com.mi.bluetooth` 窗口，系统 UID 1000，类型为 `SYSTEM_ALERT`，位置在右上，尺寸 520×186。包管理器确认它是位于 `/system_ext/app/MiBluetooth` 的系统应用。采样只保留窗口元数据，未读取通知内容。

在 HDMI Activity 有焦点的独立采样中，窗口管理器同时记录 `com.miui.hybrid.tv` 的 `APPLICATION_OVERLAY`，窗口为 520×200 且状态为 ready。该包带有 `SYSTEM` 和 `UPDATED_SYSTEM_APP` 标记。它在采样开始时已存在，不能据此归属本次耳机提示。小米官方也描述了在电视显示部分手机应用通知的互联功能。设备证据说明 HDMI 会话允许部分系统应用窗口，当前尚未找到互联通知为第三方提供通用字幕绘制的公开接口。 [小米互联通知说明](https://hyperos.mi.com/continuity/abilities/ab0004)

## TvView HDMI 直通实测

同一固件上用独立测试 APK `local.gamesubtv.tifprobe` 通过公开 API 枚举到 MediaTek 的两个 HDMI 直通输入。电视输入服务把此前在用的 HDMI 1 标识为 `HW5`。选择该输入后，普通 APK 两次都从 `TvView.TvInputCallback` 收到 `onVideoAvailable`，间隔约 0.6 秒。服务状态显示该会话的调用 UID 属于测试 APK，当时测试 Activity 保持在前台。测试包没有声明悬浮窗权限，通过同一个 Activity 将 Canvas 字幕绘制在 TvView 上方。

`onVideoAvailable` 确认可用的输入会话。SurfaceFlinger 枚举到 Activity 窗口和 TvView 的 SurfaceView。随后现场复测，用户明确看到 HDMI 1 的电脑画面，未看到底部字幕。HDMI 1 接电脑，HDMI 2 接 PS5。

0.1.1 同时显示左上蓝色 A 内容标记和右上橙色 B 应用内弹窗。Android 创建了弹窗，用户确认面板上只看到 B。说明普通 APK 的应用内弹窗可以与该 TvView 会话的电脑画面共存。

0.1.2 将底部白色字幕移入透明弹窗。19:48:08，HDMI 1 收到视频就绪回调，随后 WindowManager 记录底部 1690×162 的 `APPLICATION_PANEL`，像素格式为 `TRANSPARENT`，窗口设置为不可聚焦、不可触摸。用户现场确认电脑画面正常、白字直接叠在画面上且字周围正常显示电脑画面。**HDMI 1 的字幕可见性和透明背景通过。** HDMI 2 的 PS5 画面、4K HDR、原有 MEMC 和输入体验仍待验收。

### PS5 音频

0.1.2 在 HDMI 2（HW6）成功建立视频会话并创建字幕弹窗。用户报告画面看起来正常，但没有声音。切换时音频服务创建了 HDMI 输入到扬声器的 AudioPatch，输入服务记录了音频轨，并已将会话相对音量传为 1.0。厂商音频层在测试 Activity 启动前记录了输入全局静音，直通期间未观察到解除静音。随后厂商播放器获得媒体音频焦点并发送解除输入静音的命令。日志显示音频通路存在，现有证据更指向厂商静音状态。0.1.3 加入标准媒体音频焦点和会话音量控制，待现场复测。工程未调用厂商音频参数接口。

0.1.3 复测确认 PS5 画面上字幕可见，但仍无声。20:30:02 厂商播放器将 `TV-Mute` 设为 1，20:30:06 普通 APK 成功获得音频焦点并开始 HDMI 2 会话，20:30:09 收到视频就绪并创建字幕弹窗。测试直到 20:30:50 释放会话都未出现解除输入静音的记录。20:30:52 返回厂商播放器后才出现 `TV-Mute=0`。因此标准媒体音频焦点和会话音量通过了设置检查，但未解除这一固件的 HDMI 输入静音。HDMI 2 字幕可见性通过，显示器原声保留未通过，4K HDR 和 MEMC 仍待检查。

继续调查发现，上游 MiTV-Beekeeper-Tools 的 `modules/xposed/src/signal-keep/src/com/beekeeper/signalkeep/HookEntry.java` 区分了会话音量和厂商 HDMI 输入静音。它在厂商播放器相关进程内调用音频 HAL 参数，与本机日志一致。当前未找到普通 APK 通过受支持接口控制该参数的资料。小米发布的本型号 MIoT 规格含扬声器静音和音量属性，未说明其是否会同时解除 HDMI 输入静音。下一轮可在 0.1.3 保持 HDMI 2 会话时，用显示器正常的用户静音控件做一次静音与取消静音，并对照声音、窗口及输入静音日志。优先按遥控器或米家界面已有的控件操作。 [本型号 MIoT 规格](https://miot-spec.org/miot-spec-v2/instance?type=urn%3Amiot-spec-v2%3Adevice%3Atelevision%3A0000A010%3Axiaomi-m232h1%3A1) · [SignalKeep 源码](https://github.com/Packeting1/MiTV-Beekeeper-Tools/blob/123a9bca7ec185d4ba12eecbe19f156897a4cfb6/modules/xposed/src/signal-keep/src/com/beekeeper/signalkeep/HookEntry.java)

同一版本的用户控件对照中，HDMI 2 于 20:34:18 就绪，音频服务在 20:34:29、20:34:39 和 20:34:54 分别记录静音、取消静音、再次静音。直到 20:35:01 会话释放，未记录 `TV-Mute=0`。测试后的 Android 媒体流为静音，与最后一次操作一致。用户控件的取消静音事件未改变日志中的 HDMI 输入静音状态。

经用户同意，0.1.4 在独立的 **HW6 原声诊断** 中通过 Android 的音频参数接口试验小米专用的 `TV-Mute`。测试前媒体音量非静音，AudioFlinger 确认厂商播放器离开时已将 HDMI 输入静音。诊断读取该参数未获得有效值，20:38:47 普通应用 UID 10062 发出的取消静音请求到达 AudioFlinger 和小米音频 HAL，HAL 对 HDMI 输入返回解除静音成功。用户确认诊断期间 PS5 原声与字幕均可用。20:39:07 应用按超时恢复进场静音并释放会话，20:39:08 原厂播放器接管并再次解除静音。媒体音量设置保持不变。结论限于本机固件和 20 秒诊断，长期播放及显示模式仍待验收。

### HDMI 2 三分钟对照

0.1.5 在 20:41:28 建立 PS5 视频会话、打开字幕弹窗并解除 HDMI 输入静音。MediaTek 日志报告 3840×2160 逐行、60 Hz，并给出与原厂 HDMI 会话一致的 `u4_hdr_type:3` 和 HDR 游戏图像模式编号 16。此处的 60 Hz 来自 HDMI 输入时序，与 Android UI 分辨率无关。原厂会话与测试会话的图像合成器各有过渡时序变化，不能用这些过渡记录代替输入时序。

测试中只读查询到游戏模式 MEMC 配置为 3。上游工具将 3 标记为「高」，通用 MEMC 字段同时为 0。用户在测试中主观报告「好像正常」。这些结果支持当前场景下无明显使用异常，MEMC 插帧是否实际运行及输入延迟是否一致仍未量测。 [上游 MEMC 配置定义](https://github.com/YiHoooong/Mimonitor_Toolbox/blob/d2e747607c43cca326d4d32c5dfcb1923f5ad914/mimonitor_toolbox/core.py)

20:44:18 会话因切回原厂输入页提前释放，实际约 2 分 50 秒，测试日志无视频丢失或直通断开事件。恢复静音请求在释放时发出，原厂播放器随后接管并解除输入静音。结束时原厂播放器使用的是 HDMI 1（HW5），其设置读数不参与 HDMI 2 对照。

## 四通道原型检查

0.2.0 在 HDMI 1 会话中创建了 1920×1080 透明应用内窗口，窗口不可聚焦、不可触摸。Canvas 绘出了首帧，21 秒采样后通过返回键释放会话并由原厂 HDMI 1 接管。未读取电脑画面像素，四通道在 PS5 游戏中的可见性和实际对白避让仍待观看验收。

0.2.1 已安装至显示器。固件没有可解析的标准文件选择器，因此使用 ADB 推送版本 1 布局，验证菜单成功导入并恢复预设，随后移除测试 JSON。宿主侧几何检查覆盖单语、双语自动上移、自定义布局与原生对白区相交、过小区间隐藏以及顶部警情卡避让。

### HDMI PCM 探针

0.2.2 的普通应用使用 `AudioManager.getDevices(GET_DEVICES_INPUTS)` 枚举到公开的 `TYPE_HDMI` 输入端口 10。探针检查首选设备是否被接受，并在 `AudioRecord.getRoutedDevice()` 返回对应 HDMI 端口时才执行读取。请求格式为 48 kHz、单声道、16 位 PCM，只记录约 2 秒的聚合电平。实际能否取得 PS5 音频以授权后的路由和电平结果为准。 [AudioRecord 路由 API](https://developer.android.com/reference/android/media/AudioRecord#getRoutedDevice())

授权后，AudioPolicy 与探针均确认实际录音路由为 HDMI 端口 10。0.2.2 读取到 94,464 个单声道 PCM 帧，峰值 28、RMS 4（满刻度约 32768）。用户确认采样期间能听到明显的 PS5 声音。因此当前 PCM 数据的电平与可听原声表现不符。音频策略报告该端口的原生格式为 48 kHz、16 位双声道，0.2.3 改用该格式并增加逐秒统计，用于暂停／恢复对照。

0.2.3 在 HDMI 2 上确认客户端与录音设备均为双声道，配置报告 `isClientSilenced=false`。14 秒收到 672,000 帧。前两秒 RMS 约 1，第 3–8 秒约 9–12，第 9–13 秒约 38–82；全段峰值 762、RMS 50，均明显低于满刻度。电平在此轮对照中确实发生变化，但用户的恢复动作未单独打时间标记，不能据此确定变化与恢复时刻的对应关系。当前结果确认普通 APK 可以从 HDMI 路由读取非零双声道 PCM，这些数据是否能稳定用于字幕识别仍需检验。未保存音频，会话已释放。

0.2.4 在电脑 HDMI 1 做了已知信号对照。Windows 使用指定的 `Mi Monitor (NVIDIA High Definition Audio)` WASAPI 端点发送 48 kHz 双声道数据，默认音频设备未更改。Android 确认路由为端口 10。第 3–6 秒只检测到 997 Hz，第 8–11 秒只检测到 1499 Hz，中间和末尾静音段的峰值约为 1。两个稳定音段各自测得频率幅度约 303，说明录到的 PCM 对应 HDMI 1 上播放的实际内容。应用释放会话，未保存采样。已生成并校验 H.264 / AAC-LC 的 [PS5 USB 对照片](../prototype/dist/GameSub-TV-HDMI-Audio-Reference.mp4)。HDMI 2 的已知信号对照和实际识别仍待做。

同一版本在 PS5 HDMI 2 播放 USB 对照片时，从端口 10 取得了 672,000 个 48 kHz 双声道 PCM 帧，录音配置未标记静音。第 3 秒检测到 997 Hz，第 5–8 秒检测到 1499 Hz，中间第 4 秒与随后第 9–10 秒为静音。频率与播放顺序匹配，证实普通 APK 能取得来自 PS5 的实际 HDMI 音频。相较电脑参考，PS5 的这个片段电平更低，1499 Hz 的稳定测量幅度约 78，不能据此推定不同游戏和输出格式的固定衰减。未保存原始音频，诊断正常结束并释放了会话。GameSub 指纹的识别率和延迟仍待验证。

## Android 本机识别基准

将参考项目发布的 `com.gtaviradio.subtitles` 1.1.1 独立安装到 Redmi，核验了发布页 SHA-256、APK 签名与 `arm64-v8a`。未装警频包，GameSub-TV 的 HDMI 字幕 APK 保持原有版本。应用成功加载电台 5,056 条、音乐 798 条、NPC 35,485 条音轨。观测到进程总 PSS 约 168 MiB。安装并首次展开资源后，`/data` 可用空间仍约 19.4 GiB。

默认阵列模式短暂进入本机检索，日志可见单步耗时。首轮约半分钟后，进程在原生 `MicArrayDsp::run_gcc_phat_and_beam` 的内存复制中发生 SIGSEGV。退出历史为原生应用崩溃，不能将该结果归因为磁盘或系统内存不足。再次进入应用也读取到检索日志，但尚未完成单麦模式的已知曲目命中实验。已核实基础音乐库确有 U2 的《The Unforgettable Fire》。下一轮固定单麦模式，先做声学命中，不以默认麦克风阵列路径代表后续 HDMI PCM 适配。 [参考 APK 发布页](https://github.com/cuicui-V5/gtavi-radio-zh-android/releases/tag/v1.1.1)

用户随后试播并反馈识别效果良好。21:41:18 至 21:41:37 的日志持续锁定音乐库 `lib=1 trk=5`，曲目位置随播放由约 66 秒推进至约 85 秒。读取发布包中的 SQLite 核实第 5 轨是 U2 的《The Unforgettable Fire》，匹配区间存在中英双语字幕。该轮无新增崩溃记录。日志中的识别单步耗时约 150–300 ms；它没有计入采音滑窗或首次等待，因此不能当作字幕端到端延迟。已证实该引擎能在 Redmi 本机通过麦克风命中一首已知曲目，HDMI PCM 与四通道 HUD 的一体化仍待实现和测试。

## 只读命令

先用 `adb devices -l` 确定授权目标。以下为 PowerShell，在 `$target` 内填入用户确认的 serial，并结合固件支持情况逐条读取。先收集字段，再把需要留存的显示和音频信息摘入报告。完整系统 dump 可含设备或应用标识，报告仅保留核验所需字段。

```powershell
$target = '<authorized-adb-serial>'
$props = @(
  'ro.product.manufacturer', 'ro.product.model', 'ro.product.device',
  'ro.build.version.release', 'ro.build.version.sdk', 'ro.build.display.id',
  'ro.product.cpu.abilist', 'ro.product.cpu.abilist32', 'ro.product.cpu.abilist64'
)
foreach ($prop in $props) {
  $value = adb -s $target shell getprop $prop
  "{0} = {1}" -f $prop, $value
}
adb -s $target shell cat /proc/meminfo | Select-String '^Mem(Total|Available):'
adb -s $target shell df -h /data
adb -s $target shell wm size
adb -s $target shell wm density
adb -s $target shell dumpsys display
adb -s $target shell pm list packages -3
adb -s $target shell cmd package resolve-activity --brief -a android.intent.action.VIEW -d content://example.invalid/probe.apk -t application/vnd.android.package-archive
adb -s $target shell cmd package resolve-activity --brief -a android.settings.MANAGE_UNKNOWN_APP_SOURCES
adb -s $target shell dumpsys user
adb -s $target shell cmd package resolve-activity --brief -a android.settings.action.MANAGE_OVERLAY_PERMISSION -d package:com.example.gamesubtv
adb -s $target shell cmd appops query-op --user 0 SYSTEM_ALERT_WINDOW allow
adb -s $target shell dumpsys tv_input
adb -s $target shell dumpsys media.audio_policy
adb -s $target shell dumpsys webviewupdate
```

只读证据有边界。存在安装器、第三方包或 SAW 允许记录时，仍需用目标 APK 验证用户正常授权、目标窗口叠加和进程生命周期。安装器 Activity 解析失败也可能由厂商实现或 intent 匹配导致，需要分别记录。对安装、授权和清理的真实操作在原型实测阶段进行。

HDMI 在 `dumpsys media.audio_policy` 或 `AudioManager.getDevices(GET_DEVICES_INPUTS/OUTPUTS)` 中出现，只证明系统或应用能看到端口。普通 `AudioRecord` 采集还受音源、录音权限及路由控制。系统播放采集面向符合条件的 Android 播放流并需要用户授权，外部 HDMI 音频需另外验证。仅在有授权的后续实验中确认麦克风或其他候选实际能提供所需 PCM。 [AudioManager](https://developer.android.com/reference/android/media/AudioManager#getDevices(int)) · [Android 播放音频采集](https://developer.android.com/media/platform/av-capture)
## Veyra 2026.12.7 数据读取验证

2026-12-09，通过 ADB 安装 `GameSub-TV-Native-HUD-0.2.5.apk`，保留原有 `RECORD_AUDIO` 授权。本次从测试入口打开目录中的 SQLite 和索引清单。显示器应用目录新增 891 MiB，含四库音轨表、简中字幕及清单。完整指纹索引和警频模板保存在开发机。

| 通道 | 音轨条目 | 简中字幕行 |
| --- | ---: | ---: |
| 电台 | 5,109 | 33,728 |
| 歌曲 | 798 | 32,172 |
| NPC | 35,485 | 82,134 |
| 警频 | 1,128,799 | 1,112,704 |

四个资源的音轨、简中字幕 SQLite `audio_revision` 相符。条目数来自显示器上的 Android SQLite 查询，警频含大量候选音轨，不能按条目数换算独立对白数量。本次验证覆盖数据库打开、版本配对和查询。实际 HDMI 识别和字幕定位尚待引擎联调。

## 0.2.6 HUD 绘制验证

在 Redmi 上覆盖安装已签名的 0.2.6，录音授权仍为 `granted`。使用 Android instrumentation 在实机将三组 HUD 快照绘制到 1920×1080 的透明 Canvas，分别验证调度中心、警员和空中支援的角色轨道、右侧歌词分隔线和对白保护区的透明像素。JDK 几何检查通过。临时验证包已卸载，显示器前台仍是原厂 HDMI 输入页。这次测试以演示快照验证渲染，游戏效果留给整条识别链路联调后的实测。

## 参考安卓 App 的自动多麦闪退

2026-12-09 22:11–22:12，Redmi 的崩溃缓冲记录 `com.gtaviradio.subtitles` 多次在 `RecognitionWork` 线程收到 `SIGSEGV`。调用栈经 `RecognitionSession::step` 进入 `MicArrayDsp::run_gcc_phat_and_beam`。同期 GameSub-TV 的最近退出记录来自开发验证进程结束。源码 `MainActivity.kt` 显示参考 App 在资源就绪且已有录音授权时自动启动识别。`SettingsRepository.kt` 默认采用「自动全兼容多麦阵列」，可在设置的「多麦克风阵列策略」选择「安全兼容单麦」。本次未修改参考 App 任何授权或设置。[参考 App v1.1.1 源码](https://github.com/cuicui-V5/gtavi-radio-zh-android/tree/aebb336a1c861ae8b3102ae3d60abc594243a63c)

## 0.2.7 HUD 绘制验证

覆盖安装并验证 APK 签名。Redmi 上的离屏测试通过三种警频角色配色、歌词分隔线、原生对白保护区透明检查，也确认外观显示双栏、较新的分体衣着覆盖全身套装，减少动态时长句可以切换分页。测试包已卸载。0.2.7 的 HDMI HUD 使用演示数据，真实识别和复杂警情转场仍待验证。

## 0.3.0 本地歌曲识别

2026-12-09，Redmi 安装且验签通过。设备新增约 59 MiB 的 Veyra `2026.12.7` 歌曲索引，和之前校验的同版音轨 SQLite、简中歌词一起使用。Apple Music 的公开歌曲试听用作已知输入。桌面 Veyra 对照的六个窗口均识别到 U2《The Unforgettable Fire》，音轨 ID `02365c29`。同一试听直接以 PCM 输入 Redmi 上的 Android 识别器，45 个窗口中 44 次输出该音轨，其中 21 次输出当前歌词，静音测试清除了歌词。最长一次分析约 2.1 秒，含首次冷启动，不能据此推断游戏中的字幕延迟。[歌曲试听来源](https://music.apple.com/us/song/the-unforgettable-fire/1440732117)

随后在 Windows 使用指定 `Mi Monitor` 端点经 HDMI 1 放出同一试听。应用接收到 HW5 视频、确认 HDMI PCM 实际路由为端口 10、识别到 `02365c29`，并向已绘制的歌词 HUD 交付了多个真实歌词索引。结束后释放会话并交还原厂 HDMI 页，显示器上的临时试听 PCM 已删除。本次未在 PS5 游戏混音里验证识别率、歌词时差、HDR 或游戏响应。实时入口目前接入歌曲库，口播、NPC 和警频继续使用旧演示入口。

## 0.4.0 四通道实时版

用户确认 0.3.0 在 PS5 电台可用后，0.4.0 延续同一包 `local.gamesubtv.tifprobe`，桌面名称改为 GameSub-TV，入口改为 **HDMI 2 · PS5 · 实时字幕**。卸载本项目安装的旧悬浮窗探针 `local.gamesubtv.probe` 与参考安卓识别 App `com.gtaviradio.subtitles`。安装版本仍保留已有授权和资源目录。`com.example.adbguardian` 记录显示 2026-11-19 已安装，早于本项目的安装记录，来源未与本项目关联。

已在 Redmi 读取四组原始 Veyra `2026.12.7` 索引。真实歌曲用公开试听回归。口播、NPC 和警频用各自发行索引还原的已知查询指纹验证确认、音轨 ID、字幕和角色映射。另用 HDMI 1 将实际音乐送入开启四库的应用，从日志确认四库就绪，并实测匹配 U2 音轨且发出歌词。后三通道在真实 PS5 混音中的锁定率、时延和误匹配仍需实测。

已将由 Veyra 规则生成的 1,016,828 条警情 HUD 投影放入 Redmi。应用资源占约 4.5 GiB，系统报告约 15 GiB 可用。交付时删除临时验证包和音频样本，保留 GameSub-TV 0.4.0，实机游戏验收由用户进行。

## 0.5.0 原版识别后端实测

Veyra 源码提交 `cd5995ed2ca9e785fccf71ce736155139cbef1e1`。资源发行 `2026.12.7`。Redmi 上 `MultiEngine` 的四个资源均报告就绪，NPC 为 `completion`，警频使用 `LegacyPoliceProvider` 与 `SequenceChannel`。Python、NumPy、SciPy 和原版候选 C++ 代码均在 APK 进程内运行。初版离屏测试的 PSS 约 1.21 GiB，歌曲回归失败。警频改用有界的 SQLite 目录后，复测 PSS 约 497 MiB，原版后端在离屏输入中识别 U2 并输出定时歌词。两次 PSS 均为各自用例内的采样值。

最终 APK 的 HDMI 1 回归先等待四库就绪，再使用同一公开试听。日志确认实际 HDMI PCM 端口、原版歌曲识别锁定 `02365c29`，以及 HUD 收到多条歌词。Redmi 录音输入应用了专用增益，扬声器由现有 HDMI 播放链路负责。使用的上游回归用例涵盖 NPC 两种模式、对话补全、警频多语句、DCT 与频谱模板、警情 UI 元数据。真实 PS5 混音下的 NPC 对话和警频表现留给现场验收。 [测试试听来源](https://music.apple.com/us/song/the-unforgettable-fire/1440732117)

## 0.5.1 应用列表入口

Redmi 确认 0.5.0 已安装，但包管理器只从 `LEANBACK_LAUNCHER` 查到主界面。早期字幕探针也注册了普通 `LAUNCHER`。0.5.1 补上这个入口并覆盖安装，包管理器已从两类入口查到同一个 GameSub-TV 主界面，录音权限保留。安装后设备仍在原厂 HDMI 页面，小米应用列表的实际显示待确认。

## 0.5.1 HDMI 识别诊断

2026-12-10 在 HDMI 1 实际播放 Veyra 演示。诊断版采到双声道 PCM，警频确认了 `audio_71c48000_0a771787`，用户看到了「疑似发现」状态卡。该录音在简中库中有一条 3.2 秒的台词，日志当时未记录台词输出。对照期间主扫描耗时约 1.1–1.9 秒，补查约 3.7–7.5 秒，NPC 单窗耗时最高约 6.4 秒。录音输入日志记录了过期包和队列丢包，也观察到采集时间戳连续但因交付晚于 500 毫秒而清空缓冲的实例。

诊断版将警频索引打开移到实时采集前，并复用同一目录文件的已校验摘要。显示器一次实测预加载约 15 秒，HDMI 1 歌曲试听仍有同步歌词。空闲底噪窗口可跳过警频候选搜索。随后为 Android PCM 入队延迟单独增加容限，并将警频末句的已有补显机制扩展到确认晚 2 秒内。两项均通过构造输入的回归检查，真实警频与 NPC 命中率仍需和演示对照。

安装入队修正后的诊断版，用户重播时约 100 秒未记录 PCM 重置，但未记录到警频或 NPC 台词。警频候选扫描仍跟不上。之后调整原生频谱剪枝的内存布局，保留峰值选择和并列排序规则。Windows 对照中的合成频谱输出逐元素一致，48 项相关上游测试通过。Windows 单核函数耗时不能用于推算 Redmi 端识别率。
