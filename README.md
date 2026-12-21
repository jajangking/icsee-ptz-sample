# iCSee PTZ Sample (FunSDK)

Sampel Android minimal yang memakai SDK vendor iCSee/XiongMai (`com.lib.FunSDK`
+ `libFunSDK.so`) untuk: login akun XM (tersimpan otomatis), terima gambar
kamera, gerakkan PTZ, snapshot JPG, dan record MP4 — dari device Android
yang sama dengan aplikasi iCSee aslinya, hasil reverse engineering APK
`com.xm.csee` v7.8.9_G. Laporan lengkap prosesnya ada di
[`docs/REVERSE-ENGINEERING-REPORT.md`](docs/REVERSE-ENGINEERING-REPORT.md).

> Riset/pembelajaran untuk kamera **milik sendiri**. Binary vendor
> (APK iCSee, `libFunSDK.so`, dll) **tidak** disertakan di repo ini —
> sediakan lokal dari instalasi iCSee milikmu (lihat Prasyarat).

## Status

Berjalan di device (Infinix X6855, Android 16):

- Login akun XM berhasil; token tersimpan via `SysGetCurLoginParams()`
  (bukan password!) dan auto-login saat aplikasi dibuka lagi.
- PTZ bergerak (`DevPTZControl`, speed 1 = paling pelan, ada tombol STOP).
- Live streaming asli lewat GL drawer native SDK
  (`CYUVDrawer`/`GLSurfaceView20`, 12 fps stream utama 1920×1080).
  Kunci yang sempat membuat layar hitam berlapis: urutan
  `SetIntAttr(10015,1)` tepat setelah `MediaRealPlayEx`
  (log native `View visual[bDrawView:1]`), mode render `WHEN_DIRTY`
  bawaan view (native memanggil `ReDraw()` per frame), dan
  `setZOrderOnTop(true)` agar surface GL tidak tertutup window
  background tema opaque. Detail di laporan RE §14 iterasi v8.
- Snapshot JPG dan Record MP4 tersimpan di
  `Android/data/sample.ptzsample/files/icsee-sample/`.

## Prasyarat build

Tidak pakai Gradle. Yang dibutuhkan:

- `javac` (JDK 21), `d8`, `aapt2`, `apksigner` — di device riset ini dari
  paket Termux `d8`/Android SDK (`platforms/android-36/android.jar`).
- File hasil ekstraksi iCSee milikmu sendiri di layout berikut
  (path bisa dioverride lewat env `ICSEE_DIR` / `ANDROID_JAR`):
  - `$ICSEE_DIR/apk/base.apk` (+ split `arm64.apk`) — sumber dex, assets, `.so`
  - `$ICSEE_DIR/dex_extract/classes*.dex`
  - `$ICSEE_DIR/native/arm64/lib/arm64-v8a/{libFunSDK,libvrsoft,libfisheye}.so`
- `src/sample/ptzsample/CloudConfig.java` — salin dari
  `CloudConfig.java.example`. Sekarang hanya fallback: nilai utama
  diturunkan runtime persis `g3.f` iCSee 7.9.5 — baca asset
  `banner_res/ic_banner_main.png`, dekripsi via
  `FunSDK.hello("com.xm.csee","79531","",payload)` → JSON
  `cnAndroid.appKey/appSecret` (bundel `build.sh` menyertakan asset itu).
  File ini sengaja di-gitignore.

## Build & install

```sh
cp src/sample/ptzsample/CloudConfig.java.example src/sample/ptzsample/CloudConfig.java
# edit CloudConfig.java dengan nilai dari ekstraksimu
./build.sh
adb install -r build/ptz-sample.apk
adb shell am start -n sample.ptzsample/.MainActivity
```

`build.sh` menyusun: stub API (`src/stub/`, hanya compile-time) → compile
sampel (`src/sample/`, `--release 17`) → `d8` → `aapt2 link` manifest+assets →
gabung dex asli iCSee (`classes.dex`… runtut mengikuti jumlah di
`$ICSEE_DIR/dex_extract`) + dex sampel sebagai nomor berikutnya (loader
berhenti di nomor DEX yang hilang) + 3 `.so` → sign key debug lokal.

## Cara pakai

1. Pertama kali: isi username/password XM → **LOGIN AKUN XM**.
2. Buka aplikasi berikutnya: auto-login dari token tersimpan, SN terisi.
3. **PLAY LIVE** sekali → gambar kamera muncul.
4. Tahan tombol arah/Zoom/Focus untuk PTZ; lepas = berhenti; **■ STOP PTZ**
   untuk stop eksplisit.
5. **SNAPSHOT JPG** / **RECORD MP4** untuk menyimpan hasil.

Semua event SDK di-log ke UI dan ke
`Android/data/sample.ptzsample/files/icsee-sample/sample.log`.

## Struktur

```
src/sample/ptzsample/   App.java (init FunSDK), MainActivity.java (UI + semua panggilan SDK)
src/stub/               stub compile-time com.lib/com.basic/com.video.opengl
AndroidManifest.xml
build.sh
docs/                   laporan reverse engineering (manifest, FunSDK JNI, init, PTZ, debug log)
```
