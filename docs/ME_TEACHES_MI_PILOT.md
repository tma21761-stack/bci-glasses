# ME 教 MI 1 人预实验（静息 60 s + 8 MI + 12 ME + 40 MI）

版本：0.12.0-prototype（在 0.11.0 基础上新增，向后兼容原有 SSVEP / 40 次 MI 功能）。

入口：首页 →「进入脑电采集模式」→ 右上角选择设备档案 → 选 **`NSW2BA0032 Recorder 1000 Hz（32+1 全通道）`** → 开始采集 → 范式下拉框第 1 项 **`ME 教 MI 1人预实验 (静息60s+8MI+12ME+40MI)`**。

> 必须用 **32+1 全通道** 档案。8+1 档案会被拒绝。运动区 11 导：FC5, FC1, FC2, FC6, C3, Cz, C4, CP5, CP1, CP2, CP6（模型槽位 7,8,9,10,12,13,14,16,17,19,20）。

## 采集步骤

1. PC 端 Neuracle Recorder / DataService：32 通道 EEGCap32-V7 + 1 路 Event（33 路，1000 Hz，Float32，TCP 8712）；建议 Recorder 同步保存 BDF 作双备份；
2. 受试者戴帽，重点打运动区 11 导阻抗（湿电极尽量 < 10 kΩ）；
3. App 连接后状态应为 `connected 1000Hz · EEG32+event1`；
4. 开始采集 → 选第 1 项范式 → 填受试者 ID（如 `Pilot01`）→ 开始；
5. 5 组（单试次 9 s：十字 2 s → 箭头 1.25 s → 动作/想象 3.75 s → 休息 2 s）：

| 阶段 | 内容 | 约耗时 | 要点 |
| --- | --- | ---: | --- |
| Block 1 · RESTING | 闭眼静息 60 s | 1 min | 全身放松，不咬牙，少眨眼 |
| Block 2 · CAL_MI | 8 次纯想象（4 左 / 4 右） | 1.5 min | 空手，双手放桌面不动，动觉想象握拳 |
| Block 3 · CAL_ME | 12 次真实握拳（6 左 / 6 右） | 2 min | 拿软海绵球，按橙色箭头真实均匀握紧；勿咬牙耸肩 |
| Block 4 · MI_BLOCK_1 | 20 次纯想象（10 左 / 10 右） | 3.5 min | 立刻拿走海绵球，休息 1 分钟，空手想象 |
| Block 5 · MI_BLOCK_2 | 20 次纯想象（10 左 / 10 右） | 3.5 min | 组间休息 1–2 分钟，空手完成最后 20 次 |

合计约 15 分钟。组间弹窗会明确提示“下一步是否拿/放海绵球”。

## 导出

1. Block 5 结束弹窗提示「MI 采集结束（60/60 次已记录）」；
2. 右上角菜单 →「导出最近一次采集」→ 得到 `calibration_mi_<时间戳>.zip`；
3. 必发：该 ZIP（`raw_stream.f32`、`markers.csv`、`trials.csv`、`session.json`、`checksums.sha256`）；
4. 选发：Recorder 的 BDF；并备注受试者是否右利手、有无明显电极脱落/大动作/不适。

## 事件码（MI 与 ME 严格区分）

- 通用：1 实验开始、2 区块开始、9 实验结束、768 trial start、250 取消；
- MI：769/770 左右提示，101/102 左右想象激活，201 想象结束，202 休息结束；
- ME：771/772 左右真实握拳提示，111/112 左右真实握拳激活，211 结束；
- REST：301 静息开始，302 静息结束；
- `markers.csv` / `trials.csv` 末尾新增 `stage_name, task_modality`；`session.json` 写 `protocol_mode`、11 导感觉运动通道原始索引。

## 本地质检（可选）

需要 Python 3.10+、`numpy`、`scipy`：

```powershell
python tools/offline/analyze_bci_glasses_pilot.py path\to\calibration_mi_xxxxxxxx_xxxxxx.zip
```

输出 `pilot_qc_report.md` / `pilot_qc_summary.json`：完整性校验、11 导降采样 250 Hz、静息 SMR、各阶段 C3/C4 ERD 深度、ME=ON vs ME=OFF 对比。

## 说明

- 该预实验与 SSVEP 主线互不影响；SSVEP 功能仍在原入口；
- 只有 CCA 正式可用等限制不变；
- 真实采集前请确认电极/设备链路正常；先跑一次空载或短采集检查数据是否落盘。
