# OPPO RAW Max 网格状噪点降噪工具

针对 **OPPO 大师模式 50MP RAW Max** 照片中的水平砖块状 / 网格状合成噪点，本项目分析了其数学成因，并提供单文件降噪脚本 `rawmax_inverse.py`。

目前覆盖 **Find X7 Ultra、Find X8 Ultra、Find X9、Find X9 Ultra** 四代共 15 颗镜头与全部 4 种 Bayer 排列，也支持通过单帧自动拟合适配其他 OPPO RAW Max 机型。输出 DNG 保留全部原始元数据，并在 `DNGPrivateData` 中写入像素级恢复数据，支持无损还原原始 16 位 Bayer 像素。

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

RAW Max 在写出 16 位 Bayer DNG 前，会在连续浮点 RGB 信号上叠加一层伪随机高斯颗粒，再按 Bayer 排列采样并向零截断写入 `uint16`：

- 伪随机种子为一维像素序号 `idx = float32(y * width + x) + shift`；
- 经两次正弦取小数 `u = clamp(fract(100 * fract(10000 * sin(x))), 0.01, 1.0)` 与 Box-Muller 变换生成三路高斯场 `(z_R, z_G, z_B)`；
- 按三通道幅度 `A_c = sqrt(shot_c * C_c / 256 + read_c)` 叠加 `delta = (z_R A_R + z_G A_G + z_B A_B) / 3`，截断至 `[0, 65535]` 后取整。

由此产生三个叠加退化：

### 1.1 `float32` 精度耗尽导致随机噪点重复

`float32` 仅 24 位有效尾数，而 50MP（`8192 × 6144`）像素序号超过 `5 × 10^7`：
- `>= 2^23`（约 `y >= 1024`）：`ULP = 1.0`，小数相位开始丢失；
- `>= 2^24`（约 `y >= 2048`）：**`ULP = 2.0`**，相邻 2 像素共享同一随机数；
- `>= 2^25`（约 `y >= 4096`）：**`ULP = 4.0`**，连续 4 像素共享同一随机数，在中下部形成明显水平砖块与周期网格。

![](assets/cause_1a_rounding.avif)

![](assets/cause_1b_ulp.avif)

### 1.2 暗部截黑偏色

负向噪点将低信号通道（常为 R / B）削平为 `0`，破坏正负对称性；提亮阴影时表现为洋红/青色色斑。

![](assets/cause_2_clipping.avif)

### 1.3 跨代芯片 `sin(x)` 精度差异与坐标偏移

`sin(x)` 经 `10000 × 100` 放大 `10^6` 倍后，不同芯片在小数点后第 7 位哪怕只差 **1 个 `float32` 最小精度单位（1 ULP）**，最终生成的随机数就会彻底分叉。

以像素序号 `x = 43,174,432`（即下图中 `+32` 的位置）为例：

| 机型与芯片路径 | `sin(43,174,432)` | `× 10000` | `fract₁` | 最终 `u = fract(100 × fract₁)` |
| --- | ---: | ---: | ---: | ---: |
| **Find X9 Ultra / X8 Ultra**（Adreno 800 系列） | `+0.993622065` | `+9936.2207` | `0.220703` | **`0.0703`** |
| **Find X9 / X10 等天玑机型**（Mali GPU） | `+0.993622005` | `+9936.2197` | `0.219727` | **`0.9727`** |
| **Find X7 Ultra**（Adreno 750） | `+0.993621988` | `+9936.2199` | `0.219883` | **`0.9883`** |

可以看到，Adreno 800 与 Mali（标准 IEEE `float32`）的 `sin(x)` 只相差 **`0.000000060`**（仅 1 ULP），经过 `× 10000 → fract → × 100 → fract` 后，随机数 `u` 直接从 `0.0703` 跳变到了 `0.9727`，进而在 Box-Muller 变换后产生截然不同的噪点强度与方向。

此外，**Find X7 Ultra** 的像素编号起点与行步长也不同于后续机型：例如画面左上角 `(x, y) = (0, 0)` 在其他机型上对应序号 `0`，但在 Find X7 Ultra 上按裁切前画幅映射为 `(0 + 60) × 8358 + (0 + 82) = 501,562`（行步长 `8358`、`shift = 0`），因此必须单独建模。

![](assets/cause_3_chip_sin.avif)

---

## 2. 解决办法

这层合成噪点完全由整张图的相位 `shift`、对应芯片的 `sin(x)` 计算路径以及 R/G/B 三个通道的噪声强弱决定。脚本按前向公式直接反推并扣除它，不做常规的空间涂抹降噪：

1. 自动搜索照片的相位 `shift`，并按机型匹配对应的随机场计算路径，让重放出的随机场与原图完全对齐。
2. 先在当前照片上校验内置的 12 组镜头参数，吻合即启用；对于 Find X7 Ultra、未内置的机型或参数不匹配的照片，自动从照片本身拟合 R/G/B 通道噪声参数，再逐像素解方程扣回原值。
3. 所有未截黑像素（`raw > 0`）扣完后不再做额外改动，避免损伤高频细节；只对已被负向噪点削平为 `0` 的截黑像素，结合周围像素的色彩关系与合理数值范围做估算，减轻暗部洋红/青色斑块。
4. 写出新 DNG 时保留全部原始元数据（EXIF / MakerNote / 预览图等），去除重复的旧 RAW 数据流以控制体积，并在 `DNGPrivateData` 中保存带校验的恢复残差，使用 `--restore` 可无损还原原始 16 位 Bayer 像素。

| 机型 | 噪点模型 | 参数方式 |
| --- | --- | --- |
| **Find X9 Ultra / Find X8 Ultra** | 骁龙（Adreno 800 系列） | 内置镜头参数校验 / 自动拟合 |
| **Find X9 系列 / Find X10 系列等天玑机型** | 天玑（标准 IEEE `float32`） | Find X9 内置校验；其余自动拟合 |
| **Find X7 Ultra** | 骁龙（Adreno 750 + 固定步长） | 单帧自动拟合 |

---

## 3. 快速使用

需要 Python 3.9+。推荐安装 `numpy` 和 `rawpy`（用于 DNG 解码）：

```bash
python3 -m pip install -r requirements.txt
# 或直接安装：python3 -m pip install numpy rawpy
```

解码器按 `rawpy` → `tifffile` → LibRaw 的 `unprocessed_raw` 顺序尝试。后两者为可选回退路径；如需通过 `tifffile` 解码压缩 DNG，通常还需安装 `imagecodecs`，例如 `python3 -m pip install tifffile imagecodecs`。

```bash
# 单张处理（默认输出到原目录或 -o 指定目录，后缀为 _inverse.dng）
python3 rawmax_inverse.py photo.dng -o ./out/

# 批量处理整个目录（不递归子目录）
python3 rawmax_inverse.py /path/to/raw_dir/ -o ./out/

# 写出未压缩 16 位 DNG（默认使用无损 JPEG / LJPEG92）
python3 rawmax_inverse.py photo.dng -o ./out/ --uncompressed

# 强制使用标准 IEEE float32 正弦
python3 rawmax_inverse.py photo.dng -o ./out/ --standard-sin

# 从 DNGPrivateData 逐像素无损还原原始 16 位 Bayer 数据
python3 rawmax_inverse.py --restore ./out/photo_inverse.dng -o ./restored/
```

---

## 4. 局限性与已知边界

1. **量化下界与截黑信息损失**：未截黑像素受整数截断限制，单帧理论误差下界约 `0.50 DN` RMSE；`raw == 0` 的死黑像素已丢失原始亮度，极暗区域只能结合邻域信息保守估算。
2. **Find X7 Ultra 约 7.5% 相关残差**：Adreno 750 当前使用经验误差表校正 `sin(x)`，随机场相关性约 `0.924`（已可消除约 90%–99.6% 的合成噪点）。欢迎骁龙 8 Gen 3 设备贡献更精细的 `float32` `sin(x)` 误差表以补齐余下部分。
3. **跳过范围**：低于 30MP 的 DNG、非零黑电平（`BlackLevel != 0`）、非 OPPO 机型、Find X7 Ultra 的 `6144 × 6144` 方形画幅，以及未检测到明显网格状噪点的照片均会安全跳过。
4. **部分镜头输出体积变大**：超广角（如 Find X8 Ultra / Find X9 广角）以及 Find X7 Ultra 本身叠加的合成噪点较强，保存在 `DNGPrivateData` 中的恢复残差占用的空间较大，输出 DNG 会比原图大 15–30 MiB（而 Find X9 Ultra 主摄等合成噪点较轻的镜头，输出体积反而比原图更小）。若确认不再需要 `--restore` 还原，经 Lightroom 或 Adobe DNG Converter 重新保存即可移除恢复数据，文件体积会降到低于原图。

---

## 许可与致谢

- 本项目采用 [Apache-2.0](LICENSE) 协议开源。
- 本项目为独立第三方工具，与 OPPO 无任何关联。脚本始终输出新文件且不修改原图，但批量处理前仍建议备份原始 DNG。
- 欢迎在 [Issues](https://github.com/21Z121Z1/OPPO-RAW-MAX-Patch/issues) 反馈问题或提交未覆盖机型的样本情况。
- 示例对比图使用 [FilmDragon](https://github.com/MixroTao/FilmDragon) 渲染为 HDR AVIF。
