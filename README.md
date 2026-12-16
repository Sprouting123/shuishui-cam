# 水水碗边相机 0.3

0.3 已在 Redmi K20 Pro（Android 9 / MIUI 10）上实测：主界面、回放页、连续录像、移动值守录像、回放与另存均正常。接下来在真实水碗场景中试拍和调整。

## 0.3 版的变化

- 修复该机上的界面渲染异常：0.2 一屏内重复平铺/重叠出现多份标题和按钮，原因是 MIUI 10 上该应用的硬件加速绘制路径异常。0.3 在 AndroidManifest 设置 `android:hardwareAccelerated="false"`，界面改为软件绘制；相机预览仍用 SurfaceView 独立图层，PixelCopy 移动检测不受影响。真机已验证界面正常、预览与检测正常。
- 修复「我的片段」页一直空白/只剩导航按钮的布局 bug（0.1 起就有）：导航栏里一个 `WRAP_CONTENT` 高度的空 `View` 占位会撑满父布局剩余高度，把标题、状态和列表挤成高度 0。已改为固定 1px 高度的权重占位（列表页和播放页两处）。之前以为「没保存」，实际片段一直都在 `Movies` 目录里，只是列表显示不出来。
- 新增「诊断」：在「我的片段」页右上角。显示机型与 Android 版本、「Movies」与内部 Clips 目录中的 `Shui_*` 文件列表及字节数、最近约 400 行低频事件日志（启动、相机、触发、编码器格式与首帧、封装、发布、错误），可复制、清空。日志保存在应用内部 `diag.txt`，不含视频内容；只记录低频事件。
- `build.ps1` 兼容 Windows PowerShell 5.1：javac 的提示输出不再中断构建。

## 0.2 版的变化

- 使用独立的 SurfaceView 显示相机预览。后台线程做 PixelCopy 缩图与移动检测，界面只在信息变化时改文字，去掉逐帧跳动的进度条。
- 移动值守请求一次同步帧，并检查 H.264 数据来补充缺失的关键帧标志。手动点「停止并保存」或「保存并回放」时，如果本轮尚无片段，会尝试保存最近的预录。退出到后台不会主动补存空镜。
- 片段写完后用系统读取器检查视频轨道和首个样本，完成改名后才计入已保存数量。失败会保留错误提示，回放页可找回部分有有效视频轨道的临时文件。
- 「连续录像」单独使用系统 MediaRecorder，从开始录到停止，没有预录或自动分段，单段上限约 1 GB，空间不足时会提前停止。

## 行为与限制

- 仅相机权限，后摄、竖屏、前台运行。没有网络、麦克风、广告或遥测。默认使用主后摄可用于预览与编码的最大公共尺寸，上限 1280×720，文件带 90° 旋转信息，竖屏回放正常。自动对焦及帧率由手机支持情况决定。
- 约每 200 毫秒采样缩小的预览图。补偿曝光变化，过滤孤立噪点。启动后前 2 秒用于稳定画面。达到所选变化比例的两帧，或一次较大的移动，即可触发。灵敏、标准和抗干扰档的起始阈值分别为 0.6%、1.5%、3%。所有移动物体都有可能触发，尚无猫或异物分类。实测镜头对着亮着的电脑显示器时，屏幕内容变化会触发并不断重置 15 秒尾录倒计时；对着静止水碗应无此问题。
- H.264 编码缓存从最近可用的关键帧开始，目标约 12 秒。刚启动、编码器或内存受限时预录可能较短。画面连续静止约 15 秒后结束，长时间活动约每两分钟分段，相邻段可能重叠。手动留片也包含已有预录。
- 片段优先保存到应用专属 `Movies` 目录（`/sdcard/Android/data/cn.shuishui.cam/files/Movies`），无法写入时尝试内部 `Clips` 目录。用「我的片段」回放及另存，另存时可选本机保存位置（如 Download）。卸载、清除应用数据前请先导出。不会覆盖旧片，剩余空间低于约 512 MB 时停止值守。
- 亮度开关只影响应用窗口，不改变系统亮度。切换应用、锁屏、来电中断或回放会停止值守。Android 10 及以上可响应系统严重过热状态，旧系统请自行检查手机温度及电池状态。

## 用数据线安装与调试（推荐）

`%TEMP%\ShuishuiCam-Build-v1\adb-tools\platform-tools\adb.exe` 是官方 platform-tools（adb 1.0.41）。手机为 Redmi K20 Pro（Android 9 / MIUI 10），开发者选项里需要开启「USB 调试」「USB安装」「USB调试（安全设置）」。

```powershell
$adb = "$env:TEMP\ShuishuiCam-Build-v1\adb-tools\platform-tools\adb.exe"
& $adb install -r '.\ShuishuiCam.apk'    # 在项目目录执行
& $adb shell am start -n cn.shuishui.cam/.MainActivity
& $adb exec-out screencap -p > screen.png
& $adb shell input tap 540 2230
```

- 该手机锁屏后 MIUI 会断开 adb，调试时保持亮屏；重新解锁后若显示 offline，重新拔插数据线即可。
- 用户要求：adb 只用于调试本应用（`cn.shuishui.cam`），不得查看或改动手机里的其他数据。
- 长按/点击位置可用 `adb shell dumpsys activity top` 查看当前界面各 View 的实际坐标（屏幕 1080×2340，底部手势导航，内容区约 y=96..2340）。

## 无线更新（备用）

`updates/启动手机更新.cmd` 可起一个 60 分钟的局域网下载页（二维码 `.local/update-qr.png`，地址 `.local/update-url.txt`）。当前 Windows 网络为「公用」，每次使用前需临时放行防火墙端口 18767（仅 `python.exe`、电脑局域网 IP:18767、同网段 /24，60 分钟后自动删除），需要管理员确认。有数据线时直接用上面的 adb 安装即可，不需要二维码和防火墙。具体见 `updates/README.md`。

## 在 Windows 重新构建

纯 Java 8 与 Android 原生 API，无 Gradle 和外部库。使用 JDK 17、Android SDK Platform 35 与 Build Tools 35.0.0，工具在 `$env:TEMP\ShuishuiCam-Build-v1`。Windows PowerShell 5.1 即可运行。

```powershell
Set-Location -LiteralPath '<项目目录>'
./checks/run.ps1                                  # 录像线程离线回归
./build.ps1                                       # 四组算法测试 + 编译 + 对齐 + 签名 + 校验
python -B -X utf8 './updates/test_update.py'      # 把 python 换成你的 Python 3 路径
```

如临时目录被清理，可按下面传入工具路径：

```powershell
./build.ps1 -JavaHome 'C:/jdk-17' -BuildTools 'C:/Android/sdk/build-tools/35.0.0' -AndroidJar 'C:/Android/sdk/platforms/android-35/android.jar'
```

本地测试证书保存在 `.local/shuishui-test.p12`（SHA-256 `4c7e0d7d2872c21d57319d0d2a3f0da51bdebfce6678ae02f73d9941178f2f86`），仅用于此原型，请勿分发私钥。源码压缩包不含密钥，新密钥签名的版本不可直接覆盖安装，先导出片段再更换版本。

## 验收清单

1. 手机放稳、后摄对准水碗和猫走来的方向。先用手从画面外伸入再移开，确认触发并在 15 秒静止后自动保存；回放里应包含手进入前的预录和离开后的静止画面。
2. 选一段另存到本机 Download，用系统播放器确认竖屏方向正常、画面清晰。确认停止后相机关闭（状态栏相机指示消失）。
3. 对着静止的碗测试 15–30 分钟，查看误触次数和机身温度（避免画面里有电视、风扇、窗帘等持续变化的景物）。再等水水自然经过，检查画面能否覆盖完整来路。
4. 有异常时进「我的片段」→「诊断」→「复制」，把文本发给开发者。
