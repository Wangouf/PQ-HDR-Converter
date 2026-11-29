# 佳能HIF转换器

面向佳能相机 HDR PQ 模式拍摄的 HIF 照片。应用在手机本地解码佳能的 10 位 HEVC 4:2:2，按源图的 BT.2020/PQ 参数解码，完成 ST 2084 逆变换，再统一在线性 Display P3 色域中处理并生成 SDR 基础图和 HDR 增益图。主图保留原始分辨率。应用兼容 Android 9 及以上的 arm64-v8a、x86_64 设备。相册、系统和屏幕的能力决定最终的广色域和 HDR 显示效果。

## 使用

1. 通过 Android 文件夹选择器指定输入和输出目录。批量处理输入目录这一级的 HIF 文件。
2. 在「批量转换」下方选择 JPG 色度采样。默认 4:2:0，可切换到 4:2:2。点击“预览首张”可以查看当前参数对应的 SDR 基础图。
3. 点击“开始转换”。文件名添加 `_UltraHDR`，遇到同名文件时追加数字。界面会显示处理进度及逐张失败的原因。

如果 Android 不允许选择 Download 根目录，可以在其中新建子目录再选择。转换期间可点击“处理完当前照片后停止”。

| 参数 | 默认 | 作用 |
|---|---:|---|
| 曝光 | 0 EV | 在线性亮度域上微调。v1.6.5 的 0 EV 对应 v1.6.4 的 +0.6 EV |
| PQ 参考白 | 203 nit | 设定 PQ 绝对亮度与 SDR 线性白点的对应关系 |
| SDR 高光压缩起点 | 40% | 降低时更早压缩高光 |
| HDR 峰值上限 | 3 档 | 给高光设定相对 SDR 参考白的峰值上限 |
| 饱和度 | 100% | 在线性 RGB 中调整色彩饱和度 |
| 编码质量 | 92 | 控制 SDR 基础图的压缩质量 |
| HDR 增益图尺寸 | 宽高各 1/2 | 保留更细的增益变化，也可选 1/4 或 1/8 减少文件大小 |

从旧版升级后，曝光滑块首次打开时会回到 0 EV，之后会记住手动调整的曝光。点击「恢复默认」可将所有转换参数恢复为默认值。

JPG 采用 4:2:0 或 4:2:2 的 SDR 基础图和灰度增益图，同时写入 Ultra HDR XMP 和 ISO 21496-1 元数据。正式导出的基础图和 SDR 预览均嵌入 Display P3 ICC，HDR 增益图以基础图的 Display P3 色域为准。

正式导出的 JPG 保留原图 EXIF，包括相机、镜头、拍摄时间、曝光参数和原图已有的 GPS 信息。转换会校正 EXIF 方向、图像尺寸和色彩空间标记，并清除旧缩略图的链接。无法读取或超过 JPEG APP1 容量的 EXIF 会被跳过。

## 转换速度

在「HIF 解码」设置并行线程数，默认最多 4 线程，设为 1 时逐块解码。勾选「使用最大线程数」可采用 Android 向应用报告的 CPU 数量。预览和开始转换时会读取当前设置。实际可用的并行数由图块数量、尺寸和解码内存预算进一步限制。4:2:2 全分辨率转换使用等效的色度插值。批量结果显示总用时，包含读取和写入文件夹的时间。

## 后台转换

点击“开始转换”会启动 Android 前台服务。退回桌面、锁屏或从最近任务划掉界面时，服务继续运行。通知显示批量进度，点击可返回应用，也可选择处理完当前照片后停止。Android 13 及以上可授权显示通知。任务完成后前台服务结束并释放唤醒锁。

从系统执行“强行停止”、系统终止应用进程或重启手机都会中断转换。Android 15 及以上还对后台媒体处理设置运行时限。

## 从源码构建 APK

在 Linux 上准备 JDK 17 或更新版本、CMake 3.22 或更新版本、Ninja、zip、Android SDK Platform 35、Build Tools 35.0.1 和 NDK r28c（28.2.13676358）。

```sh
export ANDROID_HOME=/path/to/android-sdk
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/28.2.13676358"
./tools/build-apk.sh
```

输出位置默认是 `build/PQ-HDR-Converter-v1.6.6.apk`。构建脚本默认创建本地签名密钥。通过 `APK_KEYSTORE`、`APK_KEY_ALIAS`、`APK_STORE_PASS` 和 `APK_KEY_PASS` 可以指定自有签名。使用旧版的签名密钥构建后可覆盖安装。设置 `ANDROID_ABIS=arm64-v8a` 只打包 ARM64。若 Build Tools 安装目录名称与默认值不同，使用 `ANDROID_BUILD_TOOLS` 指定其绝对路径。

桌面验证可用 `./tools/build-native.sh host` 构建共享转换核心，然后运行：

```sh
export LD_LIBRARY_PATH="$PWD/build/host/prefix/lib"
build/host/app/pqhdr-cli input.HIF output.jpg jpg
build/host/app/pqhdr-cli input.HIF output-422.jpg jpg422
```

## 开源组件

`third_party/` 包含编译使用的完整源码及许可证。libheif 1.21.2 和 libde265 1.0.16 使用 LGPL，分别以独立的动态库打包。libjpeg-turbo 3.1.0 和 libultrahdr 1.4.0 的许可证随源码附上。
