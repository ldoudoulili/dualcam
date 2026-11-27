# 双镜头推流（dualcam）

Android 端同时采集前置与后置摄像头，各跑一路 H.264 + MPEG-TS 流，通过局域网 HTTP 提供给电脑端 OBS。OBS 把两路画面拼成画中画或左右分屏，再经虚拟摄像头送给抖音直播伴侣。

不需要 root，不改动直播软件，画面全部在局域网内传输，不上传云端。

## 特性

- 后置、前置两路独立开关，可以只开一路，也可以同时开
- 两路分辨率各自设置（1280×720 / 1920×1080 / 960×540），互不影响
- MediaCodec 硬件编码，自写 MPEG-TS 封装，OBS「媒体源」直接可读
- 任一路启动失败不影响另一路，界面会写清失败原因
- 前台服务常驻，通知栏显示两路运行状态，可一键全部停止

## 链路

```
后置相机 ─ Camera2 ─→ MediaCodec #1 ─→ MPEG-TS ─→ HTTP :8899/stream.ts ┐
                                                                        ├─→ OBS 两个媒体源 → 虚拟摄像头 → 直播伴侣
前置相机 ─ Camera2 ─→ MediaCodec #2 ─→ MPEG-TS ─→ HTTP :8900/stream.ts ┘
```

两路各自持有独立的 `HttpStreamServer`、`VideoEncoder`、`CameraController` 实例，不共享状态。同一个 HTTP 服务支持多个客户端，每个客户端各自一份 muxer，PTS 按各自首帧归一。

## 使用

1. 手机与电脑连接同一个 Wi-Fi
2. 安装 APK，授予相机权限，按需分别点「开始后置」「开始前置」
3. OBS 添加两个「媒体源」，地址填界面显示的 `http://<手机IP>:8899/stream.ts` 与 `:8900/stream.ts`，网络缓冲设为 0 MB
4. 在同一个场景里缩放两路画面，做画中画或左右分屏
5. OBS 启动虚拟摄像头，直播伴侣选择 `OBS Virtual Camera`

音频不经过本应用，直接使用电脑麦克风。

## 源码

| 文件 | 作用 |
|---|---|
| `StreamService.kt` | 双路编排：按 `EXTRA_LANE` 单路启停，任一路失败不影响另一路 |
| `CameraController.kt` | Camera2 采集；`pickCameraId()` 用朝向标记 + 闪光灯 + 传感器方向三项投票选机位 |
| `VideoEncoder.kt` | MediaCodec 硬编，每路一个实例 |
| `MpegTsMuxer.kt` | PAT/PMT/PES 封装，PTS 按客户端首帧归一 |
| `HttpStreamServer.kt` | 局域网 HTTP 服务，每个客户端独立 muxer 与队列 |
| `NetworkUtils.kt` | 取本机局域网 IP |
| `MainActivity.kt` | 双路状态、地址、分辨率与启停 |

## 构建

```bash
gradle assembleRelease     # 需要本机安装 Gradle 8.7 与 JDK 17
```

也可以用 Android Studio 打开本目录，由 IDE 生成 wrapper 后执行 `./gradlew assembleRelease`。

需要 JDK 17 与 Android SDK（compileSdk 34）。签名信息不写在仓库里，从 `local.properties` 或环境变量读取：

```
RELEASE_STORE_FILE=keystore/your.jks
RELEASE_STORE_PASSWORD=...
RELEASE_KEY_ALIAS=...
RELEASE_KEY_PASSWORD=...
```

或对应的 `RELEASE_*` 环境变量。没有签名信息时 release 构建会因签名缺失失败，调试可先用 `assembleDebug`。

> 工程路径不要包含中文，AGP 对含非 ASCII 路径的工程会报错。

## 已知限制

前后摄像头能否同时打开取决于机型相机 HAL 的能力。`CameraManager.getConcurrentCameraIds()` 在 Android 11 以上可查，但**声明支持不代表实机能跑**。

常见表现：

- 第二路 `openCamera` 抛出 `CameraAccessException`，错误码 2（`MAX_CAMERAS_IN_USE`）→ 界面提示「设备不支持前后摄像头同时打开（系统限制）」
- 两路都开成功但自动降到 720p 或更低 → 属正常，HAL 会限制总带宽
- 两路都开成功但帧率减半 → SoC 编码资源不足，把分辨率降到 960×540 再试

## 版本

- v1.0：单一「开始双路推流」总开关，两路共用一个分辨率
- v1.1：拆成两路独立控制，各自有开关与分辨率，服务在最后一路停止时才退出前台

## 隐私

应用只在局域网内提供视频流，不联网上传、不采集音频、不申请存储与位置权限。相机画面仅在本机编码后通过 HTTP 发给同一局域网内的客户端。

## License

MIT，见 [LICENSE](LICENSE)。
