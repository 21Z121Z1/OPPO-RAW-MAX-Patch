# OPPO HybridRaw 网格状噪点降噪工具

针对 **OPPO 相机 HybridRaw 管线**在输出 **50MP RAW Max** 与 **12MP RAW** 时叠加的水平砖块状 / 网格状合成噪点，本项目分析了其数学成因，并提供单文件降噪脚本 `rawmax_inverse.py`。

目前覆盖 **Find X7 Ultra、Find X8 Ultra、Find X9、Find X9 Ultra** 四代共 15 颗镜头与全部 4 种 Bayer 排列，**支持大师模式所有画幅**（4:3、1:1、16:9、XPAN 65:24、全屏）以及 `4096 × 3072` 的 12MP RAW；也支持通过单帧自动拟合适配其他采用 HybridRaw 管线的 OPPO 机型。输出 DNG 保留全部原始元数据，并在 `DNGPrivateData` 中写入像素级恢复数据，支持无损还原原始 16 位 Bayer 像素。

---

## 视觉对比

以下示意图来自同一张 Find X9 Ultra 50MP RAW Max 样张，原图与降噪结果使用完全相同的无降噪、无锐化参数，经 [FilmDragon](https://github.com/MixroTao/FilmDragon) 导出为 **HDR AVIF**。

![](assets/overview.avif)

### 对比一

| 原图 | 降噪后 |
| :---: | :---: |
| ![](assets/compare_boat_ulp4_orig.avif) | ![](assets/compare_boat_ulp4_inv.avif) |

### 对比二

| 原图 | 降噪后 |
| :---: | :---: |
| ![](assets/compare_shadow_floor_orig.avif) | ![](assets/compare_shadow_floor_inv.avif) |

大幅提亮极暗阴影时，原图因负向合成噪点大量截黑（`raw == 0`）产生剧烈的品红/青色砖块彩噪。

---

## 1. 问题成因

`HybridRaw` 管线（`libOPAlgoCamHybridRaw.so` 内的 `ProProcCl::process → PostGenBayyer::generateBayyer → proproc_post_gen_bayyer_u16`）在写出 16 位 Bayer DNG 前，会在可选加噪阶段（`noiseFlag == 1`）在连续浮点 RGB 信号上叠加一层伪随机高斯颗粒，再按 Bayer 排列采样并向零截断写入 `uint16`：

- Find X8 Ultra、Find X9 和 Find X9 Ultra 使用 `idx = float32(y * width + x) + shift` 与两次取小数 `u = clamp(fract(100 * fract(10000 * sin(x))), 0.01, 1.0)`；Find X7 Ultra 使用单次取小数 `u = clamp(fract(1000000 * sin(x)), 0.01, 1.0)`（坐标规则见 1.3）。各自经 Box-Muller 变换生成三路高斯场 `(z_R, z_G, z_B)`。
- 按三通道幅度 `A_c = sqrt(shot_c * C_c / 256 + read_c)` 叠加 `delta = (z_R A_R + z_G A_G + z_B A_B) / 3`，截断至 `[0, 65535]` 后取整。

由此产生三个叠加退化：

### 1.1 `float32` 精度耗尽导致随机噪点重复

`float32` 仅 24 位有效尾数，而 50MP（`8192 × 6144`）像素序号超过 `5 × 10^7`：
- `>= 2^23`（约 `y >= 1024`）：`ULP = 1.0`，小数相位开始丢失；
- `>= 2^24`（约 `y >= 2048`）：**`ULP = 2.0`**，相邻 2 像素共享同一随机数；
- `>= 2^25`（约 `y >= 4096`）：**`ULP = 4.0`**，连续 4 像素共享同一随机数，在中下部形成明显水平砖块与周期网格。

12MP RAW（`4096 × 3072`）的最大像素序号为 `12,582,911`，仍小于 `2^24`，`ULP = 1.0`，因此不会产生上述砖块状重复；但在带有 HybridRaw 加噪阶段的 12MP RAW 中，同源的伪随机颗粒依然存在，脚本同样会反演。

![](assets/cause_1a_rounding.avif)

![](assets/cause_1b_ulp.avif)

### 1.2 暗部截黑偏色

负向噪点将低信号通道（常为 R / B）削平为 `0`，破坏正负对称性；提亮阴影时表现为洋红/青色色斑。

![](assets/cause_2_clipping.avif)

### 1.3 跨代芯片 `sin(x)` 精度差异与坐标偏移

正弦结果相差 1 个 `float32` 最小精度单位（1 ULP）就可能改变取小数后的随机数。下面对比脚本中的两种双次取小数路径。

以像素序号 `x = 43,174,432`（即下图中 `+32` 的位置）为例：

| 机型与芯片路径 | `sin(43,174,432)` | `× 10000` | `fract₁` | 最终 `u = fract(100 × fract₁)` |
| --- | ---: | ---: | ---: | ---: |
| **Find X9 Ultra / X8 Ultra**（Adreno 800 系列） | `+0.993622065` | `+9936.2207` | `0.220703` | **`0.0703`** |
| **Find X9 / Find X10 等天玑机型**（Mali GPU） | `+0.993622005` | `+9936.2197` | `0.219727` | **`0.9727`** |

两种计算路径的正弦值只差 1 ULP，经过两次取小数，`u` 分别为 `0.0703` 和 `0.9727`。即使在 Mali 自身路径与标准 IEEE `float32` `sin(x)` 之间，也存在约 3.8% 的输入相差 1 ULP，采用 Mali 精确 64 项查表多项式路径后可消除这部分分叉。

**Find X7 Ultra**（Adreno 750）除了使用单次 `fract(1000000 * sin(x))` 与 Adreno 750 硬件定点 SFU 精确 `sin(x)`（52 位向零截断 `2/π` 规约 + 144 段定点二次查找表）外，坐标计算先将行乘积舍入到 `float32`，再叠加横坐标并再次舍入。合并两次舍入会使 `8192 × 6144` 画面从第 `3955` 行（从 0 起算）开始出现错位。实拍匹配得到以下有效坐标，`shift = 0`：

| 输出尺寸 | 行步长 | 横向偏移 | 行偏移 | 左上角序号 |
| --- | ---: | ---: | ---: | ---: |
| `8192 × 6144` | 8358 | 82 | 60 | 501562 |
| `6144 × 6144` | 8378 | 1046 | 60 | 503726 |
| `4096 × 3072` | 4180 | 40 | 28 | 117080 |

三种画幅均使用 `float32(float32((y + top) * stride) + float32(x + offset))`。脚本会用横向错开 64 个位置的随机场做对照，只有实际坐标匹配才继续处理。

![](assets/cause_3_chip_sin.avif)

---

## 2. 解决办法

这层合成噪点完全由整张图的相位 `shift`、对应芯片的 `sin(x)` 计算路径以及 R/G/B 三个通道的噪声强弱决定。脚本按前向公式直接反推并扣除它，不做常规的空间涂抹降噪：

1. 按机型选择对应的 `sin(x)` 硬件数学路径（Adreno 800 系列整数规约、天玑 Mali 64 项查表多项式，或 Adreno 750 精确 144 段定点 SFU 模型），在原图上搜索相位或验证固定坐标。
2. 按焦距选择候选 R/G/B 噪声参数，在两组互不相交的高度区域上交叉校验幅度。预设参数未通过时，自动对当前照片做单帧全亮度三路拟合并在留出区域复验；复验失败则安全跳过。
3. 所有未截黑像素（`raw > 0`）扣完后不再做额外改动，避免损伤高频细节；只对已被负向噪点削平为 `0` 的截黑像素，结合周围像素的色彩关系与合理数值范围做估算，减轻暗部洋红/青色斑块。
4. 写出新 DNG 时保留全部原始元数据（EXIF / MakerNote / 预览图等），去除重复的旧 RAW 数据流，并在 `DNGPrivateData` 中保存带双 SHA-256 校验的 `v2` 稀疏恢复残差（通常仅占约 `40–210 KiB`；去噪后输出 DNG 通常比原片更小）。使用 `--restore` 可逐像素无损还原原始 16 位 Bayer 数据，且向后兼容旧版 `v1` 恢复数据。

| 机型 | 噪点模型 | 参数方式 |
| --- | --- | --- |
| **Find X9 Ultra / Find X8 Ultra** | 骁龙（Adreno 800 系列） | 内置镜头参数校验 / 自动拟合 |
| **Find X9 / Find X10 等天玑机型** | 天玑（Mali GPU 精确查表多项式） | 内置镜头参数校验 / 自动拟合 |
| **Find X7 Ultra** | 骁龙（Adreno 750，按画幅选步长） | 四摄内置参数校验 / 单帧自动拟合 |

---

## 3. 快速使用

只需下载 `rawmax_inverse.py`。安装 Python 3.9 或以上版本和依赖：

```bash
python3 -m pip install numpy rawpy
```

处理一张照片：

```bash
python3 rawmax_inverse.py photo.dng
```

输出是同目录下的 `photo_inverse.dng`，不会改动原片。把文件名换成目录可批量处理（不含子目录），`-o ./out` 可另选输出位置。用 `python3 rawmax_inverse.py --restore photo_inverse.dng` 可还原原始 Bayer 像素；新生成的文件不保证和原片逐字节相同。其余选项见 `--help`。

解码优先用 `rawpy`；也可用 `tifffile`（压缩 DNG 通常还需 `imagecodecs`）或 LibRaw 的 `unprocessed_raw`。

### 自动加速

本机有合适的 C++ 编译器时，脚本会在首次运行时编译内嵌源码，之后复用用户缓存；无需下载动态库。没装编译器、缓存不可写或驱动不支持时，仍可用 NumPy。用 `--no-gpu` 可跳过所有原生加速，直接与 NumPy 对照。

- **Mac**：有相应开发工具时自动使用 Metal，设备不可用时可用系统 CPU 并行计算（GCD）。要单独比较 GCD，可在命令前加 `RAWMAX_FORCE_CPU_NATIVE=1`。
- **其他平台**：Adreno 840 模型的连续像素可用 C++ 加速；支持的 CPU 会使用 NEON 或 AVX2。系统有合适的 OpenCL GPU 时，脚本会先用参考值自检，再让 GPU 生成三通道场。舍入边界交回 CPU；恢复数据始终沿用双精度预测。
- **验证范围**：M1 Pro 上，同一张 8160 × 6120 的 Find X9 Ultra DNG 交错运行三轮，完整命令的中位耗时为 NumPy 15.15 秒、Metal 6.19 秒、GCD 6.31 秒；三种输出文件逐字节相同。另用空的原生编译缓存运行一次，Metal 耗时 9.32 秒。
- **手机验证**：Find X9 Ultra 的 Adreno 840 在同一相位下生成 149,817,600 个 RGB 分量，与独立 NumPy 参考逐位一致。GPU 计算、读回和 CPU 边界修正合计 0.68 秒，同机 NEON 为 1.10 秒（各一轮）。这是噪声场的计时，不含 DNG 解码、反演和写盘；其他机型和驱动需单独实测。

---

## 4. 局限性与已知边界

1. **量化下界与截黑信息损失**：未截黑像素也已量化为整数，不能保证逐像素找回加噪前的连续亮度；`raw == 0` 的死黑像素已丢失原始亮度，极暗区域只能结合邻域信息保守估算。
2. **画幅与跳过限制**：脚本跳过小于 8.5MP 的 DNG、非零黑电平文件与未通过噪声显著性校验的照片；新增 `4096 × 3072`（12MP）画幅支持，Find X7 Ultra 目前支持 `8192 × 6144`、`6144 × 6144` 与 `4096 × 3072`（方形画幅已通过主摄与 3× 长焦验证）。
3. **恢复数据版本兼容**：新版脚本默认写出更紧凑的 `v2` 恢复数据（需使用新版脚本执行 `--restore`），同时完全兼容还原旧版脚本生成的 `v1` 文件。Lightroom、Adobe DNG Converter 等软件另存时可能改写或移除 `DNGPrivateData`；需要使用 `--restore` 时，请保留脚本直接写出的 DNG。

---

## 5. Android 应用：集团影像能力（`app/`）

仓库 `app/` 目录是同项目的 Android 客户端（Kotlin/Compose + C++ JNI），将 RAW / DNG 转为无损 **JPEG XL** DNG 1.7.1，支持可逆去噪与 HDR Gain Map 预览。应用名为「集团影像能力」，包名 `com.imaging.capability`，沿用本仓库 Apache-2.0 许可。

- 源码、构建方式、依赖与已知限制见 [`app/README.md`](app/README.md)。
- 预编译 libjxl 静态库随源码提供（已 strip 调试信息）；JNI/核心代码位于 `app/app/src/main/cpp/`。
- 无网络权限，全部处理在设备本地完成；与 OPPO / 一加无关联。

---

## 许可与致谢

- 本项目采用 [Apache-2.0](LICENSE) 协议开源。内嵌的 NEON / AVX2 代码来自同一许可的 `rawmax840-asm`。
- 本项目为独立第三方工具，与 OPPO 无任何关联。脚本始终输出新文件且不修改原图，但批量处理前仍建议备份原始 DNG。
- 欢迎在 [Issues](https://github.com/21Z121Z1/OPPO-RAW-MAX-Patch/issues) 反馈问题或提交未覆盖机型的样本情况。
- 示例对比图使用 [FilmDragon](https://github.com/MixroTao/FilmDragon) 渲染为 HDR AVIF。
