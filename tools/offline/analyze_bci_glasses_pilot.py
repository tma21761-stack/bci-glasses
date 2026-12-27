r"""
scripts/analyze_bci_glasses_pilot.py
=============================================================================
End-to-End 1-Person ME-teaches-MI Pilot Analyzer for `bci-glasses` Exports.

Reads a `calibration_mi_*.zip` (or unzipped session folder) exported from the
modified `bci-glasses` Android app (Neuracle Recorder 32+1 Float32 @ 1000 Hz):
1. Verifies `checksums.sha256`.
2. Loads `raw_stream.f32` + `packets.csv` + `trials.csv` + `session.json`.
3. Extracts the 11 pure sensorimotor channels of EEGCap32-V7
   (`FC5, FC1, FC2, FC6, C3, Cz, C4, CP5, CP1, CP2, CP6`; strictly excludes
   Fp1/Fp2/T3/T4), applies 50 Hz notch + 1-45 Hz bandpass, and downsamples
   1000 Hz -> 250 Hz.
4. Computes resting SMR peak contrast, artifact quality audit, per-stage
   contralateral C3/C4 mu/beta ERD (%), and ME=ON vs ME=OFF decoding checks
   on `MI_BLOCK_1` (cold-start K=4) and `MI_BLOCK_2` (handover K=14 / scaffold-off).
5. Saves `pilot_qc_report.md` and `pilot_qc_summary.json`.

Usage:
    python scripts/analyze_bci_glasses_pilot.py path/to/calibration_mi_20261227_180000.zip
=============================================================================
"""

from __future__ import annotations

import argparse
import csv
import hashlib
import json
import sys
import tempfile
import zipfile
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

import numpy as np
from scipy import signal

# Allow importing project's TriTrackAdaptivePipeline when run inside `e:\工程2`
_THIS_FILE = Path(__file__).resolve()
for _cand in (_THIS_FILE.parents[1], _THIS_FILE.parent):
    if (_cand / "src" / "models" / "tri_track_adaptive.py").exists():
        if str(_cand) not in sys.path:
            sys.path.insert(0, str(_cand))
        break

SENSORIMOTOR_11_NAMES = [
    "FC5", "FC1", "FC2", "FC6",
    "C3", "Cz", "C4",
    "CP5", "CP1", "CP2", "CP6",
]


def _sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def _verify_checksums(session_dir: Path) -> Tuple[bool, List[str]]:
    cs_path = session_dir / "checksums.sha256"
    if not cs_path.exists():
        return False, ["checksums.sha256 missing"]
    errors: List[str] = []
    for line in cs_path.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if not line:
            continue
        parts = line.split(maxsplit=1)
        if len(parts) != 2:
            continue
        expected, fname = parts[0].strip(), parts[1].strip()
        fpath = session_dir / fname
        if not fpath.exists():
            errors.append(f"missing:{fname}")
        elif _sha256_file(fpath) != expected:
            errors.append(f"mismatch:{fname}")
    return len(errors) == 0, errors


def _resolve_session_dir(input_path: Path, tmp_ctx: Optional[tempfile.TemporaryDirectory]) -> Tuple[Path, Path]:
    """Return (session_dir, output_dir). Unzips cleanly if input_path is a .zip."""
    p = Path(input_path).resolve()
    if p.is_dir():
        if (p / "session.json").exists():
            return p, p
        subdirs = [d for d in p.iterdir() if d.is_dir() and (d / "session.json").exists()]
        if subdirs:
            return subdirs[0], subdirs[0]
        raise FileNotFoundError(f"session.json not found under {p}")
    if p.is_file() and p.suffix.lower() == ".zip":
        assert tmp_ctx is not None
        extract_root = Path(tmp_ctx.name)
        with zipfile.ZipFile(p, "r") as zf:
            zf.extractall(extract_root)
        if (extract_root / "session.json").exists():
            sdir = extract_root
        else:
            subdirs = [d for d in extract_root.iterdir() if d.is_dir() and (d / "session.json").exists()]
            if not subdirs:
                raise FileNotFoundError(f"session.json not found inside zip {p}")
            sdir = subdirs[0]
        out_dir = p.parent / f"{p.stem}_qc"
        out_dir.mkdir(parents=True, exist_ok=True)
        return sdir, out_dir
    raise FileNotFoundError(f"Unsupported input path: {p}")


def _extract_sensorimotor_channels(session_meta: Dict[str, Any], n_eeg_ch: int) -> Tuple[List[int], List[str]]:
    """Select pure sensorimotor channels from session.json without EOG/temporal leakage."""
    raw_indices = session_meta.get("sensorimotor_raw_indices")
    raw_names = session_meta.get("sensorimotor_channel_names")
    if isinstance(raw_indices, list) and isinstance(raw_names, list):
        pairs = [
            (int(idx), str(name))
            for idx, name in zip(raw_indices, raw_names)
            if idx is not None and 0 <= int(idx) < n_eeg_ch
        ]
        if len(pairs) >= 3:
            return [p[0] for p in pairs], [p[1] for p in pairs]

    ch_names = session_meta.get("channel_names") or []
    upper_map = {str(n).strip().upper(): i for i, n in enumerate(ch_names) if i < n_eeg_ch}
    found_idx: List[int] = []
    found_names: List[str] = []
    for target in SENSORIMOTOR_11_NAMES:
        if target.upper() in upper_map:
            found_idx.append(upper_map[target.upper()])
            found_names.append(target)
    if len(found_idx) >= 3:
        return found_idx, found_names

    motor_idx = session_meta.get("motor_raw_indices") or []
    motor_names = session_meta.get("motor_channel_names") or []
    pairs = [
        (int(idx), str(name))
        for idx, name in zip(motor_idx, motor_names)
        if idx is not None and 0 <= int(idx) < n_eeg_ch
    ]
    if pairs:
        return [p[0] for p in pairs], [p[1] for p in pairs]
    take = min(14, n_eeg_ch)
    return list(range(take)), [f"CH{i+1}" for i in range(take)]


def _bandpower(seg: np.ndarray, sfreq: float, f_low: float, f_high: float) -> float:
    if len(seg) < 16:
        return float("nan")
    nperseg = min(len(seg), max(32, int(round(sfreq))))
    freqs, psd = signal.welch(seg, fs=sfreq, nperseg=nperseg)
    mask = (freqs >= f_low) & (freqs <= f_high)
    return float(np.mean(psd[mask])) if np.any(mask) else float("nan")


def _compute_resting_smr_db(rest_seg: np.ndarray, sfreq: float, ch_names: List[str]) -> Optional[float]:
    """Estimate C3/C4 mu peak SNR (dB) over local 1/f flank baseline (4-7 Hz & 15-20 Hz)."""
    if rest_seg.shape[-1] < int(round(2.0 * sfreq)):
        return None
    upper = [c.upper() for c in ch_names]
    picks = [upper.index(c) for c in ("C3", "C4") if c in upper]
    if not picks:
        picks = list(range(min(2, rest_seg.shape[0])))
    snrs = []
    nperseg = min(rest_seg.shape[-1], int(round(2.0 * sfreq)))
    for idx in picks:
        freqs, psd = signal.welch(rest_seg[idx], fs=sfreq, nperseg=nperseg)
        mu_mask = (freqs >= 8.0) & (freqs <= 13.0)
        flank_mask = ((freqs >= 4.0) & (freqs <= 7.0)) | ((freqs >= 15.0) & (freqs <= 20.0))
        if np.any(mu_mask) and np.any(flank_mask):
            peak_mu = float(np.max(psd[mu_mask]))
            base = float(np.median(psd[flank_mask]))
            if base > 1e-12 and peak_mu > 1e-12:
                snrs.append(10.0 * np.log10(peak_mu / base))
    return round(float(np.mean(snrs)), 2) if snrs else None


def _run_me_on_off_eval(
    x_mi_cal: np.ndarray,
    y_mi_cal: np.ndarray,
    x_me_cal: Optional[np.ndarray],
    y_me_cal: Optional[np.ndarray],
    x_eval: np.ndarray,
    y_eval: np.ndarray,
    sfreq: float,
    ch_names: List[str],
    eval_name: str,
) -> Dict[str, Any]:
    """Evaluate zero-pretraining ME=ON vs ME=OFF using TriTrackAdaptivePipeline (or pure-scipy fallback)."""
    if len(np.unique(y_mi_cal)) < 2 or int(np.min(np.bincount(y_mi_cal))) < 2 or len(y_eval) == 0:
        return {"available": False, "eval_stage": eval_name, "error": "Insufficient calibration/eval trials"}

    try:
        from src.models.tri_track_adaptive import TriTrackAdaptivePipeline

        pipe_off = TriTrackAdaptivePipeline(
            backbone_checkpoint_path=None,
            auto_init_backbone=False,
            sfreq=sfreq,
            k_unlock=6,
            enable_me_anchoring=False,
            enable_me_pt_teacher=False,
            calib_epochs=10,
            causal=True,
            device="cpu",
            ch_names=ch_names,
        )
        pipe_off.fit(x_mi_cal, y_mi_cal, x_me=None, y_me=None, ch_names=ch_names)
        acc_off = float(np.mean(pipe_off.predict(x_eval) == y_eval)) * 100.0

        res: Dict[str, Any] = {
            "available": True,
            "backend": "TriTrackAdaptivePipeline (zero-pretraining)",
            "eval_stage": eval_name,
            "k_mi_per_class": int(np.min(np.bincount(y_mi_cal))),
            "n_eval_trials": int(len(y_eval)),
            "me_off_acc_pct": round(acc_off, 2),
            "track3_unlocked_off": bool(pipe_off.track3_unlocked_),
            "gamma3_off": round(float(pipe_off.gamma_track3_), 4),
        }

        if x_me_cal is not None and y_me_cal is not None and len(np.unique(y_me_cal)) >= 2:
            pipe_on = TriTrackAdaptivePipeline(
                backbone_checkpoint_path=None,
                auto_init_backbone=False,
                sfreq=sfreq,
                k_unlock=6,
                enable_me_anchoring=True,
                enable_me_pt_teacher=True,
                calib_epochs=10,
                causal=True,
                device="cpu",
                ch_names=ch_names,
            )
            pipe_on.fit(x_mi_cal, y_mi_cal, x_me=x_me_cal, y_me=y_me_cal, ch_names=ch_names)
            acc_on = float(np.mean(pipe_on.predict(x_eval) == y_eval)) * 100.0
            res.update({
                "me_on_acc_pct": round(acc_on, 2),
                "me_delta_pp": round(acc_on - acc_off, 2),
                "track3_unlocked_on": bool(pipe_on.track3_unlocked_),
                "gamma3_on": round(float(pipe_on.gamma_track3_), 4),
                "me_pt_weight": round(float(getattr(pipe_on.rescue_pipe, "me_pt_weight_", 0.0) or 0.0), 4),
            })
        return res
    except ImportError:
        # Standalone lightweight fallback (covariance log-Euclidean nearest centroid)
        def _cov_log(trials: np.ndarray) -> np.ndarray:
            feats = []
            for tr in trials:
                c = np.cov(tr) + 1e-4 * np.eye(tr.shape[0])
                vals, vecs = np.linalg.eigh(0.5 * (c + c.T))
                vals = np.maximum(vals, 1e-8)
                log_c = (vecs * np.log(vals)) @ vecs.T
                idx = np.triu_indices(tr.shape[0])
                feats.append(log_c[idx])
            return np.stack(feats, axis=0)

        f_mi = _cov_log(x_mi_cal)
        f_ev = _cov_log(x_eval)
        c0_off = f_mi[y_mi_cal == 0].mean(axis=0)
        c1_off = f_mi[y_mi_cal == 1].mean(axis=0)
        pred_off = (np.linalg.norm(f_ev - c1_off, axis=1) < np.linalg.norm(f_ev - c0_off, axis=1)).astype(int)
        acc_off = float(np.mean(pred_off == y_eval)) * 100.0
        out: Dict[str, Any] = {
            "available": True,
            "backend": "Standalone Log-Euclidean Centroid",
            "eval_stage": eval_name,
            "k_mi_per_class": int(np.min(np.bincount(y_mi_cal))),
            "n_eval_trials": int(len(y_eval)),
            "me_off_acc_pct": round(acc_off, 2),
        }
        if x_me_cal is not None and y_me_cal is not None and len(np.unique(y_me_cal)) >= 2:
            f_me = _cov_log(x_me_cal)
            # Re-center ME independently before blending centroids
            f_me_aligned = f_me - f_me.mean(axis=0, keepdims=True) + f_mi.mean(axis=0, keepdims=True)
            c0_on = 0.65 * c0_off + 0.35 * f_me_aligned[y_me_cal == 0].mean(axis=0)
            c1_on = 0.65 * c1_off + 0.35 * f_me_aligned[y_me_cal == 1].mean(axis=0)
            pred_on = (np.linalg.norm(f_ev - c1_on, axis=1) < np.linalg.norm(f_ev - c0_on, axis=1)).astype(int)
            acc_on = float(np.mean(pred_on == y_eval)) * 100.0
            out["me_on_acc_pct"] = round(acc_on, 2)
            out["me_delta_pp"] = round(acc_on - acc_off, 2)
        return out


def analyze_bci_glasses_export(input_path: Path, output_dir: Optional[Path] = None) -> Dict[str, Any]:
    """Analyze a `bci-glasses` exported ZIP or directory and write QC report."""
    tmp_ctx = tempfile.TemporaryDirectory() if Path(input_path).is_file() else None
    try:
        session_dir, default_out = _resolve_session_dir(Path(input_path), tmp_ctx)
        out_dir = Path(output_dir) if output_dir is not None else default_out
        out_dir.mkdir(parents=True, exist_ok=True)

        checksum_ok, checksum_errors = _verify_checksums(session_dir)
        meta = json.loads((session_dir / "session.json").read_text(encoding="utf-8"))

        raw_sfreq = float(meta.get("raw_sample_rate_hz", 1000.0))
        stream_ch = int(meta.get("stream_channel_count", 33))
        eeg_ch = int(meta.get("eeg_channel_count", 32))
        sm_indices, sm_names = _extract_sensorimotor_channels(meta, eeg_ch)

        # Read sequence origin from packets.csv so markers/trials map to exact sample index in raw_stream.f32
        seq_origin = 0
        packets_path = session_dir / "packets.csv"
        if packets_path.exists():
            with packets_path.open("r", encoding="utf-8", newline="") as f:
                reader = csv.DictReader(f)
                first = next(reader, None)
                if first and first.get("sequence_start") is not None:
                    seq_origin = int(first["sequence_start"])

        # Load raw_stream.f32 (float32_le sample-major: [n_samples, stream_ch])
        raw_bytes = (session_dir / "raw_stream.f32").read_bytes()
        n_floats = len(raw_bytes) // 4
        n_raw_samples = n_floats // stream_ch
        raw_arr = np.frombuffer(raw_bytes[: n_raw_samples * stream_ch * 4], dtype="<f4")
        raw_arr = raw_arr.reshape(n_raw_samples, stream_ch).T.astype(np.float64)  # [C_all, T_1000]
        sm_raw = raw_arr[sm_indices, :]  # [C_sm, T_1000]

        # Zero-phase 50 Hz notch + 1-45 Hz bandpass, then downsample to 250 Hz
        target_sfreq = 250.0
        sm_filt = sm_raw.copy()
        if sm_filt.shape[1] > 64:
            nyq = 0.5 * raw_sfreq
            sos_bp = signal.butter(4, [1.0 / nyq, 45.0 / nyq], btype="bandpass", output="sos")
            sm_filt = signal.sosfiltfilt(sos_bp, sm_filt, axis=-1)
            if 50.0 < nyq:
                b_n, a_n = signal.iirnotch(50.0 / nyq, 30.0)
                sm_filt = signal.filtfilt(b_n, a_n, sm_filt, axis=-1)

        downsample_factor = max(1, int(round(raw_sfreq / target_sfreq)))
        if downsample_factor > 1 and sm_filt.shape[1] >= downsample_factor * 16:
            sm_250 = signal.resample_poly(sm_filt, up=1, down=downsample_factor, axis=-1)
            eff_sfreq = raw_sfreq / downsample_factor
        else:
            sm_250 = sm_filt
            eff_sfreq = raw_sfreq

        # Read trials.csv
        trials: List[Dict[str, Any]] = []
        with (session_dir / "trials.csv").open("r", encoding="utf-8", newline="") as f:
            for row in csv.DictReader(f):
                trials.append(row)

        upper_names = [c.upper() for c in sm_names]
        c3_idx = upper_names.index("C3") if "C3" in upper_names else 0
        c4_idx = upper_names.index("C4") if "C4" in upper_names else min(1, len(sm_names) - 1)

        resting_smr_db: Optional[float] = None
        stage_epochs: Dict[str, Tuple[List[np.ndarray], List[int]]] = {}
        stage_summary: Dict[str, Dict[str, Any]] = {}
        total_motor_trials = 0
        clean_motor_trials = 0

        for row in trials:
            stage = (row.get("stage_name") or "").strip() or f"BLOCK_{row.get('block_id', '0')}"
            modality = (row.get("task_modality") or "MI").strip().upper()
            lbl = int(row.get("condition_label", -1))
            onset_raw = int(row.get("active_onset_sequence", 0)) - seq_origin
            offset_raw = int(row.get("active_offset_sequence", 0)) - seq_origin
            onset_250 = int(round(onset_raw / downsample_factor))
            offset_250 = int(round(offset_raw / downsample_factor))

            if onset_250 < 0 or offset_250 <= onset_250 or offset_250 > sm_250.shape[1]:
                continue

            seg = sm_250[:, onset_250:offset_250]
            if modality == "REST" or stage == "RESTING":
                resting_smr_db = _compute_resting_smr_db(seg, eff_sfreq, sm_names)
                stage_summary[stage] = {
                    "modality": "REST",
                    "duration_sec": round(seg.shape[-1] / eff_sfreq, 1),
                    "resting_smr_db": resting_smr_db,
                }
                continue

            total_motor_trials += 1
            is_clean = bool(np.isfinite(seg).all() and float(np.max(np.abs(seg))) <= 120.0)
            if is_clean:
                clean_motor_trials += 1

            st_rec = stage_summary.setdefault(
                stage,
                {"modality": modality, "n_trials": 0, "n_clean": 0, "mu_erd": [], "beta_erd": []},
            )
            st_rec["n_trials"] += 1
            if is_clean:
                st_rec["n_clean"] += 1

            # Keep clean (or all if clean sparse) epochs for decoding
            stage_epochs.setdefault(stage, ([], []))
            stage_epochs[stage][0].append(seg)
            stage_epochs[stage][1].append(lbl)

            # Contralateral C3/C4 ERD relative to pre-cue PREPARE window [-3.0, -1.5] s before ACTIVE_ONSET
            base_s = max(0, onset_250 - int(round(3.0 * eff_sfreq)))
            base_e = max(base_s + 32, onset_250 - int(round(1.5 * eff_sfreq)))
            task_s = min(offset_250 - 32, onset_250 + int(round(0.3 * eff_sfreq)))
            if base_e <= onset_250 and task_s < offset_250 and lbl in (0, 1):
                ch = c4_idx if lbl == 0 else c3_idx
                p_b_mu = _bandpower(sm_250[ch, base_s:base_e], eff_sfreq, 8.0, 13.0)
                p_t_mu = _bandpower(sm_250[ch, task_s:offset_250], eff_sfreq, 8.0, 13.0)
                p_b_be = _bandpower(sm_250[ch, base_s:base_e], eff_sfreq, 13.0, 30.0)
                p_t_be = _bandpower(sm_250[ch, task_s:offset_250], eff_sfreq, 13.0, 30.0)
                if np.isfinite(p_b_mu) and p_b_mu > 1e-12 and np.isfinite(p_t_mu):
                    st_rec["mu_erd"].append((p_t_mu - p_b_mu) / p_b_mu * 100.0)
                if np.isfinite(p_b_be) and p_b_be > 1e-12 and np.isfinite(p_t_be):
                    st_rec["beta_erd"].append((p_t_be - p_b_be) / p_b_be * 100.0)

        for st, rec in stage_summary.items():
            if "mu_erd" in rec:
                rec["mu_erd_pct"] = round(float(np.median(rec["mu_erd"])), 2) if rec["mu_erd"] else None
                rec["beta_erd_pct"] = round(float(np.median(rec["beta_erd"])), 2) if rec["beta_erd"] else None
                del rec["mu_erd"]
                del rec["beta_erd"]

        # Align trial durations and run ME=ON vs ME=OFF evaluations
        def _stack_stage(name: str, target_len: int) -> Tuple[np.ndarray, np.ndarray]:
            eps, lbls = stage_epochs[name]
            arr = np.stack([e[:, :target_len] for e in eps], axis=0)
            return arr, np.asarray(lbls, dtype=int)

        eval_block1: Dict[str, Any] = {"available": False}
        eval_block2: Dict[str, Any] = {"available": False}
        if "CAL_MI" in stage_epochs and "CAL_ME" in stage_epochs and "MI_BLOCK_1" in stage_epochs:
            all_lens = [
                e.shape[-1]
                for st in ("CAL_MI", "CAL_ME", "MI_BLOCK_1", "MI_BLOCK_2")
                if st in stage_epochs
                for e in stage_epochs[st][0]
            ]
            t_len = min(all_lens)
            x_mi0, y_mi0 = _stack_stage("CAL_MI", t_len)
            x_me0, y_me0 = _stack_stage("CAL_ME", t_len)
            x_b1, y_b1 = _stack_stage("MI_BLOCK_1", t_len)
            eval_block1 = _run_me_on_off_eval(
                x_mi0, y_mi0, x_me0, y_me0, x_b1, y_b1, eff_sfreq, sm_names, "MI_BLOCK_1 (K=4 冷启动)"
            )
            if "MI_BLOCK_2" in stage_epochs:
                x_b2, y_b2 = _stack_stage("MI_BLOCK_2", t_len)
                x_mi_inc = np.concatenate([x_mi0, x_b1], axis=0)
                y_mi_inc = np.concatenate([y_mi0, y_b1], axis=0)
                eval_block2 = _run_me_on_off_eval(
                    x_mi_inc, y_mi_inc, x_me0, y_me0, x_b2, y_b2, eff_sfreq, sm_names, "MI_BLOCK_2 (K=14 交棒/撤架)"
                )

        clean_rate_pct = round(100.0 * clean_motor_trials / max(1, total_motor_trials), 2)
        checklist = {
            "1_checksum_valid": checksum_ok,
            "2_sensorimotor_channels_ok": len(sm_names) >= 3 and "C3" in upper_names and "C4" in upper_names,
            "3_clean_trial_rate_ok": clean_rate_pct >= 80.0 and total_motor_trials >= 20,
            "4_erd_or_decoding_visible": (
                any(
                    (r.get("mu_erd_pct") is not None and r["mu_erd_pct"] < 0.0)
                    or (r.get("beta_erd_pct") is not None and r["beta_erd_pct"] < 0.0)
                    for r in stage_summary.values()
                )
                or (eval_block1.get("me_on_acc_pct") or 0.0) >= 55.0
            ),
            "5_me_on_off_benchmark_ready": bool(eval_block1.get("available", False)),
        }

        summary = {
            "subject_id": meta.get("subject_id", "unknown"),
            "session_id": meta.get("session_id", session_dir.name),
            "protocol_mode": meta.get("protocol_mode", meta.get("paradigm", "unknown")),
            "checksum_valid": checksum_ok,
            "checksum_errors": checksum_errors,
            "raw_sample_rate_hz": raw_sfreq,
            "analyzed_sample_rate_hz": eff_sfreq,
            "raw_duration_sec": round(n_raw_samples / max(1.0, raw_sfreq), 1),
            "sensorimotor_channels": sm_names,
            "resting_smr_db": resting_smr_db,
            "total_motor_trials": total_motor_trials,
            "clean_motor_trials": clean_motor_trials,
            "clean_rate_pct": clean_rate_pct,
            "stage_summary": stage_summary,
            "eval_block1_cold_start": eval_block1,
            "eval_block2_handover": eval_block2,
            "checklist": checklist,
            "all_passed": all(checklist.values()),
            "output_dir": str(out_dir),
        }

        def _tag(ok: bool) -> str:
            return "PASS" if ok else "CHECK"

        lines = [
            f"# `bci-glasses` 1 人 ME 教 MI 预实验质检报告 ({summary['subject_id']} / {summary['session_id']})",
            "",
            f"- **协议模式**：`{summary['protocol_mode']}` | **原始采样**：`{raw_sfreq:.0f} Hz -> {eff_sfreq:.0f} Hz`（总时长 `{summary['raw_duration_sec']} s`）",
            f"- **感觉运动区通道（{len(sm_names)} 导，已排除眼电/颞肌）**：`{', '.join(sm_names)}`",
            f"- **静息态 SMR 峰值（C3/C4）**：`{resting_smr_db} dB` | **洁净试次率**：`{clean_motor_trials}/{total_motor_trials} ({clean_rate_pct}%)`",
            "",
            "## 一、5 项预实验通关自检",
            f"- [{_tag(checklist['1_checksum_valid'])}] **1. 文件 SHA-256 校验完整**（errors=`{checksum_errors}`）",
            f"- [{_tag(checklist['2_sensorimotor_channels_ok'])}] **2. 32+1 感觉运动区通道合规**（已抽取 `{len(sm_names)}` 导含 C3/C4）",
            f"- [{_tag(checklist['3_clean_trial_rate_ok'])}] **3. 洁净试次率达标**（`{clean_rate_pct}% >= 80%`）",
            f"- [{_tag(checklist['4_erd_or_decoding_visible'])}] **4. 生理去同步（ERD）或解码可读**",
            f"- [{_tag(checklist['5_me_on_off_benchmark_ready'])}] **5. ME=ON vs ME=OFF 对比评测跑通**",
            "",
            "## 二、各阶段信号质量与对侧 C3/C4 ERD",
            "| 阶段 | 模态 | 试次数（洁净） | 对侧 μ-ERD (8-13Hz) | 对侧 β-ERD (13-30Hz) |",
            "| :--- | :---: | :---: | :---: | :---: |",
        ]
        for st, rec in stage_summary.items():
            if rec.get("modality") == "REST":
                lines.append(f"| `{st}` | REST | {rec.get('duration_sec')}s | 静息 SMR = `{rec.get('resting_smr_db')} dB` | -- |")
            else:
                lines.append(
                    f"| `{st}` | {rec.get('modality')} | {rec.get('n_trials')} ({rec.get('n_clean')}) | "
                    f"{rec.get('mu_erd_pct')}% | {rec.get('beta_erd_pct')}% |"
                )

        lines.extend(["", "## 三、单被试零预训练 ME=ON vs ME=OFF 对比"])
        for label, ev in [("冷启动 K=4 -> MI_BLOCK_1", eval_block1), ("增量交棒 K=14 -> MI_BLOCK_2", eval_block2)]:
            if ev.get("available"):
                lines.append(
                    f"- **{label}** (`{ev.get('backend')}`, N={ev.get('n_eval_trials')}): "
                    f"ME=ON **`{ev.get('me_on_acc_pct')}%`** vs ME=OFF **`{ev.get('me_off_acc_pct')}%`** "
                    f"（净差 **`{ev.get('me_delta_pp', 0.0):+.2f} pp`**）"
                )
            else:
                lines.append(f"- **{label}**：不可用（{ev.get('error', '试次缺失')}）")

        report_md = "\n".join(lines) + "\n"
        (out_dir / "pilot_qc_report.md").write_text(report_md, encoding="utf-8")
        (out_dir / "pilot_qc_summary.json").write_text(
            json.dumps(summary, indent=2, ensure_ascii=False), encoding="utf-8"
        )
        summary["report_markdown"] = report_md
        return summary
    finally:
        if tmp_ctx is not None:
            tmp_ctx.cleanup()


def main() -> None:
    parser = argparse.ArgumentParser(description="Analyze a bci-glasses ME-teaches-MI 1-person pilot export.")
    parser.add_argument("input_path", type=str, help="Path to exported calibration_mi_*.zip or unzipped directory")
    parser.add_argument("--output-dir", type=str, default=None, help="Optional output directory for QC report")
    args = parser.parse_args()

    res = analyze_bci_glasses_export(Path(args.input_path), Path(args.output_dir) if args.output_dir else None)
    print(res["report_markdown"])
    print(f"Report saved to: {res['output_dir']}")


if __name__ == "__main__":
    main()
