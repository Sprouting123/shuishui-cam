# 水水碗边相机 · Claude Code 交接

截至 2026-12-18 21:48，当前版本为 0.7（versionCode 7），已在用户手机 Redmi K20 Pro 上通过 USB adb 安装并实测通过：主界面/回放页/播放页显示正常，连续录像、移动值守自动触发与保存（均带 AAC 声音）、回放、另存到 Download、云同步自动上传、息屏值守、本地与网页端批量删除均成功。已部署私有的云相册服务端（用户阿里云轻量服务器）。下一步是在真实水碗场景中试拍和调参。

## 0.7 新增：批量删除（已真机验证）

- App「我的片段」：标题行右侧新增「管理 / 完成」按钮（`manage`）。管理模式下每行左侧显示 28dp 圆形勾选标记（`Rows.getView` 用 `circle()` 绘制，选中填充 GREEN 白勾，未选 PALE 描边），右侧「播放 ›」隐藏，点击整行切换选中（`picked` HashSet 存绝对路径）；底部出现 `selectBar`：全选/取消全选、清空全部（删除当前列表全部）、删除所选 N（按 `picked` 过滤，按钮文字 `删除所选 n` 且 setSingleLine 防换行）。删除有二次确认弹窗，确认后从内存列表移除、通过既有 `DISK` 单线程执行器逐文件删除（与另存/扫描串行，避免竞争），全部完成后 toast 并 `scan()` 刷新；`navigateBack()` 在管理模式下先退出管理。`scan()` 会清理已不存在的选中项，列表为空时自动退出管理并禁用「管理」。
- 服务端 `cloud/server.py`：`/clips` 列表页改为表单包裹（`POST /clips/delete` + csrf hidden），每段前加 `name="ids"` 复选框，顶部「全选本页」+「删除所选」（内联 JS 校验与确认），`handle_batch_delete()` 用 `parse_qs` 读取多个 ids 逐个删库删文件后 302 回 `/clips`；单个删除 `/clip/<id>/delete` 不变。已重新部署到服务器（scp server.py + `systemctl restart shuishui-web`）并用线上临时片段验证 302 删除成功。
- 真机验证（2026-12-18 21:44–21:46）：本地 69 段（1.65 GB，昨夜息屏值守连续录制并自动上传；云端 19 段——用户今早 09:02 在旧网页逐个删了 55 段旧测试片段，所以才有批量删除需求）→ 点「管理」出现勾选圈与底部栏 → 单勾 2 行显示 ✓ 且「删除所选 2」可点 → 全选 69 显示「取消全选」「删除所选 69」→ 取消全选归零 → 再选 2 段删除 → 确认弹窗 → 本地 69→67 段、服务器仍 19 条、自动退出管理并刷新。

## 0.6 新增：息屏值守（前台服务，已真机验证）

- 架构调整：相机/预录/触发/保存在新前台服务 `WatchService`（`android:foregroundServiceType="camera|microphone"`，常驻低优先级通知频道 `watch`，带「停止并保存」动作）；`MainActivity` 只做界面，每 500ms 轮询 `WatchService` 的静态快照刷新文案，并通过 `WatchService.previewAvailable/previewUnavailable` 把 SurfaceView 的预览交给服务。新增权限：FOREGROUND_SERVICE、FOREGROUND_SERVICE_CAMERA、FOREGROUND_SERVICE_MICROPHONE、WAKE_LOCK、POST_NOTIFICATIONS；服务持有 `PARTIAL_WAKE_LOCK`（`shuishui:watch`），不再使用 `FLAG_KEEP_SCREEN_ON`。
- `CameraPipe` 改造：预览是可选的。界面可见时输出 [SurfaceView, 编码器 surface]，用原来的 PixelCopy 做移动检测；界面 onStop/surfaceDestroyed 后输出切换为 [编码器 surface, 小尺寸 YUV `ImageReader`（≤640×480，第 0 平面 luma 直接喂 Motion，约 180ms 节流）]，用同一 CameraDevice 重建 capture session（`restartSession`），编码器/ClipRecorder/MediaRecorder 不重建；`setPreview(view)` 可在任意时刻切换。DirectRecorder 的 `direct.start()` 只调用一次（`directStarted`）。预览尺寸协商仍靠 `configurePreview` → 服务 `holder.setFixedSize(streamW, streamH)` → `surfaceChanged` → `previewAvailable` → `attachPreview` 帧尺寸匹配后 `pipe.setPreview(view)`。
- 流程：开始按钮→权限检查→`WatchService.start(ctx, continuous)`；保存并回放→`WatchService.stop(ctx, saveIfEmpty=true, openAlbum=true)`（服务关闭后自己 `startActivity(ClipsActivity)`）；「停止并保存」按钮/通知栏动作→`stop(save=true)`；手动留片/灵敏度→ `WatchService.manual(ctx)` / `setThreshold`。服务的 tick 负责 15 秒无检测画面超时、存储与过热检查、通知栏每秒左右的倒计时更新。
- 真机验证（2026-12-17 23:50–23:56）：亮屏值守、保存并回放（自动跳到回放页、新片段自动上传）正常。息屏测试：点开始值守→`input keyevent 26` 息屏，`mWakefulness=Dozing` 保持；`.part` 3.0MB→19.9MB 持续增长；唤醒了锁 `shuishui:watch`；息屏约 2 分钟触发 SPLIT：自动发布 122.3 秒/72.5MB 片段并立刻开始下一段；随后静止 15 秒 END 保存 29.3 秒片段；两段均在息屏期间自动上传到云端（服务器 24 条）。重新亮屏（仍锁屏）时服务保持前台运行；点停止后服务、通知、唤醒锁均释放。测试中第一次息屏第 7 秒被用户指纹解锁（日志 `Waking up ... reason=android.policy:FINGERPRINT`）导致重新测了一次——排查时先看电源日志确认是否人为唤醒。
- 注意：息屏值守依赖前台服务 + 唤醒锁，MIUI 上已实测可行，但长时间运行耗电/发热明显；如被系统省电策略限制，可提醒用户在 MIUI 电池设置里把本应用设为「无限制」。`startForegroundService` 后必须在 5 秒内 `startForeground`（已在 startSession 开头调用）。

## 0.5 新增：云同步（已真机验证）

- 服务端：`cloud/server.py`（Python 3 标准库，无第三方依赖）+ `cloud/shuishui-web.service`（systemd，User=admin，ReadWritePaths=/opt/shuishui/data，MemoryMax=300M）。部署在用户阿里云轻量服务器（Ubuntu 22.04，杭州；连接方式、网站密码与上传口令记录在 **未提交** 的 `.local/cloud-credentials.txt`，SSH 部署私钥 `.local/deploy_key`）。服务名 `shuishui-web`，监听 TCP 18080，数据在 `/opt/shuishui/data`（SQLite `shuishui.db` + `videos/`）。服务器原有 `robot-receiver`(127.0.0.1:8080) 与 nginx(443) 属于别的项目，不要改动。阿里云控制台防火墙已由用户放行 TCP 18080。
- 服务端功能：密码登录（PBKDF2 + HMAC Cookie 30 天，失败限流）、`/clips` 列表、`/clip/<id>` 播放页（`<video controls playsinline>`）、`/video/<id>` 支持 Range 206、`?download=1`、删除（CSRF 校验）、`POST /api/upload`（`X-Upload-Token`、`X-File-Name`、`X-Clip-Time`，流式写临时文件、SHA-256 去重、解析 MP4 时长/宽高/是否含音轨）、`/api/clips`、`/healthz`。默认 HTTP 明文（无域名/备案）；以后有域名+备案可加 Caddy HTTPS。
- App 端：新增 `CloudSync.java`（单后台线程上传队列，SharedPreferences 存服务器地址/上传口令/仅 Wi-Fi/已上传路径集合；Wi-Fi 判断用 ConnectivityManager，注意需要 `ACCESS_NETWORK_STATE` 权限，缺失会导致后台线程崩溃——首次实测踩过）；`ClipsActivity` 导航栏新增「云同步」按钮与设置弹窗（服务器地址、上传口令、仅 Wi-Fi、立即同步/保存并同步），列表状态行每秒刷新「云同步 已传/总数 · 上传中 x% / 待上传 n / 待重试」；`MainActivity` 保存回调里 `CloudSync.onClipSaved`，启动/回前台 `CloudSync.kick` 自动补传本地未上传片段。Manifest 增加 `INTERNET`、`ACCESS_NETWORK_STATE`，`usesCleartextTraffic="true"`。
- 真机验证（2026-12-17 23:37–23:40）：用 adb 在 App 里填好服务器地址与上传口令后，17 个本地片段（139 MB）自动上传完成，网页列表与余量统计正常，Range 请求返回 206；随后连续录像录一段 7.8 秒带声音的新片段（4.79 MB），保存后无需任何操作自动出现在服务器（共 18 条）。首次 0.4 测试留下的 60 小时音轨损坏片段（Shui_20261217_230047_568…）已从手机与服务器删除。
- 注意：之前设置保存时若进程立即崩溃，`SharedPreferences.apply()` 可能未落盘导致要重新填写；已修复导致崩溃的权限问题。

## 用户与设备

- 用户想做不露脸的抖音账号，记录灰白美短「水水」喝水、叼纸巾到水碗里放下就走的过程。手机固定竖拍，必须拍全进场、放下、离开。用手模拟试拍，不要放头绳等小物件诱导猫。
- 设备为 Redmi K20 Pro（代号 raphael），Android 9（API 28），MIUI V10。电脑 Windows，同一家庭局域网。项目目录即本仓库根目录。
- **用户铁律（已存入持久记忆）**：adb 只用于调试 `cn.shuishui.cam` 应用本身（界面、截图、logcat、本应用自己的片段/诊断文件），不得查看、修改、导出或删除手机里的其他任何数据，不改系统设置。查询文件时只查应用自己的路径（如 `/sdcard/Android/data/cn.shuishui.cam/files/Movies/`、应用导出的 `/sdcard/Download/Shui_*`）。
- 纯 Java 8、原生 Android API，minSdk 26、targetSdk 35，无 Gradle。包名 `cn.shuishui.cam`。申请相机与麦克风权限，带环境声音、无网络、前台运行，锁屏或离开会停止。没有猫或纸巾识别。

## 0.4 新增：录制声音（已真机验证）

- 权限：AndroidManifest 增加 `RECORD_AUDIO`（及 `microphone` required=false 特性）；MainActivity 开始拍摄时同时检查/请求相机与麦克风权限，任一拒绝则提示并不启动。
- 连续录像（DirectRecorder）：MediaRecorder 增加 `AudioSource.MIC` + AAC 编码（单声道 44.1 kHz 128 kbps）。
- 移动值守（ClipRecorder，新增 `AacCapture.java`）：独立线程用 AudioRecord(MIC, 44100 Hz, mono, PCM16) 采集 PCM，喂给 MediaCodec AAC-LC 编码器；编码后的 AAC 帧进音频环形缓存（约预录时长 + 2 秒），触发时与视频一起写入同一 MediaMuxer 的第二音轨（从视频起始关键帧起），静音/失败自动退回无声视频。`checks` 下有 `AacCapture` 无操作桩，离线回归只覆盖视频路径。
- 时间戳对齐（关键坑）：该机 Camera2 视频 PTS 与 `elapsedRealtimeNanos` 不同源（实测视频首帧 PTS 41508091543 µs ≈ 11.5 h，elapsedRealtime 216818605898 µs ≈ 60.2 h，相差约 48.7 h，即休眠时间）。ClipRecorder 在收到第一帧视频时计算 `audioShiftUs = videoPts - elapsedRealtimeNanos/1000`，写音频时 `pts = (audioPts + audioShiftUs) - originUs`。修改前音轨被写成 2.4 天时长并导致 MPEG4Writer 超时警告；修改后正常。
- 真机验证（2026-12-17）：移动值守片段 7.34 MB，视频 12.353 s / 371 帧 + 音轨 12.547 s / 540 帧（mp4a 1ch 44100，起始偏移 8 ms，AAC 数据 200525 字节≈128 kbps，非静音）；连续录像片段 4.46 MB，视频 6.897 s + 音轨 6.860 s（mp4a 1ch 44100）。应用内回放带声音正常无报错；首次开始拍摄弹出「允许录制音频吗」系统权限框，允许后正常。
- 备注：MPEG4Writer 在保存时可能打印 “Timed-out waiting for video track to reach final audio timestamp” 警告（音频比视频长约 0.2 秒），不影响播放，仅让保存多等约 0.8 秒。

## 0.3 根因与修复（均已真机验证）

1. **界面重复平铺/重叠（0.2 实测）**：用户截图显示一屏内重复出现多份标题、模式按钮、猫图标、状态和按钮，缩放和位置不一。判断为 MIUI 10 上该应用的硬件加速绘制路径异常（0.1 的「开始值守后界面一直闪」同源）。修复：AndroidManifest 设 `android:hardwareAccelerated="false"`（软件绘制），主界面根布局加 PAPER 底色。预览仍是 SurfaceView 独立图层，PixelCopy 正常。真机验证主界面、预览、移动采样全部正常。
2. **回放页空白、只剩导航按钮（0.1 起就存在）**：真机 `dumpsys activity top` 显示导航栏 `nav` 高度 2161px（占满整屏）、按钮被垂直居中，标题/状态/列表高度全为 0。根因：`ClipsActivity` 导航栏里的空 `View` 占位 `nav.addView(new View(this), weight())` 的 LayoutParams 是 `(0, WRAP_CONTENT, 1)`，在水平 LinearLayout 里被以 `AT_MOST` 测量时，空 View 的 `getDefaultSize` 返回整个可用高度，把整行撑满。主界面没有此问题是因为它的空占位 View 都写了固定高度。修复：新增 `gap()` 返回 `(0, 1, 1)`，用于列表页和播放页两处导航栏占位（`Rows` 里的 `weight()` 保留）。**之前 0.1/0.2 的「正在留片但列表为空」不是没保存**——`Movies` 目录里一直存有 9 个旧片段，只是列表被挤没了。
3. **诊断**：`Diag.java` 记录低频事件到内存环形缓冲和 `filesDir/diag.txt`（上限 96KB，约 400 行）；回放页「诊断」弹窗显示机型/Android 版本、两个片段目录的 `Shui_*` 文件及字节数、日志，提供 清空/关闭/复制。
4. `build.ps1` 的 `Invoke-BuildStep` 兼容 Windows PowerShell 5.1（把 native stderr 提示转成普通输出，只看退出码）。

## 真机验证记录（2026-12-16 23:15–23:35，adb）

- 主界面：标题「水水碗边相机  0.3」、移动值守/连续录像切换、开始/停止按钮、状态文字全部正常，无重叠。
- 连续录像（MediaRecorder）：录制约 18 秒，点停止后「保存完成 / 本次已存 1 段」，`Shui_20261216_232002_…mp4` 12.4 MB；MP4 解析：avc1 1280×720、20.82 秒、626 帧（30fps）、tkhd 旋转矩阵 90°；回放页播放正常、竖屏画面正确。
- 移动值守（ClipRecorder 预录）：启动后 PixelCopy 正常出数，镜头对着亮着的电脑显示器，屏幕内容变化使移动检测自动触发（状态「正在录制 · 15 秒」，持续有新移动故倒计时一直重置），约 66 秒后点「保存并回放」→ 自动跳到回放页，`Shui_20261216_233126_…mp4` 23.41 MB；解析：avc1 1280×720、41.12 秒、1234 帧、42 个同步样本（约每秒 1 个关键帧）、旋转矩阵 90°；播放正常。注：对显示器时持续触发属预期（任何移动都会触发）；静止水碗场景应正常。
- 「我的片段」列表显示 11 段（9 个旧片段 + 2 个新片段），按时间倒序；播放页、删除/另存按钮、MediaController 正常；另存为 → 系统文件选择器 → Download，得到 23,406,111 字节副本；诊断弹窗显示正常。
- 四个离线测试（AvcTest、ClipTest、MotionTest、TriggerTest）、checks/run.ps1 8 项回归、updates/test_update.py 2 项均通过。APK 签名证书 SHA-256 仍为 `4c7e0d7d2872c21d57319d0d2a3f0da51bdebfce6678ae02f73d9941178f2f86`。

## adb 调试环境

- adb：`$env:TEMP\ShuishuiCam-Build-v1\adb-tools\platform-tools\adb.exe`（官方 platform-tools 37.0.3，adb 1.0.41；本次下载解压）。
- 手机上已开启（用户操作）：「USB 调试」「USB安装」「USB调试（安全设置）」。三者缺一不可：没有「USB安装」会 `INSTALL_FAILED_USER_RESTRICTED`；没有「USB调试（安全设置）」时 `adb shell input tap` 退出码 137，无法模拟点击。
- 该机锁屏后 MIUI 会断开 adb（设备变 offline/消失），解锁/拔插数据线后恢复；调试时保持亮屏。曾提议 `adb shell svc power stayon usb`（需用户同意，尚未执行）。
- 常用：`adb install -r ShuishuiCam.apk`、`adb shell am start -n cn.shuishui.cam/.MainActivity`、`adb exec-out screencap -p > x.png`、`adb shell input tap X Y`、`adb shell input keyevent 4`（返回）、`adb shell dumpsys activity top`（含当前界面每个 View 的实际坐标，uiautomator 有时返回 null root，dumpsys 更可靠）、`adb logcat -d | grep Shui-`。
- 屏幕 1080×2340，底部是手势导航；主界面常用坐标：我的片段(926,190)、移动值守(286,330)、连续录像(791,317)、开始/停止(540,2230)、手动留片(868,2075)；回放页：返回/全部片段(190,200)、诊断(947,201)、第一条片段(400,660)、另存为(540,2230)。
- 注意 Git Bash 会把 `/sdcard/...` 参数当路径转换，用 `MSYS_NO_PATHCONV=1`（或 PowerShell）。
- 拉取片段到电脑检查：`adb pull /sdcard/Android/data/cn.shuishui.cam/files/Movies/Shui_xxx.mp4 <临时目录>`；MediaMuxer 以 `-I` 选项启动的 python 解析 MP4 box 即可看时长/帧数/旋转矩阵。

## 下一步（待做）

1. 让用户在真实水碗场景试拍：手伸入触发、15 秒静止自动保存、回放包含进入前预录和离开后画面；记录触发延时。若误触多/漏拍，调整「标准/灵敏/抗干扰」档位或 Motion/Trigger 参数。
2. 静止水碗场景 15–30 分钟：误触次数、机身温度。画面避开 TV/风扇/窗帘等动态背景。
3. 可选：测试「手动留片」、忙碌时 2 分钟分段（SPLIT）、缩小时长/分段、导出后系统播放器方向、锁屏/来电停止、剩余空间不足等边界。
4. 若用户还要无线更新，再按「无线更新」一节重启服务并取得当次防火墙放行授权（上次已过期，检查 `.local/share-session.txt`）。

## 代码与构建

- `src/cn/shuishui/cam/`：MainActivity 只管界面和预览 SurfaceView，WatchService 是承载相机/预录/触发/保存/通知的前台服务，CameraPipe 管 Camera2 输出会话（预览 + PixelCopy 或 YUV ImageReader 检测）与热切换，Motion 与 Trigger 管移动检测和时序，ClipRecorder 与 Avc 管预录，AacCapture 管麦克风采集与 AAC 编码，DirectRecorder 管连续录像，ClipFiles 管创建和发布，ClipsActivity 管回放、另存、诊断和云同步设置页，CloudSync 管后台上传队列，Diag 管本地诊断日志。默认 720p 上限，约 12 秒预录、15 秒尾录、持续活动约 2 分钟分段。
- 云相册服务端在 `cloud/`，已部署到用户服务器（细节见 `.local/cloud-credentials.txt`，该文件和 `.local/deploy_key` 都不可提交）。
- 使用 Windows PowerShell 5.1 即可（本机 PATH 里没有 pwsh 7）。JDK 17、Android 35 平台与构建工具在 `$env:TEMP\ShuishuiCam-Build-v1`。

```powershell
Set-Location -LiteralPath '<项目目录>'
./checks/run.ps1
./build.ps1
python -B -X utf8 './updates/test_update.py'
```

- **保留 `.local/shuishui-test.p12`。** build.ps1 找不到密钥时会自动生成新密钥。不要卸载原应用或清除数据。签名证书 SHA-256 为 `4c7e0d7d2872c21d57319d0d2a3f0da51bdebfce6678ae02f73d9941178f2f86`。不要分享 .local 文件夹或打进源码包。
- 下一版同步更新 AndroidManifest.xml 的 versionCode、versionName、MainActivity 中写死的标题（0.7）以及 ClipsActivity 诊断页里的版本文字（0.7）。构建产物为根目录 ShuishuiCam.apk。ShuishuiCam-source.zip 是 0.7 最终版快照，不会随构建自动刷新。根目录另有 README.md、「摆位与试拍.html」和 `cloud/`（云相册服务端，部署方法见 `cloud/README.md`）。
- checks/run.ps1 同时编译 Diag.java，checks 里的 Context/MediaFormat 桩已补齐对应方法。

## 无线更新（备用）

- `updates/启动手机更新.cmd` 或 `python -I -B -X utf8 './updates/serve_update.py' --show-qr` 提供 60 分钟局域网下载页（脚本默认用 PATH 中的 python，或设置环境变量 `SHUI_PYTHON` 指向 python.exe）。二维码 `.local/update-qr.png`，地址 `.local/update-url.txt`（口令在 `.local/update-token.txt`，保留可使旧链接有效）。电脑局域网 IPv4 由脚本自动选择（也可用 `--ip` 指定），端口 TCP 18767，限同网段。
- Windows 网络为「公用」。2026-12-16 22:06 的 60 分钟临时放行与 22:07 的服务均已到期自动清理（23:06:47 规则移除，约 23:07 服务退出）。此后曾获用户口头同意但被自动模式安全检查拦截，未再创建规则（`.local/share-once-2.ps1` 是未使用的草稿，已过期勿用）。若再用：先说明并取得当次授权，仅限 `python.exe`、电脑局域网 IP:18767、同网段 /24、约 60 分钟，通过 UAC 运行管理员 PowerShell 创建 ActiveStore 规则；不要永久开放端口。
- 用户已改用数据线 adb（更快、无需扫码与防火墙），无线更新仅作备用。

## 版本管理

- GitHub 仓库：https://github.com/Sprouting123/shuishui-cam ，分支 `main`，提交作者 `Sprouting123 <Sprouting123@users.noreply.github.com>`。
- 仓库已脱敏（2026-12-17）：不含本机路径、局域网 IP、手机序列号、Python 安装路径和更新口令；远端历史已重写为单个初始提交，旧提交对象可能仍在 GitHub 服务端短暂保留，仓库应保持 Private。
- `.gitignore` 已排除 `.local/`（签名密钥、更新口令、二维码、授权脚本）、`*.apk`、`*.zip`、`checks/.classes/`、`__pycache__/`、`.claude/`。不要把这些文件提交或推送到仓库，也不要再往受版本控制的文件里写入本机路径、IP、序列号等个人信息。
- 每版完成构建并真机验证后：`git add -A && git commit -m "..." && git push`（凭据已由 Git 凭据管理器保存）。若是新机器且 git 报 dubious ownership，执行 `git config --global --add safe.directory <项目路径>`。
