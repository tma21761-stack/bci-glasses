"""时间戳 trigger ↔ BDF 对齐脚本（离线）。

输入：
  - Recorder 保存的 data.bdf（32 通道、1000 Hz）
  - App 生成的 trigger_<会话>.csv（TriggerLogger）
输出：
  - 对齐后的 offset / 每个 target_onset 的采样点
  - align_<trigger>.json（含对齐质量）
  - 可选：带 sample_index 的事件 CSV

对齐思路：
  1. 粗对齐：BDF 头的 startdate/starttime（秒级）+ App 的 t_wall_ms，假设同一主机时钟；
  2. 精对齐：用 code 21–24（target_onset）做锚点，扫描 offset，
     让 cue 后 0.15–1.15 s 窗口内目标频率的 CCA 分数最大；
  3. 没有 target_onset 时只能用粗对齐，并会明确提示。

用法：
  python align_and_analyze.py --bdf data.bdf --trigger trigger_xxxx.csv
  python align_and_analyze.py --bdf data.bdf --trigger trigger.csv --write-aligned aligned.csv
"""

import argparse
import csv
import json
import math
import os
import sys
from datetime import datetime

import numpy as np

BDF_FIELDS = [("label", 16), ("transducer", 80), ("phys_dim", 8), ("phys_min", 8),
              ("phys_max", 8), ("dig_min", 8), ("dig_max", 8), ("filter", 80),
              ("samples", 8), ("reserved", 32)]
OCCIPITAL_IDX = [27, 28, 29, 30, 31]  # PO3 PO4 Oz O1 O2
FREQ_BY_TARGET = {
    "8.6 Hz": 60.0 / 7.0,
    "10 Hz": 10.0,
    "12 Hz": 12.0,
    "15 Hz": 15.0,
}
FREQ_BY_CODE = {21: 60.0 / 7.0, 22: 10.0, 23: 12.0, 24: 15.0}
ALL_FREQS = [60.0 / 7.0, 10.0, 12.0, 15.0]


def read_bdf_header(path):
    with open(path, "rb") as f:
        head = f.read(256)
        if len(head) < 256:
            raise SystemExit("BDF 文件太短")
        header_bytes = int(head[184:192].decode("ascii", "replace").strip() or 0)
        n_records = int(head[236:244].decode("ascii", "replace").strip() or 0)
        n_signals = int(head[252:256].decode("ascii", "replace").strip() or 0)
        f.seek(0)
        header = f.read(header_bytes)
    offsets = {}
    start = 256
    for name, width in BDF_FIELDS:
        offsets[name] = start
        start += width * n_signals

    def field(name, width):
        return [header[offsets[name] + i * width: offsets[name] + (i + 1) * width]
                .decode("ascii", "replace").strip() for i in range(n_signals)]

    startdate = header[168:176].decode("ascii", "replace").strip()
    starttime = header[176:184].decode("ascii", "replace").strip()
    duration = float(header[244:252].decode("ascii", "replace").strip() or 1.0)
    samples = [int(x) for x in field("samples", 8)]
    fs = samples[0] / duration if samples else 1000.0
    return {
        "header_bytes": header_bytes,
        "n_records": n_records,
        "n_signals": n_signals,
        "samples": samples,
        "fs": fs,
        "startdate": startdate,
        "starttime": starttime,
        "phys_min": [float(x) for x in field("phys_min", 8)],
        "phys_max": [float(x) for x in field("phys_max", 8)],
        "dig_min": [float(x) for x in field("dig_min", 8)],
        "dig_max": [float(x) for x in field("dig_max", 8)],
    }


def bdf_start_wall_ms(info):
    # startdate "dd.mm.yy", starttime "hh.mm.ss" 或 "hh:mm:ss"（本地时间，秒级精度）
    time_text = info["starttime"].replace(".", ":").replace("-", ":")
    date_text = info["startdate"].replace("-", ".").replace("/", ".")
    dt = datetime.strptime(date_text + " " + time_text, "%d.%m.%y %H:%M:%S")
    return int(dt.timestamp() * 1000), dt


def load_occipital(path, info):
    wanted = set(OCCIPITAL_IDX)
    channels = {i: [] for i in OCCIPITAL_IDX}
    rec_bytes = sum(info["samples"]) * 3
    with open(path, "rb") as f:
        f.seek(info["header_bytes"])
        for _ in range(info["n_records"]):
            record = f.read(rec_bytes)
            if len(record) < rec_bytes:
                break
            offset = 0
            for ci in range(info["n_signals"]):
                count = info["samples"][ci]
                seg = record[offset:offset + count * 3]
                offset += count * 3
                if ci not in wanted:
                    continue
                scale = 1.0
                if info["dig_max"][ci] != info["dig_min"][ci]:
                    scale = (info["phys_max"][ci] - info["phys_min"][ci]) / (
                        info["dig_max"][ci] - info["dig_min"][ci])
                arr = np.frombuffer(seg, dtype=np.uint8).reshape(-1, 3).astype(np.int32)
                raw = arr[:, 0] | (arr[:, 1] << 8) | (arr[:, 2] << 16)
                raw = np.where(raw & 0x800000, raw - 0x1000000, raw)
                channels[ci].append(raw.astype(np.float64) * scale)
    for i in OCCIPITAL_IDX:
        channels[i] = np.concatenate(channels[i]) if channels[i] else np.zeros(0)
    return np.stack([channels[i] for i in OCCIPITAL_IDX], axis=0)


def detrend_rows(x):
    n = x.shape[1]
    t = np.arange(n, dtype=np.float64)
    means = x.mean(axis=1, keepdims=True)
    slopes = ((x - means) * (t - t.mean())).sum(axis=1, keepdims=True) / ((t - t.mean()) ** 2).sum()
    return x - means - slopes * (t - t.mean())


def reference_matrix(freq, fs, n, harmonics=3):
    t = np.arange(n) / fs
    rows = []
    for h in range(1, harmonics + 1):
        rows.append(np.sin(2 * np.pi * h * freq * t))
        rows.append(np.cos(2 * np.pi * h * freq * t))
    ref = np.array(rows)
    ref -= ref.mean(axis=1, keepdims=True)
    return ref


def cca_rho(x, ref):
    # x: C x N; ref: R x N
    x = detrend_rows(x)
    ref = ref - ref.mean(axis=1, keepdims=True)
    cxx = x @ x.T / x.shape[1]
    cxy = x @ ref.T / x.shape[1]
    cyy = ref @ ref.T / ref.shape[1]
    cxx += np.eye(cxx.shape[0]) * max(np.trace(cxx) / cxx.shape[0] * 1e-4, 1e-9)
    cyy += np.eye(cyy.shape[0]) * 1e-6
    lx = np.linalg.cholesky(cxx)
    ly = np.linalg.cholesky(cyy)
    k = np.linalg.solve(lx, cxy)
    k = np.linalg.solve(ly, k.T).T
    b = k @ k.T
    vals = np.linalg.eigvalsh(b)
    return float(np.sqrt(max(vals.max(), 0.0)))


def load_triggers(path):
    with open(path, "r", encoding="utf-8-sig", newline="") as f:
        reader = csv.DictReader(f)
        rows = []
        for r in reader:
            rows.append({
                "code": int(r["code"]),
                "name": r.get("name", ""),
                "trial": int(r.get("trial") or -1),
                "target": (r.get("target") or "").strip(),
                "algorithm": r.get("algorithm", ""),
                "t_mono_ns": int(r.get("t_mono_ns") or 0),
                "t_wall_ms": int(r.get("t_wall_ms") or 0),
            })
    rows.sort(key=lambda r: r["t_wall_ms"])
    return rows


def target_events(rows):
    out = []
    for r in rows:
        if 21 <= r["code"] <= 24:
            freq = FREQ_BY_TARGET.get(r["target"])
            if freq is None:
                freq = FREQ_BY_CODE.get(r["code"])
            if freq is not None:
                out.append((r, freq))
    return out


def align_offset(events, eeg, fs, coarse_sec, window=1.0, scan_sec=2.0, step_sec=0.02):
    """返回 (best_offset_sec, objective, scores_at_best, details)."""
    if not events:
        return coarse_sec, None, None, []
    n_samples = eeg.shape[1]
    win = int(round(window * fs))
    lead = int(round(0.15 * fs))
    pre_len = int(round(0.4 * fs))
    offsets = np.arange(coarse_sec - scan_sec, coarse_sec + scan_sec + 1e-9, step_sec)
    best = (coarse_sec, -1e9, None)
    for delta in offsets:
        objs = []
        details = []
        for r, target_freq in events:
            onset = int(round((r["t_wall_ms"] / 1000.0 - bdf_start_ms_global / 1000.0 + delta) * fs))
            start = onset + lead
            if start < 0 or start + win > n_samples:
                continue
            seg = eeg[:, start:start + win]
            scores = {}
            for f in ALL_FREQS:
                scores[f] = cca_rho(seg, reference_matrix(f, fs, win))
            target_score = scores[target_freq]
            other = [v for k, v in scores.items() if abs(k - target_freq) > 1e-6]
            # 用 onset 前 0.4 s 的目标频率响应做对比：正确对齐时应当“前低后高”
            pre_start = onset - pre_len
            pre_score = 0.0
            if pre_start >= 0:
                pre_seg = eeg[:, pre_start:pre_start + pre_len]
                pre_score = cca_rho(pre_seg, reference_matrix(target_freq, fs, pre_len))
            objs.append(target_score - pre_score)
            details.append({"trial": r["trial"], "target": r["target"], "sample": onset,
                            "target_score": round(target_score, 4),
                            "pre_target_score": round(pre_score, 4),
                            "other_mean": round(sum(other) / len(other), 4) if other else 0.0})
        if not objs:
            continue
        obj = float(np.mean(objs))
        if obj > best[1]:
            best = (float(delta), obj, details)
    return best[0], best[1], best[2]


def main():
    global bdf_start_ms_global
    ap = argparse.ArgumentParser()
    ap.add_argument("--bdf", required=True)
    ap.add_argument("--trigger", required=True)
    ap.add_argument("--scan", type=float, default=2.0, help="精对齐扫描范围 ±秒")
    ap.add_argument("--step", type=float, default=0.02, help="精对齐步长（秒）")
    ap.add_argument("--offset", type=float, default=None, help="直接指定 offset（秒），不扫描")
    ap.add_argument("--write-aligned", default=None)
    ap.add_argument("--out", default=None)
    args = ap.parse_args()

    info = read_bdf_header(args.bdf)
    fs = info["fs"]
    bdf_start_ms, dt = bdf_start_wall_ms(info)
    bdf_start_ms_global = bdf_start_ms
    eeg = load_occipital(args.bdf, info)
    rows = load_triggers(args.trigger)
    events = target_events(rows)

    if args.offset is not None:
        offset = args.offset
        details = []
        objective = None
    elif events:
        offset, objective, details = align_offset(
            events, eeg, fs, coarse_sec=0.0, scan_sec=args.scan, step_sec=args.step)
    else:
        offset, objective, details = 0.0, None, []

    result = {
        "bdf": os.path.abspath(args.bdf),
        "trigger": os.path.abspath(args.trigger),
        "bdf_start": dt.isoformat(sep=" "),
        "bdf_sampling_rate_hz": fs,
        "bdf_duration_s": eeg.shape[1] / fs,
        "trigger_events": len(rows),
        "target_onset_events": len(events),
        "offset_seconds": round(offset, 4),
        "objective": None if objective is None else round(objective, 4),
        "method": "fixed" if args.offset is not None else ("target_onset_scan" if events else "coarse_only"),
        "warning": None if events else "没有 target_onset（21–24），只能粗对齐；请用校准/提示式数据验证",
        "details": details,
    }

    out = args.out or os.path.splitext(args.trigger)[0] + "_align.json"
    with open(out, "w", encoding="utf-8") as f:
        json.dump(result, f, ensure_ascii=False, indent=2)

    if args.write_aligned:
        with open(args.write_aligned, "w", encoding="utf-8-sig", newline="") as f:
            writer = csv.writer(f)
            writer.writerow(["code", "name", "trial", "target", "algorithm",
                             "t_wall_ms", "sample_index", "aligned"])
            for r in rows:
                sample = int(round((r["t_wall_ms"] / 1000.0 - bdf_start_ms_global / 1000.0 + offset) * fs))
                aligned = 0 <= sample < eeg.shape[1]
                writer.writerow([r["code"], r["name"], r["trial"], r["target"], r["algorithm"],
                                 r["t_wall_ms"], sample, int(aligned)])

    print(json.dumps(result, ensure_ascii=False, indent=2))
    if events and objective is None:
        print("注意：未找到足够的数据窗口，精对齐失败。", file=sys.stderr)


if __name__ == "__main__":
    main()
