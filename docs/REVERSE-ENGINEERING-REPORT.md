# Bongkar iCSee — `com.xm.csee`

Hasil pull dari device via ADB (`192.168.1.28:37413`, Infinix X6855), bukan download Play Store.
Dikerjakan di folder `/root/icsee/`. JADX full (27.177 class) **dihentikan di 55%**
(25.108 file Java, 140 MB) karena terlalu berat — server sempat restart/FC.
Lanjut pakai decompile targeted per-class (heap dibatasi), itu ringan dan terbukti jalan.

## 1. Identitas APK

| Item | Nilai |
|---|---|
| Package | `com.xm.csee` (label: iCSee) |
| Version | `7.8.9_G` (versionCode 78931) |
| minSdk / targetSdk / compileSdk | 24 / 37 / 36 |
| Signer (V3) | `CN=XWorld`, SHA-256 `63e81de1f66a2fc7e9a9f4efdf75519954c3a0c7b71beedb9fafd1ef03866c3c` |
| Application class | `com.mobile.main.MyApplication` |
| Launcher | `com.xworld.activity.welcome.view.WelcomePageActivity` |
| Split | base 86 MB + arm64 54 MB + xxhdpi 14 MB (+ in/ms kecil), total ter-pull 153 MB |
| DEX | 8 file (`classes.dex` … `classes8.dex`) |
| Native libs (arm64) | 15 `.so` |

## 2. Peta DEX (class yang benar-benar didefinisikan per DEX)

Dihitung dengan parser DEX sendiri (bukan tebakan dari strings):

| DEX | Class | Isi utama |
|---|---:|---|
| classes.dex | 10.117 | SDK pihak ketiga |
| classes2.dex | 9.348 | SDK pihak ketiga |
| classes3.dex | 14.058 | SDK pihak ketiga |
| classes4.dex | 8.517 | **`com.lib` 713 class (FunSDK wrapper) + `com.mobile.main.MyApplication`** |
| classes5.dex | 5.428 | pendukung |
| classes6.dex | 9.917 | **`com.xworld` 5.831 class — semua UI: Welcome/MainActivity/Login/Monitor`** |
| classes7.dex | 13.160 | SDK pihak ketiga |
| classes8.dex | 3.274 | pendukung |

Artinya: kerja RE yang relevan cukup fokus ke **classes4 (native bridge)** dan
**classes6 (UI/logika app)**. DEX lain dominan SDK iklan/analytics.

## 3. Arsitektur

```
WelcomePageActivity (launcher, banyak deep-link)
  -> LoginPageActivity / MainActivity
       -> MonitorActivity (live view), PlayBackActivity, CloudPlayBackActivity
       -> AddDeviceActivity / SnAddDevActivity / AP onboarding WiFi printer/kamera
       -> DevSetting* (alarm, storage, PTZ preset, doorlock, IDR intercom)
  -> MyApplication.onCreate()
       -> FunSDK (Java, classes4) --JNI--> libFunSDK.so (34 MB, inti)
                                      \---> libvrsoft.so, libfisheye.so
```

- Package app sendiri: `com.xworld.*` (UI), `com.xm.*` (device/IDR/eventlog),
  `com.mobile.main.MyApplication`, `com.lib.*` (FunSDK SDK vendor XiongMai/JFTech).
- Sub-package `com.xworld` terbanyak: `activity.account` (192 ref),
  `devset.idr` (153), `activity.monitor` (140), `activity.playback` (122),
  `activity.localset` (101), `activity.adddevice` (97).
- Manifest hasil merge SDK: **330 activity, 23 service, 16 receiver, 17 provider**.

## 4. `MyApplication.onCreate()` — alur init (dari `targeted/myapp/.../MyApplication.java`)

1. `MultiDex.install()`, `registerActivityLifecycleCallbacks`, RxJava error handler custom.
2. `A()` → `MyNetworkMonitor` aktif, `DecoderManaer.SetEnableSDKInHardDec` (pref `device_decoding`),
   `CookieSyncManager.createInstance`.
3. `w()` → `FunSDK.InitLanguage(assets, "language/<files>")`.
4. `u()` → bikin `SInitParam { nAppType=5, nSource="xmshop", language=... }`, lalu:
   - `FunSDK.Init(0, param)` atau `InitExV2(..., p2pDns, 8765)` kalau country punya `p2pDns`,
   - `FunSDK.SysInitNet("", 0)`,
   - `FunSDK.XMCloundPlatformInit(...)`.
5. `x()` → `PathManager` menentukan semua path internal/eksternal (video, foto, log, cache),
   lalu `v()`:
   - `SetFunStrAttr`/`SetFunIntAttr` ke native: path cfg/record/photo,
   - `SetP2PDataEncryptEnable(pref "P2P_Data_Encrypt_Enable_new", default 1)`,
   - `SysInitUserAgentInfo("<device>_iCSee_<model>_<...>_<sdkVersion>")`,
   - `LogInit(..., "<logpath>/log.txt")`, max log 10 MB (`SetLogFileMaxLen(10485760)`),
   - `net_ip_Encrypt_Enable_new` (default 1) → `SetFunIntAttr(16, ...)`.
6. `S()` → auto-login: ambil `accessToken`/`refreshToken`/`logintype` dari `AutoLoginManager`,
   kirim JSON `at_basic_info` ke `FunSDK.SysInitBasicInfo(...)`.
7. `B()` → init SDK pihak ketiga: Facebook SDK, **Google MobileAds**, Universal Image Loader,
   `EventLogManager` (`com.xm.eventtrack...`), dan —
   `WebView.setWebContentsDebuggingEnabled(true)` setelah delay 3000 ms.
8. `y()` → event log global attribute: app, appKey, versionCode `78931`.

## 5. Native: `libFunSDK.so` (jantungnya app)

- 34 MB, AArch64, **stripped** (tidak ada symtab) — tapi dynsym JNI tetap ekspor:
  **703 symbol `Java_*`**, dikelompokkan:
  `FunSDK` 470, `Mps` 45, `AS` (AlarmService) 25, `AP` (AudioProcess) 16,
  `ClientMessage` 11, `cloud` 10, `media` 9, `BluetoothClient` 6, `DevSDK` 6, `WebRtcAudio` 6, `CS` 5.
- Java side `com/lib/FunSDK.java` (1.692 baris, dari classes4.dex): **489 method `native`**,
  load berurutan `vrsoft` → `fisheye` → `FunSDK` (atau `FunSDK_VIoT` kalau `BUILD_VIOT`).
  Banyak method dilengkapi anotasi `@FunSDKAnnotation` berbahasa Mandarin yang mendokumentasikan
  msg-id protokolnya (mis. `DEV_CONTROL_AV_TALK = 5559`) — ini gold mine untuk RE protokol XM.
- Crypto di native (dari nama JNI): AES-128 ECB/CBC PKCS5/7, `DecDevInfo`, `DecQRCodeDevInfo`
  (parse QR pairing kamera), `BleEncrypt/BleDecrypt/DecBleToken` (pairing Bluetooth),
  `DataEnc/DataDec` (cloud drive), `DecHttpData`.
- **FFmpeg statis tertanam** (config string bocor utuh): encoder `libx264/libx265/libfdk_aac/mjpeg/png/aac`,
  decoder `h264/hevc/mpeg4/mjpeg/aac/mp3`, protokol `http/https/rtmp/tcp/hls/crypto`,
  plus `--enable-gpl --enable-nonfree --enable-jni --enable-mediacodec`.
- Path source build bocor di strings: `/Users/yuanxiaotian/builds/t2_kD6Gj7/0/client-sdk/funsdk/FunSDK/...`
  (AlarmService.cpp, CloudStorageTalker.cpp, Decoder/FFMPEGDec.cpp, dll).
- IP/port hardcoded: `192.168.10.1:34567` (port DVR/XM klasik), `172.16.10.1:9001` (AP config),
  `224.2.127.254` (multicast pencarian device LAN), `255.255.255.255` broadcast.
- `NEEDED`: `libvrsoft`, `libGLESv3`, `libEGL`, `libOpenSLES`, `libmediandk`, `libandroid`, `liblog`, `libc/m/dl`.

Native lain (15 total): `libmlkitcommonpipeline` 11 MB (ML Kit barcode/object),
`libbarhopper_v3` 4,8 MB (barcode), `libvrsoft` 1,2 MB (render VR/fisheye),
`libyuv` (chromium libyuv), `libTargetTrack`, `libnms`, `libfisheye`,
sisanya kecil-kecil punya SDK iklan Pangle (`libpglarmor`, `libtobEmbedPagEncrypt`, dll).

## 6. Manifest & permission

- `android:allowBackup=true`, `usesCleartextTraffic=true`, `largeHeap=true`,
  `extractNativeLibs=false`, `preserveLegacyExternalStorage=true`.
- Permission sensitif: `CAMERA`, `RECORD_AUDIO`, `ACCESS_FINE_LOCATION`,
  `BLUETOOTH_SCAN/CONNECT/ADVERTISE`, `NEARBY_WIFI_DEVICES`, `CHANGE_WIFI_STATE`,
  `OVERRIDE_WIFI_CONFIG`, `CHANGE_WIFI_MULTICAST_STATE` (cari kamera di LAN),
  `SYSTEM_ALERT_WINDOW`, `WRITE_SETTINGS`, `POST_NOTIFICATIONS`, `READ_CALENDAR` (!),
  `FOREGROUND_SERVICE_REMOTE_MESSAGING`, `AD_ID` + ad-services.
- Feature flag di meta-data, mis: `SUPPORT_GOOGLE_AD=true`, `SUPPORT_START_UP_AD=true`,
  `SUPPORT_INTERSTITIAL_AD=true`, `SUPPORT_CLOUD_SERVER=true`, `SUPPORT_GOOGLE_LOGIN/FACEBOOK/WECHAT/LINE=true`,
  `DEVICE_SHARE_ENABLE=true`, `STREAM_TYPE_IN_LAN="Main"`.
  Ada sejumlah app-key/ID SDK pihak ketiga tertanam langsung di meta-data manifest.
- Deep-link exported di `WelcomePageActivity`: scheme `znn://goods:8888/personal.html`,
  `icsee.boss.jftech.com`, `icsee-jf-general-back`, `xgscheme://com.xm.csee/notify_detail` (push),
  VIEW/SEND file+http(s). `ThirdServiceActivity` exported + AutoVerify:
  `https://aisvr-new.bcloud365.net/link-account` dan `/iCSee-alexa` (linking Alexa/Google Assistant).

## 7. Network endpoint (dari strings DEX, 344 URL — lengkap di `urls.txt`)

Domain vendor inti:
`jftechws.com` (`api`, `ais`, `ams`, `caps`, `jvss`, `dsc-node`, `rs`),
`xmcsrv.net/com` (`boss2`, `logsvr`, `pairing`, `tts`, `fdbs`, `statics`, `appbook`),
`bcloud365.net` (`aisvr-new`, `aisvr-google`, `jfdrive:5636`, `rds`), `xmeye.net`
(`app`, `live`, `d`, `promotion`, `privacy`), `xm030.com`, `jftechsoft.com` (`boss-api`, `boss` sr-ota).

SDK iklan/analytics yang ikut ter-merge (ini yang bikin DEX bengkak):
Pangle/ByteDance (`snssdk.com`, `pangle.io`), Mintegral/mBridge, Yandex, Vungle,
BIGO, TopOn/AnyThink (`secmtp`), AppMetrica, Umeng, Mob ShareSDK, Google Ads/Firebase.
Config ad-network ada di `assets/network_debug_*.json`.

## 8. Assets menarik

89 entry. Yang relevan buat RE:
- `assets/key/qrkey.txt` + `assets/key/sdkkey.txt` — key pairing QR/SDK (base64-like, 24 & 28 byte).
- `assets/geo_global_ca.cer` — CA bundle custom.
- `assets/language/*.txt` + `assets/country/*.txt` — dipakai `FunSDK.InitLanguage`.
- `assets/mlkit_barcode_models/*.tflite`, `mlkit_odt_localizer/*` — model scan QR/DT.
- `assets/dic`, `assets/img/*.json` (animasi Lottie tutorial pairing), `assets/supplierconfig.json` (push vendor), `assets/ShareSDK.xml` (template ShareSDK).

## 9. Catatan keamanan (temuan, bukan vonis)

1. `WebView.setWebContentsDebuggingEnabled(true)` di build release (`MyApplication.B()`) —
   WebView app bisa di-debug siapa pun yang punya akses ADB/device saat app jalan.
2. Token login (`accessToken`/`refreshToken`) di-log ke logcat di `MyApplication.S()`
   (tag `dzc111111`) dengan `u.d(...)` — token bocor ke log/device yang ter-root/diambil.
3. `usesCleartextTraffic=true` global + `network_security_config` base-config cleartext,
   dengan domain-config khusus domain ads (`*.snssdk.com` dsb) yang trust user CA.
4. `allowBackup=true` — data app (termasuk token) bisa ikut backup ADB.
5. permission `READ_CALENDAR` tidak jelas relevansinya untuk app kamera — kemungkinan sisa merge SDK.
6. Permukaan serangan luas dari SDK iklan pihak ketiga (banyak provider/service exported milik SDK).

## 10. File hasil kerja di `/root/icsee/`

```
apk/            base.apk + split arm64/xxhdpi/in/ms (asli dari device)
dex_extract/    classes*.dex hasil unzip base.apk
native/         lib/arm64-v8a/*.so hasil unzip split arm64
jadx-out/       decompile parsial: 25.108 file .java (55%, berhenti saat server restart)
targeted/       decompile per-class: MyApplication, WelcomePageActivity, MainActivity,
                LoginPageActivity, MonitorActivity (18.913 baris)
jadx/           JADX 1.5.3 lokal
manifest_tree.txt, urls.txt, dex_classes.txt
```

## 11. Hasil targeted decompile lanjutan (classes6)

File di `/root/icsee/targeted/`:
`com_xworld_activity_welcome_view_WelcomePageActivity` (1.150 baris),
`com_xworld_MainActivity` (1.539), `com_xworld_activity_account_LoginPageActivity` (2.278),
`com_xworld_activity_monitor_view_MonitorActivity` (18.913, selesai dengan 1 error decompile).

- **WelcomePageActivity**: gate auto-login `AutoLoginManager.u()` (+ `Q0()`),
  splash ad `initAd/startAdShow` → `AdvertisementActivity`, parse push/alarm
  (`PushMsgBean`: sn, alarmID, alarmEvent, alarmTime, alarmMsg) dari intent extras/query,
  deep-link `icsee.boss.jftech.com://` dan `icsee-jf-general-back://`, ada jalur ke `SnAddDevActivity`.
- **MainActivity**: host fragment `DeviceFragment`, `MessageCenterFragment`,
  `SquareLiveFragment`, `LocalSettingFragment`, cloud (`H5CloudServerFragment` +
  `LocalCloudServerFragment`); logout = `FunSDK.SysLogout` + `FunSDK.XMVideoLogout`
  + bersihkan `AutoLoginManager`.
- **LoginPageActivity**: MVP + `LoginByOtherWay` (Google `gg`/FB `fb`/WeChat `wx` 5, LINE 8,
  phone 9 — mapping di `MyApplication.p()`), `loginByXMAccount`/`loginByLocal`,
  `FunSDK.MyInitNetSDK()` saat network restore, WebView agreement/privacy, permission CAMERA untuk scan.
- **MonitorActivity**: 18.913 baris — 1 activity raksasa untuk multi-window live/playback,
  PTZ, fisheye panoramik, gun-ball linkage, talk, record/snapshot, multi-channel.
  Listener PTZ: `PtzView.onPtzDirection(i, z)` → `zb()` → `MonitorBottomFragment.onPtzDirection()`
  → `PtzControlCmdManager.c()` (singleton, `release()` saat destroy).
  Record live: file `.mp4` dari player per-window (`U1()`/`S1(path)`, folder tanggal via `MyApplication.t(devId)`).

## 12. Apakah PTZ + hasil gambar bisa dipakai lagi? (kelayakan pakai-ulang)

**Bisa.** Bukan sekadar bisa dimodif di app ini — `FunSDK` memang SDK vendor yang
dipakai OEM untuk ditanam ke app lain (`nSource="xmshop"`, app-type 5). Jalur-jalurnya:

### PTZ

- Inti: `FunSDK.DevPTZControl(hUser, devId, channel, controlType, param..., seq)`
  (`com/lib/FunSDK.java:357`), hasil async lewat msg `DEV_PTZ_CONTROL = 5105` (`EUIMSG`).
- Konstanta lengkap di `SDKCONST.PTZ_ControlType` / `EPTZCMD`:
  `TILT_UP=0, TILT_DOWN=1, PAN_LEFT=2, PAN_RIGHT=3, PAN_LEFTTOP=4, PAN_LEFTDOWN=5,
  PAN_RIGTHTOP=6, PAN_RIGTHDOWN=7, ZOOM_OUT=8, ZOOM_IN=9, FOCUS_NEAR=10, FOCUS_FAR=11,
  IRIS_OPEN/CLOSE=12/13`, preset `EXTPTZ_POINT_SET_CONTROL=17 / MOVE=19 / DEL=18`,
  cruise `STARTPANCRUISE=20`, line-scan `STARTLINESCAN=24`, borders 22/23, `FASTGOTO=31`,
  lampu `LAMP_ON/OFF=15/16`.
- Tap-to-locate (klik gambar → kamera noleh, khas gun-ball): JSON `OPPtzLocate`
  via `FunSDK.DevCmdGeneral(hUser, devId, 3032, "OPPtzLocate", ..., timeout 8000)` — dipakai di 3 tempat di MonitorActivity.
- Syarat: device memang support — app mengecek
  `FunSDK.GetDevAbility(devId, "OtherFunction/SupportPTZDirectionHorizontalControl")`,
  `...VerticalControl...`, `SupportGunBallTwoSensorPtzLocate`, dan bean `PtzAbility`/`ChannelSystemFunction.SUPPORT_PTZ_DIRECTION_CONTROL`.
  Kamera fixed tanpa PTZ tidak akan merespons (bukan masalah kode, masalah hardware/firmware).

### Hasil gambar / video

- Live view: `FunSDK.MediaRealPlayEx(hUser, devId, channel, streamType, sharedLink, surfaceView, seq)`
  (atau `MediaRealPlay`/`MediaRtspPlay` untuk URL RTSP).
- Snapshot: `FunSDK.MediaSnapImage(playerHandle, path, param)` dan
  `FunSDK.SnapImageSuperResolution(...)` (untuk fisheye/dual-lens).
- Record: `FunSDK.MediaStartRecord(player, path, param)` / `MediaStopRecord`,
  atau `FunSDK.DevSaveRealTimeStream(...)`, `StartStorePlayingMediaData(player, json)` (msg 5560/5561).
  Hasilnya file lokal (app iCSee menyimpannya sebagai `.mp4` + foto di folder per-device/tanggal `PathManager`) —
  **file ini langsung bisa dipakai di luar app** (di PC, diedit, diupload) tanpa proses khusus.
- Playback rekaman device/cloud: `MediaLocRecordPlay`, `MediaNetRecordPlay(ByTime)`,
  `MediaCloudRecordPlay(V2)`, download `MediaCloudRecordDownload(V2)`.

### Batasan jujurnya

1. **Stream default iCSee bukan RTSP polos.** Live view lewat tunnel P2P/cloud di dalam
   `libFunSDK.so` (inilah yang didemux FFmpeg statis di dalam .so). Tidak ada URL
   `rtsp://...` yang diekspos UI untuk dibuka di VLC — kecuali firmware device
   mengaktifkan RTSP/ONVIF sendiri, yang bisa dimainkan lewat `MediaRtspPlay`/player biasa.
   > Untuk "hasil gambarnya" tetap aman: pakai snapshot/record SDK → file jpg/mp4.
2. **Butuh kredensial device/akun**: inisialisasi seperti `MyApplication.u()`
   (`FunSDK.Init`/`InitExV2` dengan `p2pDns:8765`, `SysInitNet`, `SysInitBasicInfo` token akun)
   dan/atau `FunSDK.DevLogin(hUser, devId, user, password)`. Tanpa itu PTZ/stream ditolak device/cloud.
3. **Reuse .so jauh lebih cepat daripada tulis ulang protokol XM dari nol.**
   Protokol tunnel-nya ada di native (stripped); implementasi Python murni (DVRIP/XMeye)
   adalah proyek riset tersendiri yang besar dan belum terbukti dari APK ini.
4. Lisensi: `FunSDK` adalah SDK vendor untuk integrasi OEM — wajar dipakai untuk
   kamera sendiri/riset personal; mendistribusikan ulang .so sebagai produk lain
   adalah ranah lisensi vendor (XiongMai/JFTech), bukan ranah teknis.

### Gambaran pemakaian ke depan (paling realistis)

- **Jangka pendek (tanpa coding berat)**: pakai iCSee untuk PTZ/snapshot/record seperti biasa,
  lalu hasil jpg/mp4 di folder app diambil lewat ADB/`PathManager` — langsung bisa dipakai.
  Ini sudah jalan hari ini.
- **Menengah**: app kecil sendiri yang menanam `classes4` (`com.lib`) + 3 `.so`
  (`FunSDK`, `vrsoft`, `fisheye`, arm64) lalu memanggil `MediaRealPlayEx` +
  `DevPTZControl` + `MediaSnapImage`/`MediaStartRecord` untuk otomasi
  (timelapse, screenshot berkala, patrol preset PTZ, deteksi dari frame snapshot).
- **Panjang/ambisius**: balik `libFunSDK.so` di Ghidra untuk memahami tunnel XM,
  atau cek apakah firmware kamera membuka RTSP/ONVIF — kalau iya, PTZ tetap lewat
  SDK/protokol vendor, tapi gambar bisa diambil player generik.

## 13. Langkah lanjut yang disarankan (ringan, satu per satu)

1. Decompile targeted `PtzControlCmdManager` + `MonitorBottomFragment` (classes6)
   untuk melihat persis argumen `DevPTZControl` per arah, dan `DevPtzAbilityManager` untuk capability check.
2. Telusuri onboarding AP/WiFi: `AddDeviceActivity`, `SnAddDevActivity`,
   `SearchDevApActivity`, `APConfigNetWorkTip` + `FunSDK.DecQRCodeDevInfo` / `BleDecrypt`.
3. Native: `nm -D` sudah dipetakan; lanjut `objdump`/`readelf` per fungsi JNI di `libFunSDK.so`
   atau Ghidra bila perlu balik ke C.
4. Kalau mau patch/repack: `apktool` decode `base.apk` + split arm64, edit smali, rebuild,
   sign pakai key sendiri (signer asli `CN=XWorld` tidak bisa ditiru).

## 14. Sampel PTZ + gambar (`/root/icsee-sample/`)

APK sampel standalone **sudah dibangun dan terinstall** di device:
`sample.ptzsample` ("PTZ Sampel iCSee"), 38 MB, signed key sendiri.
Sumber: `src/sample/ptzsample/{App,MainActivity}.java`, build tanpa Gradle
(`javac` android-36 + `d8` + `aapt2` + `apksigner`, lihat `build.sh`).
APK sampel = manifest sendiri + `classes9.dex` (kode sampel) + 8 dex asli iCSee
(`classes.dex`…`classes8.dex`) + `libFunSDK.so`/`libvrsoft.so`/`libfisheye.so`
+ assets `language/` & `key/`. Stub di `src/stub/` hanya untuk compile-time.

Alur sampel (persis dari decompile):
`App` init (`SetApplication`, `InitLanguage`, `Init` appType 5/xmshop, `SysInitNet`, `MyInitNetSDK`)
→ `SysGetDevList(hUser, G.ToURLString(user), pwd, 0)` (hasil msg 5000)
→ `MediaRealPlayEx(hUser, devId, 0, 0, false, surfaceView, 0)` ke `SurfaceView` sendiri
→ PTZ tahan-tekan `DevPTZControl(...)` (type dari `SDKCONST.PTZ_ControlType`, speed 4 horizontal / 2 vertikal)
→ `MediaSnapImage(player, jpg, 0)`, `MediaStartRecord/MediaStopRecord(player, mp4)`.
Semua event SDK di-log ke UI + file `Android/data/sample.ptzsample/files/icsee-sample/sample.log`.

Verifikasi runtime di device (2026-12-21): install sukses, activity foreground,
`FunSDK.Init ret=0`, `FunSDK version=compiletime=2026-07-21&number=v1.8.3b`, `GetId -> hUser=1`,
tidak crash. Login/Play/PTZ/snapshot **belum teruji** — menunggu pemilik akun mencoba
di aplikasi (kredensial diketik di device, tidak lewat chat), lalu log+file hasil
bisa ditarik via ADB untuk iterasi berikutnya.

**Iterasi v2 (setelah login v1 gagal `arg1=-100000` = `EE_ERROR`)**:
v1 melewatkan init app asli. Ditambahkan dari `MyApplication.x()/v()`,
`PathManager`, `o3.f.D()`, `AreaCodeUtils.initLanguage()`:
path attr 2/3/9/10 (CONFIG/TEMP/UPDATE/USER_PWD_DB), int attr 22/26/45/44/16
(termasuk `LOGIN_SUP_RSA_ENC`), `XMCloundPlatformInit("xmeye", appKey, appSecret, 2)`
dari konstanta Base64 `o3.f.D(0..3)`, `SysInitBasicInfo` JSON region/country
= locale (`ID`) + `SysSetLoginCountryCode(0,"ID",0)`, `LogInit` + `SetLogFileMaxLen`,
thread `SysInitVerificationCodeSize("6")`, retry login kode
`-99988/-99993/-99987` seq<2 ala `D4.c`. Semua return init v2 terverifikasi `ret=0`
di `sample.log` device. Login ulang dengan akun pemilik masih menunggu percobaan user;
hipotesis lanjutan bila masih `-100000`: ambil region server ID via
`SysGetPhoneSupportAreaCodeAndUrl` (msg 5206) lalu `InitExV2` dengan `p2pDns` dari `RegionBean`.

**Iterasi v3 (gambar hitam)**: login v2 ternyata berhasil (msg 5000/5093 sukses),
tapi sampel salah mengisi Device SN dari `mc.str` (string user-info) sehingga
`MediaRealPlayEx` dipanggil dengan serial yang salah — log native:
`RealPlay[...] LoginErr:-11307, process:login`, status device `Offline`,
PTZ async `5105 arg1=-11307`, ability `-11306`. SN benar ada di `pData`
struct device (msg 5093) dan di nama file
`CSee/.ConfigPath/XConfigFiles/.<SN>_dev_info_modification_record.txt`.
Parser sampel diperbaiki: hanya dari `pData` (prioritas pola 16-hex,
fallback nama file config SDK), tidak lagi dari `mc.str`; `startPlay`
sekarang me-reset handle lama (`MediaStop`) supaya koreksi SN bisa Play ulang.
v3 terinstall + jalan (`Init ret=0`); menunggu user login ulang lalu Play.

**Iterasi v4 (FC saat gambar pertama)**: dengan SN benar, stream SDK masuk
(`1920x1080`, msg statistik 5508) tapi proses mati ~2 detik kemudian.
Tombstone DropBox: `signal 11 (SIGSEGV)` di
`libFunSDK.so CYUVDrawer::DeliverFrame(int,int)` → JNI `CallVoidMethod`
→ `art::InvokeVirtualOrInterfaceWithVarArgs`. Akar masalah: window object
untuk `MediaRealPlayEx` bukan `SurfaceView` polos — native drawer memanggil
method Java `RegisterNativeObject(long)` pada view. App asli memakai
`com.video.opengl.GLSurfaceView20` (classes5, `PlayVideoWnd.q()` jalur
`GENERAL_VIDEO`: `new GLSurfaceView20(context)`, constructor-nya
`init(false,0,0)` memasang renderer sendiri), yang punya
`RegisterNativeObject(long)`/`DeRegisterNativeObject()`.
`SurfaceView` polos tidak punya method itu → methodID invalid → ART segfault.
Perbaikan v4: sampel memakai `GLSurfaceView20` asli (stub compile-time,
impl dari dex iCSee), video dikeluarkan dari `ScrollView` (surface GL
tidak boleh ikut scroll/auto-scroll log), `android:largeHeap=true`,
log statistik frame di-throttle. v4 terinstall + launch tanpa crash;
menunggu user login ulang + Play untuk verifikasi render.

**Iterasi v5 (hitam tapi tidak FC)**: v4 membuktikan stream+decode+GL jalan
(`bits`, `1920x1080`, `CreateOpenGLNativeStatic`, `SetupTextures(1920,1080)`),
PTZ sukses (`5105 arg1=0`, `Ret:100`), proses hidup — tapi kotak video hitam.
Yang kurang: urutan bind-view app asli sesudah `MediaRealPlayEx` —
`MediaSetPlayView(handle, view, 0)`, `MediaSetPlayViewAttr` fullscreen
`{"play_view":{"coord_vertices":{0,1,1,0},"render_enable":true}}`
(rumus `XMMediaPlayer.E()` + callsite Monitor `h1(0,1,1,0,true)`),
`SetIntAttr(10020=hUser)`, `SetIntAttr(10015=1)`, `SetIntAttr(10012=100)`
(`a7.b` x2/y2). Tanpa itu drawer tidak menggambar. Ditambahkan di v5
(terinstall + launch OK); menunggu user login+Play sekali untuk verifikasi.

**Verifikasi v5 di device**: `MediaSetPlayView/Attr` + semua `SetIntAttr` `ret=0`,
stream tetap masuk, PTZ sukses, proses hidup — tapi tampilan masih hitam.
Snapshot via `MediaSnapImage` terbukti berisi gambar kamera asli
(390 KB, `1920x1080`), jadi decode sehat; masalah murni di jalur tampil GL.
Log native v5: `CreateOpenGLNativeStatic`, `SetupTextures(1920,1080)`,
`UpdateTextureCoordinates` fullscreen — GL jalan, gambar tidak tampil.

**v6**: (1) simpan-login ala `AutoLoginManager` — sesudah login sukses disimpan
`FunSDK.SysGetCurLoginParams()` (format `accessToken=..&&refreshToken=..` per
`AutoLoginManager.w()`) ke SharedPreferences privat (tanpa password plaintext,
nilai token tidak di-log); start berikutnya `SysInitBasicInfo(at_basic_info)`
+ `SysInitLocal(CSFile.db)` + `SysGetDevList("","",0)` (pola
`MyApplication.S()` + `D4.c.r()`), `SysLogout` saat destroy dihapus.
(2) Display: `RENDERMODE_CONTINUOUSLY` + forward `glView.onResume()/onPause()`
dari Activity (GLSurfaceView standar; app asli WHEN_DIRTY + `ReDraw()` native).
Menunggu build/install selesai lalu user login manual sekali di v6
(penyimpanan token aktif sesudahnya) + Play untuk verifikasi gambar.

**v7 — BERHASIL (terverifikasi di device, 2026-12-21 19:27)**:
- Auto-login dari token tersimpan jalan tanpa password:
  `SysInitBasicInfo` + `SysInitLocal(CSFile.db)` + `SysGetDevList("","")`
  → msg 5000 sukses, params tersimpan ulang, SN terisi dari pData.
- Gambar tampil lewat jalur snapshot: `MediaSnapImage` di-poll tiap 800 ms,
  callback msg 5507 (`str`=path jpg) → decode Bitmap → `ImageView`
  di atas `GLSurfaceView20`. Screenshot device menunjukkan gambar kamera
  live `1920x1080` dengan timestamp berjalan. GL drawer native SDK
  (CYUVDrawer/RenderOpenGles20) tidak kunjung menggambar di jalur ini
  walau decode+texture setup OK — jalur snapshot adalah jalur tampil
  yang terbukti; frame-rate tampil ~1-2 fps (bukan 12 fps stream).
- Debounce Play: tap ulang SN yang sama diabaikan (sebelumnya tiap tap
  me-reset stream `MediaStop`+RealPlay dan bikin channel occupied).
- PTZ terbukti bergerak (`5105 Ret:100`), `MediaSnapImage` manual
  menghasilkan JPG asli ~390 KB, `MediaStartRecord/StopRecord`
  menghasilkan MP4 (524 KB / 6 detik) bersamaan dengan snapPoll aktif.
Sampel memenuhi tujuan: login akun XM (tersimpan), terima gambar,
gerakkan PTZ, snapshot JPG, record MP4 — semua dari `com.lib.FunSDK`
di atas dex+`libFunSDK.so` asli iCSee.

**v8 — live GL asli BERHASIL (device TECNO LJ8k, iCSee 7.9.5_G, 2026-12-22)**:
Polling snapshot v7 diganti live streaming native. Diagnosis dilakukan
dengan membandingkan log native sampel vs app asli (`CSee/log/log.txt`
keduanya) + disassembly `libFunSDK.so` (`CYUVDrawer::render/DeliverFrame`,
`RenderOpenGles20::SetupTextures/UpdateTextures/Render`) + probe runtime
refleksi field `GLSurfaceView20` dan `glReadPixels`:
- Framebuffer GL berisi gambar yang benar (probe piksel tengah ≈ abu
  kamera, `glErr=0`), `onDrawFrame` naik +12/detik mengikuti
  `DeliverFrame` → `ReDraw()` — decode, drawer, tekstur, shader semua jalan.
- Yang hilang berlapis-lapis: (1) `SetIntAttr(10015,1)` tepat sesudah
  `MediaRealPlayEx` (log asli `View visual[bDrawView:1]`; tanpa ini
  decoder tidak menyerahkan frame ke drawer), (2) jangan pakai
  `RENDERMODE_CONTINUOUSLY` (view asli `WHEN_DIRTY`, digambar per
  `DeliverFrame`), (3) jangan `MediaSetPlayView`/`10020` di jalur live
  normal (itu pola preload `b7.b.x2`), (4) **penyebab terakhir:
  `surfaceView.setZOrderOnTop(true)`** — window tema opaque sampel
  menutupi surface GL; framebuffer benar tapi tidak terkomposit ke layar.
- Urutan final meniru log asli: `MediaRealPlayEx` →
  `SetIntAttr(10015,1)` → `SetIntAttr(10012,100)` → `MediaSetFluency(3)`;
  play dimulai setelah `surfaceChanged` (ukuran terpasang).
  Live utama 1920×1080 dan sub-stream SD keduanya tampil.
- `CloudConfig` kini diturunkan runtime mengikuti `g3.f` 7.9.5:
  asset `assets/banner_res/ic_banner_main.png` (teks Base64) dibaca
  `g3.f.u1`, didekripsi `FunSDK.hello(pkg, vc, "", payload)` →
  JSON `cnAndroid.appKey/appSecret`; sampel memakai pasangan
  `com.xm.csee`/`79531` sesuai build asal asset+.so. Fallback
  `CloudConfig.java` tetap didukung.
- `build.sh`: nomor DEX sampel kini dinamis runtut setelah DEX asli
  (7.9.5 hanya 7 DEX; `classes9` dengan celah `classes8` membuat
  `ClassNotFoundException` untuk `sample.ptzsample.App`), compile
  `--release 17`, asset `banner_res` ikut dibundel.

## 15. Bug `-11302` live mati — token device lokal basi (28 Des 2026)

**Gejala:** live tidak terbuka sama sekali. Log SDK:
`what=5501 arg1=-11302` dengan payload
`{"play_type":"real play","preview_mode":"RPS","process":"login"}`,
watchdog me-restart play tiap 12 detik selamanya. Frame terakhir
berhenti permanen (file `ai_tmp.jpg` basi berjam-jam).

**Arti kode:** menurut tabel error JFTech/FunSDK, `-11302` =
`H264_DVR_LOGIN_USER_NOEXIST` (“user tidak ada”) pada **login
level-device**, bukan error jaringan. Di dalam
`MediaRealPlayEx`, SDK login ke kamera memakai kredensial device
(end user + enc token) yang di-cache lokal, bukan password akun XM.

**Peta alur token sample (bahasa bug):**

```
Akun XM   : SysGetCurLoginParams() -> SharedPreferences "sample_login"
            (accessToken+refreshToken) -> auto-login SysGetDevList  [sehat]
Device    : USER_PWD_DB (attr 10) = files/CSee/.ConfigPath/password.txt
            + <ext>/CSee/CSFile.db (SysInitLocal)  -> cache enc-token device
Play      : SysGetDevEncToken(ret=0) -> MediaRealPlayEx
            -> login device internal -> 5501 arg1=-11302  [GAGAL di sini]
```

**Root cause terverifikasi:** cache token device lokal sample basi
kemungkinan setelah kredensial/sesi device berubah (app asli login/
play berkepanjangan, kamera reboot) dan sample berulang kali
di-`force-stop` di tengah sesi. Login cloud tetap `BERHASIL`,
`SysGetDevEncToken` tetap `ret=0`, tetapi login device di RPS
menjawab user-tidak-ada selamanya — dan watchdog memperparah dengan
mengulang play tiap 12 detik. Terbukti bukan regresi commit:
build lama `8849175` pun gagal identik; app asli sehat karena
punya DB lokal sendiri; `pm clear sample.ptzsample` + login manual
langsung menyembuhkan.

**Fix (branch `mediapipe-full`, `recoverStaleDeviceToken`):**

1. Deteksi `what=5501 && arg1==-11302` di `OnFunSDKResult`.
2. Stop watchdog/play (tidak hammering RPS), `SysLogout`.
3. Hapus `password.txt` (USER_PWD_DB) + `CSFile.db` (+wal/shm/journal).
   Token akun di SharedPreferences **dipertahankan**.
4. `tryAutoLogin()` ulang (`SysInitLocal` + `SysGetDevList`) agar
   `SysGetDevEncToken` mengambil token segar; sukses login → resume
   play otomatis. Tanpa token tersimpan → instruksi login manual.
5. Throttle 1x/2 menit; kegagalan saat cooldown hanya menghentikan
   loop play.

**Recovery manual bila tombol perlu:** `adb shell pm clear
sample.ptzsample`, buka app, login manual, Play Live.

## 16. Ganti sumber orang: deteksi `yolo11_bayi` → YOLO11n-pose (28 Des 2026)

Branch `mediapipe-full` ditinggalkan: PoseLandmarker lite
menghalusinasi skeleton penuh pada tricycle pink (kaki/bahu
mustahil secara world-landmark) dan melewatkan anak duduk
membelakang. FP tricycle juga penyakit model deteksi lama
(`yolo11_bayi.onnx`, detection-only `[1,5,8400]`): 0.49–0.58
pada tricycle tegak/jatuh di frame uji offline.

Pengganti: **YOLO11n-pose pretrained COCO** (17 keypoint,
output `[1,56,8400]`), di-export ONNX opset 12 dari bobot resmi
Ultralytics (`yolo11n-pose.pt` v8.3.0) → `third_party/onnx/yolo11n_pose.onnx`
(12MB). Validasi offline (onnxruntime host, letterbox identik
kode Android) pada 5 frame kamera nyata:

| Frame | det lama | n-pose |
|---|---|---|
| Tricycle tegak, ruangan kosong | 2 FP (0.49/0.29) | **0 det** |
| Tricycle jatuh, ruangan kosong | 1 FP (0.58) | **0 det** |
| Anak duduk membelakang + ibu | 0.87/0.97 (+1 FP) | 0.88/0.94, keypoint waras |
| Anak berdiri profil | 0.94 (+1 FP) | 0.91, vis nose rendah (profil) benar |

Integrasi di `runPersonModel`: channel dideteksi dari panjang
output eksak (`56*8400`), keypoint COCO ditempel ke kandidat
(indeks 6+), NMS/tracker tidak berubah, plus filter skeleton
terbalik (`REJgeo`: hidung jauh di bawah panggul + pergelangan
kaki di atas panggul, digerbang visibilitas ≥0.5–0.6 — orang
membungkuk/duduk tidak memenuhi). Terverifikasi live di device:
infer 290–670ms, tricycle di frame tidak dapat box, anak duduk
+ ibu dapat box benar, wajah SCRFD/ArcFace tidak berubah.
`s-pose` (39MB) diuji juga — tidak jauh lebih baik, tidak dipakai.
File lama `yolo11_bayi.onnx` tetap di repo (dipakai `server/detect.py`).

**Tampilan pose + stabilisasi box (28 Des 2026, keluhan "pose tidak
tampil, box geter"):** keypoint COCO kini digambar sebagai
skeleton cyan + titik kuning di overlay GL (dicocokkan ke box
terbit via IoU; garis hanya bila kedua ujung vis≥0.3). Sumber
geter utama ditemukan: ekstrapolasi kecepatan dihitung **dua
kali** — publish me-coast box (`vel*coast` s.d. 0.5 dtk) lalu
overlay menambah `vel*age` lagi, sehingga box overshoot lalu
snap balik tiap snapshot. Coast-bake dihapus (ekstrapolasi
tinggal di overlay, cap 0.6 dtk/±0.25), ditambah deadband
per-koordinat 0.004 di update tracker. Log BOX sesudahnya
konstan saat subjek diam; skeleton mengikuti deteksi mentah
per snapshot (~2 fps) sehingga titiknya masih bisa lompat
antar-frame saat bergerak cepat.

**Drift saat diam (lanjutan):** keluhan "diam pun box ngedrif
beberapa cm lalu balik" dilacak ke estimasi geser kamera SAD:
deadband lama 4 grid (≈0.025 frame) terlalu longgar sehingga
SAD mengunci gerakan subjek saat kamera diam, lalu warp track
+ kompensasi overlay menggeser box dan snapshot berikutnya
menariknya balik. Fix: `estimateGlobalShift` kini mengembalikan
error SAD shift-nol sebagai acuan; shift hanya diterima bila
membaik ≥15% (kamera benar berpindah) — terverifikasi: `camVel`
0,000 saat diam, tetap terdeteksi saat pan manual. Sekaligus
predict-step alpha-beta di tracker (box diprediksi pakai
kecepatan sebelum EMA, menghilangkan lag permanen saat orang
bergerak) dan clamp warp camShift ±0.06/snapshot.

**Turun ke input 512 (28 Des 2026, keluhan infer berat):**
Varian imgsz diuji offline pada 5 frame yang sama:
@416 infer host ~2× lebih cepat tetapi **anak duduk
membelakang hilang total** (skor <0.10, kasus utama di
ruangan ini); @512 mempertahankan semua kasus (anak duduk
0.68, berdiri 0.91, tricycle 0 deteksi bahkan di threshold
0.10). INT8 dynamic quantization menghasilkan op
`ConvInteger` yang tidak diimplementasikan ORT CPU
(`NOT_IMPLEMENTED` saat load) — jalur itu ditolak.
Yang dicolok: `yolo11n_pose512.onnx`. Infer device terukur
**171–197ms** (sebelumnya 290–670ms @640). Deteksi channel
di kode kini diturunkan dari rumus anchor YOLO11 terhadap
ukuran input (`(S/8)²+(S/16)²+(S/32)²`), bukan hardcode 8400
— di 512, `56×5376` juga habis dibagi 84.

**Batas deteksi anak kecil + gerbang publish (28 Des 2026):**
Uji skala offline (anak berdiri ditempel ke background kosong
di berbagai ukuran): @512 ≈ @640 sampai tinggi anak ~28%
frame (0.58 vs 0.68); di 22% keduanya ~0.42–0.50; di 17%
640=0.28 vs 512=0.07. Pembatas praktis ternyata gerbang
publish tracker (peak≥0.58 dari era model deteksi FP-tinggi),
bukan resolusi: sweep @512 pada 18 frame kamera tersimpan
menunjukkan **0 deteksi ≥0.30 pada semua frame kosong/
tricycle/sofa**, jadi gerbang dilonggarkan ke peak≥0.48 /
current≥0.38 agar anak agak jauh (mentah ~0.50) tetap terbit.
Batas bawah realistis tetap ~20% tinggi frame (≈4m di
pojok jauh ruangan ini) — di bawah itu semua model yang
diuji menyerah; sweep @640 berkala adalah opsi lanjutan
bila perlu.

## 17. Cold-start live terasa lama: watchdog salah tembak (28 Des 2026)

Timeline cold-start terukur dari logcat (3 run): proses→
`MediaRealPlayEx` hanya 0.2–0.7 dtk (init+auto-login lokal
cepat), frame pertama (snapshot 5507) +2.6–3.4 dtk setelah
play, notifikasi login-selesai 5501 +5–6 dtk. Sisi app sudah
seawal mungkin (auto-play di surfaceChanged); sisa waktu
adalah handshake RPS + keyframe di SDK.

Bug nyata di sisi kita: `streamWatchdog` lama memakai ambang
12 dtk dari `lastFrameMs` yang hanya diupdate msg statistik
5508 — padahal 5508 pertama baru datang ~20–26 dtk setelah
play mulai. Akibatnya stream yang sehat selalu di-restart
watchdog di ~15 dtk (freeze+reload sesaat setelah live
terbuka, teramati live). Fix: `lastFrameMs` juga diupdate
snapshot 5507 sukses (arg1=0) dan ambang dinaikkan ke 35 dtk
(> kadens statistik ~21 dtk). Pasca-fix 3 cold-start berturut:
satu `MediaRealPlayEx` per start, tanpa restart tengah.

`MediaSetFluency` diuji 3→1 (app asli default 6): waktu
frame pertama tidak berubah bermakna (2.59–2.66 dtk vs
2.62–3.35 dtk) — dibiarkan 1 untuk buffering lebih rendah
(snapshot AI lebih segar), bukan untuk startup.
