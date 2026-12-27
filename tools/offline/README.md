# 离线工具（不依赖 Android 源码）

需要 Python 3.10+ 和 `numpy`（matplotlib 等不需要）。

这些工具用于：时间戳 trigger 与 BDF 对齐、离线算法基准、旧数据伪标签、BDF/合成数据回放。
**不包含任何真实数据**；请自备 BDF/trigger/日志。

## 文件

| 文件 | 用途 |
| --- | --- |
| `align_and_analyze.py` | trigger CSV 与 BDF 对齐（粗对齐 + target_onset 前后 CCA 精对齐） |
| `offline_preprocess.py` | 离线复刻 App 预处理：去均值 + 50 Hz notch + 6–45 Hz 带通 + 250 µV 伪迹判定 |
| `benchmark_offline.py` | 离线基准：CCA / FBCCA / 模板(LOO) / CCA+模板；control 误触；JSON + HTML 报告 |
| `make_pseudo_dataset.py` | 旧 BDF + 旧 App 日志 → pseudo-label CSV（不是 ground truth） |
| `replay_bdf_to_recorder.py` | 把 BDF 回放成 App 可接收的 8+1 / 32+1 实时 TCP 流（给 Recorder/DataService 联调用） |
| `replay_synthetic_multifreq.py` | 合成 4 频 SSVEP 流，用于测试/演示 |
| `analyze_bci_glasses_pilot.py` | ME 教 MI 预实验导出 ZIP 的本地质检（需要 numpy + scipy） |

## 1. 时间戳对齐

```powershell
python align_and_analyze.py --bdf data.bdf --trigger trigger_20261221_120000.csv
```

输出对齐 offset 与每个 target_onset 前后目标频率的 CCA 对比。真实数据需先采集一次带真实标签的提示测试来验证。

## 2. 离线算法基准

```powershell
python benchmark_offline.py `
  --bdf data.bdf `
  --trigger trigger_20261221_120000.csv `
  --log multi_20261221_120000_CCA.jsonl
```

- 默认预处理与 App 一致（`--no-preprocess` 可做原始对照）；
- `--log` 读取 `SESSION_START` 的 `window_seconds` / `threshold` / `margin`，不填时窗口 1.0 s、阈值 0.30、余量 0.05；
- trigger 里有 `control_onset(25)` 时输出 CCA/FBCCA 误触率；
- 输出：`<out>.json` 和 `<out>.html`；
- 也可显式覆盖：`--window 1.5 --threshold 0.4 --margin 0.04 --offset 0`。

**注意**：真实准确率需要真实标签（提示测试的 target_onset），不要用 pseudo label 当 ground truth。

## 3. 旧数据伪标签

```powershell
python make_pseudo_dataset.py `
  --bdf data.bdf `
  --log multi_20261205_180927.jsonl `
  --out pseudo_labels.csv
```

- 旧日志的 `SELECT` 当弱标签；窗口默认读取日志 `SESSION_START.window_seconds`（旧版 2026-12-05 为 1.5 s），走同一预处理；
- 输出带 `pseudo=1`、`target_score`、`margin`、`p2p_uv`、`accepted`；
- **只能用于回归/流程调试/弱监督探索，不能用于报告准确率或证明个人化效果**。

## 4. 回放

`replay_bdf_to_recorder.py` / `replay_synthetic_multifreq.py` 用于把数据回放给 Recorder/DataService 或 App 联调；具体参数见脚本 `--help`（端口、通道、BDF 路径等）。真实采集前仍建议直接用真实设备走一遍短提示测试。

## 数据与隐私

- 工具不附带 `*.bdf` / `*.jsonl` / 原始 EEG；
- 生成的 `*_benchmark.json/.html`、伪标签 CSV 等不要提交到 Git；
- 如果公开仓库，请勿把真实被试数据放进 `tools/` 或 `docs/`。
