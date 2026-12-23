#!/usr/bin/env python3
"""
Server deteksi Linux — port dari deteksi AI di MainActivity.java (Android).

Model yang sama persis: third_party/onnx/yolo11_bayi.onnx
(input [1,3,640,640] float, output [1,5,8400] = cx,cy,w,h,conf 1 kelas,
koordinat di bidang letterbox 640).

Pakai:
  # sekali jalan (CLI):
  python3 detect.py path/to/snapshot.jpg [--conf 0.35]

  # mode server (jembatan HP -> server, lihat README server):
  python3 detect.py --serve 8000
  curl --data-binary @snapshot.jpg http://localhost:8000/detect
  curl http://localhost:8000/health

Dependensi Linux: python3-onnxruntime python3-numpy python3-pil
(Debian/Ubuntu) atau pip: onnxruntime pillow numpy.
Noise "Schema error: Trying to register..." di stderr adalah bug cosmetic
paket Debian (libonnx + onnxruntime sama-sama register schema) — abaikan,
atau jalankan dengan 2>/dev/null.
"""
import argparse
import io
import json
import sys
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import numpy as np
from PIL import Image

MODEL_DEFAULT = Path(__file__).resolve().parent.parent / "third_party" / "onnx" / "yolo11_bayi.onnx"
IMG_SIZE = 640
PAD_VALUE = 114


class Detector:
    def __init__(self, model_path: str, conf: float = 0.35, iou: float = 0.45):
        import onnxruntime as ort

        providers = [p for p in ort.get_available_providers()
                     if p in ("XnnpackExecutionProvider", "CPUExecutionProvider")]
        so = ort.SessionOptions()
        so.intra_op_num_threads = 4
        so.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
        self.session = ort.InferenceSession(model_path, sess_options=so, providers=providers)
        self.input_name = self.session.get_inputs()[0].name
        self.conf = conf
        self.iou = iou
        self.last_infer_ms = 0.0

    def detect_bytes(self, data: bytes) -> dict:
        img = Image.open(io.BytesIO(data)).convert("RGB")
        return self.detect_image(img)

    def detect_image(self, img: Image.Image) -> dict:
        w0, h0 = img.size
        scale = min(IMG_SIZE / w0, IMG_SIZE / h0)
        nw, nh = max(1, round(w0 * scale)), max(1, round(h0 * scale))
        resized = img.resize((nw, nh), Image.BILINEAR)
        canvas = Image.new("RGB", (IMG_SIZE, IMG_SIZE), (PAD_VALUE,) * 3)
        pad_x, pad_y = (IMG_SIZE - nw) // 2, (IMG_SIZE - nh) // 2
        canvas.paste(resized, (pad_x, pad_y))

        arr = np.asarray(canvas, dtype=np.float32) / 255.0
        arr = arr.transpose(2, 0, 1)[None, :, :, :]

        t0 = time.time()
        out = self.session.run(None, {self.input_name: arr})[0]
        self.last_infer_ms = (time.time() - t0) * 1000.0

        pred = out[0].T  # [8400, 5] cx,cy,w,h,conf (koordinat letterbox 640)
        dets = []
        for cx, cy, bw, bh, conf in pred:
            if conf < self.conf:
                continue
            x1 = (cx - bw / 2 - pad_x) / scale
            y1 = (cy - bh / 2 - pad_y) / scale
            x2 = (cx + bw / 2 - pad_x) / scale
            y2 = (cy + bh / 2 - pad_y) / scale
            dets.append({
                "label": "person",
                "conf": round(float(conf), 4),
                "x1": round(float(np.clip(x1, 0, w0)), 1),
                "y1": round(float(np.clip(y1, 0, h0)), 1),
                "x2": round(float(np.clip(x2, 0, w0)), 1),
                "y2": round(float(np.clip(y2, 0, h0)), 1),
            })

        # NMS greedy per IoU (1 kelas)
        def iou(a, b):
            ix1, iy1 = max(a["x1"], b["x1"]), max(a["y1"], b["y1"])
            ix2, iy2 = min(a["x2"], b["x2"]), min(a["y2"], b["y2"])
            inter = max(0.0, ix2 - ix1) * max(0.0, iy2 - iy1)
            area_a = (a["x2"] - a["x1"]) * (a["y2"] - a["y1"])
            area_b = (b["x2"] - b["x1"]) * (b["y2"] - b["y1"])
            return inter / max(1e-9, area_a + area_b - inter)

        dets.sort(key=lambda d: -d["conf"])
        kept = []
        for d in dets:
            if all(iou(d, k) <= self.iou for k in kept):
                kept.append(d)

        return {
            "detections": kept,
            "image": {"w": w0, "h": h0},
            "infer_ms": round(self.last_infer_ms, 1),
        }


def main():
    ap = argparse.ArgumentParser(description="YOLO11-bayi detector server (Linux port)")
    ap.add_argument("image", nargs="?", help="file JPG untuk mode CLI")
    ap.add_argument("--model", default=str(MODEL_DEFAULT))
    ap.add_argument("--conf", type=float, default=0.35)
    ap.add_argument("--serve", type=int, metavar="PORT", help="jalankan HTTP server")
    args = ap.parse_args()

    det = Detector(args.model, conf=args.conf)

    if args.serve:
        class Handler(BaseHTTPRequestHandler):
            def log_message(self, fmt, *a):  # diamkan log bawaan (tetap ke stderr bila perlu)
                sys.stderr.write("detect-server: %s\n" % (fmt % a))

            def _json(self, code, obj):
                body = json.dumps(obj).encode()
                self.send_response(code)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def do_GET(self):
                if self.path == "/health":
                    self._json(200, {"ok": True, "model": Path(args.model).name,
                                     "last_infer_ms": round(det.last_infer_ms, 1)})
                else:
                    self._json(404, {"error": "not found (POST /detect)"})

            def do_POST(self):
                if self.path != "/detect":
                    self._json(404, {"error": "not found"})
                    return
                n = int(self.headers.get("Content-Length", "0"))
                data = self.rfile.read(n) if n > 0 else b""
                try:
                    self._json(200, det.detect_bytes(data))
                except Exception as e:  # gambar rusak dsb.
                    self._json(400, {"error": str(e)})

        srv = ThreadingHTTPServer(("0.0.0.0", args.serve), Handler)
        print(f"detect-server listening on :{args.serve}  model={args.model}", flush=True)
        srv.serve_forever()
    elif args.image:
        result = det.detect_bytes(Path(args.image).read_bytes())
        print(json.dumps(result, indent=2))
    else:
        ap.print_help()
        sys.exit(2)


if __name__ == "__main__":
    main()
