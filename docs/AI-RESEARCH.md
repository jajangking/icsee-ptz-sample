# Riset Model AI & Fitur Deteksi — Monitor Bayi (Kontrol CCTV)

Ringkasan eksplorasi internet (Desember 2026) untuk upgrade deteksi
di aplikasi ini. Konteks: kamera XiongMai GK7201V300 di Ciamis,
dipantau dari Bekasi; bayi umur 1 tahun (merangkak/berjalan, sering
kelewat dari detektor bawaan kamera).

## 1. Dari mana delay berasal (pipeline sekarang)

Deteksi di HP berjalan dari snapshot, bukan frame langsung:

```
kamera (12 fps) -> cloud relay XM -> MediaSnapImage (SDK retry
~100 ms/frame-ready) -> decode JPEG 1920x1080 -> resize 640
-> inferensi YOLO11n-seg int8 (CPU) -> publish kotak
```

- Inferensi adalah komponen terbesar yang bisa dikendalikan
  (ratusan ms di CPU HP kelas ini untuk input 640).
- Grab sekarang tiap 300 ms + single-flight; inferensi jalan di
  executor 1 thread — bila inferensi lebih lambat dari kedatangan
  frame, frame menumpuk di antrian dan kotak makin basi.
  Mitigasi termurah: **buang frame lama dari antrian** (hanya
  proses yang terbaru).
- Delay relay cloud (~200–500 ms) adalah lantai yang tidak bisa
  diturunkan selama jalur FunSDK/cloud dipakai. Jalur RTSP lokal
  akan jauh lebih rendah, tapi hanya mungkin dalam satu jaringan
  lokal dengan kamera.

## 2. Kandidat model deteksi orang (TFLite, jalan di HP)

| Model | Input | Ukuran int8 | mAP COCO | Latency acuan | Output |_status di proyek ini_ |
|---|---|---|---|---|---|---|
| EfficientDet-Lite0 | 320² | 4,4 MB | 25,7 | ±37 ms (Pixel 4, 4 thread) | box+cls+num | Dipakai sebelumnya; skor orang di scene IR malam sering 0,2–0,4 → threshold harus rendah → false positive |
| EfficientDet-Lite1 | 384² | 5,8 MB | 30,6 | ±49 ms | sama | File .tflite publik langsung sulit (TFHub 404 untuk handle ini) |
| EfficientDet-Lite2 | 448² | 7,2 MB | 34,0 | ±69 ms | sama | Sama seperti Lite1 soal ketersediaan file |
| **YOLO11n-seg (EdgeFirst)** | 640² | 3,2 MB | deteksi ±39,5 (kelas deteksi) | CPU ONNX ±56 ms (Ultralytics); int8 Android bervariasi 30–150 ms per perangkat | box+cls+coeff+proto (raw) / varian end2end | **Dipakai sekarang** |
| YOLO11n (deteksi saja) | 640² | ±5–6 MB | 39,5 | int8 Android ±27–90 ms (berbagai benchmark) | end2end `(1,300,6)` bila export `nms=True`, atau raw `(1,84,8400)` | Perlu export sendiri via Ultralytics; post-processing end2end justru lebih simpel |
| **NanoDet-Plus-m** | 416² | **1,2 MB** | 30,4 | **19,8 ms** ARM CPU (4×A76, ncnn) | box+cls (raw anchor-free) | Paling cepat di kelasnya; file resmi berupa checkpoint PyTorch/ONNX — perlu konversi ke TFLite |
| NanoDet-Plus-m-1.5x | 416² | 2,3 MB | 34,1 | 25,5 ms ARM CPU | sama | Akurasi mendekati YOLO11n, tetap jauh lebih cepat |
| MediaPipe Object Detector | 320² | ±5 MB (task bundle) | berbasis EfficientDet-Lite2 | GPU delegate kencang | via MediaPipe Tasks API | Butuh runtime MediaPipe (vendor AAR + .so sendiri), bukan TFLite polos |

Catatan lisensi penting: bobot YOLO (Ultralytics) berlisensi
**AGPL-3.0** — aman untuk pemakaian pribadi/riset, tapi distribusi
atau komersial wajib patuh AGPL. EfficientDet (TensorFlow) dan
NanoDet berlisensi permisif (Apache/MIT).

## 3. Kandidat model pose bayi (lapisan kedua)

| Model | Ukuran | Latency | Output |
|---|---|---|---|
| MoveNet Lightning int8 | 2,9 MB | ±52 ms CPU Pixel 5 | 17 keypoint COCO, 1 orang |
| MoveNet Thunder int8 | 7,1 MB | ±100 ms CPU Pixel 5 | sama, lebih akurat |
| MediaPipe BlazePose (Lite/Full) | 3 / 6 MB (task bundle) | 20–53 ms GPU | 33 landmark 3D + detector terintegrasi |

Kegunaan untuk bayi 1 tahun: klasifikasi posisi dari keypoint
(telungkup, merangkak, duduk, berdiri) → alert spesifik seperti
“bayi berdiri di crib” (risiko jatuh) — sesuatu yang tidak bisa
dilakukan detektor kotak. MoveNet bisa jalan langsung dengan
TFLite Interpreter yang sudah dipakai; BlazePose butuh runtime
MediaPipe.

## 4. Teknik anti-lag & stabilisasi (yang terbukti di literatur/proyek)

- **GPU delegate (TFLite)**: di banyak HP 2–4× lebih cepat dari
  CPU untuk CNN int8/float16, tapi hasilnya tidak konsisten —
  pada model kecil yang memory-bound, CPU bisa sama cepat atau
  lebih cepat. Wajib diukur di perangkat target, jangan diasumsikan.
- **NNAPI / MediaTek Neuron delegate**: untuk CNN int8 kecil di
  MediaTek bisa membantu, tapi cakupan op-nya tidak lengkap dan
  di beberapa kasus lebih lambat dari CPU. Perlu fallback otomatis.
- **XNNPACK**: aktif secara bawaan di TFLite CPU modern untuk
  op yang didukung; pastikan tidak dimatikan.
- **Drop frame basi**: proses hanya snapshot terbaru; frame yang
  sudah basi dibuang, bukan diproses berurutan.
- **Input lebih kecil**: 640→512→416 memangkas biaya kuadratik;
  NanoDet dirancang di 416 dengan akurasi tetap kompetitif.
- **Tracking perantara (SORT/ByteTrack/OC-SORT)**: Kalman filter
  memprediksi posisi antar-frame deteksi jarang; ByteTrack
  memakai deteksi skor-rendah sebagai asosiasi tahap dua;
  OC-SORT memakai momentum observasi — membuat kotak tidak
  kedip/hilang saat deteksi sesaat kelewat, dan mengikuti
  pergerakan lebih rapat daripada deteksi mentah per snapshot.
  Di pipeline kita (snapshot ~1–2 fps efektif) ini setara dengan
  smoothing + coast + prediksi yang sudah dipasang, dengan
  Kalman sebagai bentuk lebih formalnya.
- **Score-history filtering ala Frigate**: kotak dianggap sah
  hanya bila skor median beberapa frame terakhir melewati
  threshold — menekan false positive sesaat tanpa menaikkan
  threshold per-frame.

## 5. Dataset & model khusus bayi

Tidak ditemukan model `.tflite` bayi siap pakai yang publik.
Yang ada adalah **dataset untuk fine-tuning**:

- **Roboflow Universe**: “KidSentry Master Dataset” (keselamatan
  anak), “Infant Pose Estimation” (~700 gambar), dataset bayi
  telentang proyek SIDS (700 gambar, anotasi 17 keypoint).
  Format YOLO/COCO; training bisa di Roboflow (tier gratis),
  export ke TFLite int8 tersedia.
- **SyRIP** (riset): 400 gambar bayi asli + 504 sintetis untuk
  pose bayi telentang/merangkak/duduk.
- **NYCU Infant Pose Estimation** (GitHub): 238 video / 6.965
  frame bayi teranotasi, format Keras/PyTorch.
- **Jalur paling sesuai domain**: kumpulkan frame dari kamera
  ini sendiri (siang berwarna + IR malam, bayi berbagai pose),
  labeli, lalu fine-tune YOLO11n. Hasilnya spesifik untuk
  sudut pandang dan kondisi cahaya kamera ini, mengalahkan
  model generik di kasus bayi telentang dari atas.

Batasan fisik yang jujur: bayi tertutup selimut atau tidur
dalam gelap total tidak terdeteksi model visual mana pun;
untuk itu domain solusinya adalah audio (tangis) — bukan
kamera.

## 6. Fitur canggih acuan (Frigate) vs kondisi kita

| Fitur Frigate | Di aplikasi kita |
|---|---|
| Zona polygon + required zones | Zona persegi (gambar langsung di video) — polygon belum |
| Motion mask + object filter mask | Masking di luar zona (visual) + filter zona; mask gerak terpisah belum |
| Autotracking PTZ + kalibrasi kecepatan motor + return-to-preset | Tracking PD derivasi dari deteksi HP; kalibrasi & return preset belum |
| Score-history threshold (median) | Smoothing EMA + konfirmasi 2 frame (ekuivalen ringan) |
| Snapshot/event saat masuk zona | Belum (snapshot manual saja) |
| Review/alert terpisah per zona | Belum |

## 7. Rekomendasi bertahap untuk proyek ini

1. **Tuning pipeline (tanpa ganti model):** GPU delegate dengan
   fallback CPU otomatis, buang frame basi dari antrian,
   aktifkan XNNPACK secara eksplisit, ukur latency per tahap
   dari log. Target: delay kotak <0,7 dtk.
2. **Ganti model ke NanoDet-Plus-m-1.5x 416 int8** (atau
   YOLO11n deteksi 512 end2end): inferensi puluhan ms,
   kotak stabil; post-processing ditulis ulang mengikuti
   format masing-masing.
3. **Lapisan pose MoveNet Lightning:** alert posisi bayi
   (berdiri/telungkup) di atas deteksi orang yang ada.
4. **Fine-tune dataset bayi** (Roboflow / frame kamera sendiri)
   bila recall bayi telentang masih kurang.
5. **Server lokal (Frigate) di lokasi kamera** untuk 24/7
   sejati — butuh verifikasi RTSP/ONVIF kamera; akses jarak
   jauh lewat VPN (Tailscale), bukan expose port.

## 8. Fine-tune YOLO11n-bayi v1 (dikerjakan, Desember 2026)

Dipilih user langsung fine-tune (bukan generik saja). Dataset lokal
di host (tidak di-commit ke repo karena berisi frame ruangan):
64 frame dari snapshot kamera ini sendiri (150 frame ditarik,
disubsample) + 12 frame video bayi + 2 frame scene, pre-label
YOLO11n generik lalu dikoreksi manual per frame (buang box
boneka/tirai/foto, tambah bayi yang lolos, pecah box gabungan):
83 box `person`, 9 frame kosong sebagai negatif.

Training: YOLO11n pretrained, imgsz 512, freeze backbone 10 layer,
batch 8, CPU. Early stopping epoch 37, best epoch 22.
Val held-out (10 frame, 9 instance): P 0,742 / R 1,0 /
mAP50 0,935 / mAP50-95 0,732. Export ONNX 640 (opset 12),
output 1 kelas `[1,5,8400]`, letterbox di aplikasi.

Di HP (Dimensity 700, ORT 4 thread, FP32 @640): inferensi
103–143 ms. Skor bayi di perangkat: berdiri 0,83–0,89,
merangkak 0,63 (bandingkan NanoDet lama 0,4–0,5);
boneka sepeda/tirai/foto tidak lagi mencapai ambang tampil.
Sisa masalah v1: kadang muncul box gabungan dua orang
(umumnya tertahan dedupe/containment di publish).

## Sumber

- Ultralytics YOLO11 docs & benchmarks —
  https://docs.ultralytics.com/models/yolo11
- NanoDet-Plus (RangiLyu) — https://github.com/RangiLyu/nanodet
- Google AI Edge: EfficientDet-Lite0/1/2 benchmark —
  https://developers.google.com/edge/litert/libraries/modify/object_detection
- Google AI Edge: Pose Landmarker (BlazePose) —
  https://developers.google.com/edge/mediapipe/solutions/vision/pose_landmarker
- TensorFlow: Pose Estimation dengan MoveNet —
  https://www.tensorflow.org/lite/examples/pose_estimation/overview
- EdgeFirst YOLO11-seg model zoo —
  https://huggingface.co/EdgeFirst/yolo11-seg
- Frigate: Zones, Masks, Autotracking, Object Filters —
  https://docs.frigate.video/configuration/zones ·
  https://docs.frigate.video/configuration/masks ·
  https://docs.frigate.video/configuration/autotracking
- Roboflow Universe (dataset bayi) —
  https://universe.roboflow.com/kidsentry/kidsentry_master_dataset/dataset/2 ·
  https://universe.roboflow.com/sids-project-3gvel/infant-pose-dataset-6xa2n
- SyRIP / Infant Pose Learning with Small Data —
  https://arxiv.org/abs/2010.06100
- ByteTrack / OC-SORT (tracking) —
  https://arxiv.org/abs/2203.14360 ·
  https://roboflow.com/blog/sort-vs-deepsort-vs-bytetrack-vs-oc-sort
