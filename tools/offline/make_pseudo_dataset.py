r"""把旧 App 日志里的 SELECT（历史选择）转成 pseudo-label 数据集。

重要：这些标签是 App 当时算法自己的输出，不是被试真实注视目标，只能叫 pseudo label，
用于回归/流程调试/弱监督探索，不能用来报告真实准确率。

输入：
  --bdf   Recorder 的 data.bdf（32 通道 / 1000 Hz）
  --log   旧 App 日志 multi_*.jsonl（含 SELECT + wall_time_ms）
输出：
  --out   CSV（每行一个弱标签试次），旁边同名 .meta.json 记录对齐 offset 和统计

默认：
  - 取 SELECT 时刻往前推 window 秒（默认 1.0 s）的窗口；
  - 自动扫描 offset（±scan 秒）；
  - 计算 4 个频率的 CCA、伪迹峰峰值；
  - `accepted`：argmax 与历史 label 一致、target_score≥min-score、margin≥min-margin、p2p<max-p2p。

用法：
  python make_pseudo_dataset.py --bdf "...\data.bdf" --log "...\multi_20261205_180927.jsonl"
"""

import argparse
import csv
import json
import os
import sys

import numpy as np

import align_and_analyze as aa
import offline_preprocess as op


def load_selects(log_path):
    rows = []
    with open(log_path, "r", encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if not line:
                continue
            try:
                r = json.loads(line)
            except json.JSONDecodeError:
                continue
            if r.get("type") == "SELECT" and r.get("wall_time_ms") is not None:
                rows.append(r)
    return rows


def read_session_start(log_path):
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


def window_at(select_wall_ms, offset, start_ms, fs, win, end_offset=0.0):
    end = int(round((select_wall_ms / 1000.0 - start_ms / 1000.0 + offset - end_offset) * fs))
    return end - win, end


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--bdf", required=True)
    ap.add_argument("--log", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--window", type=float, default=None, help="不填则读取日志 SESSION_START 的 window_seconds，否则 1.0")
    ap.add_argument("--end-offset", type=float, default=0.0, help="窗口结束相对 SELECT 时刻的偏移（秒）")
    ap.add_argument("--offset", type=float, default=None)
    ap.add_argument("--scan", type=float, default=5.0)
    ap.add_argument("--step", type=float, default=0.05)
    ap.add_argument("--min-score", type=float, default=0.30)
    ap.add_argument("--min-margin", type=float, default=0.05)
    ap.add_argument("--max-p2p", type=float, default=250.0)
    args = ap.parse_args()

    info = aa.read_bdf_header(args.bdf)
    fs = info["fs"]
    start_ms, _ = aa.bdf_start_wall_ms(info)
    aa.bdf_start_ms_global = start_ms
    eeg = aa.load_occipital(args.bdf, info)
    selects = load_selects(args.log)
    session = read_session_start(args.log)
    window_s = args.window if args.window is not None else float(session.get("window_seconds", 1.0))
    if not selects:
        raise SystemExit("日志里没有带 wall_time_ms 的 SELECT 事件")

    win = int(round(window_s * fs))
    prep = op.get_preprocessor(fs)
    n_samp = eeg.shape[1]
    freqs = aa.ALL_FREQS
    labels = ["8.6 Hz", "10 Hz", "12 Hz", "15 Hz"]

    items = []
    for r in selects:
        label = r.get("label", "")
        target_freq = aa.FREQ_BY_TARGET.get(label)
        if target_freq is None:
            idx = r.get("index")
            if idx is not None and 0 <= int(idx) < 4:
                target_freq = freqs[int(idx)]
                label = labels[int(idx)]
        if target_freq is None:
            continue
        items.append((r, label, target_freq))

    def eval_offset(offset):
        objs = []
        for r, label, target_freq in items:
            s, e = window_at(r["wall_time_ms"], offset, start_ms, fs, win, args.end_offset)
            if s < 0 or e > n_samp:
                continue
            seg = eeg[:, s:e]
            if prep is not None:
                seg = prep.process(seg)
            scores = [aa.cca_rho(seg, aa.reference_matrix(f, fs, win)) for f in freqs]
            ti = int(np.argmin([abs(target_freq - f) for f in freqs]))
            others = [v for i, v in enumerate(scores) if i != ti]
            objs.append(scores[ti] - (sum(others) / len(others) if others else 0.0))
        return float(np.mean(objs)) if objs else -1e9

    if args.offset is not None:
        offset = args.offset
    else:
        cands = np.arange(-args.scan, args.scan + 1e-9, args.step)
        scores = [eval_offset(float(o)) for o in cands]
        best_i = int(np.argmax(scores))
        # 细化
        lo, hi = cands[best_i] - args.step, cands[best_i] + args.step
        fine = np.arange(lo, hi + 1e-9, args.step / 5.0)
        fscore = [eval_offset(float(o)) for o in fine]
        offset = float(fine[int(np.argmax(fscore))])

    rows = []
    for r, label, target_freq in items:
        s, e = window_at(r["wall_time_ms"], offset, start_ms, fs, win, args.end_offset)
        if s < 0 or e > n_samp:
            rows.append({
                "trial": r.get("trial", -1), "label": label, "target_hz": target_freq,
                "select_wall_ms": r["wall_time_ms"], "window_start": s, "window_end": e,
                "target_score": "", "second_score": "", "margin": "", "argmax_label": "",
                "agreement": 0, "p2p_uv": "", "accepted": 0, "reason": "window_out_of_range",
                "pseudo": 1, "source": "app_select",
            })
            continue
        seg, p2p, is_artifact = prep.process_window(eeg[:, s:e])
        scores = [aa.cca_rho(seg, aa.reference_matrix(f, fs, win)) for f in freqs]
        ti = int(np.argmin([abs(target_freq - f) for f in freqs]))
        order = np.argsort(scores)[::-1]
        top = int(order[0])
        second = float(scores[int(order[1])])
        margin = float(scores[ti] - second if top == ti else scores[ti] - scores[top])
        agreement = int(top == ti)
        accepted = int(
            agreement == 1
            and float(scores[ti]) >= args.min_score
            and margin >= args.min_margin
            and p2p <= args.max_p2p
        )
        reason = []
        if not agreement:
            reason.append("argmax_mismatch")
        if float(scores[ti]) < args.min_score:
            reason.append("low_score")
        if margin < args.min_margin:
            reason.append("low_margin")
        if p2p > args.max_p2p:
            reason.append("artifact")
        rows.append({
            "trial": r.get("trial", -1), "label": label, "target_hz": round(target_freq, 4),
            "select_wall_ms": r["wall_time_ms"], "window_start": s, "window_end": e,
            "target_score": round(float(scores[ti]), 4),
            "second_score": round(second, 4),
            "margin": round(margin, 4),
            "argmax_label": labels[top],
            "agreement": agreement,
            "p2p_uv": round(p2p, 2),
            "accepted": accepted,
            "reason": "ok" if accepted else ";".join(reason),
            "pseudo": 1,
            "source": "app_select",
        })

    out = os.path.abspath(args.out)
    os.makedirs(os.path.dirname(out), exist_ok=True)
    fields = ["trial", "label", "target_hz", "select_wall_ms", "window_start", "window_end",
              "target_score", "second_score", "margin", "argmax_label", "agreement",
              "p2p_uv", "accepted", "reason", "pseudo", "source"]
    with open(out, "w", encoding="utf-8-sig", newline="") as f:
        w = csv.DictWriter(f, fieldnames=fields)
        w.writeheader()
        for row in rows:
            w.writerow(row)

    meta = {
        "bdf": os.path.abspath(args.bdf),
        "log": os.path.abspath(args.log),
        "bdf_start": start_ms,
        "offset_seconds": round(offset, 4),
        "window_seconds": window_s,
        "session_window_seconds": session.get("window_seconds"),
        "session_threshold": session.get("threshold"),
        "session_required_consecutive": session.get("required_consecutive"),
        "preprocess": True,
        "end_offset_seconds": args.end_offset,
        "selects": len(items),
        "accepted": sum(1 for r in rows if r["accepted"]),
        "min_score": args.min_score,
        "min_margin": args.min_margin,
        "max_p2p": args.max_p2p,
        "warning": "pseudo labels = old App SELECT outputs, not ground truth; do not report as accuracy",
    }
    meta_path = os.path.splitext(out)[0] + ".meta.json"
    with open(meta_path, "w", encoding="utf-8") as f:
        json.dump(meta, f, ensure_ascii=False, indent=2)

    print("saved:", out)
    print("meta:", meta_path)
    print(json.dumps(meta, ensure_ascii=False, indent=2))
    for row in rows:
        print(row)


if __name__ == "__main__":
    main()
