"""合成多频率 SSVEP 测试流（用于验证多目标界面：看哪个闪块，其他闪块消失）。

输出与 Neuracle Recorder/DataService 兼容的 TCP 流：
  - 1000 Hz，Float32 小端，sample-major，每包 40 点
  - 8 EEG + 1 Event（共 9 通道），event 恒为 0

模拟内容：
  - 每个目标阶段，8 个 EEG 通道叠加该目标频率的 SSVEP（+2/3 次谐波）；
  - REST 阶段只有 1/f 噪声；
  - 默认序列：REST 5 s → 目标 0（20 s）→ REST 3 s → 目标 1（20 s）→ … 循环；
  - 同时写 groundtruth JSONL（状态/目标/频率/时间戳），便于和 App 日志核对。

用法：
  python replay_synthetic_multifreq.py [--port 8712] [--frequencies "8.5714,10,12,15"]
        [--target-seconds 20] [--rest-seconds 3] [--groundtruth synthetic_multifreq_gt.jsonl]
"""

import argparse
import json
import math
import random
import socket
import struct
import time

SAMPLE_RATE = 1000
PACKET_SAMPLES = 40
EEG_CHANNELS = 8
EVENT_CHANNELS = 1
TOTAL_CHANNELS = EEG_CHANNELS + EVENT_CHANNELS


def now_ms():
    return int(time.time() * 1000)


class MultiFreqEeg:
    def __init__(self, frequencies, target_seconds, rest_seconds, initial_rest,
                 ssvep_uv, noise_uv, gt_path, eeg_channels):
        self.frequencies = frequencies
        self.target_seconds = target_seconds
        self.rest_seconds = rest_seconds
        self.initial_rest = initial_rest
        self.ssvep_uv = ssvep_uv
        self.noise_uv = noise_uv
        self.gt_path = gt_path
        self.eeg_channels = eeg_channels
        self.ar = 0.995
        self.rng = random.Random(20261205)
        self.noise_state = [0.0] * eeg_channels
        self.sample_index = 0
        self.started = None
        self.state = None
        self.target = None
        self.segment_start = 0.0
        self.segment_index = -1  # -1 = initial rest
        if eeg_channels == 32:
            # EEGCap32-V7 顺序：PO3(27) PO4(28) Oz(29) O1(30) O2(31) 强响应，其余通道弱一些。
            self.channel_gain = [0.18] * 32
            for index in (27, 28, 29, 30, 31):
                self.channel_gain[index] = 1.0
        else:
            self.channel_gain = [1.0] * eeg_channels

    def reset(self):
        self.rng = random.Random(20261205)
        self.noise_state = [0.0] * self.eeg_channels
        self.sample_index = 0
        self.started = time.perf_counter()
        self.state = None
        self.target = None
        self.segment_start = 0.0
        self.segment_index = -1

    def _schedule(self, elapsed):
        """返回 (state, target_index, segment_start_elapsed)。"""
        cursor = 0.0
        # 初始 REST
        if elapsed < self.initial_rest:
            return "REST", None, 0.0
        cursor = self.initial_rest
        k = 0
        while True:
            if elapsed < cursor + self.target_seconds:
                return "TARGET", k % len(self.frequencies), cursor
            cursor += self.target_seconds
            if elapsed < cursor + self.rest_seconds:
                return "REST", None, cursor
            cursor += self.rest_seconds
            k += 1

    def log_transition(self, state, target):
        line = {
            "wall_time_ms": now_ms(),
            "sample_index": self.sample_index,
            "state": state,
            "target": target,
            "hz": self.frequencies[target] if target is not None else None,
        }
        with open(self.gt_path, "a", encoding="utf-8") as f:
            f.write(json.dumps(line, ensure_ascii=False) + "\n")
        print("[GT] %s target=%s hz=%s sample=%d" % (state, target, line["hz"], self.sample_index), flush=True)

    def next_packet(self):
        if self.started is None:
            self.reset()
        elapsed = time.perf_counter() - self.started
        state, target, segment_start = self._schedule(elapsed)
        if state != self.state or target != self.target:
            self.state = state
            self.target = target
            if self.gt_path:
                self.log_transition(state, target)

        payload = bytearray(PACKET_SAMPLES * (self.eeg_channels + 1) * 4)
        offset = 0
        sqrt_term = math.sqrt(1.0 - self.ar * self.ar)
        base_t = self.sample_index / SAMPLE_RATE
        hz = self.frequencies[target] if target is not None else 0.0
        for _ in range(PACKET_SAMPLES):
            t = base_t
            for channel in range(self.eeg_channels):
                noise = self.ar * self.noise_state[channel] + sqrt_term * self.rng.gauss(0.0, 1.0)
                self.noise_state[channel] = noise
                value = noise * self.noise_uv
                if state == "TARGET":
                    gain = self.channel_gain[channel] * self.ssvep_uv
                    value += gain * math.sin(2 * math.pi * hz * t)
                    value += 0.30 * gain * math.sin(2 * math.pi * 2 * hz * t)
                    value += 0.15 * gain * math.sin(2 * math.pi * 3 * hz * t)
                struct.pack_into("<f", payload, offset, float(value))
                offset += 4
            struct.pack_into("<f", payload, offset, 0.0)
            offset += 4
            self.sample_index += 1
            base_t = self.sample_index / SAMPLE_RATE
        return state, bytes(payload)


def serve(args):
    frequencies = [float(x) for x in args.frequencies.split(",") if x.strip()]
    eeg = MultiFreqEeg(
        frequencies=frequencies,
        target_seconds=args.target_seconds,
        rest_seconds=args.rest_seconds,
        initial_rest=args.initial_rest,
        ssvep_uv=args.ssvep_uv,
        noise_uv=args.noise_uv,
        gt_path=args.groundtruth,
        eeg_channels=args.channels,
    )
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as server:
        server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        server.bind(("0.0.0.0", args.port))
        server.listen(2)
        print("multi-frequency SSVEP replay listening on 0.0.0.0:%d" % args.port, flush=True)
        print("frequencies=%s  channels=%d+event1  target=%.0fs rest=%.0fs initial_rest=%.0fs ssvep=%.1f uV noise=%.1f uV" % (
            frequencies, args.channels, args.target_seconds, args.rest_seconds, args.initial_rest,
            args.ssvep_uv, args.noise_uv),
            flush=True)
        while True:
            conn, addr = server.accept()
            print("client connected: %s" % (addr,), flush=True)
            with conn:
                try:
                    conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                    eeg.reset()
                    next_send = time.perf_counter()
                    while True:
                        _, packet = eeg.next_packet()
                        conn.sendall(packet)
                        next_send += PACKET_SAMPLES / SAMPLE_RATE
                        delay = next_send - time.perf_counter()
                        if delay > 0:
                            time.sleep(delay)
                        elif delay < -1.0:
                            next_send = time.perf_counter()
                except (BrokenPipeError, ConnectionResetError, OSError) as exc:
                    print("client disconnected: %s" % (exc,), flush=True)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--port", type=int, default=8712)
    parser.add_argument("--frequencies", default="8.5714,10,12,15")
    parser.add_argument("--target-seconds", type=float, default=20.0)
    parser.add_argument("--rest-seconds", type=float, default=3.0)
    parser.add_argument("--initial-rest", type=float, default=5.0)
    parser.add_argument("--ssvep-uv", type=float, default=8.0)
    parser.add_argument("--noise-uv", type=float, default=6.0)
    parser.add_argument("--groundtruth", default="synthetic_multifreq_gt.jsonl")
    parser.add_argument("--channels", type=int, choices=(8, 32), default=8,
                        help="8 = SSVEP-8 montage（8+1），32 = EEGCap32-V7（32+1）")
    args = parser.parse_args()
    serve(args)


if __name__ == "__main__":
    main()
