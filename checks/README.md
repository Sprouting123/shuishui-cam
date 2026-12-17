# 录像线程离线回归

在 PowerShell 运行 `./checks/run.ps1`，也可传 `-JavaHome <JDK目录>`。脚本直接编译应用的 ClipRecorder.java、Avc.java 和 Diag.java，模拟类只进入 checks/.classes，应用构建不引用此目录。诊断日志在离线测试中只存在内存里，不写文件。

编码器按脚本投递带偏移量的合成 NAL 数据。录制线程、命令处理、预录缓存、时间戳修正和关键帧识别均来自应用源码。测试中的 MediaMuxer 记录每帧的编号、时间戳和标志，ClipFiles 只提供虚拟路径，`checks/cn/shuishui/cam/AacCapture.java` 是无操作桩（离线回归只走无声视频路径，音频路径需真机验证）。校验保存和错误回调，不写视频。实际手机的相机、麦克风、编码器、MP4 可播放性、磁盘与界面需另行验证。
