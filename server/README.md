# Server Deteksi Linux (port dari Android)

Memindahkan deteksi AI dari aplikasi Android ke server Linux, memakai
model yang sama persis: `third_party/onnx/yolo11_bayi.onnx`
(input `[1,3,640,640]`, output `[1,5,8400]`).

## Jalan

```sh
# Debian/Ubuntu:
sudo apt install python3-onnxruntime python3-numpy python3-pil
python3 server/detect.py --serve 8000
# tes:
curl --data-binary @snapshot.jpg http://localhost:8000/detect
curl http://localhost:8000/health
```

Mode CLI sekali jalan juga ada: `python3 server/detect.py frame.jpg`.

Catatan: paket Debian kadang mencetak noise `Schema error: Trying to
register...` di stderr saat ONNX Runtime dimuat — tidak apa-apa, atau
jalankan dengan `2>/dev/null`.

## Protokol jembatan HP → server (tahap berikutnya di Android)

1. HP tetap login FunSDK + capture snapshot seperti sekarang.
2. JPG dikirim ke server: `POST /detect` dengan body JPEG.
3. Server membalas JSON: perhatian `detections[].x1..y2` (koordinat piksel
   gambar asli) dan `infer_ms`:
   ```json
   {"detections":[{"label":"person","conf":0.83,"x1":..,"y1":..,"x2":..,"y2":..}],
    "image":{"w":1920,"h":1080},"infer_ms":123}
   ```
4. HP menggambar kotak dari balasan itu dan/atau mengeksekusi PTZ
   (`DevPTZControl`) berdasarkan target terpilih.

Transport antar-lokasi yang disarankan: Tailscale/WireGuard
(server tidak perlu diekspos ke internet publik). Alternatif di lokasi
kamera: tarik RTSP lokal ke server mini di sana (lihat
`docs/AI-RESEARCH.md` §7 butir 5) — detektor ini tidak berubah, hanya
sumber framenya.
