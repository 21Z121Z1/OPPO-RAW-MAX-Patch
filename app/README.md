# 集团影像能力（Android）

`app/` 是 [OPPO-RAW-MAX-Patch](../README.md) 的 Android 客户端工程：把 OPPO RAW / DNG 转为无损 **JPEG XL** 编码的 DNG 1.7.1，并提供可逆去噪、内嵌预览（含 HDR Gain Map）与批量队列。应用界面按 ColorOS 17 的材质与动效规范实现，在系统支持时直接调用设备上的 COUI 控件；本仓库不分发 OPPO / ColorOS 的专有源码或二进制。

- 应用名：**集团影像能力**（`app_name`）
- applicationId / namespace：`com.imaging.capability`
- 版本：`1.10`（versionCode `5`）
- 形态：自包含 Gradle 工程（本目录为工程根，Android 模块在 `app/` 子目录）

## 功能

- **RAW → FP16 无损 JPEG XL DNG**：默认采用自研 v7-fast 原生 FP16 数学无损 JPEG XL 编码器写入 DNG 1.7.1（`Compression=52546`, `SampleFormat=3`, `WhiteLevel=1`），在保持极低额外耗时的同时保留暗部亚整数精度，并保留 Adobe NewRawImageDigest。
- **跨机型自动可逆去噪**：自动识别噪声场（Adreno 840 / Mali / IEEE32）并拟合跨机型 RGB 噪声参数，写入两阶段紧凑恢复载荷 `RMAXFP16`（`DNGPrivateData` tag 50740），支持对整数与 FP16 JPEG XL DNG 执行 `--restore` 语义逐 bit 还原原始 Bayer 并校验 SHA-256。
- **内嵌预览**：默认「保持原始 JPEG」（原样保留内嵌 JPEG 与 Ultra HDR 信息），同时可选「无损 JPEG XL 预览 / 移除预览」；选择无损 JPEG XL 预览时兼容的 JPEG 走 JPEG Lossless Transcoding（可字节级还原原始 JPEG），特殊变体回退像素级无损 JPEG XL。
- **队列与通知**：前台服务（`mediaProcessing`）批量处理，支持实时进度通知 / Android Live Updates（API 36+，旧系统使用标准进度通知）。
- **首次启动权限**：首次启动自动请求全部照片图库权限（Android 13+ 为 `READ_MEDIA_IMAGES`，Android 11–12 为 `READ_EXTERNAL_STORAGE`），用于应用内相册浏览与多选；仅首次启动请求一次，拒绝后仍可使用系统 Photo Picker / SAF 导入。
- **ColorOS 17 视觉**：磨砂材质、陀螺仪轮廓高光、连续化预测性返回模糊、共享元素式变形容器与相册多选；非 ColorOS 设备有 Compose 近似回退。

## 环境要求

| 项目 | 版本 |
| --- | --- |
| JDK | 17+（Gradle 8.14.3；本机验证使用 JDK 21） |
| Android SDK | compileSdk / targetSdk 36，minSdk 30 |
| Android NDK | `28.2.13676358` |
| CMake | `3.22.1` |
| Gradle | 8.14.3（wrapper 已包含） |
| AGP / Kotlin | 8.13.2 / 2.2.10 |
| Compose BOM | 2026.03.01 |

完整 UI 效果（COUI 控件、系统材质、预测性返回）需要 ColorOS 17 真机，并在运行时从设备自带的系统相册包加载 COUI；其他设备使用回退实现。ABI 仅 `arm64-v8a`。

## 构建

```bash
cd app
export ANDROID_HOME="$HOME/Library/Android/sdk"   # 按本机路径调整
export JAVA_HOME="$(/usr/libexec/java_home -v 21)"

./gradlew :app:testDebugUnitTest :app:assembleDebug :app:assembleRelease
```

- `assembleDebug` 使用本机 debug 签名，可直接 `adb install`。
- `assembleRelease` 启用 R8 混淆与资源缩减，**默认输出未签名 APK**。需要签名时通过环境变量提供 keystore：

```bash
export RELEASE_STORE_FILE=/path/to/release.jks
export RELEASE_STORE_PASSWORD=...
export RELEASE_KEY_ALIAS=...
export RELEASE_KEY_PASSWORD=...
```

- 预编译 libjxl 静态库已随源码提供（已去除调试信息，约 8 MB；校验见 `app/src/main/cpp/core/prebuilt/android/arm64-v8a/jxljt/SHA256SUMS`）。
  需要重建时从 libjxl 0.11.2（或 Adobe DNG SDK 1.7.1 内置 libjxl）源码执行：

```bash
ANDROID_NDK_HOME="$ANDROID_HOME/ndk/28.2.13676358" \
bash scripts/build_jxl_jt_prebuilt.sh \
  /path/to/libjxl \
  app/src/main/cpp/core/prebuilt/android/arm64-v8a/jxljt
```

## 依赖与专有组件

- `gsai.sdk:sharedview-kit:1.0.0.5` 来自 ITGSA 官方 Maven 仓库（`settings.gradle.kts` 已配置），是 **ITGSA 专有许可**的 SDK，不在本仓库 Apache-2.0 许可范围内，本仓库也不包含/再分发其 AAR 文件；使用时须遵守适用的 ITGSA SharedView Kit 协议。`SeamlessMotionBridge` 在运行时通过它调用系统 ROM 能力，不支持时会降级。
- `org.lsposed.hiddenapibypass:hiddenapibypass:6.1`（Apache-2.0）。
- AndroidX / Compose 等依赖（Apache-2.0）。
- 运行时可能加载设备系统相册中的 COUI / 字体 / 材质资源，本仓库不包含也不分发这些资源。

## 目录

```
app/
├── app/                      # Android 模块（Java/Kotlin 源码、资源、JNI 与 core C++）
│   ├── src/main/java/        # com.imaging.capability（应用）+ io.rawjxl（原生绑定）
│   ├── src/main/cpp/         # JNI、DNG/JPEG XL/OPPO 逆向核心、预编译 libjxl
│   ├── src/main/assets/      # 第三方许可全文
│   ├── src/test/             # JVM 单元测试
│   └── src/androidTest/      # 真机/模拟器 instrumentation 测试（见下）
├── scripts/build_jxl_jt_prebuilt.sh
├── gradle/wrapper/
├── build.gradle.kts
├── settings.gradle.kts
└── gradlew
```

## 测试

```bash
./gradlew :app:testDebugUnitTest                 # JVM 单元测试（无需设备）
./gradlew :app:assembleDebugAndroidTest          # 编译 instrumentation 测试
./gradlew :app:connectedDebugAndroidTest         # 连接真机/模拟器后运行
```

JVM 单测共 99 项（15 个测试类），发布验证时全部通过。`./gradlew :app:lintDebug` 仍会报告历史遗留的 RenderEffect API 级别 / Compose lint 错误，未纳入构建门禁。

`app/src/androidTest` 中的用例面向 ColorOS 17 真机，部分依赖应用私有目录下的真实 DNG 夹具（`files/test_inputs/IMG20261218224215.dng` 等，**未随仓库分发**）、完整照片权限与固定屏幕分辨率/坐标；在 AOSP 模拟器或其他设备上可能失败或跳过，不属于本仓库的 CI 门禁。

## 隐私

- **无 `INTERNET` 权限**，无统计、广告或账号；所有转换均在设备本地完成。
- 仅在应用私有目录与用户显式选择的 `content://` URI 上读写；`android:allowBackup="false"`，不参与系统云备份。
- 测试图片夹具已移除 EXIF（含 GPS/设备标识/时间）、缩略图与 QTI 调试段，仅保留 Ultra HDR 解析所需的 XMP / ISO 21496-1 / MPF / ICC 结构。

## 许可与声明

- 本目录源码沿用仓库根 [LICENSE](../LICENSE) 的 **Apache-2.0** 许可。
- 第三方组件许可见 `app/src/main/assets/third_party_licenses.txt` 与 `app/src/main/cpp/core/NOTICE`（含 libjxl BSD-3-Clause、Brotli MIT、Highway Apache-2.0、skcms BSD-3-Clause、HiddenApiBypass Apache-2.0）。
- **This product includes DNG technology under license by Adobe.**
- 集团影像能力是独立项目，与 OPPO / 一加无关联、未获其背书或赞助；OPPO、ColorOS、COUI 等名称/资源归其权利人所有。
