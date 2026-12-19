# 水水碗边相机 · Claude Code 交接

截至 2026-12-19 11:19，当前版本为 0.10（versionCode 11），已在用户手机 Redmi K20 Pro 上通过 USB adb 安装并实测通过：主界面/回放页/播放页显示正常，连续录像、识猫值守、回放、另存到 Download、云同步自动上传、息屏值守、本地与网页端批量删除均成功。识猫值守已完成真机模型加载、亮屏预览与息屏 YUV 两条识别路径核对，以及模拟猫置信度下的「触发 → 录制 → 结束 → 保存 → 上传」端到端验证，并用云相册真实片段离线验证猫识别效果；0.8.1 修复了无猫时点停止仍保存空镜片段的问题；0.9 云相册网页新增手机电量与充电状态显示并已真机上报验证；0.10 新增 50 Hz 防频闪模式（AE antibanding 50Hz）并已真机验证。已部署私有的云相册服务端（用户阿里云轻量服务器）。

## 0.10 新增：50 Hz 防频闪模式（已真机验证）

- 需求：从拍摄源头减少室内灯光频闪造成的水波纹/滚动条带。实现：Camera2 捕获请求设置 `CaptureRequest.CONTROL_AE_ANTIBANDING_MODE = CONTROL_AE_ANTIBANDING_MODE_50HZ`，曝光对齐 50Hz 市电 10ms 周期。该请求同时输出给预览/编码器/（息屏时）YUV reader，因此两种模式与息屏路径均生效；DirectRecorder 连续录像走同一 `makeSession` 请求也生效。
- `CameraPipe.java`：新增 `volatile boolean antibanding50 = true` 与 `setAntibanding50(boolean)`（变化时 post 到相机线程，若已有 session 则 `restartSession()` 使其立即生效；UI 运行中禁用按钮，正常只在启动前设置）。`prepare()` 日志增加 `antibanding=[...]`（`CONTROL_AE_AVAILABLE_ANTIBANDING_MODES` 原值：0=OFF,1=50HZ,2=60HZ,3=AUTO）；`makeSession()` 新增 `chooseAntibanding()`：开启且支持 50Hz → 50HZ；否则若支持 AUTO → AUTO；否则不设置（default）。request 设置后日志 `repeating started ... antibanding=50Hz/auto/…`；开启但设备不支持 50Hz 时日志「50Hz antibanding requested but unavailable, using ...」。
- `WatchService.java`：新增 `static volatile boolean antibanding50 = true` 与 `static void setAntibanding50(boolean)`（更新静态值并转发给当前 `pipe`）；`startSession()` 创建 `CameraPipe` 后、`prepare()` 前调用 `pipe.setAntibanding50(antibanding50)`。
- `MainActivity.java`：新增 `flicker` 按钮与 `flickerOn` 状态，SharedPreferences 键 `antibanding50`（默认 true）；`applyFlicker()` 更新按钮深色/浅色底、文字颜色、无障碍描述并调用 `WatchService.setAntibanding50`；`toggleFlicker()` 在 `WatchService.running` 时忽略，切换后写偏好并日志 `[Main] antibanding50=true/false`；`controls()` 运行期间禁用按钮并降透明度。选项行改为 4 个 `compact()` 按钮（14sp、单行、padding 6dp）：`标准 ▾`(0.75)、`50Hz 防频闪`(1.35)、`调暗屏幕`(0.95)、`手动留片`(0.95)，第一版 4 按钮用 15sp 时「调暗屏幕/手动留片」换行，已修正并截图确认。
- 版本：Manifest versionCode 11 / versionName 0.10；MainActivity 标题/日志、ClipsActivity 日志/诊断头 0.10。最终 APK SHA-256 `AD9AB974DDE7FDF0ECA99010BCB2D5008E9975CF8FD645C78D2962EDBCDA0B87`。
- 真机验证（2026-12-19 11:16–11:18）：设备相机 `antibanding=[0, 1, 2, 3]`；默认开启时点击开始值守日志 `repeating started fps=[8, 30] preview=true reader=false antibanding=50Hz`；截图确认 4 个选项按钮单行显示，50Hz 防频闪为深色选中；点击关闭后日志 `[Main] antibanding50=false`、按钮变浅色，开始值守日志 `antibanding=auto`；运行中点击开关无 `[Main] antibanding50` 日志（按钮禁用生效）；重新开启（`antibanding50=true`）后开始值守日志恢复 `antibanding=50Hz`；两次空闲停止均 `stop save=false`、无新片段，本地片段数保持 6。测试中 adb 短暂掉线一次（MIUI 息屏/锁屏断开），重新执行即可。
- 说明：50Hz 抗闪烁只对市电频率光源（国内 50Hz LED/日光灯）造成的亮度起伏有效，高频 PWM 调光或水面反光本身变化无法靠 AE antibanding 消除；默认开启可在主界面按钮关闭。

## 0.9 新增：网页显示手机电量（已真机与线上验证）

- 需求：用户在云相册网页上看到手机电量。方案：App 通过现有上传口令向服务器上报电量与充电状态，服务端存单行表，列表页/播放页渲染电量条。
- 服务端 `cloud/server.py`：`init_db()` 追加 `device_status(id INTEGER PRIMARY KEY CHECK(id=1), level, charging, updated_at_ms)`（`CREATE TABLE IF NOT EXISTS`，已有库重启自动迁移）；新增 `POST /api/status`（`X-Upload-Token` 校验，`Transfer-Encoding` 拒绝，`read_form()` 读 `level`/`charging`，level 0..100、charging 0/1/2，否则 400；`INSERT OR REPLACE` 写入，stderr 记一行 `battery 87% charging=1`）；新增 `fmt_ago()`、`load_status()`、`battery_html(status)`；`render_list(rows,total,page_no,disk_free,disk_total,session_value,status=None)` 在 header 后、`sub` 前插入电量条，`render_clip(r,session_value,status=None)` 在 sub 后插入；CSS 新增 `.statusbar/.chip/.batt`（低电量 ≤20% 且未充电时红色 `.batt.low` +「电量偏低」，charging 1「充电中」、2「已充满」，无数据「手机电量 暂无数据 / 打开 App 或开始值守后自动上报」）；`do_GET /clips` 与 `/clip/<id>` 传入 `load_status()`；`do_POST` 增加 `/api/status` 分支（不需网页登录，仅上传口令）；`server_version` 1.2。已备份旧版为服务器 `/opt/shuishui/server.py.0.8.1.bak`，scp 部署并 `sudo systemctl restart shuishui-web`（active，healthz ok，DB 表 clips+device_status，旧片段未动）。
- App `CloudSync.java`：新增 `reportStatus(Context)`（未配置/worker 未启动/已有 pending 时直接返回，合并请求后 notifyAll）、`batteryStatus(Context)`（`registerReceiver(null, ACTION_BATTERY_CHANGED)` 取 `EXTRA_LEVEL/EXTRA_SCALE` 与 `EXTRA_STATUS`：CHARGING→1、FULL→2，异常/取不到时退回 `BatteryManager.getIntProperty(BATTERY_PROPERTY_CAPACITY)`，读不到返回 null）、`postStatus(base, token, c)`（`POST /api/status`，`application/x-www-form-urlencoded` 体 `level=..&charging=..`，`X-Upload-Token`，连接 15s/读取 15s，复用 `Result`）；worker `loop()` 等待条件改为 `QUEUE.isEmpty() && !statusPending`，优先处理一次状态上报（遵守 `wifiOnly(c) && !wifiConnected(c)` 跳过），再做视频上传；状态失败只进诊断日志状态切换（`status failed: …` / `status reported again`），首次成功日志 `status reported`，不设置视频上传的 `lastError`；`saveConfig()` 保存后也调用 `reportStatus`。
- 触发点：`MainActivity.onResume()` 调 `CloudSync.reportStatus(this)`；`WatchService.startSession()` 调 `CloudSync.init(this)` + `CloudSync.reportStatus(this)` 并记录 `lastStatusAt`；`events.saved` 保存片段后 `CloudSync.reportStatus(...)` 并刷新 `lastStatusAt`；`tick` 每 300000ms 上报一次（`lastStatusAt`）。无需新权限。
- 版本：Manifest versionCode 10 / versionName 0.9；MainActivity 标题与日志、ClipsActivity 日志/诊断头 0.9。最终 APK `ShuishuiCam.apk`，SHA-256 `91436D97455656D70E1E2F5CD3BF97A90AAC9BE752CD6C1A63A5109E1AC24007`。
- 验证：本地临时端口+临时数据目录启动 server.py，测试 401（错误口令）、400（101/-1/junk/charging=9）、82%+充电中渲染（`width:82%`、刚刚更新）、15% 低电量红色+播放页渲染、DB 值均通过（临时脚本在 TEMP，已删）。生产部署后用 adb 查手机仍为 0.8.1（用户反馈页面显示「暂无数据」的原因就是 0.8.1 尚未上报，不是服务端问题；此前 adb 设备曾掉线），随即安装 0.9 并打开，logcat 出现 `[Cloud] status reported`；生产库 `device_status` = level 87, charging 1；用网站登录后抓取 `/clips` 与 `/clip/<id>` HTML，均含 `<span class="batt"><i style="width:87%"></i></span>手机电量 87%</span><span class="chip charge">充电中</span><span class="chip muted">刚刚更新</span>`。测试期间云端片段数 6（用户自行新增，未动）。
- 注意：若以后改上传口令，App 的云同步设置需同步更新否则状态/上传都会 401；网页「N 分钟前更新」按服务器收到上报的时间算；App 不常开且未值守时电量只会停留在上次打开/值守上报的时间。

## 0.8.1 修复：识猫值守空闲停止不再保存空镜（已真机验证）

- 用户实测反馈：没有猫，点「停止并保存」仍会生成视频。查日志（22:25:12、22:26:55 两次）确认猫识别没有误触发（没有 `cat conf` 达标或 `trigger START`）；视频来自 `SAVE_AND_CLOSE` 强制保存最近约 12 秒预录的旧逻辑——`ClipRecorder` 在空闲且 `savedCount==0` 时 `SAVE_AND_CLOSE` 会置 `requested=true` 并发布预录。这是 0.1–0.7 为「停止并保存/保存并回放」保留的手动留片行为，现在与「只在识别到猫后录制」的预期冲突。
- 修改 `WatchService.stopInternal()`：新增静态快照 `closingSaves`；`boolean save = saveIfEmpty && (continuous || trigger.active() || writing)`。连续录像行为不变；识猫值守下只有正在录制（`trigger.active()`，包括猫触发或手动留片）或尾录收尾中（`writing`）才把 `save=true` 传给 `pipe.close()`，空闲停止传 `save=false`（`ClipRecorder` 走 `CLOSE` 直接丢弃预录，不产生文件）。通知/关闭文案按 `closingSaves` 显示「正在保存…」或「正在停止…」。`pipelineClosed()` 无片停止提示改为：识猫值守「本次没有识别到猫，未保存片段。」、连续录像「没有可保存的视频帧。」。
- 界面：识猫值守运行时主按钮「停止值守」、右上角「停止并回放」、通知栏动作「停止值守」；连续录像保持「停止并保存 / 保存并回放」。等待文案改为「没有识别到猫时停止不会保存片段。」；空闲停止后状态为中性色「已停止」（`quietStop` 判定 notice 以「本次没有识别到猫」开头），详情显示原因；不再用红色「拍摄已停止」。
- 真机验证（2026-12-18 22:28–22:29，adb）：安装 0.8.1（versionCode 9）→ 开始识猫值守 4 秒无猫 → 点「停止值守」：日志 `stop save=false active=false writing=false saved=0`、`close saveIfEmpty=false`、`command CLOSE ... muxer=false`、无 `published`；本地片段数保持 2；界面截图确认「已停止 / 本次没有识别到猫，未保存片段。」。随后开始值守 → 点「手动留片」→ 录制中（`active=true writing=true`）点「停止值守」：`stop save=true active=true writing=true saved=0`，保存 5.9 秒片段 `Shui_20261218_222916_967_7360729308973030759.mp4` 并上传。该测试片段已从手机与服务器删除（按精确文件名删除，未动用户的 2 段片段）。
- 备注：用户在 22:18–22:25 之间自行清空了旧的本地 67 段；云端旧 19 段也已被用户删除（服务器现仅剩用户 22:25、22:26 两次测试生成的 2 段空镜片段 `Shui_20261218_222512_825_5057272419774246941.mp4`、`Shui_20261218_222656_168_589873670080382771.mp4`，本地同样 2 段，均已自动上传；未替用户删除）。
- 最终 APK：`ShuishuiCam.apk`，SHA-256 `1850B5AE395DC1E9E78DDBFBE968524CFA9C6A6169A12F55B7B66117FDB06819`；证书 SHA-256 仍为 `4c7e0d7d2872c21d57319d0d2a3f0da51bdebfce6678ae02f73d9941178f2f86`。桌面测试（Avc/CatInput/Clip/Motion/Trigger）、checks、updates 测试均通过。

## 0.8 新增：识猫值守（只识别到猫才录制；核心链路已真机验证，真实片段离线验证识别）

- 目标：0.7 及以前任何画面变化（光影、水波、人走过）都会触发录制。0.8 改为内置目标检测，只有 COCO 类别 `cat`（标签索引 16）置信度达标才触发/维持录制；普通移动只作为是否立刻跑识别的预筛，不再直接触发。
- 依赖与构建：`build.ps1` 首次运行时下载并 SHA-256 校验到 `$Base/cat-detector-deps`：
  - `tensorflow-lite-2.14.0.aar`（Maven Central，`709db81fbfba461b1ed27e9c1e83817c2d7cc60469074eaa36c88fb8dbea4886`）
  - `tensorflow-lite-api-2.14.0.aar`（`1d1ffffe9d15969882c856249a3018ccd2199319e195a63b7b58699fc8cb836f`）
  - `efficientdet_lite0_metadata_1.tflite`（`download.tensorflow.org/models/tflite/task_library/object_detection/android/lite-model_efficientdet_lite0_detection_metadata_1.tflite`，`2e04c53bfeac0ac2a30c057c7e2a777594ce39baaac35a92f74fb1e8c4fc4e0b`）
  - 从两个 AAR 取 `classes.jar` 做 javac 类路径与 d8 的额外输入；把 `classes.jar` 的 `lib/arm64-v8a`、`lib/armeabi-v7a` 下 `libtensorflowlite_jni.so` 和模型 `assets/cat_model.tflite` 用 `jar uf` 打进 APK（APK 从 74 KB 增至 6.34 MB）。Manifest 显式 `android:extractNativeLibs="true"`。构建脚本仍支持项目根目录临时 `assets/` 目录（曾用于放入临时自检图片，已删除）。
- 模型与推理：`CatDetector.java`（`CatDetector.open` 读 asset 到直接 ByteBuffer，`Interpreter.Options().setNumThreads(2).setUseXNNPACK(true)`，校验输入 `[1,320,320,3]` UINT8、4 个输出 `[1,25,4]`/`[1,25]`/`[1,25]`/`[1]`，取类别索引 16 的最高分返回 0..1）。**踩坑**：TFLite 2.14 Java 的 `interpreter.run(input, map)` 会把 Map 当成单个输出导致 `cannot resolve DataType of java.util.HashMap`；改用 `runForMultipleInputsOutputs(new Object[]{input}, outputs)` 后正常。模型输入为 uint8 RGB 0..255（模型量化参数 0.0078125/127 内部映射到约 [-1,1]），**按训练/验证方式直接整幅拉伸到 320×320（不做 letterbox）**——实测 letterbox 会让部分碗边画面被识别成 dog（cat 0.02–0.08），拉伸则稳定 0.57–0.80。标签表 `labels.txt` 无背景行：0=person … 15=bird, 16=cat, 17=dog。
- 像素输入：`CatInput.java`（纯 Java，桌面单测 `CatInputTest`）：`rgbFromArgb` 把 PixelCopy 的 320×320 ARGB 转 RGB；`rgbFromYuv` 把 YUV_420_888 按 `rotation` 顺时针转正（90/270 交换宽高，rx=uy, ry=rawH-1-ux 等）、Y 双线性、UV 最近邻、BT.601 有限范围转 RGB，再拉伸到 320×320。
- `CameraPipe`：仅非连续模式在 `configure()` 里通过 detect 线程 `CatDetector.open()` 加载（15 秒门闩等待，失败则 `fail("猫识别模型加载失败…")`）；新增专用 `HandlerThread("Shui-Detect")`，检测状态用 `detectLock` 保护（`detectBusy`/`lastDetectAt`/`quickUntil`/`recordingActive`）；`mark()` 维护 `recordingActive`。调度 `beginDetect()`：录制中每 ≥420ms；`quickUntil` 窗口（上次 conf ≥0.22 后 1.5 秒）每 ≥150ms；空闲且 Motion ≥0.35% 每 ≥350ms；否则每 ≥2500ms 心跳。单帧检测失败日志，连续 3 次 `events.failed("猫识别运行出错…")`。`release()` 先清空 detect 队列，再向 detect 线程 post `detector.close()` 后 `quitSafely()`；`runDetect` 入口检查 `stopping`，避免关闭后使用 interpreter。预览路径：`Analyze` 改为按模型尺寸动态分配 320×320 ARGB 位图（连续模式仍 128×128），PixelCopy 成功后同一 `pixels` 同时算 luma（Motion）与 `CatInput.rgbFromArgb`；息屏/后台 `onReaderImage` 保持原 luma 喂 Motion，另取 planes[1]/[2] 调 `rgbFromYuv`。事件新增 `cat(conf, latencyMs)`。
- `WatchService`：`threshold` 默认 45f（百分比）；`Trigger.threshold` 默认也改 45f（测试里显式设置）。`checkMotion()` 只更新 `lastChecked/firstFrameAt`，不再调用 Trigger。新增 `checkCat(conf, ms)`：记录节流日志（`[Service] cat conf=0.72 84ms (above)`，约 1.2 秒最多一条，conf≥0.2 或变化≥0.2 或越过阈值时打）；保留启动前 2 秒稳定期；把 `conf*100` 交给 `Trigger.sample`；触发时日志 `trigger START/END/SPLIT cat=…` 并 `apply()`。`Trigger` 语义未改：空闲时 ≥阈值需 650ms 内两次（≥2×阈值单帧）；录制中 ≥0.45×阈值（标准档 20.25%）重置 15 秒尾录；120 秒 SPLIT 不变。手动留片仍 `trigger.sample(now, 0, true)`。通知标题「识猫值守」，看门狗提示改为「无法读取检测画面」。
- UI：`MainActivity` 标题/日志 0.8，模式按钮「识猫值守」，说明「识别到猫才录制 · 预录约 12 秒 · 猫离开后再录 15 秒」，录制中说明「识别到猫时持续录制，猫离开 15 秒后自动保存。」灵敏度 `THRESHOLDS={30f,45f,60f}`（旧 `{0.6,1.5,3}` 语义已换）；首次 0.8 启动用 SharedPreferences 标记 `cat_sensitivity_v1` 把旧档位重置为 1（标准）一次。`ClipsActivity` 版本文字/诊断头 0.8。`Diag.log` 同步写 `android.util.Log.i("Shui-Diag", line)`。
- 真机验证（2026-12-18 22:03–22:17）：
  - 临时自检（`--ez shui_selftest true`，已删）：模型 input=320x320 det=25；`selftest_cat.jpg` → 0.758（162/140/140ms）；`selftest_dog.jpg` → 猫 0.137（142ms）。
  - 临时模拟触发（`--ez shui_fakecat true`，已删）：息屏 reader 路径实时检测空镜 `first inference 52ms`、`cat conf=0.00 77ms`；模拟 conf 0.80 每 300ms 注入 18 次 → 触发 START（当时旧偏好为灵敏 30%，80% ≥ 2×30 单帧触发）→ 录制 → 模拟停止 15 秒后 END → 发布 11.97 MB（20.07 秒）片段 → 自动上传服务器（临时片段 `Shui_20261218_220426_550_7588800286714186443.mp4`，id `56d6b17ff8009d6f`，测完已从手机和服务器删除，服务器回到 19 条、手机 67 条）。
  - `dumpRgb` 临时导出两条路径实际喂给模型的 320×320 帧（已删）：亮屏 PixelCopy 帧与息屏 YUV 帧均方向正确、颜色正常、与预览画面一致。
  - 最终 0.8 APK（无临时钩子）安装后亮屏值守 12 秒：`preview=true reader=false`、`model ready input=320x320 detections=25`、`first inference 49ms`、无触发、无错误；截图确认标题 0.8、识猫值守、标准档、界面排版正常。后台（回桌面）切换 reader=true，回前台恢复 preview=true。
  - 最终 APK：`ShuishuiCam.apk`，SHA-256 `388F068E4ED4ADCD2F13CEEFE61F15931DE15A8F36BF704970EB8B7462B6F26D`。
- 真实数据离线验证（本机用 `ai-edge-litert` Python + OpenCV 跑同一模型，临时目录已清理，未入库）：从云相册下载 19 段真实片段共 489 MB。3 段拍到水水在碗边（`1854d294…`、`291c06d1…`、`d75ff3d9…`）：每 0.5 秒采样，猫置信度稳定 0.57–0.80（`1854d294` 15.0–50.5s 出现，中间 44s 附近约 2 秒掉到 0.16/0.06；`291c06d1` 12.1–36.7s；`d75ff3d9` 20.0–54.0s，极近模糊 0.57–0.72）。空碗/无人片段几乎全为 0.00（个别 0.066）；猫走远只剩腿的画面 0.23–0.31（如 `6f50d4ca` 0.26–0.31、`b3d5485c` 0.31），标准档 45% 不触发，灵敏 30% 需连续两帧才可能触发。YUV 640×480 旋转/颜色模拟与拉伸输入都复测了分数一致（约 0.65–0.72）。
- 临时测试代码已全部移除（`CatSelfTest.java`、`assets/selftest_*.jpg`、`shui_selftest`/`shui_fakecat` 钩子、`fakeCat`、`dumpRgb`）；`grep TEMP\|fakeCat\|selftest` 无残留。`checks/android/util/Log.java` 补了 `i(String,String)` 桩，供 `checks/run.ps1` 编译 Diag.java。
- 桌面测试全部通过：`build.ps1` 内 AvcTest / CatInputTest / ClipTest / MotionTest / TriggerTest，`checks/run.ps1` 8 项回归，`updates/test_update.py` 2 项；`ShuishuiCam-source.zip` 已刷新为 0.8 快照（48 个文件）。
- 待用户真实场景确认：水水走到碗边喝水时真机触发是否及时（应在一秒内开始录制）；如漏检/误触发，可调整 `WatchService/MainActivity` 的 `{30f,45f,60f}` 档位，或 `CameraPipe` 的 `DETECT_*` 频率、`QUICK_CONF=0.22f`、`MOTION_GATE=0.35f`。若长时间无猫画面被误识别（如 0.2–0.3 的弱分数），可提高标准/抗干扰阈值或要求多帧连续确认。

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
- 纯 Java 8、原生 Android API，minSdk 26、targetSdk 35，无 Gradle。包名 `cn.shuishui.cam`。申请相机与麦克风权限，带环境声音；0.5 起可配置自建云相册上传；0.6 起为前台服务息屏值守；0.8 起内置 TensorFlow Lite 猫识别（仅识别「猫」类别，不识别纸巾）。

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
- 屏幕 1080×2340，底部是手势导航；主界面常用坐标：我的片段(926,190)、识猫值守(286,330)（原移动值守）、连续录像(791,317)、开始/停止(540,2230)、手动留片(868,2075)；回放页：返回/全部片段(190,200)、诊断(947,201)、第一条片段(400,660)、另存为(540,2230)。调试 0.8 时可看 `adb logcat -d -s Shui-Diag:I`（Diag 同步写 logcat）。
- 注意 Git Bash 会把 `/sdcard/...` 参数当路径转换，用 `MSYS_NO_PATHCONV=1`（或 PowerShell）。
- 拉取片段到电脑检查：`adb pull /sdcard/Android/data/cn.shuishui.cam/files/Movies/Shui_xxx.mp4 <临时目录>`；MediaMuxer 以 `-I` 选项启动的 python 解析 MP4 box 即可看时长/帧数/旋转矩阵。

## 下一步（待做）

1. 让用户在真实水碗场景让水水实测 0.8 识猫值守：手/物体/光影变化不应触发；水水走到碗边喝水应自动开始录制（目标 1 秒内），离开约 15 秒后保存；回放确认包含进入前预录和离开后画面；记录触发置信度（诊断里 `cat conf=…`）。若误触发多/漏拍，调整「标准/灵敏/抗干扰」档位（30/45/60）或 CameraPipe 的检测调度参数。
2. 静止水碗场景 15–30 分钟：确认零误触发和机身温度（识别 + 编码比 0.7 之前的纯预录稍耗电）。
3. 可选：测试「手动留片」、忙碌时 2 分钟分段（SPLIT）、连续录像仍不加载模型、导出后系统播放器方向、锁屏/来电停止、剩余空间不足等边界。
4. 若用户还要无线更新，再按「无线更新」一节重启服务并取得当次防火墙放行授权（上次已过期，检查 `.local/share-session.txt`）。

## 代码与构建

- `src/cn/shuishui/cam/`：MainActivity 只管界面和预览 SurfaceView，WatchService 是承载相机/预录/触发/保存/通知的前台服务（`stopInternal` 决定是否保存：识猫值守空闲停止不保存；启动/每 5 分钟/保存后触发电量上报），CameraPipe 管 Camera2 输出会话（预览 + PixelCopy 或 YUV ImageReader 检测）、猫识别调度、50Hz 防频闪（AE antibanding 50Hz，默认开）与热切换，CatDetector 封装 TensorFlow Lite 模型，CatInput 做 ARGB/YUV→RGB 预处理，Motion 管画面变化预筛，Trigger 管触发与尾录时序，ClipRecorder 与 Avc 管预录，AacCapture 管麦克风采集与 AAC 编码，DirectRecorder 管连续录像，ClipFiles 管创建和发布，ClipsActivity 管回放、另存、诊断和云同步设置页，CloudSync 管后台上传队列与手机电量上报（`/api/status`），Diag 管本地诊断日志。默认 720p 上限，约 12 秒预录、15 秒尾录、持续活动约 2 分钟分段；识猫阈值 30/45/60%。
- 云相册服务端在 `cloud/`，已部署到用户服务器（细节见 `.local/cloud-credentials.txt`，该文件和 `.local/deploy_key` 都不可提交）。
- 使用 Windows PowerShell 5.1 即可（本机 PATH 里没有 pwsh 7）。JDK 17、Android 35 平台与构建工具在 `$env:TEMP\ShuishuiCam-Build-v1`；TensorFlow Lite 与模型首次构建自动下载缓存到 `$env:TEMP\ShuishuiCam-Build-v1\cat-detector-deps`（不再需要本机另有文件，联网即可）。

```powershell
Set-Location -LiteralPath '<项目目录>'
./checks/run.ps1
./build.ps1
python -B -X utf8 './updates/test_update.py'
```

- **保留 `.local/shuishui-test.p12`。** build.ps1 找不到密钥时会自动生成新密钥。不要卸载原应用或清除数据。签名证书 SHA-256 为 `4c7e0d7d2872c21d57319d0d2a3f0da51bdebfce6678ae02f73d9941178f2f86`。不要分享 .local 文件夹或打进源码包。
- 下一版同步更新 AndroidManifest.xml 的 versionCode、versionName、MainActivity 中写死的标题（0.10）以及 ClipsActivity 诊断页里的版本文字（0.10）。构建产物为根目录 ShuishuiCam.apk。ShuishuiCam-source.zip 是 0.10 最终版快照，不会随构建自动刷新。根目录另有 README.md、「摆位与试拍.html」和 `cloud/`（云相册服务端，部署方法见 `cloud/README.md`）。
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
