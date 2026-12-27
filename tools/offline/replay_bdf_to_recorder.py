"""把保存的原始实验数据（Recorder BDF）回放成 App 可接收的实时 TCP 流。

用途：没有放大器/Recorder 时，用**原来实验记录的真实脑电**测试 App
（多目标选择、单目标触发等），而不只是合成数据。

输入：Neuracle Recorder 保存的 data.bdf（32 通道 / 1000 Hz / 24-bit）。
输出：TCP 0.0.0.0:8712，Float32 小端、sample-major、每包 40 点：
  - --montage 8  : 8 EEG + 1 event（SSVEP-8，App 的 8+1 档案用）
     输出通道 1/2/5/6/7 = BDF 的设备通道 27/28/29/30/31（PO3/PO4/Oz/O1/O2）
  - --montage 32 : 32 EEG + 1 event（EEGCap32-V7，App 的 32+1 档案用）

依赖：仅 Python 3 标准库。

用法：
  python replay_bdf_to_recorder.py "data.bdf" --montage 8 --port 8712 --loop
  python replay_bdf_to_recorder.py "data.bdf" --montage 32 --loop
"""

import argparse
import socket
import struct
import sys
import time

FS = 1000.0
PACKET_SAMPLES = 40
BDF_FIELDS = [("label", 16), ("transducer", 80), ("phys_dim", 8), ("phys_min", 8),
              ("phys_max", 8), ("dig_min", 8), ("dig_max", 8), ("filter", 80),
              ("samples", 8), ("reserved", 32)]

# BDF（EEGCap32-V7）中的枕区通道索引：PO3, PO4, Oz, O1, O2
BDF_OCCIPITAL = {27: "PO3", 28: "PO4", 29: "Oz", 30: "O1", 31: "O2"}


def parse_header(path):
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

    return {
        "header_bytes": header_bytes,
        "n_records": n_records,
        "n_signals": n_signals,
        "samples": [int(x) for x in field("samples", 8)],
        "phys_min": [float(x) for x in field("phys_min", 8)],
        "phys_max": [float(x) for x in field("phys_max", 8)],
        "dig_min": [float(x) for x in field("dig_min", 8)],
        "dig_max": [float(x) for x in field("dig_max", 8)],
    }


def load_bdf_channels(path, wanted_indices):
    """读取 BDF 中指定通道，返回 {bdf_index: [float,...]}（µV）。"""
    info = parse_header(path)
    rec_bytes = sum(info["samples"]) * 3
    wanted = set(wanted_indices)
    channels = {i: [] for i in wanted_indices}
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
                vals = []
                for k in range(0, len(seg), 3):
                    raw = seg[k] | (seg[k + 1] << 8) | (seg[k + 2] << 16)
                    if raw & 0x800000:
                        raw -= 0x1000000
                    vals.append(raw * scale)
                channels[ci].extend(vals)
    return {i: v for i, v in channels.items() if v}


class BdfReplay:
    def __init__(self, bdf_path, montage, packet_samples, loop, start_seconds):
        self.path = bdf_path
        self.montage = montage
        self.packet_samples = packet_samples
        self.loop = loop
        self.start_seconds = max(0.0, start_seconds)
        if montage == 8:
            self.wanted = [27, 28, 29, 30, 31]
            self.out_channels = 9
            # 输出 EEG 通道索引 -> BDF 通道；其余输出通道填 0
            self.out_map = {1: 27, 2: 28, 5: 29, 6: 30, 7: 31}
        else:
            self.wanted = list(range(32))
            self.out_channels = 33
            self.out_map = {i: i for i in range(32)}
        print("读取 BDF：%s" % bdf_path, flush=True)
        self.channels = load_bdf_channels(bdf_path, self.wanted)
        if not self.channels:
            raise SystemExit("没有读到 BDF 通道")
        n = min(len(v) for v in self.channels.values())
        self.total_samples = n
        self.duration = n / FS
        print("通道 %d，时长 %.1f s，输出 %d 通道（%s）" % (
            len(self.wanted), self.duration, self.out_channels,
            "8+1" if montage == 8 else "32+1"), flush=True)

    def packet_bytes(self, start_sample):
        # sample-major: 每个采样点依次写 out_channels 个 float32
        buf = bytearray(self.packet_samples * self.out_channels * 4)
        offset = 0
        for s in range(self.packet_samples):
            idx = start_sample + s
            if idx >= self.total_samples:
                idx = idx % self.total_samples if self.loop else self.total_samples - 1
            for out_ch in range(self.out_channels):
                value = 0.0
                bdf_ch = self.out_map.get(out_ch)
                if bdf_ch is not None and bdf_ch in self.channels:
                    value = self.channels[bdf_ch][idx]
                struct.pack_into("<f", buf, offset, float(value))
                offset += 4
        return bytes(buf)


def serve(args):
    replay = BdfReplay(args.bdf, args.montage, args.packet_samples, args.loop, args.start)
    start_sample = int(replay.start_seconds * FS)
    if start_sample >= replay.total_samples:
        raise SystemExit("--start 超出记录时长")

    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as server:
        server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        server.bind(("0.0.0.0", args.port))
        server.listen(2)
        print("BDF 回放监听 0.0.0.0:%d（App 连接 10.0.2.2:%d）" % (args.port, args.port), flush=True)
        while True:
            conn, addr = server.accept()
            print("客户端已连接：%s" % (addr,), flush=True)
            with conn:
                conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                sample = start_sample
                next_send = time.perf_counter()
                try:
                    while True:
                        conn.sendall(replay.packet_bytes(sample))
                        sample += args.packet_samples
                        if sample >= replay.total_samples:
                            if args.loop:
                                sample = start_sample
                            else:
                                print("回放结束", flush=True)
                                break
                        next_send += args.packet_samples / FS
                        delay = next_send - time.perf_counter()
                        if delay > 0:
                            time.sleep(delay)
                        elif delay < -1.0:
                            next_send = time.perf_counter()
                except (BrokenPipeError, ConnectionResetError, OSError) as exc:
                    print("客户端断开：%s" % (exc,), flush=True)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("bdf", help="Recorder 保存的 data.bdf 路径")
    parser.add_argument("--montage", type=int, choices=(8, 32), default=8,
                        help="8 = 8+1（SSVEP-8 档案）；32 = 32+1（EEGCap32-V7 档案）")
    parser.add_argument("--port", type=int, default=8712)
    parser.add_argument("--packet-samples", type=int, default=40)
    parser.add_argument("--start", type=float, default=0.0, help="从第几秒开始回放")
    parser.add_argument("--loop", action="store_true", help="循环回放")
    serve(parser.parse_args())


if __name__ == "__main__":
    main()
