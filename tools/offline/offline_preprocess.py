"""离线复刻 App 的窗口预处理（与 SignalPreprocessor.kt 对齐）。

App 当前流程（每个检测窗口、每个通道独立、零初值）：
    50 Hz notch (Q=25)  ->  6–45 Hz bandpass  ->  去均值峰峰值伪迹检查

Kotlin 侧要点（bci-glasses/.../SignalPreprocessor.kt）：
- RBJ 二阶节，Direct Form I：
      y[n] = b0*x[n] + b1*x[n-1] + b2*x[n-2] - a1*y[n-1] - a2*y[n-2]
  每个窗口从 x1=x2=y1=y2=0 开始（有限长窗口会有轻微起始瞬态）；
- notch：w0=2π*50/fs, alpha=sin(w0)/(2*Q), a0=1+alpha,
      b0=b2=1/a0, b1=-2cos(w0)/a0, a1=-2cos(w0)/a0, a2=(1-alpha)/a0；
- bandpass：f0=(6+45)/2, bw=39, w0=2π*f0/fs, alpha=sin(w0)/(2*(f0/bw)),
      a0=1+alpha, b0=alpha/a0, b1=0, b2=-alpha/a0,
      a1=-2cos(w0)/a0, a2=(1-alpha)/a0；
- 伪迹：在**滤波后**的信号上，逐通道去均值后求峰峰值，取 5 通道最大值；
      最大值 > 250 µV 记为 artifact（App 随后把该窗分数置 0 并跳过判决）。

本模块用两种等价实现：
- `biquad_apply`：逐步递推，和 Kotlin 一一对应（参考实现/自检用）；
- `AppPreprocessor.process`：用级联滤波器的脉冲响应做卷积（零初值 LTI 系统，
  数学上与递推完全等价，数值差 ~1e-14），速度约快 4–5 倍，供 offset 扫描等
  需要反复滤波的场合使用。

重要（离线 BDF 与 App 在线输入的差异）：
- App 在线流（Recorder DataService float32）的窗口是近似零均值的；
- Recorder 写出的 BDF 带有很大的电极直流偏置（本工作区数据约 ±(5–20) mV）。
  若把 BDF 原始窗口直接送进零初值 biquad，首窗瞬态会在 50 Hz 陷波器上被
  激励出上万 µV 的伪迹（实测 12-05 主数据单窗 p2p ≈ 12,000 µV），所有窗口
  都会被判为 artifact。这不是滤波公式的问题，而是“零初值假设输入为 0”与
  BDF 直流偏置不匹配。
- 因此默认 `remove_dc=True`：先对每个窗口逐通道去均值，再做与 App 相同的
  陷波 → 带通 → 伪迹检查（等价于把窗口当成 App 拿到的近似零均值输入）。
  需要逐字节复刻“Kotlin 直接处理带直流偏置的 BDF 窗口”时可设
  `remove_dc=False` / 命令行 `--dc-removal none`。

只依赖 numpy。
"""

from __future__ import annotations

import math
from typing import Sequence, Tuple

import numpy as np

# App SignalPreprocessor.kt / MultiTargetSsvepActivity.kt 常量
SAMPLE_RATE_HZ = 1000
NOTCH_FREQ_HZ = 50.0
NOTCH_Q = 25.0
BAND_LOW_HZ = 6.0
BAND_HIGH_HZ = 45.0
ARTIFACT_P2P_UV = 250.0

BiquadCoeffs = Tuple[float, float, float, float, float]


def notch_coeffs(fs: float, freq: float = NOTCH_FREQ_HZ, q: float = NOTCH_Q) -> BiquadCoeffs:
    """RBJ notch，与 SignalPreprocessor.Biquad.notch 相同。"""
    w0 = 2.0 * math.pi * freq / float(fs)
    alpha = math.sin(w0) / (2.0 * q)
    a0 = 1.0 + alpha
    return (
        1.0 / a0,
        -2.0 * math.cos(w0) / a0,
        1.0 / a0,
        -2.0 * math.cos(w0) / a0,
        (1.0 - alpha) / a0,
    )


def bandpass_coeffs(fs: float, low: float = BAND_LOW_HZ, high: float = BAND_HIGH_HZ) -> BiquadCoeffs:
    """RBJ bandpass，与 SignalPreprocessor.Biquad.bandpass / BiquadBandpass 相同。"""
    f0 = (low + high) / 2.0
    bw = max(high - low, 1.0)
    w0 = 2.0 * math.pi * f0 / float(fs)
    alpha = math.sin(w0) / (2.0 * (f0 / bw))
    a0 = 1.0 + alpha
    return (
        alpha / a0,
        0.0,
        -alpha / a0,
        -2.0 * math.cos(w0) / a0,
        (1.0 - alpha) / a0,
    )


def biquad_apply(input_signal: Sequence[float], coeffs: BiquadCoeffs) -> np.ndarray:
    """零初值 Direct Form I 递推，逐步对应 Kotlin Biquad.apply。"""
    b0, b1, b2, a1, a2 = coeffs
    x = np.asarray(input_signal, dtype=np.float64)
    out = np.empty(x.shape[0], dtype=np.float64)
    x1 = x2 = y1 = y2 = 0.0
    for i in range(x.shape[0]):
        x0 = float(x[i])
        y0 = b0 * x0 + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
        out[i] = y0
        x2 = x1
        x1 = x0
        y2 = y1
        y1 = y0
    return out


def _impulse_response(coeffs: BiquadCoeffs, n: int) -> np.ndarray:
    """零初值递推下的脉冲响应（前 n 个样本）。"""
    h = np.zeros(n, dtype=np.float64)
    if n <= 0:
        return h
    h[0] = 1.0
    return biquad_apply(h, coeffs)


class AppPreprocessor:
    """50 Hz notch + 6–45 Hz bandpass + 去均值峰峰值伪迹判定。"""

    def __init__(
        self,
        fs: float = SAMPLE_RATE_HZ,
        *,
        notch_freq_hz: float = NOTCH_FREQ_HZ,
        notch_q: float = NOTCH_Q,
        band_low_hz: float = BAND_LOW_HZ,
        band_high_hz: float = BAND_HIGH_HZ,
        artifact_p2p_uv: float = ARTIFACT_P2P_UV,
        remove_dc: bool = True,
    ) -> None:
        self.fs = float(fs)
        self.artifact_p2p_uv = float(artifact_p2p_uv)
        #: True=逐窗逐通道去均值后再滤波（离线 BDF 的默认，见模块说明）；False=直接滤波
        self.remove_dc = bool(remove_dc)
        self.notch = notch_coeffs(fs, notch_freq_hz, notch_q)
        self.band = bandpass_coeffs(fs, band_low_hz, band_high_hz)
        self._cascade_ir: dict[int, np.ndarray] = {}

    # ---- 滤波 ----
    def _cascade_impulse(self, n: int) -> np.ndarray:
        h = self._cascade_ir.get(n)
        if h is None:
            h = np.convolve(_impulse_response(self.notch, n), _impulse_response(self.band, n))[:n]
            self._cascade_ir[n] = h
        return h

    def process(self, channels) -> np.ndarray:
        """对 (C, N) 窗口做（可选逐窗去均值）-> notch -> bandpass，逐通道零初值。"""
        arr = np.asarray(channels, dtype=np.float64)
        if arr.ndim == 1:
            arr = arr[None, :]
        if arr.ndim != 2:
            raise ValueError("channels 必须是 (通道数, 样本数) 的二维数组")
        n = arr.shape[1]
        if n == 0:
            return arr.copy()
        if self.remove_dc:
            arr = arr - arr.mean(axis=1, keepdims=True)
        h = self._cascade_impulse(n)
        out = np.empty_like(arr, dtype=np.float64)
        for c in range(arr.shape[0]):
            # 等价于 band.apply(notch.apply(ch))，见模块说明
            out[c] = np.convolve(arr[c], h)[:n]
        return out

    # ---- 伪迹 ----
    @staticmethod
    def max_peak_to_peak(channels) -> float:
        """各通道去均值峰峰值的最大值（µV）。输入应为滤波后的窗口。"""
        arr = np.asarray(channels, dtype=np.float64)
        if arr.ndim == 1:
            arr = arr[None, :]
        worst = 0.0
        for c in range(arr.shape[0]):
            ch = arr[c]
            if ch.size == 0:
                continue
            centered = ch - ch.mean()
            p2p = float(centered.max() - centered.min())
            if p2p > worst:
                worst = p2p
        return worst

    def is_artifact(self, channels) -> bool:
        return self.max_peak_to_peak(channels) > self.artifact_p2p_uv

    def process_window(self, channels):
        """返回 (滤波后窗口, p2p_uv, is_artifact)，伪迹在滤波后信号上判定。"""
        filtered = self.process(channels)
        p2p = self.max_peak_to_peak(filtered)
        return filtered, p2p, p2p > self.artifact_p2p_uv


_PREPROCESSORS: dict[tuple, AppPreprocessor] = {}


def get_preprocessor(fs: float = SAMPLE_RATE_HZ, **kwargs) -> AppPreprocessor:
    """按参数缓存 AppPreprocessor，方便脚本里直接复用。"""
    key = (float(fs), tuple(sorted(kwargs.items())))
    obj = _PREPROCESSORS.get(key)
    if obj is None:
        obj = AppPreprocessor(fs, **kwargs)
        _PREPROCESSORS[key] = obj
    return obj


def preprocess_window(channels, fs: float = SAMPLE_RATE_HZ, *, remove_dc: bool = True):
    """便捷接口：返回 (滤波后窗口, p2p_uv, is_artifact)。"""
    return get_preprocessor(fs, remove_dc=remove_dc).process_window(channels)


def preprocess_continuous(eeg: np.ndarray, fs: float = SAMPLE_RATE_HZ, *, remove_dc: bool = True) -> np.ndarray:
    """整段连续数据近似滤波（仅用于 offset 粗扫等非最终打分场合）。

    注意：逐窗打分仍必须用 `preprocess_window`，以保留 App 每窗零初值的起始瞬态。
    """
    return get_preprocessor(fs, remove_dc=remove_dc).process(eeg)
