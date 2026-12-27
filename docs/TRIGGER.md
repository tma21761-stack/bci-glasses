# 时间戳 Trigger 说明（soft trigger）

日期：2026-12-15  
方案：**不使用触发盒/并口**，App 在事件发生时记录高精度时间戳；离线用时间戳和 BDF 对齐。

## 1. 事件码

| code | name | 说明 |
| --- | --- | --- |
| 10 | session_start | 点「开始实验」 |
| 20 | trial_start | 试次开始（开始实验、每次 REARM、校准/对照每段开始） |
| 21–24 | target_onset | 8.6 / 10 / 12 / 15 Hz 目标出现（校准模式 + 提示式测试模式产生） |
| 25 | control_onset | 对照/不看试次的闪烁开始（提示式测试的 10 次对照） |
| 30 | selection | 检测到选择 |
| 31 | action_start | 机械臂开始动作（选中后 0.9 s 动画） |
| 32 | action_done | 动作完成（约 0.9 s 后） |
| 40 | correction | 点「纠错」 |
| 50 | trial_end | 试次结束（选择保持结束/校准段结束/对照段结束） |
| 60 | session_end | 点「结束实验」/退出时 |

> 目标提示出现时用 21–24；同一频率用 0°/180° 相位扩展时，可另加 25–28 或在 target 字段里区分。

## 2. 记录文件

每次进入页面生成：

```
files/ssvep_multi/trigger_<会话时间>.csv
```

表头：

```
code,name,trial,target,algorithm,t_mono_ns,t_wall_ms,t_frame_ns
```

示例（`验证_时间戳trigger示例.csv`）：

```csv
code,name,trial,target,algorithm,t_mono_ns,t_wall_ms,t_frame_ns
10,session_start,-1,,CCA,42071142266,1797334007394,42071142266
20,trial_start,0,,CCA,42071317741,1797334007394,42071317741
30,selection,1,8.6 Hz,CCA,42631133813,1797334007954,42631133813
21,target_onset,1,8.6 Hz,CCA,44138670953,1797334009461,44138670953
50,trial_end,1,8.6 Hz,CCA,48238859650,1797334013561,48238859650
60,session_end,1,,CCA,49288179363,1797334014611,49288179363
```

- `t_mono_ns`：`System.nanoTime()`，App 内精确计时（响应时间用这个）；
- `t_wall_ms`：`System.currentTimeMillis()`，和 BDF 对齐用；
- `t_frame_ns`：当前与 `t_mono_ns` 相同；场景接入后填实际渲染帧时间；
- 每个算法的 JSONL 里也会写一条 `type=TRIGGER`（带 code/name/t_mono_ns/t_wall_ms）。

拉取方式：

```powershell
adb -s 127.0.0.1:16384 shell "run-as com.bci.glasses.prototype cat files/ssvep_multi/trigger_<时间>.csv" > trigger.csv
```

## 3. 与 BDF 对齐

### 2D 机械臂场景（已加）

- 4 个目标块在四周，机械臂底座在中央；
- 选中目标时机械臂 0.9 s 伸向该目标抓取，`31 action_start` / `32 action_done` 写入 trigger；
- 自由模式、提示测试模式都会驱动机械臂；校准/对照模式下隐藏机械臂；
- 当前为 2D 原型（Canvas），没有物理机械臂；后续可加“确认/撤销/搬运到收纳区”。

### 提示式测试模式（已加）

左侧面板新增 **「提示测试」** 按钮，对应计划里的 20 次注视 + 10 次不看：

- 30 个试次随机顺序：20 个注视（8.6/10/12/15 各 5 次）+ 10 个对照（看向中央十字，闪块仍闪）；
- 每试次：**准备 1 s**（闪块静止）→ **注视/检测最多 4 s**（闪块开始闪，cue 出现）→ **反馈 0.8 s**；
- 注视试次：cue 出现时写 `target_onset`（21–24）；对照试次写 `control_onset`（25）；
- 命中/选错/未检测/误触发自动统计，结束弹窗显示准确率、误触率、平均/中位响应时间；
- 汇总保存：`cued_<算法>_<时间>.json`；同时写日志 `CUED_START / CUED_TRIAL / CUED_END`；
- 开始/结束/纠错按钮在提示测试期间禁用；再点「停止测试」可中止。

### 对齐脚本

脚本：[align_and_analyze.py](align_and_analyze.py)

用法：

```powershell
python align_and_analyze.py --bdf data.bdf --trigger trigger_20261215_192640.csv
python align_and_analyze.py --bdf data.bdf --trigger trigger.csv --write-aligned aligned.csv
```

对齐方法：

1. **粗对齐**：BDF 头的 `startdate/starttime`（秒级）和 App 的 `t_wall_ms` 直接比较；
2. **精对齐**：用 target_onset（21–24）事件，在 ±2 s 内扫描 offset，计算：
   - onset 后 0.15–1.15 s 目标频率 CCA 分数；
   - onset 前 0.4 s 目标频率 CCA 分数；
   - 目标：后高前低（`post - pre` 最大）；
3. 输出 `align_<trigger>.json`，含 offset、objective、每个事件的 target/pre 分数；
4. 可选 `--write-aligned` 输出带 `sample_index` 的事件 CSV。

### 已验证

用 5 s 模拟 BDF（8.6 Hz 正弦只在 2–4 s 出现）+ trigger 在 2.0 s：

```
offset_seconds = 0.0
objective = 0.8373
target_score = 0.998 vs pre_target_score = 0.1607
```

说明对齐逻辑本身正确；**真实数据仍需用一次校准/提示式采集来验证**。

## 4. 当前限制

- **自由选择模式没有 target_onset**：只能记录 selection / trial / session 时间戳；精对齐需要用**校准模式**或**提示测试模式**产生的 21–24；
- 提示测试的对照试次是“闪块仍在闪、被试看中央十字”，测的是**有刺激时的误触**；如果要测“无刺激误触”，可以用「对照实验」按钮（闪块静止）；
- BDF 头只有秒级起始时间；初始 offset 可能有 ≤1 s 误差，靠精对齐修正；
- App 在模拟器内，`t_wall_ms` 与 PC 的时钟需要验证（通常同一主机基本同步，但要实测）；
- 时间戳 trigger 不是硬件脉冲：适合离线分析/个人化训练，不适合要求硬件同步的实时外设控制；
- 下一步：**提示式测试模式**（cue 出现即写 21–24），以及场景动作事件 31/32。
