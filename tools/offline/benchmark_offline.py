"""离线算法基准平台（与 App 预处理/参数对齐版）。

输入：Recorder BDF + App 的 trigger CSV（target_onset 21–24；control_onset 25 可选）
      + 可选 App 日志（读取 SESSION_START 里的 window_seconds / threshold / margin）。

输出：CCA / FBCCA / 模板匹配(LOO) / CCA+模板融合 的准确率、平均余量、ITR；
      有 control_onset 时输出误触率；并在同目录生成 HTML 报告。

关键：打分前先做与 App 相同的预处理：
  逐窗逐通道去均值 → 50 Hz notch → 6–45 Hz bandpass → 伪迹检查（>250 µV 跳过）
  （见 offline_preprocess.py；Kotlin 侧见 SignalPreprocessor.kt）

用法：
  python benchmark_offline.py --bdf data.bdf --trigger trigger.csv --log multi_xxx.jsonl
  python benchmark_offline.py --bdf data.bdf --trigger trigger.csv --window 1.0 --offset 0
  python benchmark_offline.py --bdf data.bdf --trigger trigger.csv --no-preprocess
"""

import argparse
import html
import json
import os

import numpy as np

import align_and_analyze as aa
import offline_preprocess as op


def csv_window(seg, fs, lo, hi):
    n = seg.shape[1]
    spec = np.fft.rfft(seg, axis=1)
    freqs = np.fft.rfftfreq(n, 1.0 / fs)
    mask = ((freqs >= lo) & (freqs <= hi)).astype(np.float64)
    return np.fft.irfft(spec * mask[None, :], n=n, axis=1)


def fbcca_score(seg, fs, target_hz, win):
    best = 0.0
    for lo, hi in ((6.0, 45.0), (14.0, 45.0), (22.0, 45.0)):
        filtered = csv_window(seg, fs, lo, hi)
        rho = aa.cca_rho(filtered, aa.reference_matrix(target_hz, fs, win))
        best = max(best, rho)
    return best


def itr_bits_per_min(n_targets, p, window_s):
    if n_targets <= 1:
        return 0.0
    p = min(max(p, 1e-9), 1 - 1e-9)
    bits = np.log2(n_targets) + p * np.log2(p) + (1 - p) * np.log2((1 - p) / (n_targets - 1))
    return float(max(bits, 0.0) * 60.0 / window_s)


def read_session_start(log_path):
    """返回 App 日志里的 SESSION_START 字段；没有则返回 {}。"""
    if not log_path:
        return {}
    with open(log_path, "r", encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if not line:
                continue
            try:
                r = json.loads(line)
            except json.JSONDecodeError:
                continue
            if r.get("type") == "SESSION_START":
                return r
    return {}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--bdf", required=True)
    ap.add_argument("--trigger", required=True)
    ap.add_argument("--log", default=None, help="App 日志，用于读取 window_seconds/threshold/margin")
    ap.add_argument("--offset", type=float, default=None, help="不填则自动精对齐")
    ap.add_argument("--window", type=float, default=None, help="不填则用日志值，否则 1.0")
    ap.add_argument("--lead", type=float, default=0.2)
    ap.add_argument("--threshold", type=float, default=None, help="不填则用日志值，否则 0.30")
    ap.add_argument("--margin", type=float, default=None, help="不填则用日志值，否则 0.05")
    ap.add_argument("--no-preprocess", action="store_true", help="不做 App 预处理（用于对照）")
    ap.add_argument("--out", default=None)
    args = ap.parse_args()

    session = read_session_start(args.log)
    window_s = args.window if args.window is not None else float(session.get("window_seconds", 1.0))
    threshold = args.threshold if args.threshold is not None else float(session.get("threshold", 0.30))
    margin = args.margin if args.margin is not None else float(session.get("margin", 0.05))

    info = aa.read_bdf_header(args.bdf)
    fs = info["fs"]
    start_ms, _ = aa.bdf_start_wall_ms(info)
    aa.bdf_start_ms_global = start_ms
    eeg = aa.load_occipital(args.bdf, info)
    rows = aa.load_triggers(args.trigger)
    events = aa.target_events(rows)
    if not events:
        raise SystemExit("trigger 里没有 target_onset（21–24），无法做有监督评估")

    if args.offset is None:
        offset, _, _ = aa.align_offset(events, eeg, fs, coarse_sec=0.0, scan_sec=2.0, step_sec=0.02)
    else:
        offset = args.offset

    win = int(round(window_s * fs))
    lead = int(round(args.lead * fs))
    freqs = aa.ALL_FREQS
    labels = ["8.6 Hz", "10 Hz", "12 Hz", "15 Hz"]
    prep = op.get_preprocessor(fs)
    use_preprocess = not args.no_preprocess

    segs = []
    y = []
    artifacts = 0
    for r, target_freq in events:
        onset = int(round((r["t_wall_ms"] / 1000.0 - start_ms / 1000.0 + offset) * fs))
        s = onset + lead
        if s < 0 or s + win > eeg.shape[1]:
            continue
        raw = eeg[:, s:s + win]
        if use_preprocess:
            seg, p2p, art = prep.process_window(raw)
        else:
            seg = raw
            p2p = prep.max_peak_to_peak(raw)
            art = p2p > op.ARTIFACT_P2P_UV
        if art:
            artifacts += 1
            continue
        y.append(int(np.argmin([abs(target_freq - f) for f in freqs])))
        segs.append(seg)
    if len(segs) < 4:
        raise SystemExit("有效试次太少：%d（伪迹跳过 %d）" % (len(segs), artifacts))

    cca = np.zeros((len(segs), 4))
    fb = np.zeros((len(segs), 4))
    for i, seg in enumerate(segs):
        for c, f in enumerate(freqs):
            cca[i, c] = aa.cca_rho(seg, aa.reference_matrix(f, fs, win))
            fb[i, c] = fbcca_score(seg, fs, f, win)

    # leave-one-trial-out 模板
    template = np.full((len(segs), 4), -1.0)
    for i in range(len(segs)):
        for c in range(4):
            others = [segs[j] for j in range(len(segs)) if j != i and y[j] == c]
            if not others:
                continue
            tmpl = np.mean(others, axis=0)
            template[i, c] = aa.cca_rho(segs[i], tmpl)
    has_template = np.all(template >= 0, axis=1)
    fusion = 0.5 * cca + 0.5 * np.maximum(template, 0.0)

    def metrics(name, scores, mask=None):
        if mask is None:
            mask = np.ones(len(segs), dtype=bool)
        if not mask.any():
            return {"algorithm": name, "n": 0, "accuracy": 0.0, "mean_margin": 0.0, "itr_bits_per_min": 0.0}
        yy = np.array(y)[mask]
        ss = scores[mask]
        pred = ss.argmax(axis=1)
        acc = float((pred == yy).mean())
        sorted_s = np.sort(ss, axis=1)
        margin_val = sorted_s[:, -1] - sorted_s[:, -2]
        per_class = {}
        for c in range(4):
            m = yy == c
            if m.any():
                per_class[labels[c]] = float((pred[m] == c).mean())
        return {
            "algorithm": name,
            "n": int(mask.sum()),
            "accuracy": round(acc, 4),
            "mean_margin": round(float(margin_val.mean()), 4),
            "itr_bits_per_min": round(itr_bits_per_min(4, acc, window_s), 2),
            "per_class": per_class,
        }

    results = [
        metrics("CCA", cca),
        metrics("FBCCA", fb),
        metrics("Template(LOO)", template, has_template),
        metrics("CCA+Template", fusion, has_template),
    ]

    # 对照试次误触率（control_onset=25），使用与 target 相同的窗口/预处理/阈值
    control_events = [r for r in rows if r["code"] == 25]
    control_cca = []
    control_fb = []
    control_artifacts = 0
    for r in control_events:
        onset = int(round((r["t_wall_ms"] / 1000.0 - start_ms / 1000.0 + offset) * fs))
        s = onset + lead
        if s < 0 or s + win > eeg.shape[1]:
            continue
        raw = eeg[:, s:s + win]
        if use_preprocess:
            seg, p2p, art = prep.process_window(raw)
        else:
            seg = raw
            p2p = prep.max_peak_to_peak(raw)
            art = p2p > op.ARTIFACT_P2P_UV
        if art:
            control_artifacts += 1
            continue
        control_cca.append([aa.cca_rho(seg, aa.reference_matrix(f, fs, win)) for f in freqs])
        control_fb.append([fbcca_score(seg, fs, f, win) for f in freqs])
    control_summary = None
    if control_cca:
        ca = np.array(control_cca)
        cb = np.array(control_fb)
        def false_rate(scores):
            order = np.argsort(scores, axis=1)
            top = order[:, -1]
            second = order[:, -2]
            rows_idx = np.arange(scores.shape[0])
            top_score = scores[rows_idx, top]
            margin_val = top_score - scores[rows_idx, second]
            triggered = (top_score >= threshold) & (margin_val >= margin)
            return int(triggered.sum()), float(triggered.mean())
        cca_ft, cca_fr = false_rate(ca)
        fb_ft, fb_fr = false_rate(cb)
        control_summary = {
            "control_trials": int(ca.shape[0]),
            "control_artifact_skipped": control_artifacts,
            "threshold": round(threshold, 3),
            "margin": round(margin, 3),
            "CCA": {"false_triggers": cca_ft, "false_rate": round(cca_fr, 4)},
            "FBCCA": {"false_triggers": fb_ft, "false_rate": round(fb_fr, 4)},
        }

    out = {
        "bdf": os.path.abspath(args.bdf),
        "trigger": os.path.abspath(args.trigger),
        "log": os.path.abspath(args.log) if args.log else None,
        "offset_seconds": round(offset, 4),
        "window_seconds": window_s,
        "lead_seconds": args.lead,
        "threshold": round(threshold, 3),
        "margin": round(margin, 3),
        "preprocess": use_preprocess,
        "session": session,
        "trials": len(segs),
        "artifact_skipped": artifacts,
        "results": results,
        "control": control_summary,
        "note": "Offline benchmark only; do not treat pseudo labels as ground truth.",
    }
    out_path = args.out or os.path.splitext(args.trigger)[0] + "_benchmark.json"
    with open(out_path, "w", encoding="utf-8") as fp:
        json.dump(out, fp, ensure_ascii=False, indent=2)

    # HTML 报告
    html_path = os.path.splitext(out_path)[0] + ".html"
    def pct(x):
        return "%.1f%%" % (x * 100.0)
    rows_html = "".join(
        "<tr><td>%s</td><td>%s</td><td>%.2f</td><td>%.3f</td><td>%s</td></tr>" % (
            html.escape(r["algorithm"]), pct(r["accuracy"]), r["itr_bits_per_min"],
            r["mean_margin"],
            html.escape(", ".join("%s %.0f%%" % (k, v * 100) for k, v in r.get("per_class", {}).items())),
        ) for r in results
    )
    control_html = "N/A（trigger 中没有 control_onset）"
    if control_summary:
        control_html = "对照试次 %d（伪迹跳过 %d）；阈值 %.2f / 余量 %.2f：CCA 误触 %d（%.1f%%），FBCCA 误触 %d（%.1f%%）" % (
            control_summary["control_trials"], control_summary["control_artifact_skipped"],
            control_summary["threshold"], control_summary["margin"],
            control_summary["CCA"]["false_triggers"], control_summary["CCA"]["false_rate"] * 100,
            control_summary["FBCCA"]["false_triggers"], control_summary["FBCCA"]["false_rate"] * 100,
        )
    report = """<!DOCTYPE html><html lang="zh"><head><meta charset="utf-8">
<title>SSVEP Offline Benchmark</title>
<style>body{font-family:Microsoft YaHei,Arial;margin:28px;color:#222}table{border-collapse:collapse;margin:12px 0}
th,td{border:1px solid #bbb;padding:6px 10px;text-align:left}th{background:#d9e2f3}
.small{color:#666;font-size:13px} .warn{color:#b04020}</style></head><body>
<h1>SSVEP 离线基准报告</h1>
<p class="small">BDF: %s<br>Trigger: %s<br>Log: %s</p>
<p>参数：window=%.2f s，lead=%.2f s，threshold=%.2f，margin=%.2f，预处理=%s，offset=%.3f s</p>
<p>有效目标试次：%d，伪迹跳过：%d</p>
<table><tr><th>算法</th><th>准确率</th><th>ITR (bits/min)</th><th>平均余量</th><th>各类</th></tr>%s</table>
<p>对照：%s</p>
<p class="warn">注意：这是离线基准；如果标签来自旧 App SELECT 或 pseudo label，不能当真实准确率。</p>
</body></html>""" % (
        html.escape(out["bdf"]), html.escape(out["trigger"]), html.escape(out["log"] or "无"),
        window_s, args.lead, threshold, margin, str(use_preprocess), offset,
        len(segs), artifacts, rows_html, html.escape(control_html),
    )
    with open(html_path, "w", encoding="utf-8") as fp:
        fp.write(report)

    print("BDF: %s" % out["bdf"])
    print("trials=%d (artifact skipped %d)  window=%.2fs  lead=%.2fs  offset=%.3fs  preprocess=%s" % (
        len(segs), artifacts, window_s, args.lead, offset, use_preprocess))
    print("threshold=%.2f margin=%.2f" % (threshold, margin))
    print("%-16s %8s %10s %12s" % ("Algorithm", "Acc", "Margin", "ITR(bits/min)"))
    for r in results:
        print("%-16s %8.1f%% %10.3f %12.2f" % (
            r["algorithm"], r["accuracy"] * 100.0, r["mean_margin"], r["itr_bits_per_min"]))
        if "per_class" in r:
            print("   per-class:", ", ".join("%s %.0f%%" % (k, v * 100) for k, v in r["per_class"].items()))
    if control_summary:
        print("control:", json.dumps(control_summary, ensure_ascii=False))
    print("saved:", out_path)
    print("saved:", html_path)


if __name__ == "__main__":
    main()
