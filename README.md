# BCI Glasses — SSVEP 4 目标 + 3D 第一视角机械臂原型

Android 研究原型（`com.bci.glasses.prototype`，版本 `0.15.0-prototype`）。

当前主线：**4 目标 SSVEP（8.6 / 10 / 12 / 15 Hz）→ 3D 第一视角机械臂场景**。  
也可以不接任何硬件，直接用 **演示模式**（App 内合成脑电）看完整流程。

v0.13.0 场景改动：新增 **3D 第一视角（上下左右）** 布局并设为默认；四个闪块固定在世界坐标的上/下/左/右，机械臂也固定在场景中；识别到某个闪块时，第一视角平滑转向该方向，机械臂与闪块一起做同一套透视变换（相对位置固定）。

v0.13.1：3D 第一视角识别后**保持当前视角，不自动复位到正前方**。

v0.14.0：3D 场景加入完整室内背景（天花板/侧墙/后墙大窗/地板网格/灯带/箱子/机械臂底座平台）；3D 沉浸场景只保留**上/下/左/右四个方向**的闪块、机械臂和必要提示，隐藏底部频率条、调试数字、任务计数等 2D HUD。

v0.15.0：3D 房间改为 **360° 环形场景**；视角改为**连续累加旋转**——每次识别成功后，当前视角按该方向继续转一步（一直往右会持续向右，再往上会从当前朝向继续上仰），不再跳到初始的上/下/左/右固定方向。演示模式 3D 序列为 右→右→上→上→左→下。

v0.15.1：**闪块和机械臂固定在眼镜/相机坐标系（相对眼镜固定）**：视角转动时它们留在视野中的原位置；360° 房间、灯带、箱子、窗相对旋转。即“像戴着 3D 眼镜看 360° 全景”。

v0.12.0 新增（向后兼容）：**ME 教 MI 1 人预实验**（静息 60 s + 8 MI + 12 ME + 40 MI，需要 32+1 全通道档案），入口在「脑电采集模式」的范式下拉框，说明见 [docs/ME_TEACHES_MI_PILOT.md](docs/ME_TEACHES_MI_PILOT.md)。

> 真实采集仍是实验原型：目前**只有 CCA** 正式可用，FBCCA / MSI / TRCA 未通过真实数据验证，已从界面隐藏。真实准确率尚未采集，详见 [算法状态](#算法状态)。

---

## 1. 快速开始（换一台电脑）

### 仅运行 / 演示（不需要放大器）

1. 准备 Android 手机（Android 8.0+，minSdk 26）或 MuMu/Android 模拟器；
2. 下载 APK：
   - GitHub Actions 的 `bci-glasses-debug-apk` artifact，或
   - `artifacts/app-debug.apk`（自己构建后）；
3. 安装：`adb install -r app-debug.apk`；
4. 首页 →「进入多目标 SSVEP 实验（4 频率）」→ 设置 → 演示模式 → 开。
5. 演示模式会自动循环 4 个频率并展示机械臂搬运，不要求连接 Recorder/DataService。

### 从源码构建

环境要求：

- JDK 17
- Android SDK Platform 35、Build Tools 35.0.0
- 首次构建需要网络下载 Gradle/Maven 依赖（本机缓存不随仓库分发）

```powershell
# Windows
.\gradlew.bat :app:assembleDebug --no-daemon
# macOS / Linux
chmod +x gradlew
./gradlew :app:assembleDebug --no-daemon
```

- 用 Android Studio 打开仓库根目录也可以；`local.properties` 由本机生成（已在 `.gitignore` 中）。
- 也可以复制 `local.properties.example`，把 `sdk.dir` 改成自己电脑的 Android SDK 路径。
- 构建产物：
  - `artifacts/app-debug.apk`（构建脚本会自动复制）
  - 实际 Gradle 输出在 Gradle 用户目录下的 `bci-glasses-build/<仓库目录名>/BciGlasses/app/outputs/apk/debug/`（为兼容 Windows 中文路径）。
- 单元测试：`.\gradlew.bat :app:testDebugUnitTest --no-daemon`（首次联网下载依赖）。
- GitHub Actions 也会在 push/PR 时构建 `app-debug.apk` 并上传 artifact（见 `.github/workflows/android.yml`）。

### 真实采集（另一台电脑做 EEG 采集）

采集链路保持原样，**不随 App 仓库分发**：

```text
Neuracle 放大器 → Recorder（32 通道 BDF，1000 Hz）
               → DataService（SSVEP-8 / 8+1，TCP 8712）
               → App（10.0.2.2:8712 或局域网 IP）
```

需要：

1. 在该电脑安装 Neuracle Recorder / DataService，选择 `SSVEP-8`，启动后确认 8712 端口在监听；
2. 在 App 的设备配置里改成该电脑/放大器 IP（默认配置是作者当时的设备，见 `DeviceProfile.kt`；可在 App 设置里修改）；
3. App 顶部状态应显示 `connected 1000Hz · EEG8+event1`；
4. 正式实验前先做「设置 → 阈值校准」30 s 静息基线；
5. 用「提示测试」采集带真实标签的数据，或用自由场景直接使用。

> 没有放大器时，用「演示模式」；也可以用 `tools/offline/` 里的脚本重放已有 BDF 做链路/回归测试。

---

## 2. 当前功能（v0.12.0-prototype）

- **4 目标 SSVEP**：8.6 / 10 / 12 / 15 Hz；CCA 1.0 s 窗，3 次谐波，EMA 0.5/0.5，动态停止 2–4 窗；默认阈值 0.32、余量 0.05；
- **提示测试**：20 次注视 + 10 次对照（随机顺序）；准备 1 s → 注视最多 4 s → 反馈 0.8 s；自动记录 `target_onset` / `control_onset`，自动统计准确率 / 误触 / 响应时间；
- **对照实验**：10 次不看、闪块静止（与提示测试里的“闪块仍闪、看十字”对照不同）；
- **时间戳 trigger**：`trigger_<session>.csv`，事件码 10/20/21–24/25/30/31/32/40/41/50/60；目前是软 trigger，没有硬件触发盒；
- **静息基线自动阈值**：30 s 静息，EMA 各频率 p95 最大值 + 0.04，按算法保存；
- **预处理**：50 Hz 陷波 + 6–45 Hz 带通 + 伪迹剔除（滤波后去均值峰峰值 >250 µV 的窗口跳过）；
- **置信度交互**：高（≥0.72）直接抓；中（0.45–0.72）需额外驻留约 0.6 s“再确认”；低（<0.45）拒识（不动作、`ABSTAIN`、冷却 1 s）；提示测试保持原 CCA 逻辑；
- **3D 第一视角场景（v0.13.0，默认）**：四个闪块对应上（8.6 Hz）/ 下（10 Hz）/ 左（12 Hz）/ 右（15 Hz）；机械臂与闪块固定在同一 3D 世界坐标，识别到目标时第一视角平滑转向该方向；场景布局可在设置中切换「3D 第一视角 / 环形 / 2×2」；
- **2D 机械臂场景**：环形 / 2×2 / 自由布局（可拖动闪块、位置保存）；伸向目标 → 夹取 → 搬运到收纳区 → 放下 → 返回；夹爪物体、收纳区高亮、右上角任务完成计数；
- **确认/撤销**：中置信度“再确认”；选中后 3 s 内点「纠错」= 撤销本次抓取（`CORRECTION undone=true`）；
- **模式横幅**：待机 / 自由场景 / 自由布局 / 提示测试 / 校准模板 / 对照实验 / 静息基线 / 演示模式；
- **演示模式**：App 内合成脑电，自动循环 4 个频率，无需放大器/PC；
- **数据质量面板**：连接、算法/阈值、采样、刷新率（标称）、窗口/伪迹计数、最近分数、基线 p95；
- **会话元数据**：JSONL / trigger CSV / 汇总 JSON 都带 `participant=self`、`session_id`、`app_version`；`SESSION_START` 带布局、baseline p95、demo；
- **一键导出**：设置 → 导出数据，把本次 trigger、日志、汇总打成 `export_<session>.zip`；BDF 需从 Recorder 目录单独取；
- **离线工具**：时间戳对齐、离线基准（CCA/FBCCA/模板 LOO/融合 + 对照误触 + HTML 报告）、旧数据伪标签工具，见 `tools/offline/README.md`。
- **ME 教 MI 预实验（v0.12.0）**：静息 60 s + 8 MI + 12 ME + 40 MI；ME/MI/REST 配色与事件码严格区分；32+1 档案校验；导出 ZIP 含 `stage_name` / `task_modality`；本地质检脚本 `tools/offline/analyze_bci_glasses_pilot.py`（见 `docs/ME_TEACHES_MI_PILOT.md`）。

保留的旧原型入口（首页）：单目标 SSVEP 10 Hz 触发、眼动控制原型、脑电采集模式；当前 SSVEP 主线是多目标入口。

---

## 3. 算法状态

| 算法 | App 可选 | 状态 |
| --- | --- | --- |
| **CCA** | 是 | 当前唯一正式可用 |
| FBCCA | 否（隐藏） | 真实数据分数 0.20–0.28、无区分度，未通过验证 |
| MSI | 否（隐藏） | 真实数据分数约 0.02，不可用 |
| TRCA | 否（不在列表） | 真实数据 0.003–0.037，仍不可用；校准入口完成后会自动切到 TRCA，正式实验前应隐藏/禁用 |
| CCA+模板融合 | 否 | 只在离线 benchmark 中 |

- 2026-12-11 后没有新的真实采集；当前结论来自旧数据/合成/模拟，**真实准确率尚未得到**；
- 旧数据没有逐试次真实标签，App 的历史 SELECT 只能当 pseudo label，不能报告准确率；
- 个人化（个体阈值/模板/TRCA/融合）尚未开始；规则：只用 `participant=self` 的真实提示测试标签，按试次/会话交叉验证，不通过回退 CCA（见 `docs/PERSONALIZATION.md`）。

---

## 4. 数据与隐私

**不要提交**：原始 BDF、个人会话 JSONL、导出 ZIP、APK、签名文件、密钥、个人数据。`.gitignore` 已排除 `*.bdf`、`*.jsonl`、`*.apk`、`artifacts/` 等。

- App 数据默认保存在应用私有目录 `files/ssvep_multi/`；
- `participant` 当前固定为 `self`（用户本人）；如有其他人参与，需要给不同 ID 并重新采集；
- 原始数据只在本机；仓库中不包含任何真实 EEG 记录；
- 仓库中的 `tools/offline/` 只包含脚本，不包含数据。

---

## 5. 目录结构

```text
app/                     主 Android App（SSVEP 多目标 + 场景 + 采集 + 旧原型）
stimulus-app/            独立刺激演示模块
gradle/wrapper/          Gradle wrapper
scripts/                 构建/采集辅助 PowerShell 脚本
tools/offline/           离线分析脚本（对齐、基准、伪标签、回放）
docs/                    开发环境、算法/协议、个人化约定、ME 教 MI 预实验说明
.github/workflows/       GitHub Actions 构建 APK
```

---

## 6. 已知限制

- 真实准确率 / 误触 / 延迟 / trigger 对齐尚未验证（缺带真实标签的提示测试数据）；
- 目前只有 CCA 可用；FBCCA/MSI/TRCA 隐藏；TRCA 校准入口有自动切换风险；
- 机械臂是 2D 场景，不是真实机械臂；
- 没有硬件 trigger 盒，trigger 是 App 侧时间戳；
- 数据质量面板的刷新率是系统标称值，不是实测帧率/丢帧统计；
- benchmark 的模板是 LOO 简化版，不是完整 TRCA；FBCCA 离线是 Python FFT 子带近似；
- 旧数据 pseudo 标签样本不足（2026-12-05 仅 2 个通过筛选），不能用于个人化训练。

---

## 7. 下一步

1. 隐藏/禁用「校准模板」入口，避免误切 TRCA；
2. 做一次最小真实提示测试：30 s 静息基线 + 4 目标 × 5–10 次（约 2–3 分钟）；
3. 用真实 BDF + trigger 跑 `tools/offline/align_and_analyze.py`、`benchmark_offline.py`，得到第一份真实报告；
4. 真实标签足够后，再用 `participant=self` 做个人化，并按离线基准结果决定是否把其他算法放回界面。

---

## 8. 许可证 / 使用范围

仓库目前**没有自动附加开源许可证**。如果要公开给其他人 fork/再分发，请先由项目所有者确定授权范围（例如选择 MIT / Apache-2.0），并确认素材（含旧 stimulus 模块图片、参考专利/论文等）的来源与授权。学术研究原型，不构成医疗或安全关键用途的成品。
