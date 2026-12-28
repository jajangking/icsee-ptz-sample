package sample.ptzsample;

import android.Manifest;
import android.app.Activity;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;
import android.opengl.GLUtils;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.text.InputType;
import android.util.Log;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.basic.G;
import com.lib.FunSDK;
import com.lib.IFunSDKResult;
import com.lib.MsgContent;
import com.video.opengl.GLSurfaceView20;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;

import java.util.Collections;

/**
 * Sampel minimal iCSee/FunSDK: login akun XM, terima gambar (live view),
 * gerakkan PTZ, snapshot JPG, record MP4.
 *
 * API yang dipakai (dari decompile iCSee):
 *  - login presenter D4.c.loginByXMAccount -> FunSDK.SysGetDevList(hUser, G.ToURLString(user), pwd, 0)
 *    hasil async msg.what == 5000 (SYS_GET_DEV_INFO_BY_USER), arg1 >= 0 = sukses.
 *  - live player b7.b.y2 (iCSee 7.9.5) -> FunSDK.MediaRealPlayEx(hUser, devId, channel, 0, shared=false, glSurfaceView20, 0)
 *    lalu hanya SetIntAttr(handle, 10012, 100). Frame digambar native:
 *    CYUVDrawer DeliverFrame -> GLSurfaceView20.ReDraw() (requestRender,
 *    mode WHEN_DIRTY bawaan view) -> onDrawFrame -> DrawNative.
 *    MediaSetPlayView/10020/10015 hanya di jalur PRELOAD (b7.b.x2), bukan live
 *    normal — memakainya di live normal membuat drawer tidak menggambar.
 *    MediaSetPlayViewAttr fullscreen (XMMediaPlayer.h1/E) dipanggil
 *    MonitorActivity.aa saat single-window, meniru sampel di startPlay.
 *  - snapshot XMMediaPlayer.i/j -> FunSDK.MediaSnapImage(player, path.jpg, 0)
 *  - record XMMediaPlayer -> FunSDK.MediaStartRecord(player, path.mp4, 0) / MediaStopRecord(player, 0)
 *  - PTZ MonitorBottomPresenter.W -> FunSDK.DevPTZControl(hUser, devId, channel, controlType, startStop, speed, 0)
 *    controlType dari SDKCONST.PTZ_ControlType; speed horizontal = 4, vertikal = 2 (Y=1.0).
 *  - callback: daftar via FunSDK.GetId(0, this), pesan masuk ke OnFunSDKResult(msg, MsgContent).
 */
public class MainActivity extends Activity implements IFunSDKResult, SurfaceHolder.Callback {
    private static final String TAG = "PTZSAMPLE";

    // Palet UI
    private static final int C_BTN_PRIMARY = 0xFF2F6FED;
    private static final int C_BTN_SECONDARY = 0xFF26303B;
    private static final int C_BTN_DANGER = 0xFFB3261E;
    private static final int C_FIELD_BG = 0xFF1B242E;

    // SDKCONST.PTZ_ControlType
    private static final int TILT_UP = 0, TILT_DOWN = 1, PAN_LEFT = 2, PAN_RIGHT = 3;
    private static final int ZOOM_OUT = 8, ZOOM_IN = 9, FOCUS_NEAR = 10, FOCUS_FAR = 11;

    private static final int MSG_SYS_GET_DEV_INFO_BY_USER = 5000;
    private static final int MSG_SYS_GET_CURRENT_USER_DEV_LIST = 5093;
    private static final int MSG_DEV_PTZ_CONTROL = 5105;

    private EditText userEt, passEt, devEt;
    private TextView logTv;
    // BUKAN SurfaceView polos: native CYUVDrawer di libFunSDK memanggil
    // RegisterNativeObject(long) via JNI pada window object. Tanpa method
    // itu (di GLSurfaceView20 asli, classes5.dex) -> SIGSEGV di DeliverFrame.
    private GLSurfaceView20 surfaceView;
    private Button recordBtn;
    private Button soundBtn;
    private boolean soundOn = false; // suara live CCTV (speaker HP), bukan talk mic
    // Push-to-talk: mic HP -> speaker kamera (DevStarTalk/PCM/DevStopTalk).
    private Button talkBtn;
    private volatile boolean talking = false;
    private boolean pendingTalk = false;
    private int talkHandle = -1;
    private AudioRecord talkRecorder = null;
    private Thread talkThread = null;
    private String playingDevId = "";
    private int lastPtzType = -1;
    private int lastPtzSpeed = 1;

    private int hUser = 0;
    private int playerHandle = -1;
    private boolean surfaceReady = false;
    private boolean surfaceSized = false;

    // --- AI deteksi di sisi HP (tambahan di atas deteksi bawaan kamera) ---
    // Frame diambil berkala via MediaSnapImage, dianalisis di background:
    // model orang COCO (TFLite) + deteksi gerak frame-diff untuk bayi yang
    // merangkak/berguling dan sering kelewat dari detektor bawaan kamera.
    private boolean aiEnabled = true;
    private boolean motionEnabled = false; // deteksi gerak dimatikan: fokus deteksi bayi (orang)
    private boolean grabInFlight = false;
    private long lastFrameMs = 0;
    // Watchdog stream: bila tidak ada frame (msg 5508, atau snapshot
    // 5507 sukses) >35 dtk padahal playing, stop + play ulang.
    // Channel kamera bisa macet setelah sesi sebelumnya mati paksa
    // (claim sukses tapi media tak mengalir, tombol Play lalu
    // terdebounce selamanya tanpa watchdog ini). Ambang 35 dtk
    // (bukan 12): msg statistik 5508 pertama baru datang ~20-26 dtk
    // setelah play mulai, jadi ambang 12 dtk dulu selalu salah tembak
    // di awal sesi dan me-restart stream yang sehat (freeze+reload
    // ~15 dtk setelah live terbuka, teramati 28 Des 2026).
    private final Runnable streamWatchdog = new Runnable() {
        @Override public void run() {
            if (playRequested && playerHandle >= 0
                    && System.currentTimeMillis() - lastFrameMs > 35000) {
                log("watchdog: tidak ada frame >35s, restart play");
                stopPlayer();
                startPlay();
            }
            if (playRequested) mainHandler.postDelayed(this, 3000);
        }
    };
    private long lastPtzStartMs = 0;
    private long lastPtzEndMs = 0;
    private final ExecutorService aiExec = Executors.newSingleThreadExecutor();
    private volatile OrtSession aiSession = null;
    private volatile OrtEnvironment aiEnv = null;
    private volatile boolean aiFailed = false;
    private volatile int aiInputSize = 640;
    private volatile String lastDetections = "";
    private long lastGeoRejLogMs = 0;
    // Deteksi pose mentah frame terakhir: [x1,y1,x2,y2, kpt17x3] ternormalisasi,
    // untuk digambar sebagai skeleton di overlay (dicocokkan ke box terbit via IoU).
    private volatile float[][] lastRawPoses = new float[0][];
    private volatile int aiOutProto = -1, aiOutBox = -1, aiOutCls = -1, aiOutCoeff = -1;
    private volatile float[] lastMotionBox = null;
    private volatile long lastMotionMs = 0;
    private long lastBoxLogMs = 0;
    private volatile boolean aiBusy = false;
    private float[] prevShiftGray = null;
    private long prevShiftGrabMs = 0;
    private float camVelX = 0f, camVelY = 0f; // ternormalisasi/detik (EMA)

    // Stabilisasi deteksi orang antar-frame (anti kedip): kotak harus
    // terdeteksi 2 frame berurutan di posisi berdekatan, koordinatnya
    // dihaluskan (EMA), dan tetap ditampilkan 2,5 dtk setelah hilang.
    private static class StableTrack {
        float[] box;
        long seenMs;
        int hits;
        float velX, velY;
        float peakScore; // skor halus tertinggi yg pernah dicapai track ini
        int id; // identitas permanen track (untuk kunci anak)
        float lastFaceSim = -1f; // kemiripan wajah terakhir vs galeri anak (-1 = tak ada wajah)
        long lastFaceMs = 0;
        boolean faceAssigned = false;
    }
    private int nextTrackId = 1;
    // Track yang terbit pada frame terakhir, sejajar indeks dengan
    // overlay personBoxes (diisi smoothPersons).
    private final ArrayList<StableTrack> lastPublishedTracks = new ArrayList<StableTrack>();

    // --- Kunci anak: SCRFD (deteksi wajah) + ArcFace (embedding) ---
    // YOLO hanya menemukan "orang"; identitas anak diputuskan dari
    // kemiripan embedding wajah terhadap galeri wajah anak terdaftar.
    private Button childBtn, enrollBtn;
    private volatile boolean childLockEnabled = false;
    private volatile boolean enrollArmed = false;
    private final Object faceLock = new Object();
    private OrtSession faceDetSession, arcSession;
    private volatile boolean faceFailed = false;
    private final ArrayList<float[]> childGallery = new ArrayList<float[]>();
    private volatile StableTrack lockedTrack = null;
    private int lockCandidateId = -1, lockConfirmCount = 0;
    private long lastFaceLogMs = 0;
    private static final float CHILD_SIM_LOCK = 0.45f;
    private static final float CHILD_SIM_UNLOCK = 0.20f;
    private final ArrayList<StableTrack> stableTracks = new ArrayList<StableTrack>();
    private float[] prevGray = null; // frame abu 160x90 sebelumnya (motion)
    private volatile long curGrabMs = 0;
    private float[] prevPersonBox = null;
    private long prevPersonGrabMs = 0;
    private Button aiToggleBtn;
    private Button zoneBtn;
    // Tracking: kotak deteksi (orang > gerak) dipakai menggerakkan PTZ
    // mengikuti bayi. Denyut pendek per frame deteksi, stop otomatis.
    private boolean followEnabled = false;
    private int followType = -1;
    private Button followBtn;
    private volatile boolean aiTestNext = false;
    private int followSpeed = 1;
    private long followMoveStartMs = 0;
    private float[] followUnionPrev = null;
    private long followUnionPrevMs = 0;
    // Controller langkah-terbatas (anti-hunting): pusat grup difilter,
    // durasi gerak dihitung dari kalibrasi laju, jeda ukur-ulang sesudah.
    private float[] followSmooth = null;
    private long followCooldownUntilMs = 0;
    private long lastManualPtzMs = 0;
    private int followPendingType = -1;
    private int followPendingCount = 0;
    private int followGen = 0;
    // Lead gerak + zoom-fit: kecepatan grup tersmoothing, tipe langkah
    // terakhir (untuk cooldown pendek khusus koreksi searah lanjutan).
    private float followVelX = 0f, followVelY = 0f;
    private int lastStoppedType = -1;
    private long lastStoppedMs = 0;
    private boolean zoomActive = false;
    private int zoomTypeActive = ZOOM_OUT;
    private int zoomPulses = 0;
    private long zoomCooldownUntilMs = 0;
    private float zoomSizeBefore = 0f;
    private boolean zoomBadDirection = false;
    private long ptzLastSentMs = 0;
    private long ptzLatencyMs = 300; // EMA delay perintah PTZ (balasan 5105)
    private final Runnable followStop = new Runnable() {
        @Override public void run() {
            if (followType >= 0) {
                ptz(followType, 1, followSpeed);
                followType = -1;
            }
        }
    };
    private volatile float[][] lastRawPersons = new float[0][];
    private float[] followLock = null;
    private long followLockMs = 0;
    private int followConfirm = 0;
    // State kontrol PD tracking
    private float[] followPrevCenter = null;
    private long followPrevGrabMs = 0;
    private float[] followPrevErr = new float[]{0f, 0f};
    private float followEdxF = 0f, followEdyF = 0f;
    private float[] followIntegral = new float[]{0f, 0f};
    private long lastTickMs = 0;
    private long lastPulseEndMs = 0;
    private boolean playRequested = false;
    // Recovery bug -11302 (token device lokal basi, lihat docs §BUG-11302):
    private boolean recovery11302InProgress = false;
    private boolean pendingResumePlay = false;
    private long lastRecovery11302Ms = 0;
    private boolean recording = false;
    private boolean devListRequested = false;
    private String lastUserEnc = null;
    private String lastPass = null;
    private String lastUserPlain = null;
    private SharedPreferences prefs;
    private int mediaStatCount = 0;

    private String currentDevId = "";
    private File outDir;
    private File logFile;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    // ------------------------------------------------------------------ util

    private void log(final String s) {
        Log.i(TAG, s);
        writeFileLog(s);
        runOnUiThread(new Runnable() {
            @Override public void run() {
                if (logTv != null) {
                    logTv.append(s + "\n");
                    View parent = (View) logTv.getParent();
                    if (parent instanceof ScrollView) {
                        final ScrollView sv = (ScrollView) parent;
                        sv.post(new Runnable() {
                            @Override public void run() { sv.fullScroll(View.FOCUS_DOWN); }
                        });
                    }
                }
            }
        });
    }

    private synchronized void writeFileLog(String s) {
        try {
            FileWriter w = new FileWriter(logFile, true);
            w.write(s + "\n");
            w.close();
        } catch (IOException ignored) {
        }
    }

    private static String printableStrings(byte[] data, int max) {
        if (data == null || data.length == 0) return "";
        List<String> out = new ArrayList<String>();
        StringBuilder cur = new StringBuilder();
        for (byte b : data) {
            int c = b & 0xff;
            if (c >= 32 && c < 127) {
                cur.append((char) c);
            } else {
                if (cur.length() >= 4) out.add(cur.toString());
                cur.setLength(0);
            }
        }
        if (cur.length() >= 4) out.add(cur.toString());
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < out.size() && i < max; i++) {
            if (i > 0) sb.append(" | ");
            sb.append(out.get(i));
        }
        return sb.toString();
    }

    private String devId() {
        String fromField = devEt != null ? devEt.getText().toString().trim() : "";
        if (fromField.length() > 0) return fromField;
        return currentDevId;
    }

    // ------------------------------------------------------------------ UI

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        outDir = new File(getExternalFilesDir(null), "icsee-sample");
        outDir.mkdirs();
        logFile = new File(outDir, "sample.log");

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(16), dp(16), dp(16));
        root.setBackgroundColor(Color.rgb(15, 20, 26));
        // Safe area: targetSdk 35+ menggambar edge-to-edge, konten bisa
        // ketindih status bar / navigation bar. Terapkan padding dari
        // window insets sistem di atas padding dasar.
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
                @Override public android.view.WindowInsets onApplyWindowInsets(View v, android.view.WindowInsets insets) {
                    android.graphics.Insets sys = insets.getInsets(android.view.WindowInsets.Type.systemBars());
                    v.setPadding(sys.left + dp(16), sys.top + dp(12),
                            sys.right + dp(16), sys.bottom + dp(12));
                    return insets;
                }
            });
        }

        TextView title = new TextView(this);
        title.setText("Kontrol CCTV");
        title.setTextSize(22);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        title.setTextColor(Color.WHITE);
        root.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText("Live  •  PTZ  •  Snapshot  •  Record");
        subtitle.setTextSize(12);
        subtitle.setTextColor(Color.rgb(138, 151, 165));
        LinearLayout.LayoutParams subParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subParams.bottomMargin = dp(14);
        subtitle.setLayoutParams(subParams);
        root.addView(subtitle);

        userEt = prettyField("Username/email/nomor XM");
        addSpaced(root, userEt, 0);

        passEt = prettyField("Password XM");
        passEt.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        addSpaced(root, passEt, 10);

        Button loginBtn = prettyButton("Login akun XM", C_BTN_SECONDARY, 15, 48);
        loginBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { doLogin(); }
        });
        addSpaced(root, loginBtn, 10);

        devEt = prettyField("Device SN/ID (otomatis dari login, atau isi manual)");
        addSpaced(root, devEt, 14);

        Button playBtn = prettyButton("▶  Play Live", C_BTN_PRIMARY, 16, 50);
        playBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { doPlay(); }
        });
        LinearLayout.LayoutParams playParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(50));
        playParams.bottomMargin = dp(12);
        playBtn.setLayoutParams(playParams);
        root.addView(playBtn);

        surfaceView = new AiOverlayView();
        surfaceView.getHolder().addCallback(this);
        // Framebuffer GL terbukti berisi gambar (probe glReadPixels), tapi
        // di layar hitam: surface tertutup window background/z-order.
        surfaceView.setZOrderOnTop(true);
        // JANGAN override render mode: GLSurfaceView20.init() memasang
        // WHEN_DIRTY (0) + renderer sendiri; native DeliverFrame memanggil
        // ReDraw() -> requestRender() per frame. CONTINUOUSLY memanggil
        // DrawNative terus-menerus di sela frame dan layar jadi hitam.
        prefs = getSharedPreferences("sample_login", MODE_PRIVATE);
        String savedUser = prefs.getString("username", "");
        if (savedUser.length() > 0) userEt.setText(savedUser);
        String savedSn = prefs.getString("sn", "");
        if (savedSn.length() > 0) devEt.setText(savedSn);
        // Kotak video 16:9 selebar layar: HANYA GLSurfaceView20 (live native).
        int vidH = getResources().getDisplayMetrics().widthPixels * 9 / 16;
        FrameLayout videoBox = new FrameLayout(this);
        videoBox.setBackgroundColor(Color.BLACK);
        LinearLayout.LayoutParams vbParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, vidH);
        vbParams.bottomMargin = dp(14);
        videoBox.setLayoutParams(vbParams);
        surfaceView.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        videoBox.addView(surfaceView);
        root.addView(videoBox);

        // Baris PTZ: ▲ / ◀ ▶ / ▼ — tahan tombol = bergerak, lepas = berhenti.
        // Speed meniru presenter asli: pan Y*4, tilt/zoom Y*2 (Y default 1).
        // Pan kiri-kanan DITUKAR: kamera ini terpasang terbalik sehingga
        // perintah device PAN_LEFT terlihat ke kanan (app asli punya toggle
        // "PTZ terbalik" untuk ini) — tombol ◀ mengirim PAN_RIGHT, dst.
        // Kontrol di bawah video masuk ScrollView terpisah: video TIDAK ikut
        // scroll (surface GL di dalam scroll rawan rusak/crash), sisanya
        // bisa digeser bila layar penuh.
        ScrollView bodyScroll = new ScrollView(this);
        bodyScroll.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        bodyScroll.addView(body);
        root.addView(bodyScroll);

        addSpaced(body, ptzRow(new int[]{TILT_UP}, new String[]{"▲"}, new int[]{2}), 0);
        addSpaced(body, ptzRow(new int[]{PAN_RIGHT, PAN_LEFT}, new String[]{"◀", "▶"}, new int[]{4, 4}), 8);
        addSpaced(body, ptzRow(new int[]{TILT_DOWN}, new String[]{"▼"}, new int[]{2}), 8);
        addSpaced(body, ptzRow(new int[]{ZOOM_OUT, ZOOM_IN}, new String[]{"Zoom −", "Zoom +"}, new int[]{2, 2}), 12);
        addSpaced(body, ptzRow(new int[]{FOCUS_NEAR, FOCUS_FAR}, new String[]{"Focus −", "Focus +"}, new int[]{2, 2}), 8);
        Button stopBtn = prettyButton("■ STOP PTZ", C_BTN_DANGER, 15, 48);
        stopBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (lastPtzType >= 0) {
                    ptz(lastPtzType, 1, lastPtzSpeed);
                    log("STOP PTZ manual type=" + lastPtzType);
                } else {
                    log("STOP PTZ: belum ada arah terakhir");
                }
            }
        });
        addSpaced(body, stopBtn, 8);

        LinearLayout row = new LinearLayout(this);
        Button snapBtn = prettyButton("📷 Snapshot JPG", C_BTN_SECONDARY, 14, 48);
        snapBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { doSnapshot(); }
        });
        snapBtn.setLayoutParams(new LinearLayout.LayoutParams(0, dp(48), 1));
        recordBtn = prettyButton("⏺ Record MP4", C_BTN_SECONDARY, 14, 48);
        recordBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { toggleRecord(); }
        });
        LinearLayout.LayoutParams recParams = new LinearLayout.LayoutParams(0, dp(48), 1);
        recParams.leftMargin = dp(8);
        recordBtn.setLayoutParams(recParams);
        row.addView(snapBtn);
        row.addView(recordBtn);
        addSpaced(body, row, 8);

        LinearLayout voiceRow = new LinearLayout(this);
        soundBtn = prettyButton("🔊 Suara CCTV: OFF", C_BTN_SECONDARY, 14, 48);
        soundBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { toggleSound(); }
        });
        soundBtn.setLayoutParams(new LinearLayout.LayoutParams(0, dp(48), 1));
        talkBtn = prettyButton("🎤 Tahan Bicara", C_BTN_SECONDARY, 14, 48);
        LinearLayout.LayoutParams talkParams = new LinearLayout.LayoutParams(0, dp(48), 1);
        talkParams.leftMargin = dp(8);
        talkBtn.setLayoutParams(talkParams);
        talkBtn.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent e) {
                if (e.getAction() == MotionEvent.ACTION_DOWN) {
                    startTalk();
                    v.setPressed(true);
                    return true;
                } else if (e.getAction() == MotionEvent.ACTION_UP
                        || e.getAction() == MotionEvent.ACTION_CANCEL) {
                    stopTalk();
                    v.setPressed(false);
                    return true;
                }
                return false;
            }
        });
        voiceRow.addView(soundBtn);
        voiceRow.addView(talkBtn);
        addSpaced(body, voiceRow, 8);

        LinearLayout aiRow = new LinearLayout(this);
        aiToggleBtn = prettyButton("Deteksi AI: ON", C_BTN_SECONDARY, 13, 44);
        aiToggleBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                aiEnabled = !aiEnabled;
                aiToggleBtn.setText(aiEnabled ? "Deteksi AI: ON" : "Deteksi AI: OFF");
                if (!aiEnabled) {
                    mainHandler.removeCallbacks(aiGrab);
                    grabInFlight = false;
                    if (surfaceView instanceof AiOverlayView) {
                        ((AiOverlayView) surfaceView).personBoxes = new float[0][];
                        ((AiOverlayView) surfaceView).motionBoxes = new float[0][];
                    }
                } else if (playRequested && playerHandle >= 0) {
                    mainHandler.removeCallbacks(aiGrab);
                    mainHandler.post(aiGrab);
                }
            }
        });
        aiToggleBtn.setLayoutParams(new LinearLayout.LayoutParams(0, dp(44), 1));
        zoneBtn = prettyButton("Atur Zona Deteksi", C_BTN_SECONDARY, 13, 44);
        zoneBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (surfaceView instanceof AiOverlayView) {
                    AiOverlayView ov = (AiOverlayView) surfaceView;
                    ov.zoneEdit = !ov.zoneEdit;
                    updateZoneBtnText();
                    ov.ReDraw();
                }
            }
        });
        LinearLayout.LayoutParams zoneParams = new LinearLayout.LayoutParams(0, dp(44), 1);
        zoneParams.leftMargin = dp(8);
        zoneBtn.setLayoutParams(zoneParams);
        aiRow.addView(aiToggleBtn);
        aiRow.addView(zoneBtn);
        addSpaced(body, aiRow, 8);

        followBtn = prettyButton("Ikuti Bayi: OFF", C_BTN_SECONDARY, 13, 44);
        followBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                followEnabled = !followEnabled;
                followBtn.setText(followEnabled ? "Ikuti Bayi: ON" : "Ikuti Bayi: OFF");
                if (!followEnabled) {
                    stopFollowMove();
                    followLock = null;
                    followConfirm = 0;
                    followPrevCenter = null;
                    followUnionPrev = null;
                    followSmooth = null;
                    followVelX = 0f;
                    followVelY = 0f;
                    zoomPulses = 0;
                    zoomBadDirection = false;
                    zoomSizeBefore = 0f;
                    followIntegral[0] = 0;
                    followIntegral[1] = 0;
                }
            }
        });
        Button testBtn = prettyButton("Tes AI Sekarang", C_BTN_SECONDARY, 13, 44);
        testBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (playerHandle < 0) {
                    log("AI TEST: belum play, tap Play Live dulu");
                    return;
                }
                if (!aiEnabled) {
                    log("AI TEST: Deteksi AI sedang OFF, nyalakan dulu");
                    return;
                }
                aiTestNext = true;
                log("AI TEST: mengambil frame... (gerakkan tangan/objek di depan kamera sekarang)");
            }
        });
        LinearLayout followRow = new LinearLayout(this);
        followBtn.setLayoutParams(new LinearLayout.LayoutParams(0, dp(44), 1));
        LinearLayout.LayoutParams testParams = new LinearLayout.LayoutParams(0, dp(44), 1);
        testParams.leftMargin = dp(8);
        testBtn.setLayoutParams(testParams);
        followRow.addView(followBtn);
        followRow.addView(testBtn);
        addSpaced(body, followRow, 8);

        // Kunci anak: verifikasi wajah (ArcFace) -> satu track terkunci -> PTZ
        // mengikuti anak saja. Daftarkan wajah anak dulu saat wajahnya jelas
        // terlihat kamera (tekan lama tombol daftar = hapus semua sampel).
        LinearLayout childRow = new LinearLayout(this);
        childBtn = prettyButton("Kunci Anak: OFF", C_BTN_SECONDARY, 13, 44);
        childBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { toggleChildLock(); }
        });
        childBtn.setLayoutParams(new LinearLayout.LayoutParams(0, dp(44), 1));
        enrollBtn = prettyButton("Daftarkan Wajah Anak", C_BTN_SECONDARY, 13, 44);
        enrollBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (playerHandle < 0) { log("Daftar wajah: belum Play. Tekan Play Live dulu."); return; }
                enrollArmed = !enrollArmed;
                if (enrollArmed) log("Daftar wajah: arahkan wajah anak ke kamera, wajah terbesar akan disimpan.");
                updateChildBtns();
            }
        });
        enrollBtn.setOnLongClickListener(new View.OnLongClickListener() {
            @Override public boolean onLongClick(View v) {
                synchronized (childGallery) { childGallery.clear(); }
                if (prefs != null) prefs.edit().remove("child_embs").apply();
                lockedTrack = null; lockCandidateId = -1; lockConfirmCount = 0;
                if (surfaceView instanceof AiOverlayView) ((AiOverlayView) surfaceView).childBox = null;
                log("Wajah anak dihapus dari galeri.");
                updateChildBtns();
                return true;
            }
        });
        LinearLayout.LayoutParams enrollParams = new LinearLayout.LayoutParams(0, dp(44), 1);
        enrollParams.leftMargin = dp(8);
        enrollBtn.setLayoutParams(enrollParams);
        childRow.addView(childBtn);
        childRow.addView(enrollBtn);
        addSpaced(body, childRow, 8);

        // Log debug di balik toggle agar tampilan utama bersih; isi log
        // tetap ditulis ke TextView + file sample.log seperti sebelumnya.
        logTv = new TextView(this);
        logTv.setTextSize(11);
        logTv.setTextColor(Color.rgb(159, 176, 190));
        logTv.setPadding(dp(10), dp(10), dp(10), dp(10));
        logTv.setBackground(roundedBg(Color.rgb(27, 36, 46)));
        final ScrollView logScroll = new ScrollView(this);
        logScroll.addView(logTv);
        logScroll.setVisibility(View.GONE);
        LinearLayout.LayoutParams logParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(190));
        logParams.topMargin = dp(8);
        logScroll.setLayoutParams(logParams);
        body.addView(logScroll);

        final Button logToggle = prettyButton("▸ Log debug", C_BTN_SECONDARY, 12, 36);
        logToggle.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean show = logScroll.getVisibility() != View.VISIBLE;
                logScroll.setVisibility(show ? View.VISIBLE : View.GONE);
                logToggle.setText(show ? "▾ Log debug" : "▸ Log debug");
            }
        });
        addSpaced(body, logToggle, 10);

        // Video TIDAK di dalam ScrollView: surface GLSurfaceView yang ikut
        // scroll/auto-scrollsulit rusak dan native render bisa crash.
        setContentView(root);
        loadChildGallery();
        updateChildBtns();

        hUser = FunSDK.GetId(hUser, this);
        log("GetId -> hUser=" + hUser);
        // D4.c.initAccountLogin memanggil SysInitNet lagi di halaman login.
        log("SysInitNet (login page) ret=" + FunSDK.SysInitNet("", 0));
        tryAutoLogin();
        // Autoplay dari SN tersimpan: tidak bergantung pada ekstraksi SN
        // dari pData msg 5000/5093 (di container/emulator pData 5000 kosong
        // dan 5093 bisa lambat). surfaceChanged akan memulai play.
        String savedSnNow = prefs.getString("sn", "");
        if (savedSnNow != null && savedSnNow.length() > 0) {
            currentDevId = savedSnNow;
            playRequested = true;
        }
        log("FunSDK version=" + FunSDK.GetVersionInfo());
        log("Output folder=" + outDir.getAbsolutePath());
    }

    // ------------------------------------------------------------ UI helper

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private static int lighten(int c, float f) {
        int r = (int) (((c >> 16) & 0xFF) * (1 - f) + 255 * f);
        int g = (int) (((c >> 8) & 0xFF) * (1 - f) + 255 * f);
        int b = (int) ((c & 0xFF) * (1 - f) + 255 * f);
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }

    private GradientDrawable roundedRect(int color) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setCornerRadius(dp(12));
        d.setColor(color);
        return d;
    }

    // Background tombol: warna normal + versi terang saat ditekan.
    private android.graphics.drawable.Drawable roundedBg(int color) {
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{android.R.attr.state_pressed}, roundedRect(lighten(color, 0.25f)));
        s.addState(new int[]{}, roundedRect(color));
        return s;
    }

    private Button prettyButton(String text, int color, int textSp, int heightDp) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(textSp);
        b.setTextColor(Color.WHITE);
        b.setAllCaps(false);
        b.setMinimumHeight(dp(heightDp));
        b.setBackground(roundedBg(color));
        return b;
    }

    private EditText prettyField(String hint) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setHintTextColor(Color.rgb(122, 135, 148));
        e.setTextColor(Color.WHITE);
        e.setSingleLine(true);
        e.setBackground(roundedBg(C_FIELD_BG));
        e.setPadding(dp(12), dp(10), dp(12), dp(10));
        return e;
    }

    private void addSpaced(LinearLayout parent, View child, int topMarginDp) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        if (topMarginDp > 0) p.topMargin = dp(topMarginDp);
        child.setLayoutParams(p);
        parent.addView(child);
    }

    private LinearLayout ptzRow(final int[] types, String[] labels, final int[] speeds) {
        LinearLayout row = new LinearLayout(this);
        for (int i = 0; i < types.length; i++) {
            final int type = types[i];
            final int speed = speeds[i];
            Button b = prettyButton(labels[i], C_BTN_SECONDARY, labels[i].length() <= 2 ? 22 : 14, 56);
            LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(0, dp(56), 1);
            if (i > 0) bp.leftMargin = dp(8);
            b.setLayoutParams(bp);
            b.setOnTouchListener(new View.OnTouchListener() {
                @Override public boolean onTouch(View v, MotionEvent e) {
                    // Semantik native (field log bStop; MyDirection asli):
                    // startStop=0 = MULAI, 1 = STOP. Tahan = mulai, lepas = stop.
                    if (e.getAction() == MotionEvent.ACTION_DOWN) {
                        // Manual mengambil alih: batalkan tracking aktif
                        // supaya auto-follow tidak melawan tombol user.
                        cancelFollowForManual();
                        ptz(type, 0, speed);
                        v.setPressed(true);
                        return true;
                    } else if (e.getAction() == MotionEvent.ACTION_UP
                            || e.getAction() == MotionEvent.ACTION_CANCEL) {
                        lastManualPtzMs = System.currentTimeMillis();
                        ptz(type, 1, speed);
                        v.setPressed(false);
                        return true;
                    }
                    return false;
                }
            });
            row.addView(b);
        }
        return row;
    }

    // ------------------------------------------------------------------ actions

    private void doLogin() {
        String user = userEt.getText().toString().trim();
        String pass = passEt.getText().toString();
        if (user.length() == 0 || pass.length() == 0) {
            log("Isi username+password XM dulu.");
            return;
        }
        // Persis D4.c.loginByXMAccount: username di-URL-encode, password apa adanya.
        String encUser = G.ToURLString(user);
        lastUserEnc = encUser;
        lastPass = pass;
        lastUserPlain = user;
        int r = FunSDK.SysGetDevList(hUser, encUser, pass, 0);
        log("SysGetDevList user=" + user + " ret=" + r + " (hasil async msg 5000)");
    }

    private void doPlay() {
        String dev = devId();
        if (dev.length() == 0) {
            log("Device SN kosong. Login dulu atau isi manual SN-nya.");
            return;
        }
        if (playRequested && dev.equals(playingDevId) && playerHandle >= 0) {
            log("Play sudah jalan untuk SN ini — tap diabaikan (hindari reset stream)");
            return;
        }
        currentDevId = dev;
        log("Ability SupportPTZDirectionHorizontalControl=" +
                FunSDK.GetDevAbility(dev, "OtherFunction/SupportPTZDirectionHorizontalControl"));
        log("Ability SupportPTZDirectionVerticalControl=" +
                FunSDK.GetDevAbility(dev, "OtherFunction/SupportPTZDirectionVerticalControl"));
        log("Ability SupportGunBallTwoSensorPtzLocate=" +
                FunSDK.GetDevAbility(dev, "OtherFunction/SupportGunBallTwoSensorPtzLocate"));
        int tr = FunSDK.SysGetDevEncToken(hUser, dev, 0);
        log("SysGetDevEncToken ret=" + tr);
        playRequested = true;
        if (surfaceSized) startPlay();
        else log("Surface belum siap, play menunggu surfaceChanged (ukuran terpasang)...");
    }

    private synchronized void startPlay() {
        if (playerHandle >= 0) {
            // Play kedua dengan SN berbeda (setelah koreksi SN) tidak boleh
            // nyangkut di handle lama.
            log("MediaStop handle lama=" + playerHandle);
            FunSDK.MediaStop(playerHandle);
            playerHandle = -1;
        }
        int ph = FunSDK.MediaRealPlayEx(hUser, currentDevId, 0, 0, false, surfaceView, 0);
        playerHandle = ph;
        playingDevId = currentDevId;
        log("MediaRealPlayEx dev=" + currentDevId + " ret/handle=" + ph);
        if (ph >= 0) {
            // Urutan terbukti dari log native app asli (tepat sesudah
            // MediaRealPlayEx, thread yang sama): SetIntAttr(10015,1) ->
            // "View visual[bDrawView:1]", lalu SetIntAttr(10012,100).
            // Tanpa 10015, decoder tidak menyerahkan frame ke CYUVDrawer:
            // stream/decode/snapshot sehat tapi layar GL hitam (terbukti di
            // device). JANGAN MediaSetPlayView (jalur preload b7.b.x2).
            log("SetIntAttr(10015 visual=1) ret=" + FunSDK.SetIntAttr(ph, 10015, 1));
            log("SetIntAttr(10012 volume=100) ret=" + FunSDK.SetIntAttr(ph, 10012, 100));
            // Log native app asli: TANPA MediaSetPlayViewAttr saat play mulai
            // (attr hanya dipasang MonitorActivity.aa saat layout single-window
            // berubah). Fluency dipasang handler 5517 asli (MediaSetFluency 3):
            log("MediaSetFluency(1) ret=" + FunSDK.MediaSetFluency(ph, 1, 0));
            updateSoundBtn();
            if (soundOn) {
                log("MediaSetSound(100) ret=" + FunSDK.MediaSetSound(ph, 100, 0));
            }
            lastFrameMs = System.currentTimeMillis();
            mainHandler.removeCallbacks(streamWatchdog);
            mainHandler.postDelayed(streamWatchdog, 3000);
            mainHandler.removeCallbacks(aiGrab);
            mainHandler.post(aiGrab);
        }
    }

    private void doSnapshot() {
        if (playerHandle < 0) {
            log("Belum ada player handle. Tekan Play dulu.");
            return;
        }
        final File out = new File(outDir, devId() + "_0_" + System.currentTimeMillis() + ".jpg");
        int r = FunSDK.MediaSnapImage(playerHandle, out.getAbsolutePath(), 0);
        log("MediaSnapImage ret=" + r + " path=" + out.getAbsolutePath());
        mainHandler.postDelayed(new Runnable() {
            @Override public void run() {
                log("Snapshot file exists=" + out.exists() + " size=" + out.length());
            }
        }, 1000);
    }

    // Suara streaming CCTV -> speaker HP. Pola asli XMMediaPlayer:
    // MediaSetSound(handle, 100, 0) = bunyi, (handle, 0, 0) = mute.
    private void toggleSound() {
        if (playerHandle < 0) {
            log("Suara: belum ada player handle. Tekan Play dulu.");
            return;
        }
        boolean target = !soundOn;
        int r = FunSDK.MediaSetSound(playerHandle, target ? 100 : 0, 0);
        log("MediaSetSound(" + (target ? 100 : 0) + ") ret=" + r);
        if (r >= 0) {
            soundOn = target;
            updateSoundBtn();
        }
    }

    private void updateSoundBtn() {
        if (soundBtn != null) soundBtn.setText(soundOn ? "🔊 Suara CCTV: ON" : "🔊 Suara CCTV: OFF");
    }

    // Push-to-talk: tahan tombol = mic HP -> speaker kamera (Ciamis).
    // DevStarTalk(hUser, devSN, supportIpcTalk=0, channel=0, seq=0)
    // mengembalikan handle; kirim PCM 16-bit mono 8000Hz mentah via
    // DevSendTalkData(devSN, bytes, len); DevStopTalk(handle) berhenti.
    // Hasil start dikonfirmasi juga lewat pesan SDK (EMSG_DEV_START_TALK,
    // arg1>=0 sukses) yang tercatat di log SDK msg.
    private void startTalk() {
        if (talking) return;
        if (playerHandle < 0) {
            log("Bicara: tekan Play Live dulu.");
            return;
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            pendingTalk = true;
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 77);
            log("Bicara: meminta izin RECORD_AUDIO...");
            return;
        }
        final String dev = devId();
        if (dev.length() == 0) {
            log("Bicara: Device SN kosong.");
            return;
        }
        final int handle = FunSDK.DevStarTalk(hUser, dev, 0, 0, 0);
        log("DevStarTalk ret/handle=" + handle);
        if (handle < 0) {
            log("Bicara: gagal memulai sesi talk (lihat pesan SDK di log).");
            return;
        }
        talkHandle = handle;
        // Redam playback speaker HP selama bicara agar tidak feedback
        // (suara speaker HP tertangkap mic -> balik ke kamera).
        if (soundOn && playerHandle >= 0) {
            FunSDK.MediaSetSound(playerHandle, 0, 0);
        }
        talking = true;
        talkBtn.setText("🎤 Bicara… (lepas utk stop)");
        talkThread = new Thread(new Runnable() {
            @Override public void run() {
                talkCaptureLoop(dev, handle);
            }
        }, "talk-capture");
        talkThread.start();
    }

    private void talkCaptureLoop(String dev, int handle) {
        int minBuf = AudioRecord.getMinBufferSize(8000,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        AudioRecord rec = new AudioRecord(MediaRecorder.AudioSource.MIC, 8000,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                Math.max(minBuf, 640));
        talkRecorder = rec;
        byte[] buf = new byte[320]; // 160 sampel = 20 ms @8kHz
        int chunks = 0;
        try {
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                log("Bicara: AudioRecord gagal init state=" + rec.getState());
                return;
            }
            rec.startRecording();
            log("Bicara: mic merekam, mengirim PCM ke " + dev);
            while (talking) {
                int n = rec.read(buf, 0, buf.length);
                if (n > 0) {
                    int r = FunSDK.DevSendTalkData(dev, buf, n);
                    chunks++;
                    if (chunks == 1 || chunks % 100 == 0) {
                        log("DevSendTalkData chunk=" + chunks + " len=" + n + " ret=" + r);
                    }
                }
            }
        } catch (Throwable th) {
            log("Bicara: capture error " + th);
        } finally {
            try { rec.stop(); } catch (Throwable ignored) {}
            try { rec.release(); } catch (Throwable ignored) {}
            talkRecorder = null;
            try { FunSDK.DevStopTalk(handle); } catch (Throwable ignored) {}
            talkHandle = -1;
            log("Bicara: sesi selesai chunks=" + chunks);
            mainHandler.post(new Runnable() {
                @Override public void run() {
                    talking = false;
                    if (talkBtn != null) talkBtn.setText("🎤 Tahan Bicara");
                    if (soundOn && playerHandle >= 0) {
                        int r = FunSDK.MediaSetSound(playerHandle, 100, 0);
                        log("MediaSetSound restore ret=" + r);
                    }
                }
            });
        }
    }

    private void stopTalk() {
        if (!talking) return;
        talking = false;
        AudioRecord rec = talkRecorder;
        if (rec != null) {
            try { rec.stop(); } catch (Throwable ignored) {}
        }
        log("Bicara: lepas tombol, menghentikan sesi...");
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == 77) {
            boolean granted = grantResults.length > 0
                    && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            log("Bicara: izin RECORD_AUDIO " + (granted ? "diberikan" : "ditolak"));
            pendingTalk = false;
        }
    }

    private void toggleRecord() {
        if (playerHandle < 0) {
            log("Belum ada player handle. Tekan Play dulu.");
            return;
        }
        if (!recording) {
            final File out = new File(outDir, devId() + "_0_" + System.currentTimeMillis() + ".mp4");
            int r = FunSDK.MediaStartRecord(playerHandle, out.getAbsolutePath(), 0);
            recording = (r >= 0);
            recordBtn.setText(recording ? "⏹ Stop record" : "⏺ Record MP4");
            log("MediaStartRecord ret=" + r + " path=" + out.getAbsolutePath());
            mainHandler.postDelayed(new Runnable() {
                @Override public void run() {
                    log("Record file (masih rekam/baru stop) exists=" + out.exists() + " size=" + out.length());
                }
            }, 1500);
        } else {
            int r = FunSDK.MediaStopRecord(playerHandle, 0);
            recording = false;
            recordBtn.setText("⏺ Record MP4");
            log("MediaStopRecord ret=" + r);
        }
    }

    private void ptz(int controlType, int startStop, int speed) {
        String dev = devId();
        if (dev.length() == 0) {
            log("PTZ: Device SN kosong.");
            return;
        }
        if (startStop == 0) { // 0 = mulai (lihat ptzRow)
            lastPtzType = controlType;
            lastPtzSpeed = Math.max(1, speed);
            lastPtzStartMs = System.currentTimeMillis();
        } else { // 1 = stop
            lastPtzEndMs = System.currentTimeMillis();
        }
        ptzLastSentMs = System.currentTimeMillis();
        int r = FunSDK.DevPTZControl(hUser, dev, 0, controlType, startStop, Math.max(1, speed), 0);
        log("DevPTZControl type=" + controlType + " startStop=" + startStop + " speed=" + speed + " ret=" + r);
    }

    // ---------------------------------------------------------- AI di HP

    // View GL dengan overlay gambar langsung di surface yang sama:
    // kotak orang (hijau), kotak gerak (oranye), masking luar zona
    // (gelap transparan) + border zona (biru). Digambar sesudah
    // DrawNative bawaan GLSurfaceView20 di onDrawFrame yang sama.
    class AiOverlayView extends GLSurfaceView20 {
        volatile float[][] personBoxes = new float[0][];
        volatile float[][] poseKpts = new float[0][]; // keypoint COCO per box (51 nilai), sejajar personBoxes
        volatile float[] childBox = null; // kotak anak terkunci (cyan)
        volatile float[][] tvBoxes = new float[0][];
        volatile float[][] motionBoxes = new float[0][];
        volatile float camVelX = 0f, camVelY = 0f; // kecepatan semu kamera (norm/dtk)
        volatile long boxGrabMs = 0;
        volatile float[] zone = null; // [x1,y1,x2,y2] ternormalisasi
        volatile boolean zoneEdit = false;
        private int program = 0;
        private int attribPos = -1;
        private int uniformColor = -1;
        private int labelProgram = 0;
        private final java.util.Map<String, Integer> labelTextures =
                new java.util.HashMap<String, Integer>();
        private float ziX0, ziY0;

        AiOverlayView() { super(MainActivity.this); }

        @Override public void onSurfaceCreated(javax.microedition.khronos.opengles.GL10 gl,
                javax.microedition.khronos.egl.EGLConfig config) {
            super.onSurfaceCreated(gl, config);
            program = buildProgram();
            labelProgram = 0;
            labelTextures.clear();
        }

        private int buildProgram() {
            int vs = compile(GLES20.GL_VERTEX_SHADER,
                    "attribute vec4 aPos; void main(){ gl_Position = aPos; }");
            int fs = compile(GLES20.GL_FRAGMENT_SHADER,
                    "precision mediump float; uniform vec4 uColor;"
                    + " void main(){ gl_FragColor = uColor; }");
            if (vs == 0 || fs == 0) return 0;
            int p = GLES20.glCreateProgram();
            GLES20.glAttachShader(p, vs);
            GLES20.glAttachShader(p, fs);
            // Slot 5: JANGAN pakai 0/1 — itu milik aPosition/aTextureCoord
            // renderer SDK yang state-nya disiapkan sekali di Setup() dan
            // tidak pernah dipasang ulang; mengutak-atik slot 0 membuat
            // frame berikutnya hitam begitu kotak AI pertama digambar.
            GLES20.glBindAttribLocation(p, 5, "aPos");
            GLES20.glLinkProgram(p);
            int[] ok = new int[1];
            GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
            GLES20.glDeleteShader(vs);
            GLES20.glDeleteShader(fs);
            if (ok[0] == 0) {
                Log.i(TAG, "AI overlay: program gagal link");
                GLES20.glDeleteProgram(p);
                return 0;
            }
            attribPos = 5;
            uniformColor = GLES20.glGetUniformLocation(p, "uColor");
            return p;
        }

        private int compile(int type, String src) {
            int s = GLES20.glCreateShader(type);
            GLES20.glShaderSource(s, src);
            GLES20.glCompileShader(s);
            int[] ok = new int[1];
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
            if (ok[0] == 0) {
                Log.i(TAG, "AI overlay: shader gagal: " + GLES20.glGetShaderInfoLog(s));
                GLES20.glDeleteShader(s);
                return 0;
            }
            return s;
        }

        @Override public void onDrawFrame(javax.microedition.khronos.opengles.GL10 gl) {
            super.onDrawFrame(gl);
            if (program == 0) program = buildProgram();
            if (program == 0) return;
            float[] z = zone;
            if (z != null) drawZoneMask(z);
            // Kompensasi gerakan kamera: kotak digeser mengikuti konten
            // sejak snapshot-nya diambil, jadi tetap menempel ke orangnya
            // selama PTZ bergerak (bukan membeku di koordinat lama).
            float sx = 0f, sy = 0f, ageBox = 0f;
            if (boxGrabMs > 0) {
                float age = Math.min(0.6f, Math.max(0f,
                        (System.currentTimeMillis() - boxGrabMs) / 1000f));
                ageBox = Math.min(0.6f, Math.max(0f,
                        (System.currentTimeMillis() - boxGrabMs) / 1000f));
                sx = Math.max(-0.25f, Math.min(0.25f, camVelX * age * 0.7f));
                sy = Math.max(-0.25f, Math.min(0.25f, camVelY * age * 0.7f));
                if (Math.abs(sx) < 0.003f) sx = 0f;
                if (Math.abs(sy) < 0.003f) sy = 0f;
            }
            float[][] pB = shifted(personBoxes, sx, sy, ageBox);
            float[][] tB = shifted(tvBoxes, sx, sy, ageBox);
            float[][] mB = shifted(motionBoxes, sx, sy, ageBox);
            drawBoxes(pB, 0.25f, 1.0f, 0.45f, 1.0f);
            drawPoseSkeleton(pB);
            float[][] cB = childBox != null ? shifted(new float[][]{childBox}, sx, sy, ageBox) : null;
            drawBoxes(cB, 0.1f, 0.9f, 1.0f, 1.0f);
            drawBoxes(tB, 0.85f, 0.5f, 1.0f, 1.0f);
            drawBoxes(mB, 1.0f, 0.6f, 0.15f, 1.0f);
            if (z != null) drawBoxes(new float[][]{z}, 0.3f, 0.6f, 1.0f, 1.0f);
            drawLabels(pB, "orang");
            if (cB != null) drawLabels(cB, "ANAK");
            drawLabels(tB, "TV");
            drawLabels(mB, "gerak");
        }

        private float gx(float nx) { return nx * 2f - 1f; }
        private float gy(float ny) { return 1f - ny * 2f; }

        private void drawZoneMask(float[] z) {
            // Gelapkan area DI LUAR zona (masking privasi/isolasi area bayi).
            float[][] quads = {
                {0f, 0f, 1f, z[1]},
                {0f, z[3], 1f, 1f},
                {0f, z[1], z[0], z[3]},
                {z[2], z[1], 1f, z[3]},
            };
            ArrayList<Float> v = new ArrayList<Float>();
            for (float[] q : quads) {
                if (q[2] - q[0] < 0.001f || q[3] - q[1] < 0.001f) continue;
                float ax = gx(q[0]), ay = gy(q[1]), bx = gx(q[2]), by = gy(q[3]);
                // dua segitiga: (ax,ay)(bx,ay)(ax,by) + (bx,ay)(bx,by)(ax,by)
                addVert(v, ax, ay); addVert(v, bx, ay); addVert(v, ax, by);
                addVert(v, bx, ay); addVert(v, bx, by); addVert(v, ax, by);
            }
            if (!v.isEmpty()) {
                GLES20.glEnable(GLES20.GL_BLEND);
                GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);
                drawVerts(v, 0f, 0f, 0f, 0.55f, GLES20.GL_TRIANGLES);
                GLES20.glDisable(GLES20.GL_BLEND);
            }
        }

        private void addVert(ArrayList<Float> v, float x, float y) {
            v.add(x); v.add(y);
        }

        // Skeleton COCO 17 titik: garis cyan antar titik kunci (bila kedua
        // ujung vis>=0.3) + titik kuning kecil. Offset per orang diambil
        // dari selisih box bergeser vs box asli (kompensasi kamera +
        // ekstrapolasi kecepatan yang sama dgn kotaknya).
        private static final int[][] COCO_PAIRS = {
            {0, 1}, {0, 2}, {1, 3}, {2, 4}, {0, 5}, {0, 6},
            {5, 7}, {7, 9}, {6, 8}, {8, 10}, {5, 6}, {5, 11}, {6, 12},
            {11, 12}, {11, 13}, {13, 15}, {12, 14}, {14, 16}
        };

        private void drawPoseSkeleton(float[][] shiftedBoxes) {
            float[][] pkAll = poseKpts;
            float[][] raw = personBoxes;
            if (pkAll == null || pkAll.length == 0) return;
            ArrayList<Float> lines = new ArrayList<Float>();
            ArrayList<Float> dots = new ArrayList<Float>();
            for (int i = 0; i < pkAll.length; i++) {
                float[] kp = pkAll[i];
                if (kp == null || kp.length < 51) continue;
                float ox = 0f, oy = 0f;
                if (shiftedBoxes != null && i < shiftedBoxes.length && raw != null
                        && i < raw.length && shiftedBoxes[i] != null && raw[i] != null
                        && shiftedBoxes[i].length >= 4 && raw[i].length >= 4) {
                    ox = shiftedBoxes[i][0] - raw[i][0];
                    oy = shiftedBoxes[i][1] - raw[i][1];
                }
                for (int[] pr : COCO_PAIRS) {
                    int a = pr[0] * 3, b = pr[1] * 3;
                    if (kp[a + 2] < 0.3f || kp[b + 2] < 0.3f) continue;
                    addVert(lines, gx(kp[a] + ox), gy(kp[a + 1] + oy));
                    addVert(lines, gx(kp[b] + ox), gy(kp[b + 1] + oy));
                }
                float hs = 0.005f; // setengah ukuran titik (norm)
                for (int j = 0; j < 17; j++) {
                    if (kp[j * 3 + 2] < 0.3f) continue;
                    float cx = kp[j * 3] + ox, cy = kp[j * 3 + 1] + oy;
                    addVert(dots, gx(cx - hs), gy(cy - hs));
                    addVert(dots, gx(cx + hs), gy(cy - hs));
                    addVert(dots, gx(cx + hs), gy(cy + hs));
                    addVert(dots, gx(cx - hs), gy(cy - hs));
                    addVert(dots, gx(cx + hs), gy(cy + hs));
                    addVert(dots, gx(cx - hs), gy(cy + hs));
                }
            }
            if (!lines.isEmpty()) drawVerts(lines, 0.15f, 0.95f, 1.0f, 1.0f, GLES20.GL_LINES);
            if (!dots.isEmpty()) drawVerts(dots, 1.0f, 0.85f, 0.2f, 1.0f, GLES20.GL_TRIANGLES);
        }

        private void drawBoxes(float[][] boxes, float r, float g, float b, float a) {
            if (boxes == null || boxes.length == 0) return;
            ArrayList<Float> v = new ArrayList<Float>();
            for (float[] box : boxes) {
                if (box == null || box.length < 4) continue;
                float x1 = gx(box[0]), y1 = gy(box[1]), x2 = gx(box[2]), y2 = gy(box[3]);
                addVert(v, x1, y1); addVert(v, x2, y1);
                addVert(v, x2, y1); addVert(v, x2, y2);
                addVert(v, x2, y2); addVert(v, x1, y2);
                addVert(v, x1, y2); addVert(v, x1, y1);
            }
            if (!v.isEmpty()) drawVerts(v, r, g, b, a, GLES20.GL_LINES);
        }

        private void drawVerts(ArrayList<Float> verts, float r, float g, float b, float a, int mode) {
            float[] arr = new float[verts.size()];
            for (int i = 0; i < arr.length; i++) arr[i] = verts.get(i);
            ByteBuffer bb = ByteBuffer.allocateDirect(arr.length * 4);
            bb.order(ByteOrder.nativeOrder());
            FloatBuffer fb = bb.asFloatBuffer();
            fb.put(arr);
            fb.position(0);
            GLES20.glUseProgram(program);
            GLES20.glUniform4f(uniformColor, r, g, b, a);
            GLES20.glVertexAttribPointer(attribPos, 2, GLES20.GL_FLOAT, false, 0, fb);
            GLES20.glEnableVertexAttribArray(attribPos);
            GLES20.glLineWidth(3f);
            GLES20.glDrawArrays(mode, 0, arr.length / 2);
            GLES20.glDisableVertexAttribArray(attribPos);
            GLES20.glUseProgram(0);
        }

        // Label teks di atas kotak: bitmap teks -> tekstur GL, digambar
        // sebagai quad bertekstur di permukaan yang sama.
        private int buildLabelProgram() {
            int vs = compile(GLES20.GL_VERTEX_SHADER,
                    "attribute vec4 aPos; attribute vec2 aUv; varying vec2 vUv;"
                    + " void main(){ gl_Position = aPos; vUv = aUv; }");
            int fs = compile(GLES20.GL_FRAGMENT_SHADER,
                    "precision mediump float; uniform sampler2D uTex; varying vec2 vUv;"
                    + " void main(){ gl_FragColor = texture2D(uTex, vUv); }");
            if (vs == 0 || fs == 0) return 0;
            int p = GLES20.glCreateProgram();
            GLES20.glAttachShader(p, vs);
            GLES20.glAttachShader(p, fs);
            GLES20.glBindAttribLocation(p, 6, "aPos");
            GLES20.glBindAttribLocation(p, 7, "aUv");
            GLES20.glLinkProgram(p);
            int[] ok = new int[1];
            GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
            GLES20.glDeleteShader(vs);
            GLES20.glDeleteShader(fs);
            if (ok[0] == 0) {
                GLES20.glDeleteProgram(p);
                return 0;
            }
            return p;
        }

        private int getLabelTexture(String text) {
            Integer t = labelTextures.get(text);
            if (t != null) return t;
            Bitmap bmp = Bitmap.createBitmap(256, 64, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bmp);
            android.graphics.Paint bg = new android.graphics.Paint();
            bg.setColor(0xCC000000);
            c.drawRoundRect(0, 0, 256, 64, 14, 14, bg);
            android.graphics.Paint paint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
            paint.setColor(Color.WHITE);
            paint.setTextSize(30);
            paint.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            c.drawText(text, 12, 44, paint);
            int[] ids = new int[1];
            GLES20.glGenTextures(1, ids, 0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[0]);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0);
            bmp.recycle();
            labelTextures.put(text, ids[0]);
            return ids[0];
        }

        private float[][] shifted(float[][] boxes, float sx, float sy, float ageSec) {
            if (boxes == null || boxes.length == 0) return boxes;
            float[][] out = new float[boxes.length][];
            for (int i = 0; i < boxes.length; i++) {
                float[] b = boxes[i].clone();
                if (b.length >= 4) {
                    float ox = sx, oy = sy;
                    if (b.length > 6 && ageSec > 0) {
                        ox += Math.max(-0.25f, Math.min(0.25f, b[5] * ageSec));
                        oy += Math.max(-0.25f, Math.min(0.25f, b[6] * ageSec));
                    }
                    b[0] += ox; b[2] += ox;
                    b[1] += oy; b[3] += oy;
                }
                out[i] = b;
            }
            return out;
        }

        private void drawLabels(float[][] boxes, String kind) {
            if (boxes == null || boxes.length == 0) return;
            if (labelProgram == 0) labelProgram = buildLabelProgram();
            if (labelProgram == 0) return;
            GLES20.glEnable(GLES20.GL_BLEND);
            GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);
            GLES20.glUseProgram(labelProgram);
            int uniTex = GLES20.glGetUniformLocation(labelProgram, "uTex");
            GLES20.glUniform1i(uniTex, 0);
            float labelH = 0.055f; // fraksi tinggi layar (ternormalisasi)
            for (float[] box : boxes) {
                if (box == null || box.length < 4) continue;
                String text = kind;
                if (box.length > 4) {
                    text = kind + " " + Math.round(box[4] * 100) + "%";
                }
                int tex = getLabelTexture(text);
                float x1 = gx(box[0]), x2 = gx(box[2]);
                float yTopBox = gy(box[1]);
                float y1 = yTopBox + labelH * 2f; // tepat di atas kotak
                float y2 = yTopBox;
                if (y1 > 1f) { y1 = 1f; y2 = 1f - labelH * 2f; }
                float w = labelH * 2f * 4f; // aspek kanvas 256:64
                float xRight = Math.min(1f, x1 + w);
                float[] pos = {
                    x1, y1,  xRight, y1,  x1, y2,
                    xRight, y1,  xRight, y2,  x1, y2,
                };
                float[] uv = {
                    0f, 0f,  1f, 0f,  0f, 1f,
                    1f, 0f,  1f, 1f,  0f, 1f,
                };
                FloatBuffer pb = ByteBuffer.allocateDirect(pos.length * 4)
                        .order(ByteOrder.nativeOrder()).asFloatBuffer();
                pb.put(pos); pb.position(0);
                FloatBuffer ub = ByteBuffer.allocateDirect(uv.length * 4)
                        .order(ByteOrder.nativeOrder()).asFloatBuffer();
                ub.put(uv); ub.position(0);
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex);
                GLES20.glVertexAttribPointer(6, 2, GLES20.GL_FLOAT, false, 0, pb);
                GLES20.glEnableVertexAttribArray(6);
                GLES20.glVertexAttribPointer(7, 2, GLES20.GL_FLOAT, false, 0, ub);
                GLES20.glEnableVertexAttribArray(7);
                GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, 6);
                GLES20.glDisableVertexAttribArray(6);
                GLES20.glDisableVertexAttribArray(7);
            }
            GLES20.glUseProgram(0);
            GLES20.glDisable(GLES20.GL_BLEND);
        }

        // Mode atur zona: dispatchTouchEvent dipotong sebelum listener
        // gesture zoom bawaan GLSurfaceView20 mengonsumsi event.
        @Override public boolean dispatchTouchEvent(MotionEvent e) {
            if (zoneEdit) {
                float nx = getWidth() > 0 ? e.getX() / getWidth() : 0f;
                float ny = getHeight() > 0 ? e.getY() / getHeight() : 0f;
                if (e.getAction() == MotionEvent.ACTION_DOWN) {
                    ziX0 = nx; ziY0 = ny;
                    zone = new float[]{nx, ny, nx, ny};
                } else if (e.getAction() == MotionEvent.ACTION_MOVE) {
                    zone = normRect(ziX0, ziY0, nx, ny);
                } else if (e.getAction() == MotionEvent.ACTION_UP
                        || e.getAction() == MotionEvent.ACTION_CANCEL) {
                    float[] z = normRect(ziX0, ziY0, nx, ny);
                    zone = (z[2] - z[0] > 0.03f && z[3] - z[1] > 0.03f) ? z : null;
                    zoneEdit = false;
                    updateZoneBtnText();
                    ReDraw();
                }
                return true;
            }
            return super.dispatchTouchEvent(e);
        }

        private float[] normRect(float x0, float y0, float x1, float y1) {
            return new float[]{Math.min(x0, x1), Math.min(y0, y1),
                    Math.max(x0, x1), Math.max(y0, y1)};
        }
    }

    private void updateZoneBtnText() {
        if (zoneBtn == null) return;
        AiOverlayView ov = (AiOverlayView) surfaceView;
        if (ov.zoneEdit) zoneBtn.setText("Gambar kotak di video…");
        else if (ov.zone != null) zoneBtn.setText("Atur Ulang Zona Deteksi");
        else zoneBtn.setText("Atur Zona Deteksi");
    }

    private boolean insideZone(float cx, float cy) {
        if (!(surfaceView instanceof AiOverlayView)) return true;
        float[] z = ((AiOverlayView) surfaceView).zone;
        if (z == null) return true;
        return cx >= z[0] && cx <= z[2] && cy >= z[1] && cy <= z[3];
    }

    // Ambil frame berkala untuk AI (snapshot JPG dari player yang sama).
    private final Runnable aiGrab = new Runnable() {
        @Override public void run() {
            if (!aiEnabled || !playRequested || playerHandle < 0) return;
            if (!grabInFlight) {
                grabInFlight = true;
                curGrabMs = System.currentTimeMillis();
                File tmp = new File(outDir, "ai_tmp.jpg");
                int r = FunSDK.MediaSnapImage(playerHandle, tmp.getAbsolutePath(), 0);
                if (r < 0) grabInFlight = false;
            }
            mainHandler.postDelayed(this, 200);
        }
    };

    private OrtSession ensureSession() {
        if (aiSession != null || aiFailed) return aiSession;
        synchronized (this) {
            if (aiSession != null || aiFailed) return aiSession;
            try {
                InputStream in = getAssets().open("models/yolo11n_pose512.onnx");
                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                in.close();
                byte[] bytes = bos.toByteArray();
                aiEnv = OrtEnvironment.getEnvironment();
                OrtSession.SessionOptions opts = new OrtSession.SessionOptions();
                opts.setIntraOpNumThreads(4);
                aiSession = aiEnv.createSession(bytes, opts);
                try {
                    ai.onnxruntime.NodeInfo info = aiSession.getInputInfo().values().iterator().next();
                    long[] shape = ((ai.onnxruntime.TensorInfo) info.getInfo()).getShape();
                    // NCHW: tinggi ada di indeks 2 (indeks 1 adalah channel=3)
                    if (shape.length == 4 && shape[2] > 0) aiInputSize = (int) shape[2];
                    else if (shape.length > 1 && shape[1] > 0) aiInputSize = (int) shape[1];
                } catch (Throwable ignored) {
                }
                log("AI: model YOLO11n-pose-512 (COCO 17kpt) dimuat (" + bytes.length + " byte) input=" + aiInputSize);
            } catch (Throwable th) {
                aiFailed = true;
                log("AI: gagal memuat model (" + th + ")");
            }
            return aiSession;
        }
    }

    // Dipanggil dari thread background untuk setiap frame snapshot AI.
    private void processAiFrame(String path) {
        Bitmap bmp = null;
        try {
            BitmapFactory.Options decOpts = new BitmapFactory.Options();
            decOpts.inSampleSize = 2; // decode setengah ukuran: jauh lebih cepat, input model cuma 416
            bmp = BitmapFactory.decodeFile(path, decOpts);
            if (bmp == null) return;
            // Estimasi geseran global kamera antar-snapshot (untuk
            // kompensasi kotak selama PTZ bergerak, lihat AiOverlayView).
            float[] camShift = updateCamVelocity(bmp);
            ArrayList<float[]> persons = smoothPersons(runPersonModel(bmp), camShift);
            // Salin kotak mentah (sebelum prediksi) untuk tracking: memakai
            // kotak hasil prediksi sebagai target membuat loop umpan-balik.
            float[][] rawCopy = new float[persons.size()][];
            for (int i = 0; i < persons.size(); i++) rawCopy[i] = persons.get(i).clone();
            lastRawPersons = rawCopy;
            // Prediksi tampilan tidak lagi di sini: prediksi sudah dilakukan
            // tracker (kecepatan per track saat publish/coast). Menumpuk
            // prediksi kedua membuat kotak memantul (overshoot).
            if (surfaceView instanceof AiOverlayView) {
                AiOverlayView ovp = (AiOverlayView) surfaceView;
                ovp.personBoxes = persons.toArray(new float[0][]);
                // Skeleton pose: cocokkan tiap box terbit ke deteksi pose
                // mentah dgn IoU tertinggi (>0.25), keypointnya digambar overlay.
                float[][] rpAll = lastRawPoses;
                float[][] pk = new float[persons.size()][];
                for (int i = 0; i < persons.size(); i++) {
                    float bestIou = 0.25f;
                    for (float[] rp : rpAll) {
                        float v = boxIou(persons.get(i), rp);
                        if (v > bestIou) {
                            bestIou = v;
                            pk[i] = java.util.Arrays.copyOfRange(rp, 4, 55);
                        }
                    }
                }
                ovp.poseKpts = pk;
                ovp.boxGrabMs = curGrabMs;
                ovp.camVelX = camVelX;
                ovp.camVelY = camVelY;
            }
            if (childLockEnabled || enrollArmed) updateChildLock(bmp, persons);
            long nowBoxLog = System.currentTimeMillis();
            if (nowBoxLog - lastBoxLogMs > 1000) {
                lastBoxLogMs = nowBoxLog;
                StringBuilder sb = new StringBuilder("BOX n=" + persons.size()
                        + " camVel=" + String.format("%.3f,%.3f", camVelX, camVelY));
                for (float[] b : persons) {
                    sb.append(String.format(" [%.3f,%.3f,%.3f,%.3f@%.2f]", b[0], b[1], b[2], b[3], b[4]));
                }
                log(sb.toString());
            }
            if (motionEnabled) {
                runMotionDiff(bmp);
            } else if (surfaceView instanceof AiOverlayView) {
                ((AiOverlayView) surfaceView).motionBoxes = new float[0][];
            }
            if (aiTestNext) {
                aiTestNext = false;
                AiOverlayView ov = surfaceView instanceof AiOverlayView ? (AiOverlayView) surfaceView : null;
                log("AI TEST: model=" + (aiFailed ? "GAGAL" : aiSession != null ? "OK" : "-")
                        + " orang=" + (ov != null ? ov.personBoxes.length : -1)
                        + " tv=" + (ov != null ? ov.tvBoxes.length : -1)
                        + " gerak=" + (ov != null ? ov.motionBoxes.length : -1)
                        + " zona=" + (ov != null && ov.zone != null ? "ada" : "tidak ada")
                        + " deteksi=[" + lastDetections + "]");
            }
            if (followEnabled) aiFollowTick();
        } catch (Throwable th) {
            log("AI process error: " + th);
        } finally {
            aiBusy = false;
            if (bmp != null) bmp.recycle();
        }
    }

    // ------------------------------------------------- kunci anak (wajah)
    // SCRFD det_2.5g (input 640, mean 127.5, std 128, pad hitam kiri-atas)
    // + ArcFace w600k_mbf (align 112x112 dari 5 landmark SCRFD, embedding
    // 512-d dinormalisasi; cosine = kemiripan). Port dari kode referensi
    // yakhyo/face-reidentification (distance2bbox/distance2kps, NMS 0.4,
    // template landmark ArcFace standar).
    private static class FaceDet {
        float x1, y1, x2, y2, score; // ternormalisasi terhadap bmp
        float[] kps = new float[10]; // 5 titik (x,y) ternormalisasi
        float[] emb; // 512-d ternormalisasi, null bila gagal
    }

    private byte[] readAssetBytes(String path) throws IOException {
        InputStream in = getAssets().open(path);
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        in.close();
        return bos.toByteArray();
    }

    private OrtSession ensureFaceSessions() {
        synchronized (faceLock) {
            if (faceDetSession != null || faceFailed) return faceDetSession;
            try {
                if (aiEnv == null) aiEnv = OrtEnvironment.getEnvironment();
                if (faceDetSession == null) {
                    byte[] db = readAssetBytes("models/det_2.5g.onnx");
                    OrtSession.SessionOptions o1 = new OrtSession.SessionOptions();
                    o1.setIntraOpNumThreads(3);
                    faceDetSession = aiEnv.createSession(db, o1);
                    log("FACE: SCRFD dimuat (" + db.length + " byte) outputs="
                            + faceDetSession.getOutputInfo().size());
                }
                if (arcSession == null) {
                    byte[] ab = readAssetBytes("models/w600k_mbf.onnx");
                    OrtSession.SessionOptions o2 = new OrtSession.SessionOptions();
                    o2.setIntraOpNumThreads(2);
                    arcSession = aiEnv.createSession(ab, o2);
                    log("FACE: ArcFace dimuat (" + ab.length + " byte)");
                }
            } catch (Throwable th) {
                faceFailed = true;
                log("FACE: gagal memuat model wajah (" + th + ")");
            }
            return faceDetSession;
        }
    }

    private float[] outputFloats(OrtSession.Result result, int idx) throws Exception {
        OnnxTensor t = (OnnxTensor) result.get(idx);
        java.nio.FloatBuffer fb = t.getFloatBuffer();
        float[] arr = new float[fb.remaining()];
        fb.get(arr);
        return arr;
    }

    private ArrayList<FaceDet> detectFaces(Bitmap bmp) {
        ArrayList<FaceDet> out = new ArrayList<FaceDet>();
        if (ensureFaceSessions() == null || faceFailed) return out;
        try {
            final int S = 640;
            int bw = bmp.getWidth(), bh = bmp.getHeight();
            float scale = (float) S / Math.max(bw, bh);
            int nw = Math.max(1, Math.round(bw * scale));
            int nh = Math.max(1, Math.round(bh * scale));
            float scaleX = nw / (float) bw, scaleY = nh / (float) bh;
            Bitmap scaled = Bitmap.createScaledBitmap(bmp, nw, nh, true);
            Bitmap canvas = Bitmap.createBitmap(S, S, Bitmap.Config.ARGB_8888);
            canvas.eraseColor(0xFF000000);
            new Canvas(canvas).drawBitmap(scaled, 0, 0, null);
            if (scaled != bmp) scaled.recycle();
            int[] px = new int[S * S];
            canvas.getPixels(px, 0, S, 0, 0, S, S);
            canvas.recycle();
            float[] data = new float[S * S * 3];
            for (int i = 0; i < px.length; i++) {
                int p = px[i];
                data[i] = (((p >> 16) & 0xFF) - 127.5f) / 128f;
                data[S * S + i] = (((p >> 8) & 0xFF) - 127.5f) / 128f;
                data[2 * S * S + i] = ((p & 0xFF) - 127.5f) / 128f;
            }
            OnnxTensor input = OnnxTensor.createTensor(aiEnv,
                    java.nio.FloatBuffer.wrap(data), new long[]{1, 3, S, S});
            OrtSession.Result result = null;
            try {
                String inName = faceDetSession.getInputInfo().keySet().iterator().next();
                synchronized (faceDetSession) {
                    result = faceDetSession.run(Collections.singletonMap(inName, input));
                }
                if (result.size() < 9) {
                    log("FACE: SCRFD outputs=" + result.size() + " (harap 9)");
                    return out;
                }
                int[] strides = {8, 16, 32};
                ArrayList<FaceDet> cand = new ArrayList<FaceDet>();
                for (int si = 0; si < 3; si++) {
                    int stride = strides[si];
                    int cells = (S / stride) * (S / stride);
                    int anchors = cells * 2;
                    float[] scores = outputFloats(result, si);
                    float[] bboxP = outputFloats(result, si + 3);
                    float[] kpsP = outputFloats(result, si + 6);
                    if (scores.length < anchors || bboxP.length < anchors * 4 || kpsP.length < anchors * 10) {
                        log("FACE: bentuk output SCRFD tak sesuai stride=" + stride
                                + " scores=" + scores.length + " bbox=" + bboxP.length + " kps=" + kpsP.length);
                        return out;
                    }
                    int gw = S / stride;
                    for (int a = 0; a < anchors; a++) {
                        float sc = scores[a];
                        if (sc < 0.45f) continue;
                        int cell = a / 2;
                        float pxC = (cell % gw) * stride;
                        float pyC = (cell / gw) * stride;
                        FaceDet f = new FaceDet();
                        f.x1 = (pxC - bboxP[a * 4] * stride) / scaleX / bw;
                        f.y1 = (pyC - bboxP[a * 4 + 1] * stride) / scaleY / bh;
                        f.x2 = (pxC + bboxP[a * 4 + 2] * stride) / scaleX / bw;
                        f.y2 = (pyC + bboxP[a * 4 + 3] * stride) / scaleY / bh;
                        for (int k = 0; k < 5; k++) {
                            f.kps[k * 2] = (pxC + kpsP[a * 10 + k * 2] * stride) / scaleX / bw;
                            f.kps[k * 2 + 1] = (pyC + kpsP[a * 10 + k * 2 + 1] * stride) / scaleY / bh;
                        }
                        f.score = sc;
                        if (f.x2 - f.x1 < 0.02f || f.y2 - f.y1 < 0.02f) continue;
                        cand.add(f);
                    }
                }
                cand.sort((x, y) -> Float.compare(y.score, x.score));
                for (FaceDet f : cand) {
                    boolean dup = false;
                    float[] fb = new float[]{f.x1, f.y1, f.x2, f.y2, f.score};
                    for (FaceDet k : out) {
                        if (boxIou(fb, new float[]{k.x1, k.y1, k.x2, k.y2, k.score}) > 0.4f) { dup = true; break; }
                    }
                    if (!dup) out.add(f);
                    if (out.size() >= 6) break;
                }
            } finally {
                if (result != null) result.close();
                input.close();
            }
        } catch (Throwable th) {
            log("FACE detect error: " + th);
        }
        return out;
    }

    // Transformasi similarity src(5 landmark piksel) -> template ArcFace 112.
    private static float[] similarityToArcFace(float[][] src) {
        float[][] ref = {
            {38.2946f, 51.6963f}, {73.5318f, 51.5014f}, {56.0252f, 71.7366f},
            {41.5493f, 92.3655f}, {70.7299f, 92.2041f}
        };
        float csx = 0, csy = 0, cdx = 0, cdy = 0;
        for (int i = 0; i < 5; i++) { csx += src[i][0]; csy += src[i][1]; cdx += ref[i][0]; cdy += ref[i][1]; }
        csx /= 5; csy /= 5; cdx /= 5; cdy /= 5;
        float sxx = 0, na = 0, nb = 0;
        for (int i = 0; i < 5; i++) {
            float xs = src[i][0] - csx, ys = src[i][1] - csy;
            float xd = ref[i][0] - cdx, yd = ref[i][1] - cdy;
            sxx += xs * xs + ys * ys;
            na += xs * xd + ys * yd;
            nb += xs * yd - ys * xd;
        }
        if (sxx < 1e-6f) return null;
        float a = na / sxx, b = nb / sxx;
        float tx = cdx - (a * csx - b * csy);
        float ty = cdy - (b * csx + a * csy);
        return new float[]{a, -b, tx, b, a, ty, 0f, 0f, 1f};
    }

    private float[] faceEmbedding(Bitmap bmp, FaceDet f) {
        if (arcSession == null || faceFailed) return null;
        try {
            int bw = bmp.getWidth(), bh = bmp.getHeight();
            float[][] lm = new float[5][2];
            for (int k = 0; k < 5; k++) { lm[k][0] = f.kps[k * 2] * bw; lm[k][1] = f.kps[k * 2 + 1] * bh; }
            float[] mv = similarityToArcFace(lm);
            if (mv == null) return null;
            Bitmap aligned = Bitmap.createBitmap(112, 112, Bitmap.Config.ARGB_8888);
            aligned.eraseColor(0xFF000000);
            Matrix m = new Matrix();
            m.setValues(mv);
            Canvas cv = new Canvas(aligned);
            cv.setMatrix(m);
            Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
            cv.drawBitmap(bmp, 0, 0, paint);
            int[] px = new int[112 * 112];
            aligned.getPixels(px, 0, 112, 0, 0, 112, 112);
            aligned.recycle();
            float[] data = new float[112 * 112 * 3];
            for (int i = 0; i < px.length; i++) {
                int p = px[i];
                data[i] = (((p >> 16) & 0xFF) - 127.5f) / 127.5f;
                data[112 * 112 + i] = (((p >> 8) & 0xFF) - 127.5f) / 127.5f;
                data[2 * 112 * 112 + i] = ((p & 0xFF) - 127.5f) / 127.5f;
            }
            OnnxTensor input = OnnxTensor.createTensor(aiEnv,
                    java.nio.FloatBuffer.wrap(data), new long[]{1, 3, 112, 112});
            OrtSession.Result result = null;
            try {
                String inName = arcSession.getInputInfo().keySet().iterator().next();
                synchronized (arcSession) {
                    result = arcSession.run(Collections.singletonMap(inName, input));
                }
                float[] emb = outputFloats(result, 0);
                if (emb.length != 512) {
                    log("FACE: embedding ArcFace len=" + emb.length + " (harap 512)");
                    return null;
                }
                float norm = 0;
                for (float v : emb) norm += v * v;
                norm = (float) Math.sqrt(norm);
                if (norm < 1e-6f) return null;
                for (int i = 0; i < emb.length; i++) emb[i] /= norm;
                return emb;
            } finally {
                if (result != null) result.close();
                input.close();
            }
        } catch (Throwable th) {
            log("FACE embedding error: " + th);
            return null;
        }
    }

    private static float cosineSim(float[] a, float[] b) {
        int n = Math.min(a.length, b.length);
        float dot = 0, na = 0, nb = 0;
        for (int i = 0; i < n; i++) { dot += a[i] * b[i]; na += a[i] * a[i]; nb += b[i] * b[i]; }
        float den = (float) Math.sqrt(na * nb);
        return den > 1e-9f ? dot / den : -1f;
    }

    private float matchChildGallery(float[] emb) {
        synchronized (childGallery) {
            float best = -1f;
            for (float[] g : childGallery) best = Math.max(best, cosineSim(emb, g));
            return best;
        }
    }

    private void saveChildGallery() {
        if (prefs == null) return;
        StringBuilder sb = new StringBuilder();
        synchronized (childGallery) {
            for (float[] g : childGallery) {
                if (sb.length() > 0) sb.append(';');
                for (int i = 0; i < g.length; i++) {
                    if (i > 0) sb.append(',');
                    sb.append(String.format(java.util.Locale.US, "%.4f", g[i]));
                }
            }
        }
        prefs.edit().putString("child_embs", sb.toString()).apply();
    }

    private void loadChildGallery() {
        synchronized (childGallery) { childGallery.clear(); }
        if (prefs == null) return;
        String s = prefs.getString("child_embs", "");
        if (s == null || s.length() == 0) return;
        try {
            for (String part : s.split(";")) {
                String[] tok = part.split(",");
                if (tok.length != 512) continue;
                float[] e = new float[512];
                float norm = 0;
                for (int i = 0; i < 512; i++) { e[i] = Float.parseFloat(tok[i]); norm += e[i] * e[i]; }
                norm = (float) Math.sqrt(norm);
                if (norm < 1e-6f) continue;
                for (int i = 0; i < 512; i++) e[i] /= norm;
                synchronized (childGallery) { childGallery.add(e); }
            }
            synchronized (childGallery) {
                if (!childGallery.isEmpty()) log("FACE: galeri anak termuat " + childGallery.size() + " sampel");
            }
        } catch (Throwable th) {
            log("FACE: galeri anak rusak (" + th + ")");
        }
    }

    private void updateChildBtns() {
        int n;
        synchronized (childGallery) { n = childGallery.size(); }
        if (childBtn != null) childBtn.setText(childLockEnabled ? "Kunci Anak: ON" : "Kunci Anak: OFF");
        if (enrollBtn != null) {
            enrollBtn.setText(enrollArmed ? "Menunggu wajah anak…"
                    : (n > 0 ? "Tambah Wajah Anak (" + n + ")" : "Daftarkan Wajah Anak"));
        }
    }

    private void toggleChildLock() {
        childLockEnabled = !childLockEnabled;
        if (childLockEnabled) {
            int n;
            synchronized (childGallery) { n = childGallery.size(); }
            if (n == 0) {
                enrollArmed = true;
                log("Kunci Anak ON: belum ada wajah terdaftar — arahkan wajah anak ke kamera untuk daftar.");
            } else {
                log("Kunci Anak ON: mencari wajah anak di antara orang terdeteksi…");
            }
        } else {
            enrollArmed = false;
            lockedTrack = null;
            lockCandidateId = -1;
            lockConfirmCount = 0;
            stopFollowMove();
            if (surfaceView instanceof AiOverlayView) ((AiOverlayView) surfaceView).childBox = null;
            log("Kunci Anak OFF.");
        }
        updateChildBtns();
    }

    // Dipanggil dari thread AI tiap snapshot saat kunci/daftar aktif.
    private void updateChildLock(Bitmap bmp, ArrayList<float[]> persons) {
        ArrayList<FaceDet> faces = detectFaces(bmp);
        for (FaceDet f : faces) {
            if (f.emb == null) f.emb = faceEmbedding(bmp, f);
        }
        long now = curGrabMs;
        // Pendaftaran: utamakan wajah pada kotak orang TERKECIL (anak,
        // bukan ibu yang lebih besar/dekat kamera); wajah harus jelas
        // (skor >=0.55) agar template-nya kuat. Fallback: wajah terbesar.
        if (enrollArmed) {
            FaceDet best = null;
            float bestBoxH = Float.MAX_VALUE;
            for (FaceDet f : faces) {
                if (f.emb == null || f.score < 0.55f) continue;
                float fcx0 = (f.x1 + f.x2) / 2f, fcy0 = (f.y1 + f.y2) / 2f;
                for (int i = 0; i < persons.size(); i++) {
                    float[] b = persons.get(i);
                    if (fcx0 >= b[0] && fcx0 <= b[2] && fcy0 >= b[1] && fcy0 <= b[3]
                            && (b[3] - b[1]) < bestBoxH) {
                        bestBoxH = b[3] - b[1];
                        best = f;
                    }
                }
            }
            if (best == null) {
                float bestArea = 0;
                for (FaceDet f : faces) {
                    if (f.emb == null || f.score < 0.55f) continue;
                    float area = (f.x2 - f.x1) * (f.y2 - f.y1);
                    if (area > bestArea) { bestArea = area; best = f; }
                }
            }
            if (best != null) {
                int n;
                synchronized (childGallery) {
                    if (childGallery.size() >= 12) {
                        n = -1;
                    } else {
                        childGallery.add(best.emb.clone());
                        n = childGallery.size();
                    }
                }
                if (n >= 0) {
                    saveChildGallery();
                    enrollArmed = false;
                    log("ANAK TERDAFTAR sampel #" + n + " (skor wajah " + String.format("%.2f", best.score) + ")");
                    mainHandler.post(() -> updateChildBtns());
                } else {
                    enrollArmed = false;
                    log("FACE: galeri penuh (12 sampel). Tekan lama tombol wajah untuk reset.");
                    mainHandler.post(() -> updateChildBtns());
                }
            }
        }
        boolean galleryEmpty;
        synchronized (childGallery) { galleryEmpty = childGallery.isEmpty(); }
        // Reset tanda wajah frame ini, lalu tugaskan tiap wajah ke SATU
        // kotak orang: kotak terkecil yang memuat pusat wajah (ibu yang
        // menggendong tidak ikut mengambil wajah bayi).
        for (StableTrack tr : lastPublishedTracks) { tr.faceAssigned = false; tr.lastFaceSim = -1f; }
        if (!galleryEmpty) {
            for (FaceDet f : faces) {
                if (f.emb == null) continue;
                float fcx = (f.x1 + f.x2) / 2f, fcy = (f.y1 + f.y2) / 2f;
                int pick = -1;
                float pickArea = Float.MAX_VALUE;
                for (int i = 0; i < persons.size() && i < lastPublishedTracks.size(); i++) {
                    float[] b = persons.get(i);
                    if (fcx >= b[0] - 0.02f && fcx <= b[2] + 0.02f && fcy >= b[1] - 0.02f && fcy <= b[3] + 0.02f) {
                        float area = Math.max(0f, b[2] - b[0]) * Math.max(0f, b[3] - b[1]);
                        if (area < pickArea) { pickArea = area; pick = i; }
                    }
                }
                if (pick < 0) continue;
                StableTrack tr = lastPublishedTracks.get(pick);
                if (tr.faceAssigned) continue;
                tr.faceAssigned = true;
                tr.lastFaceSim = matchChildGallery(f.emb);
                tr.lastFaceMs = now;
            }
        }
        // Mesin status kunci.
        if (childLockEnabled && !galleryEmpty) {
            if (lockedTrack != null) {
                int idx = lastPublishedTracks.indexOf(lockedTrack);
                boolean alive = stableTracks.contains(lockedTrack);
                boolean mismatch = idx >= 0 && lockedTrack.faceAssigned && lockedTrack.lastFaceSim < CHILD_SIM_UNLOCK;
                if (!alive || idx < 0 || mismatch) {
                    log("Kunci anak LEPAS (track=" + lockedTrack.id + (mismatch
                            ? " wajah bukan anak sim=" + String.format("%.2f", lockedTrack.lastFaceSim)
                            : " track hilang") + ")");
                    lockedTrack = null;
                    lockCandidateId = -1;
                    lockConfirmCount = 0;
                    followSmooth = null;
                    followConfirm = 0;
                }
            }
            if (lockedTrack == null) {
                StableTrack best = null;
                for (int i = 0; i < lastPublishedTracks.size(); i++) {
                    StableTrack tr = lastPublishedTracks.get(i);
                    if (tr.faceAssigned && tr.lastFaceSim >= CHILD_SIM_LOCK
                            && (best == null || tr.lastFaceSim > best.lastFaceSim)) best = tr;
                }
                if (best != null) {
                    // ID track bisa berganti antar-snapshot saat anak/PTZ
                    // bergerak cepat: hitung konfirmasi dari wajah yang
                    // cocok di frame berurutan, kunci ke track terbaik
                    // terbaru. Sim sangat kuat (>=0.60) langsung kunci.
                    lockCandidateId = best.id;
                    lockConfirmCount = best.lastFaceSim >= 0.60f ? 2 : lockConfirmCount + 1;
                    if (lockConfirmCount >= 2) {
                        lockedTrack = best;
                        followSmooth = null;
                        followConfirm = 0;
                        followVelX = 0f;
                        followVelY = 0f;
                        log("ANAK TERKUNCI track=" + best.id + " sim="
                                + String.format("%.2f", best.lastFaceSim)
                                + " — PTZ mengikuti anak ini saja bila Ikuti Bayi ON");
                    }
                } else {
                    lockCandidateId = -1;
                    lockConfirmCount = 0;
                }
            }
        }
        // Kotak anak untuk overlay + follow.
        if (surfaceView instanceof AiOverlayView) {
            AiOverlayView ov = (AiOverlayView) surfaceView;
            float[] cb = null;
            if (childLockEnabled && lockedTrack != null) {
                int idx = lastPublishedTracks.indexOf(lockedTrack);
                if (idx >= 0 && idx < persons.size()) cb = persons.get(idx).clone();
            }
            ov.childBox = cb;
        }
        if (now - lastFaceLogMs > 2000) {
            lastFaceLogMs = now;
            StringBuilder sb = new StringBuilder("FACE n=" + faces.size()
                    + " kunci=" + (lockedTrack != null ? lockedTrack.id : -1));
            for (StableTrack tr : lastPublishedTracks) {
                if (tr.faceAssigned) sb.append(String.format(" [trk%d sim=%.2f]", tr.id, tr.lastFaceSim));
            }
            log(sb.toString());
        }
    }

    private static float clamp01(float v) {
        return Math.max(0f, Math.min(1f, v));
    }

    private static float iou(float[] a, float[] b) {
        float x1 = Math.max(a[2], b[2]), y1 = Math.max(a[3], b[3]);
        float x2 = Math.min(a[4], b[4]), y2 = Math.min(a[5], b[5]);
        float inter = Math.max(0f, x2 - x1) * Math.max(0f, y2 - y1);
        float ua = (a[4] - a[2]) * (a[5] - a[3]) + (b[4] - b[2]) * (b[5] - b[3]) - inter;
        return ua > 0 ? inter / ua : 0f;
    }

    // Stabilisasi ala ByteTrack + kompensasi gerakan kamera (BoT-SORT mini):
    // 1) semua track di-warp oleh geseran global kamera antar-snapshot
    //    sebelum pencocokan, sehingga gerak PTZ tidak mengacaukan identitas;
    // 2) asosiasi dua tahap: deteksi skor>=0.35 boleh membuat track baru,
    //    deteksi rendah (0.12-0.35) hanya melanjutkan track yang ada
    //    (menjaga kontinuitas saat blur/gerakan cepat tanpa false baru);
    // 3) pencocokan memakai posisi prediksi dari kecepatan track;
    // 4) output didedupe berdasarkan IoU (anti kotak ganda).
    private ArrayList<float[]> smoothPersons(ArrayList<float[]> dets, float[] camShift) {
        long now = curGrabMs;
        // Clamp warp camShift per snapshot: estimasi SAD bisa salah kunci
        // ke gerakan subjek (bukan kamera) dan tanpa clamp geserannya
        // menumpuk menggeser semua track (drift). Pan nyata yg lebih
        // besar tetap tertangani asosiasi deteksi (gate 0.25) + EMA.
        float warpX = Math.max(-0.06f, Math.min(0.06f, camShift[0]));
        float warpY = Math.max(-0.06f, Math.min(0.06f, camShift[1]));
        for (StableTrack tr : stableTracks) {
            tr.box[0] += warpX; tr.box[2] += warpX;
            tr.box[1] += warpY; tr.box[3] += warpY;
        }
        boolean[] used = new boolean[dets.size()];
        matchTracks(dets, used, true, now);
        matchTracks(dets, used, false, now);
        for (int i = 0; i < dets.size(); i++) {
            if (used[i] || dets.get(i)[4] < 0.35f) continue;
            StableTrack tr = new StableTrack();
            tr.id = nextTrackId++;
            tr.box = dets.get(i).clone();
            tr.seenMs = now;
            tr.hits = 1;
            tr.peakScore = dets.get(i)[4];
            stableTracks.add(tr);
        }
        ArrayList<StableTrack> pub = new ArrayList<StableTrack>();
        java.util.Iterator<StableTrack> it = stableTracks.iterator();
        while (it.hasNext()) {
            StableTrack tr = it.next();
            if (now - tr.seenMs > 1500) {
                it.remove();
                continue;
            }
            // Kotak terlalu kecil (foto/mainan kecil) tidak diterbitkan:
            // orang sungguhan dalam ruangan selalu jauh lebih besar.
            // Latch skor puncak: track hanya tampil setelah skor halusnya
            // pernah >=0.48 dan masih >=0.38. Gerbang lama 0.58/0.45 dari
            // era model deteksi (FP tricycle 0.49-0.58); YOLO-pose @512
            // terbukti 0 deteksi >=0.30 pada semua frame kosong/tricycle/
            // sofa yang diuji, jadi gerbang diturunkan agar anak yang
            // agak jauh (skor mentah ~0.50 di 22% tinggi frame, uji skala
            // offline) tetap bisa terbit. Orang asli tetap tampil saat
            // skornya turun sesaat (histeresis anti-kedip).
            float bcx = (tr.box[0] + tr.box[2]) / 2f, bcy = (tr.box[1] + tr.box[3]) / 2f;
            if (tr.peakScore >= 0.48f && tr.box[4] >= 0.38f
                    && (tr.hits >= 2 || tr.box[4] >= 0.65f)
                    && bcx >= -0.05f && bcx <= 1.05f && bcy >= -0.05f && bcy <= 1.05f
                    && (tr.box[3] - tr.box[1]) >= 0.12f) pub.add(tr);
        }
        pub.sort((a, b) -> Float.compare(b.box[4], a.box[4]));
        lastPublishedTracks.clear();
        ArrayList<float[]> out = new ArrayList<float[]>();
        for (StableTrack tr : pub) {
            boolean dup = false;
            int overlapCount = 0;
            for (float[] k : out) {
                float biou = boxIou(tr.box, k);
                if (biou > 0.35f) { dup = true; break; }
                if (biou > 0.15f) overlapCount++;
                // Box parsial di dalam box utuh orang yang sama (mis.
                // badan-atas bayi di dalam box full-body): IoU-nya kecil
                // (~0.26) tetapi pusatnya di dalam box besar dan areanya
                // jauh lebih kecil -> anggap duplikat.
                float tcx = (tr.box[0] + tr.box[2]) / 2f, tcy = (tr.box[1] + tr.box[3]) / 2f;
                float tArea = Math.max(0f, tr.box[2] - tr.box[0]) * Math.max(0f, tr.box[3] - tr.box[1]);
                float kArea = Math.max(0f, k[2] - k[0]) * Math.max(0f, k[3] - k[1]);
                if (tcx >= k[0] && tcx <= k[2] && tcy >= k[1] && tcy <= k[3]
                        && kArea > 0 && tArea < 0.80f * kArea) { dup = true; break; }
            }
            // Box gabungan yang menimpa dua orang sekaligus (overlap
            // >0.15 dengan >=2 box terbit) bukan orang tambahan.
            if (overlapCount >= 2) dup = true;
            if (!dup) {
                // Coast/ekstrapolasi kecepatan HANYA di overlay GL
                // (AiOverlayView.shifted via pb[5,6]). Dulu di sini juga
                // di-bake (vel*coast) -> prediksi ganda -> box overshoot
                // lalu snap balik tiap snapshot = geter yang terlihat.
                float[] pb = new float[7];
                System.arraycopy(tr.box, 0, pb, 0, Math.min(5, tr.box.length));
                pb[5] = tr.velX;
                pb[6] = tr.velY;
                // Jangan terbitkan box yang terlempar jauh keluar frame
                // oleh ekstrapolasi coast (terlihat sebagai FP di tepi).
                for (int qi = 0; qi < 4; qi++) {
                    pb[qi] = Math.max(-0.10f, Math.min(1.10f, pb[qi]));
                }
                out.add(pb);
                lastPublishedTracks.add(tr);
            }
        }
        return out;
    }

    private static float trackDtSec(StableTrack tr, long now) {
        if (tr.seenMs <= 0 || now <= tr.seenMs) return 0.5f;
        return Math.max(0.2f, Math.min(2.5f, (now - tr.seenMs) / 1000f));
    }

    // Asosiasi global: semua pasangan (track x deteksi) diskor dengan
    // biaya = jarak pusat prediksi + penalti beda ukuran - bonus IoU,
    // lalu dipasangkan termurah dulu. Mencegah track yang diproses lebih
    // dulu mengambil deteksi milik track lain (ID tertukar).
    private void matchTracks(ArrayList<float[]> dets, boolean[] used, boolean highStage,
                             long now) {
        ArrayList<float[]> pairs = new ArrayList<float[]>(); // [cost, trIdx, detIdx]
        for (int ti = 0; ti < stableTracks.size(); ti++) {
            StableTrack tr = stableTracks.get(ti);
            float dt = trackDtSec(tr, now);
            float pcx = (tr.box[0] + tr.box[2]) / 2f + tr.velX * dt;
            float pcy = (tr.box[1] + tr.box[3]) / 2f + tr.velY * dt;
            float tArea = Math.max(1e-6f, (tr.box[2] - tr.box[0]) * (tr.box[3] - tr.box[1]));
            for (int i = 0; i < dets.size(); i++) {
                if (used[i]) continue;
                float[] d = dets.get(i);
                boolean isHigh = d[4] >= 0.35f;
                if (isHigh != highStage) continue;
                float dcx = (d[0] + d[2]) / 2f, dcy = (d[1] + d[3]) / 2f;
                float dist = (float) Math.hypot(dcx - pcx, dcy - pcy);
                float iou = boxIou(tr.box, d);
                boolean gate = highStage ? (dist < 0.25f || iou > 0.15f)
                                         : (dist < 0.20f || iou > 0.20f);
                if (!gate) continue;
                float dArea = Math.max(1e-6f, (d[2] - d[0]) * (d[3] - d[1]));
                float sizePen = (float) Math.abs(Math.log(dArea / tArea));
                pairs.add(new float[]{dist + 0.15f * sizePen - 0.10f * iou, ti, i});
            }
        }
        pairs.sort((a, b) -> Float.compare(a[0], b[0]));
        boolean[] trUsed = new boolean[stableTracks.size()];
        for (float[] p : pairs) {
            int ti = (int) p[1], di = (int) p[2];
            if (used[di] || trUsed[ti]) continue;
            used[di] = true;
            trUsed[ti] = true;
            StableTrack tr = stableTracks.get(ti);
            float[] d = dets.get(di);
            float dt = trackDtSec(tr, now);
            float prevCx = (tr.box[0] + tr.box[2]) / 2f;
            float prevCy = (tr.box[1] + tr.box[3]) / 2f;
            // Tanpa "freeze": bayi merangkak pelan tetap harus diikuti
            // (freeze lama membuat kotak tertinggal dari orangnya).
            // Alpha menjaga jitter deteksi tanpa lag berlebihan.
            float spd = (float) Math.hypot(tr.velX, tr.velY);
            float alpha = highStage ? (spd < 0.08f ? 0.35f : 0.55f)
                                    : (spd < 0.08f ? 0.25f : 0.40f);
            float ncx = (d[0] + d[2]) / 2f, ncy = (d[1] + d[3]) / 2f;
            // Predict-step alpha-beta: majukan box pakai kecepatan track
            // SEBELUM EMA. Tanpa ini EMA murni selalu tertinggal di
            // belakang deteksi saat orang bergerak (drift/lag permanen,
            // diperparah interval snapshot ~0.5-0.9 dtk). Kecepatan
            // di-update di bawah dari inovasi terhadap prediksi ini
            // (formula lama 0.6/0.4 terhadap prevCx sudah setara).
            float predCx = prevCx + tr.velX * dt;
            float predCy = prevCy + tr.velY * dt;
            tr.box[0] += tr.velX * dt; tr.box[2] += tr.velX * dt;
            tr.box[1] += tr.velY * dt; tr.box[3] += tr.velY * dt;
            float cdist = (float) Math.hypot(ncx - predCx, ncy - predCy);
            if (cdist >= 0.005f) {
                // Deadband per-koordinat: jitter sub-piksel/ekstensi lengan
                // tidak menggerakkan tepi kotak (sumber geter saat diam).
                for (int k = 0; k < 4; k++) {
                    if (Math.abs(d[k] - tr.box[k]) > 0.004f) {
                        tr.box[k] = (1 - alpha) * tr.box[k] + alpha * d[k];
                    }
                }
            }
            tr.box[4] = (1 - alpha) * tr.box[4] + alpha * d[4];
            if (tr.box[4] > tr.peakScore) tr.peakScore = tr.box[4];
            if (highStage) tr.hits++;
            if (dt > 0.2f && cdist >= 0.01f) {
                float nvx = ((d[0] + d[2]) / 2f - prevCx) / dt;
                float nvy = ((d[1] + d[3]) / 2f - prevCy) / dt;
                tr.velX = 0.6f * tr.velX + 0.4f * clampVel(nvx);
                tr.velY = 0.6f * tr.velY + 0.4f * clampVel(nvy);
            }
            tr.seenMs = now;
        }
    }

    private static float clampVel(float v) {
        return Math.max(-1.5f, Math.min(1.5f, v));
    }

    private static float boxIou(float[] a, float[] b) {
        float x1 = Math.max(a[0], b[0]), y1 = Math.max(a[1], b[1]);
        float x2 = Math.min(a[2], b[2]), y2 = Math.min(a[3], b[3]);
        float inter = Math.max(0f, x2 - x1) * Math.max(0f, y2 - y1);
        float ua = (a[2] - a[0]) * (a[3] - a[1]) + (b[2] - b[0]) * (b[3] - b[1]) - inter;
        return ua > 0 ? inter / ua : 0f;
    }

    // YOLO11n-pose pretrained COCO via ONNX Runtime (28 Des 2026,
    // menggantikan yolo11_bayi deteksi-only yg FP pada tricycle).
    // Latar belakang: lihat docs/AI-RESEARCH.md. Validasi offline pada
    // frame kamera nyata: 0 FP di tricycle tegak/jatuh, anak duduk
    // membelakang & berdiri terdeteksi dgn keypoint masuk akal.
    // Preprocess WAJIB letterbox (jaga aspek rasio, pad abu 114) —
    // berbeda dengan NanoDet lama yang stretch 416.
    // Output export Ultralytics pose 1 kelas @512: [1,56,5376]
    // (cx,cy,w,h,score, 17 keypoint COCO x3) dalam koordinat piksel
    // kanvas letterbox; di sini di-un-letterbox ke koordinat frame
    // ternormalisasi, lalu NMS IoU 0.45 + filter skeleton terbalik.
    private long lastInferLogMs = 0;

    private ArrayList<float[]> runPersonModel(Bitmap bmp) {
        ArrayList<float[]> out = new ArrayList<float[]>();
        OrtSession session = ensureSession();
        if (session == null) return out;
        try {
            final int S = aiInputSize;
            int bw = bmp.getWidth(), bh = bmp.getHeight();
            float scale = (float) S / Math.max(bw, bh);
            int nw = Math.max(1, Math.round(bw * scale));
            int nh = Math.max(1, Math.round(bh * scale));
            int padX = (S - nw) / 2, padY = (S - nh) / 2;
            Bitmap scaled = Bitmap.createScaledBitmap(bmp, nw, nh, true);
            Bitmap canvas = Bitmap.createBitmap(S, S, Bitmap.Config.ARGB_8888);
            canvas.eraseColor(0xFF727272); // pad abu 114 seperti training
            Canvas cv = new Canvas(canvas);
            cv.drawBitmap(scaled, padX, padY, null);
            if (scaled != bmp) scaled.recycle();
            int[] px = new int[S * S];
            canvas.getPixels(px, 0, S, 0, 0, S, S);
            canvas.recycle();
            float[] data = new float[S * S * 3];
            // Planar NCHW RGB/255.
            for (int i = 0; i < px.length; i++) {
                int p = px[i];
                data[i] = ((p >> 16) & 0xFF) / 255f;
                data[S * S + i] = ((p >> 8) & 0xFF) / 255f;
                data[2 * S * S + i] = (p & 0xFF) / 255f;
            }
            OnnxTensor input = OnnxTensor.createTensor(aiEnv,
                    java.nio.FloatBuffer.wrap(data), new long[]{1, 3, S, S});
            OrtSession.Result result = null;
            try {
                String inName = session.getInputInfo().keySet().iterator().next();
                long inferT0 = System.currentTimeMillis();
                synchronized (session) {
                    result = session.run(Collections.singletonMap(inName, input));
                }
                long inferMs = System.currentTimeMillis() - inferT0;
                // Output pertama: [1, C, N]. Model pose 1 kelas: C=56.
                OnnxTensor ot = (OnnxTensor) result.get(0);
                java.nio.FloatBuffer fb = ot.getFloatBuffer();
                float[] o = new float[fb.remaining()];
                fb.get(o);
                int channels = 5;
                // YOLO11n-pose 1 kelas: 4 box + 1 skor + 17 kpt x3 = 56 channel.
                // Jumlah anchor YOLO11 = (S/8)^2+(S/16)^2+(S/32)^2 utk input S
                // (640->8400, 512->5376, 416->3549... 416: 52^2+26^2+13^2=3549).
                // Turunkan channel dari panjang output aktual — JANGAN hardcode
                // 8400: di 512, 56*5376 juga habis dibagi 84 (jebakan salah deteksi).
                int expAnch = (S / 8) * (S / 8) + (S / 16) * (S / 16) + (S / 32) * (S / 32);
                if (expAnch > 0 && o.length % expAnch == 0) {
                    int ch = o.length / expAnch;
                    if (ch == 56 || ch == 84 || ch == 5) channels = ch;
                }
                if (channels == 5 && o.length % 5 != 0 && o.length % 84 == 0) channels = 84;
                int nAnch = o.length / channels;
                ArrayList<float[]> cand = new ArrayList<float[]>();
                ArrayList<Float> topScores = new ArrayList<Float>();
                for (int i = 0; i < nAnch; i++) {
                    float sc = o[4 * nAnch + i];
                    if (sc < 0.20f) continue;
                    topScores.add(sc);
                    float cx = o[i], cy = o[nAnch + i];
                    float w = o[2 * nAnch + i], h = o[3 * nAnch + i];
                    float x1 = ((cx - w / 2f) - padX) / nw;
                    float y1 = ((cy - h / 2f) - padY) / nh;
                    float x2 = ((cx + w / 2f) - padX) / nw;
                    float y2 = ((cy + h / 2f) - padY) / nh;
                    if (x2 - x1 < 0.02f || y2 - y1 < 0.03f) continue;
                    if (channels == 56) {
                        // [sc,0,x1,y1,x2,y2, kpt0x,kpt0y,kpt0v, ... kpt16] ternormalisasi
                        float[] cd = new float[6 + 51];
                        cd[0] = sc; cd[2] = x1; cd[3] = y1; cd[4] = x2; cd[5] = y2;
                        for (int j = 0; j < 17; j++) {
                            cd[6 + 3 * j] = (o[(5 + 3 * j) * nAnch + i] - padX) / nw;
                            cd[6 + 3 * j + 1] = (o[(6 + 3 * j) * nAnch + i] - padY) / nh;
                            cd[6 + 3 * j + 2] = o[(7 + 3 * j) * nAnch + i];
                        }
                        cand.add(cd);
                    } else {
                        cand.add(new float[]{sc, 0, x1, y1, x2, y2});
                    }
                }
                topScores.sort((a, b) -> Float.compare(b, a));
                StringBuilder allDet = new StringBuilder();
                for (int i = 0; i < Math.min(8, topScores.size()); i++) {
                    if (i > 0) allDet.append(' ');
                    allDet.append("0:").append(String.format("%.2f", topScores.get(i)));
                }
                lastDetections = allDet.toString();
                long nowInf = System.currentTimeMillis();
                if (nowInf - lastInferLogMs > 5000) {
                    lastInferLogMs = nowInf;
                    log("AI infer=" + inferMs + "ms dets=" + cand.size());
                }
                cand.sort((a, b) -> Float.compare(b[0], a[0]));
                ArrayList<float[]> kept = new ArrayList<float[]>();
                for (float[] cd : cand) {
                    boolean overlap = false;
                    for (float[] k : kept) {
                        if (iou(cd, k) > 0.45f) { overlap = true; break; }
                    }
                    if (!overlap) kept.add(cd);
                }
                int geoRej = 0;
                ArrayList<float[]> rawPoses = new ArrayList<float[]>();
                for (float[] cd : kept) {
                    float x1 = clamp01(cd[2]), y1 = clamp01(cd[3]);
                    float x2 = clamp01(cd[4]), y2 = clamp01(cd[5]);
                    if (x2 - x1 < 0.02f || y2 - y1 < 0.03f) continue;
                    float cx = (x1 + x2) / 2f, cy = (y1 + y2) / 2f;
                    if (!insideZone(cx, cy)) continue;
                    // Filter skeleton terbalik dari keypoint COCO (hanya bila
                    // visibilitas titik kunci meyakinkan): hidung jauh di
                    // bawah panggul DAN ada pergelangan kaki di atas panggul.
                    // Orang asli yang membungkuk/duduk tidak memenuhi keduanya.
                    if (cd.length >= 57) {
                        float boxH = Math.max(0.01f, cd[5] - cd[3]);
                        float noseY = cd[6 + 1], noseV = cd[6 + 2];
                        float hLY = cd[6 + 3 * 11 + 1], hLv = cd[6 + 3 * 11 + 2];
                        float hRY = cd[6 + 3 * 12 + 1], hRv = cd[6 + 3 * 12 + 2];
                        float aLY = cd[6 + 3 * 15 + 1], aLv = cd[6 + 3 * 15 + 2];
                        float aRY = cd[6 + 3 * 16 + 1], aRv = cd[6 + 3 * 16 + 2];
                        if (noseV >= 0.6f && hLv >= 0.5f && hRv >= 0.5f) {
                            float hipMidY = (hLY + hRY) / 2f;
                            boolean ankleAbove = (aLv >= 0.6f && aLY < hipMidY - 0.10f * boxH)
                                    || (aRv >= 0.6f && aRY < hipMidY - 0.10f * boxH);
                            if (ankleAbove && noseY > hipMidY + 0.25f * boxH) {
                                geoRej++;
                                continue;
                            }
                        }
                    }
                    out.add(new float[]{x1, y1, x2, y2, cd[0]});
                    if (cd.length >= 57) {
                        float[] rp = new float[55];
                        System.arraycopy(cd, 2, rp, 0, 4);
                        System.arraycopy(cd, 6, rp, 4, 51);
                        rawPoses.add(rp);
                    }
                }
                lastRawPoses = rawPoses.toArray(new float[0][]);
                if (geoRej > 0) {
                    long nowGeo = System.currentTimeMillis();
                    if (nowGeo - lastGeoRejLogMs > 5000) {
                        lastGeoRejLogMs = nowGeo;
                        log("AI pose REJgeo x" + geoRej + " (skeleton terbalik)");
                    }
                }
            } finally {
                if (result != null) result.close();
                input.close();
            }
            if (surfaceView instanceof AiOverlayView) {
                ((AiOverlayView) surfaceView).tvBoxes = new float[0][];
            }
        } catch (Throwable th) {
            log("AI person model error: " + th);
        }
        return out;
    }

    private float[] tensorFloats(OrtSession.Result result, String name) throws Exception {
        OnnxTensor t = (OnnxTensor) result.get(name).get();
        java.nio.FloatBuffer fb = t.getFloatBuffer();
        float[] arr = new float[fb.remaining()];
        fb.get(arr);
        return arr;
    }

    private byte[] tensorBytes(OrtSession.Result result, String name) throws Exception {
        OnnxTensor t = (OnnxTensor) result.get(name).get();
        java.nio.ByteBuffer bb = t.getByteBuffer();
        byte[] arr = new byte[bb.remaining()];
        bb.get(arr);
        return arr;
    }

    private float[] smallGray(Bitmap bmp) {
        final int MW = 160, MH = 90;
        Bitmap small = Bitmap.createScaledBitmap(bmp, MW, MH, true);
        int[] px = new int[MW * MH];
        small.getPixels(px, 0, MW, 0, 0, MW, MH);
        if (small != bmp) small.recycle();
        float[] gray = new float[MW * MH];
        for (int i = 0; i < px.length; i++) {
            int p = px[i];
            gray[i] = 0.299f * ((p >> 16) & 0xFF) + 0.587f * ((p >> 8) & 0xFF) + 0.114f * (p & 0xFF);
        }
        return gray;
    }

    // Estimasi pergeseran global isi frame (akibat gerakan kamera)
    // antar dua snapshot abu 160x90 via pencarian SAD kasar.
    // Mengembalikan {dx, dy} dalam piksel grid kecil (konten bergeser
    // ke kanan dx, ke bawah dy dari frame sebelumnya ke frame ini).
    private float[] estimateGlobalShift(float[] prev, float[] cur) {
        final int MW = 160, MH = 90, R = 20, STEP = 2;
        float bestErr = Float.MAX_VALUE;
        float err0 = Float.MAX_VALUE; // error SAD pada shift (0,0) = acuan "kamera diam"
        int bestDx = 0, bestDy = 0;
        for (int dy = -R; dy <= R; dy += STEP) {
            for (int dx = -R; dx <= R; dx += STEP) {
                float sum = 0;
                int cnt = 0;
                for (int y = 8; y < MH - 8; y += 2) {
                    int cy = y + dy;
                    if (cy < 0 || cy >= MH) continue;
                    for (int x = 8; x < MW - 8; x += 2) {
                        int cx = x + dx;
                        if (cx < 0 || cx >= MW) continue;
                        sum += Math.abs(cur[cy * MW + cx] - prev[y * MW + x]);
                        cnt++;
                    }
                }
                if (cnt > 0) {
                    float mean = sum / cnt;
                    if (dx == 0 && dy == 0) err0 = mean;
                    if (mean < bestErr) { bestErr = mean; bestDx = dx; bestDy = dy; }
                }
            }
        }
        return new float[]{bestDx, bestDy, bestErr, err0};
    }

    // Perbarui kecepatan semu kamera (EMA) dari geseran antar-snapshot.
    // Dipakai AiOverlayView untuk menggeser kotak mengikuti gerakan
    // kamera sejak snapshot kotak itu diambil (kompensasi pan).
    private float[] updateCamVelocity(Bitmap bmp) {
        float[] gray = smallGray(bmp);
        float[] shiftNorm = new float[]{0f, 0f};
        if (prevShiftGray != null && curGrabMs > prevShiftGrabMs) {
            float[] sh = estimateGlobalShift(prevShiftGray, gray);
            float dt = (curGrabMs - prevShiftGrabMs) / 1000f;
            // Shift hanya diterima bila kamera BENAR berpindah: geseran
            // melewati deadband DAN error SAD terbaik membaik >=15%
            // terhadap shift-nol. Tanpa gerbang kedua, SAD mengunci
            // gerakan subjek saat kamera diam -> box ikut bergeser
            // beberapa cm lalu balik (drift geter teramati user).
            boolean trulyMoved = !(Math.abs(sh[0]) <= 6 && Math.abs(sh[1]) <= 6)
                    && sh.length >= 4 && sh[3] > 0 && sh[2] < 0.85f * sh[3];
            if (!trulyMoved) {
                // Deadband: geseran kecil / tak meyakinkan = noise pengukuran.
                camVelX *= 0.7f;
                camVelY *= 0.7f;
            } else if (dt > 0.05f && dt < 3f) {
                float vx = (sh[0] / 160f) / dt;
                float vy = (sh[1] / 90f) / dt;
                camVelX = 0.75f * camVelX + 0.25f * vx;
                camVelY = 0.75f * camVelY + 0.25f * vy;
                shiftNorm[0] = sh[0] / 160f;
                shiftNorm[1] = sh[1] / 90f;
            }
        } else {
            camVelX = 0f;
            camVelY = 0f;
        }
        prevShiftGray = gray;
        prevShiftGrabMs = curGrabMs;
        if (surfaceView instanceof AiOverlayView) {
            ((AiOverlayView) surfaceView).camVelX = camVelX;
            ((AiOverlayView) surfaceView).camVelY = camVelY;
        }
        return shiftNorm;
    }

    // Deteksi gerak frame-diff: menangkap bayi merangkak/berguling yang
    // sering kelewat dari detektor orang bawaan kamera.
    private void runMotionDiff(Bitmap bmp) {
        final int MW = 160, MH = 90;
        Bitmap small = Bitmap.createScaledBitmap(bmp, MW, MH, true);
        int[] px = new int[MW * MH];
        small.getPixels(px, 0, MW, 0, 0, MW, MH);
        if (small != bmp) small.recycle();
        float[] gray = new float[MW * MH];
        for (int i = 0; i < px.length; i++) {
            int p = px[i];
            gray[i] = 0.299f * ((p >> 16) & 0xFF) + 0.587f * ((p >> 8) & 0xFF) + 0.114f * (p & 0xFF);
        }
        ArrayList<float[]> boxes = new ArrayList<float[]>();
        boolean ptzMoving = System.currentTimeMillis() - lastPtzStartMs < 2000
                || (playRequested && playerHandle >= 0 && System.currentTimeMillis() - lastPtzStartMs < 2000);
        if (prevGray == null || ptzMoving || prevGray.length != gray.length) {
            prevGray = gray;
            if (surfaceView instanceof AiOverlayView) {
                // Saat tracking aktif, pertahankan kotak gerak terakhir
                // sebagai target fallback — jangan dikosongkan.
                if (followEnabled && lastMotionBox != null) {
                    ((AiOverlayView) surfaceView).motionBoxes = new float[][]{lastMotionBox};
                } else {
                    ((AiOverlayView) surfaceView).motionBoxes = new float[0][];
                }
            }
            return;
        }
        // Grid 16x9 sel: tandai sel yang berubah banyak.
        int cellsX = 16, cellsY = 9, cw = MW / cellsX, ch = MH / cellsY;
        int marked = 0, minCx = cellsX, maxCx = -1, minCy = cellsY, maxCy = -1;
        for (int cyi = 0; cyi < cellsY; cyi++) {
            for (int cxi = 0; cxi < cellsX; cxi++) {
                float sum = 0;
                for (int y = cyi * ch; y < (cyi + 1) * ch; y++) {
                    for (int x = cxi * cw; x < (cxi + 1) * cw; x++) {
                        sum += Math.abs(gray[y * MW + x] - prevGray[y * MW + x]);
                    }
                }
                float mean = sum / (cw * ch);
                if (mean > 14f) {
                    marked++;
                    if (cxi < minCx) minCx = cxi;
                    if (cxi > maxCx) maxCx = cxi;
                    if (cyi < minCy) minCy = cyi;
                    if (cyi > maxCy) maxCy = cyi;
                }
            }
        }
        prevGray = gray;
        if (marked >= 2 && marked <= cellsX * cellsY * 2 / 5) {
            float x1 = (float) minCx / cellsX, x2 = (float) (maxCx + 1) / cellsX;
            float y1 = (float) minCy / cellsY, y2 = (float) (maxCy + 1) / cellsY;
            if (insideZone((x1 + x2) / 2f, (y1 + y2) / 2f)) {
                float[] mb = new float[]{x1, y1, x2, y2};
                boxes.add(mb);
                lastMotionBox = mb;
                lastMotionMs = System.currentTimeMillis();
            }
        }
        // Kotak gerak menetap 2,5 detik agar tidak sekilas hilang.
        if (boxes.isEmpty() && lastMotionBox != null
                && System.currentTimeMillis() - lastMotionMs < 2500
                && insideZone((lastMotionBox[0] + lastMotionBox[2]) / 2f,
                        (lastMotionBox[1] + lastMotionBox[3]) / 2f)) {
            boxes.add(lastMotionBox);
        }
        if (surfaceView instanceof AiOverlayView) {
            ((AiOverlayView) surfaceView).motionBoxes = boxes.toArray(new float[0][]);
        }
    }

    private static float[] largestBox(float[][] boxes) {
        float[] best = null;
        float bestArea = -1;
        if (boxes != null) {
            for (float[] b : boxes) {
                float a = (b[2] - b[0]) * (b[3] - b[1]);
                if (a > bestArea) { bestArea = a; best = b; }
            }
        }
        return best;
    }

    // Stop terjadwal: satu-satunya jalur berhenti untuk gerakan tracking.
    // Durasi sudah dihitung di awal gerak (budget/rate), jadi tidak ada
    // lagi penantian "eStop lewat nol" dari error berisik.
    private final Runnable followTimedStop = new Runnable() {
        @Override public void run() {
            if (followType >= 0) {
                log("TRACK STOP terjadwal type=" + followType
                        + " durMs=" + (System.currentTimeMillis() - followMoveStartMs));
            }
            stopFollowMove();
        }
    };

    // Stop pulse zoom terjadwal (zoom-out untuk fit, atau zoom-in sekali
    // bila terbukti arah zoom-out terbalik di kamera ini).
    private final Runnable followZoomStop = new Runnable() {
        @Override public void run() {
            if (!zoomActive) return;
            final int zt = zoomTypeActive;
            zoomActive = false;
            zoomCooldownUntilMs = System.currentTimeMillis() + 4000;
            log("TRACK ZOOM STOP type=" + zt);
            ptz(zt, 1, 2);
        }
    };

    private void stopZoomPulse() {
        mainHandler.removeCallbacks(followZoomStop);
        if (zoomActive) {
            final int zt = zoomTypeActive;
            zoomActive = false;
            zoomCooldownUntilMs = System.currentTimeMillis() + 4000;
            mainHandler.post(() -> ptz(zt, 1, 2));
        }
    }

    private void stopFollowMove() {
        mainHandler.removeCallbacks(followTimedStop);
        stopZoomPulse();
        followGen++;
        followPendingType = -1;
        followPendingCount = 0;
        followCooldownUntilMs = System.currentTimeMillis() + 900;
        if (followType >= 0) {
            final int ft = followType, fs = followSpeed;
            lastStoppedType = ft;
            lastStoppedMs = System.currentTimeMillis();
            followType = -1;
            mainHandler.post(() -> ptz(ft, 1, fs));
        }
    }

    // Tombol PTZ manual ditekan: tracking mundur total dan tidak boleh
    // mengambil alih lagi selama 1,5 dtk supaya tidak melawan user.
    private void cancelFollowForManual() {
        lastManualPtzMs = System.currentTimeMillis();
        mainHandler.removeCallbacks(followTimedStop);
        stopZoomPulse();
        followGen++;
        followPendingType = -1;
        followPendingCount = 0;
        followSmooth = null;
        followVelX = 0f;
        followVelY = 0f;
        followCooldownUntilMs = System.currentTimeMillis() + 1500;
        if (followType >= 0) {
            final int ft = followType, fs = followSpeed;
            followType = -1;
            mainHandler.post(() -> ptz(ft, 1, fs));
        }
    }

    // Tracking multi-orang anti-hunting: target = pusat gabungan (union)
    // semua kotak orang tersmoothing, supaya semua orang muat di frame
    // dan tidak ada perang kunci-target (permintaan user).
    //
    // Kenapa bukan PD kontinu: pada sesi terukur sebelumnya, derivatif
    // dari error mentah + ekstrapolasi kecepatan memicu START saat target
    // sudah di tengah (ex=0.02) dan membalik arah tiap beberapa detik.
    // Kontrol baru bersifat langkah-terbatas:
    // 1) pusat union di-clamp ke frame, dilimit laju perubahannya, dan
    //    di-EMA — lonjakan akibat jumlah kotak berubah tidak meloncat;
    // 2) deadzone posisi nyata pan 0.14 / tilt 0.17: di dalam tidak gerak;
    // 3) arah harus konsisten 2 tick (kecuali error besar >=0.32);
    // 4) durasi gerak dihitung dari budget error / laju sudut terkalibrasi
    //    dikurangi cadangan delay perintah, lalu STOP terjadwal;
    // 5) jeda tenang 0.9 dtk sesudah stop untuk mengukur posisi nyata
    //    sebelum koreksi berikutnya (plant punya delay cloud ~0.3 dtk);
    // 6) anti-ketinggalan: kecepatan grup (diukur saat kamera diam)
    //    memberi lead bidik 0.5 dtk, deadzone menyusut saat orang
    //    bergerak menjauh, cooldown koreksi searah hanya 0.4 dtk;
    // 7) zoom-fit: union >86% frame -> zoom-out pulse agar orang full
    //    (maks 4 pulse per episode fit, cooldown 4 dtk).
    // Kehilangan target = STOP segera (pengaman anti-muter ke belakang).
    private void aiFollowTick() {
        long now = System.currentTimeMillis();
        float[][] src = (surfaceView instanceof AiOverlayView)
                ? ((AiOverlayView) surfaceView).personBoxes : null;
        if (childLockEnabled) {
            // Terkunci ke anak: ikuti hanya kotak anak. Belum terkunci /
            // anak hilang: berhenti, jangan mengikuti orang lain (ibu).
            float[] cb = (surfaceView instanceof AiOverlayView)
                    ? ((AiOverlayView) surfaceView).childBox : null;
            if (cb == null) {
                followConfirm = 0;
                followSmooth = null;
                followVelX = 0f;
                followVelY = 0f;
                followPendingType = -1;
                followPendingCount = 0;
                stopFollowMove();
                return;
            }
            src = new float[][]{cb};
        }
        float minX = 1e9f, minY = 1e9f, maxX = -1e9f, maxY = -1e9f;
        int cnt = 0;
        if (src != null) {
            for (float[] b : src) {
                // Ambang follow 0.34 (bukan 0.50): semua kotak terbit sudah
                // lolos latch peak>=0.50, jadi yang skornya turun sesaat
                // saat bergerak/blur tetap dikejar; benda yang tidak pernah
                // mencapai 0.50 (sepeda/tirai) tidak pernah terbit sama sekali.
                // 0.34 (mendekati lantai publish 0.32) mencegah box gabungan
                // bayi+dewasa yang skor halusnya berosilasi 0.37-0.47 keluar-
                // masuk grup follow dan membuat pusat union meloncat.
                if (b == null || b.length < 5 || b[4] < 0.34f) continue;
                if ((b[3] - b[1]) < 0.12f) continue;
                float bcx2 = (b[0] + b[2]) / 2f, bcy2 = (b[1] + b[3]) / 2f;
                if (bcx2 < -0.05f || bcx2 > 1.05f || bcy2 < -0.05f || bcy2 > 1.05f) continue;
                float x1 = clamp01(b[0]), y1 = clamp01(b[1]);
                float x2 = clamp01(b[2]), y2 = clamp01(b[3]);
                if (x2 - x1 < 0.03f || y2 - y1 < 0.12f) continue;
                minX = Math.min(minX, x1); minY = Math.min(minY, y1);
                maxX = Math.max(maxX, x2); maxY = Math.max(maxY, y2);
                cnt++;
            }
        }
        if (cnt == 0) {
            followConfirm = 0;
            followSmooth = null;
            followVelX = 0f;
            followVelY = 0f;
            followPendingType = -1;
            followPendingCount = 0;
            stopFollowMove();
            return;
        }
        float ucx = (minX + maxX) / 2f, ucy = (minY + maxY) / 2f;
        float fit = Math.max(maxX - minX, maxY - minY);
        if (fit < 0.70f) {
            zoomPulses = 0;
            zoomBadDirection = false;
            zoomSizeBefore = 0f;
        }
        if (followSmooth == null) {
            followSmooth = new float[]{ucx, ucy};
            followVelX = 0f;
            followVelY = 0f;
        } else {
            // EMA 0.35 + limit langkah 0.08/tick: pusat tidak bisa melompat
            // walau kotak gabung/hilang mendadak, tapi cukup cepat mengikuti
            // orang berjalan (sebelumnya 0.05/tick tertinggal).
            float sx = (ucx - followSmooth[0]) * 0.35f;
            float sy = (ucy - followSmooth[1]) * 0.35f;
            sx = Math.max(-0.08f, Math.min(0.08f, sx));
            sy = Math.max(-0.08f, Math.min(0.08f, sy));
            float dtTick = lastTickMs > 0 ? (now - lastTickMs) / 1000f : 0.5f;
            dtTick = Math.max(0.1f, Math.min(2f, dtTick));
            if (followType < 0 && !zoomActive) {
                // Kecepatan grup hanya diukur saat kamera diam: saat PTZ
                // bergerak, pergeseran pusat adalah efek gerakan kamera
                // sendiri, bukan gerakan orang.
                followVelX = 0.55f * followVelX + 0.45f * clampVel(sx / dtTick);
                followVelY = 0.55f * followVelY + 0.45f * clampVel(sy / dtTick);
            } else {
                followVelX *= 0.7f;
                followVelY *= 0.7f;
            }
            followSmooth[0] += sx;
            followSmooth[1] += sy;
        }
        lastTickMs = now;
        followConfirm++;
        if (followType >= 0) return; // gerak terjadwal jalan; stop terjadwal yg memutuskan
        if (zoomActive) return;
        if (now - lastManualPtzMs < 1500) return;

        float ex0 = followSmooth[0] - 0.5f;
        float ey0 = followSmooth[1] - 0.5f;
        // Lead antisipasi: bidik titik 0.5 dtk di depan pusat grup bila
        // grup bergerak, dibatasi 0.10 frame, supaya langkah koreksi
        // mendarat di tempat orang akan berada (bukan tertinggal di
        // posisi lama). Diam bila kecepatan kecil (anti-hunting tetap).
        // Saat frame hampir penuh, "kecepatan" pusat grup sering hanya
        // efek box gabungan berubah bentuk, bukan orang berpindah:
        // lead diperkecil separuh agar tidak memicu langkah palsu.
        float leadScale = fit > 0.80f ? 0.25f : 0.5f;
        float leadX = Math.abs(followVelX) > 0.06f
                ? Math.max(-0.10f, Math.min(0.10f, followVelX * leadScale)) : 0f;
        float leadY = Math.abs(followVelY) > 0.06f
                ? Math.max(-0.10f, Math.min(0.10f, followVelY * leadScale)) : 0f;
        float ex = ex0 + leadX;
        float ey = ey0 + leadY;
        boolean outX = Math.abs(followVelX) > 0.08f && ex0 != 0f
                && ((followVelX > 0) == (ex0 > 0));
        boolean outY = Math.abs(followVelY) > 0.08f && ey0 != 0f
                && ((followVelY > 0) == (ey0 > 0));
        // Deadzone menyusut saat orang bergerak menjauh dari tengah
        // (cegah ketinggalan menuju tepi), tetap lebar saat diam.
        // Saat orang makin memenuhi frame, deadzone dilebarkan bertahap
        // (mulai fit 0.70, maks +0.16): tidak ada pan/tilt yang bisa
        // memuat semua lebih baik (zoom-fit yang menangani), dan pusat
        // union yang meloncat karena box tepi/box gabungan berubah
        // bentuk tidak lagi menggeser kamera kiri-kanan.
        float fitExtra = fit > 0.70f ? Math.min(0.16f, (fit - 0.70f) * 0.8f) : 0f;
        final float DZ_PAN = (outX ? 0.10f : 0.14f) + fitExtra;
        final float DZ_TILT = (outY ? 0.12f : 0.17f) + fitExtra;
        float rPan = Math.abs(ex) / DZ_PAN;
        float rTilt = Math.abs(ey) / DZ_TILT;
        if (rPan < 1f && rTilt < 1f) {
            followPendingType = -1;
            followPendingCount = 0;
        // Zoom-fit agar orang full di frame: bila union orang >86% frame,
        // pan/tilt saja tidak cukup (orang memang lebih besar dari FOV).
        // Zoom-out pulse singkat, cooldown 4 dtk, maks 4 pulse/sesi.
        // Arah ZOOM_OUT device terverifikasi melebar di HP ini (vendor
        // enum 8); tidak ada cek arah berbasis fit karena fit juga naik
        // saat orang mendekati kamera (terconfound jarak subjek).
        if (fit > 0.86f && now >= zoomCooldownUntilMs && zoomPulses < 4) {
            zoomTypeActive = ZOOM_OUT;
            zoomActive = true;
            zoomPulses++;
            log("TRACK ZOOM-OUT fit=" + String.format("%.2f", fit) + " pulse=" + zoomPulses);
            mainHandler.post(() -> ptz(ZOOM_OUT, 0, 2));
            mainHandler.removeCallbacks(followZoomStop);
            mainHandler.postDelayed(followZoomStop, 600);
            return;
        }

            return;
        }
        boolean isPan = rPan >= rTilt;
        int wantType = isPan ? (ex > 0 ? PAN_LEFT : PAN_RIGHT)
                             : (ey > 0 ? TILT_DOWN : TILT_UP);
        float ae = isPan ? Math.abs(ex) : Math.abs(ey);
        // Anti flip-flop: membalik arah dari langkah terakhir pada sumbu
        // yang sama hanya untuk error besar (>=0.30) dalam 5 dtk terakhir.
        // Error kecil bolak-balik adalah khas pusat union yang meloncat
        // karena box tepi flicker, bukan orang benar-benar berpindah sisi.
        boolean opposite = (lastStoppedType == PAN_LEFT && wantType == PAN_RIGHT)
                || (lastStoppedType == PAN_RIGHT && wantType == PAN_LEFT)
                || (lastStoppedType == TILT_UP && wantType == TILT_DOWN)
                || (lastStoppedType == TILT_DOWN && wantType == TILT_UP);
        if (opposite && lastStoppedType >= 0 && now - lastStoppedMs < 5000 && ae < 0.30f) {
            followPendingType = -1;
            followPendingCount = 0;
            return;
        }
        // Koreksi lanjutan searah dengan langkah sebelumnya tidak perlu
        // menunggu jeda tenang penuh: orang yang masih bergerak menjauh
        // dikejar lagi setelah 0.4 dtk. Arah baru tetap cooldown 0.9 dtk
        // (mencegah pantulan akibat pengukuran basi).
        long earliest = (wantType == lastStoppedType && lastStoppedType >= 0)
                ? lastStoppedMs + 400 : followCooldownUntilMs;
        if (now < earliest) return;
        if (wantType == followPendingType) {
            followPendingCount++;
        } else {
            followPendingType = wantType;
            followPendingCount = 1;
        }
        boolean outwardFast = isPan ? (outX && Math.abs(followVelX) > 0.08f)
                                    : (outY && Math.abs(followVelY) > 0.08f);
        if (followPendingCount < 2 && ae < 0.32f && !outwardFast) return;

        int wantSpeed;
        float rate;
        float settleMargin;
        if (isPan) {
            wantSpeed = (ae > 0.36f
                    || (outX && Math.abs(followVelX) > 0.08f && ae > 0.15f)) ? 2 : 1;
            rate = wantSpeed == 2 ? 0.30f : 0.14f;
            settleMargin = 0.07f;
        } else {
            wantSpeed = (ae > 0.35f
                    || (outY && Math.abs(followVelY) > 0.08f && ae > 0.18f)) ? 2 : 1;
            rate = wantSpeed == 2 ? 0.20f : 0.12f;
            settleMargin = 0.09f;
        }
        // Budget gerak: berhenti menyisakan settleMargin di dalam deadzone,
        // dikurangi perjalanan selama delay perintah stop (~0.25 dtk).
        float budget = Math.max(0.04f, ae - settleMargin - rate * 0.25f);
        if (outwardFast) {
            // Orang bergerak menjauh: kejar posisi proyeksinya 0.8 dtk ke
            // depan (selama siklus koreksi ini berjalan ia terus bergerak).
            // Tanpa ini langkah minimum 285ms hanya menempuh ~0.04 frame
            // sementara orangnya sudah jalan 0.2 frame — tertinggal.
            float velAxis = Math.abs(isPan ? followVelX : followVelY);
            float proj = ae + velAxis * 0.8f - 0.03f - rate * 0.25f;
            if (proj > budget) budget = proj;
        }
        long dur = Math.max(250, Math.min(2200, (long) (budget / rate * 1000f)));

        followType = wantType;
        followSpeed = wantSpeed;
        followMoveStartMs = now;
        followGen++;
        followPendingType = -1;
        followPendingCount = 0;
        log("TRACK START ex=" + String.format("%.2f", ex) + " ey=" + String.format("%.2f", ey)
                + " type=" + wantType + " spd=" + wantSpeed + " dur=" + dur
                + "ms lat=" + ptzLatencyMs + "ms grup=" + cnt
                + " vel=" + String.format("%.2f,%.2f", followVelX, followVelY)
                + " fit=" + String.format("%.2f", fit));
        mainHandler.post(() -> ptz(wantType, 0, wantSpeed));
        mainHandler.removeCallbacks(followTimedStop);
        mainHandler.postDelayed(followTimedStop, dur);
    }

    private static float clampIntegral(float v) {
        return Math.max(-0.6f, Math.min(0.6f, v));
    }

    private static float centerDist(float[] a, float[] b) {
        float dx = (a[0] + a[2]) / 2f - (b[0] + b[2]) / 2f;
        float dy = (a[1] + a[3]) / 2f - (b[1] + b[3]) / 2f;
        return (float) Math.hypot(dx, dy);
    }

    // ------------------------------------------------------------------ SDK callback

    @Override
    public int OnFunSDKResult(Message message, MsgContent mc) {
        if (message.what == 5508) lastFrameMs = System.currentTimeMillis();
        if (message.what == 5105 && ptzLastSentMs > 0) {
            long lat = System.currentTimeMillis() - ptzLastSentMs;
            if (lat >= 0 && lat < 5000) {
                ptzLatencyMs = (long) (0.7f * ptzLatencyMs + 0.3f * lat);
            }
            ptzLastSentMs = 0;
        }
        // Msg statistik frame (5508 dst) datang tiap detik — throttle
        // supaya log UI tidak churn dan mengganggu surface video.
        if (message.what == 5508 || message.what == 5516 || message.what == 5517) {
            mediaStatCount++;
            if (mediaStatCount % 20 != 1) return 0;
        }
        String pStr = "";
        if (mc != null && mc.pData != null) {
            pStr = printableStrings(mc.pData, 25);
        }
        log("SDK msg what=" + message.what + " arg1=" + message.arg1 + " arg2=" + message.arg2
                + " str=" + trunc(mc != null ? mc.str : null, 300)
                + " pDataLen=" + (mc != null && mc.pData != null ? mc.pData.length : -1)
                + " pDataStr=[ " + pStr + " ]");

        if (message.what == 5501 && message.arg1 == -11302) {
            // -11302 = LOGIN_USER_NOEXIST level-device (token lokal basi).
            // Jangan biarkan watchdog mengulang play berkala.
            recoverStaleDeviceToken();
            return 0;
        }
        if (message.what == 5507) {
            // MediaSnapImage selesai: mc.str = path jpg. File ai_tmp.jpg
            // diserahkan ke pipeline deteksi AI di HP; selain itu hanya
            // snapshot manual tombol.
            if (message.arg1 == 0) lastFrameMs = System.currentTimeMillis();
            grabInFlight = false;
            final String path5507 = mc != null ? mc.str : null;
            log("MediaSnapImage selesai path=" + path5507);
            if (aiEnabled && path5507 != null && path5507.endsWith("ai_tmp.jpg") && !aiBusy) {
                aiBusy = true;
                aiExec.execute(new Runnable() {
                    @Override public void run() { processAiFrame(path5507); }
                });
            }
            return 0;
        }
        if (message.what == MSG_SYS_GET_DEV_INFO_BY_USER) {
            if (message.arg1 >= 0) {
                log("LOGIN XM BERHASIL (arg1=" + message.arg1 + ")");
                saveLoginParams();
                extractDevIdCandidate(mc);
                if (!devListRequested) {
                    devListRequested = true;
                    int r = FunSDK.SysGetCurrentUserDevList(hUser, 0);
                    log("SysGetCurrentUserDevList ret=" + r + " (hasil async msg 5093)");
                }
                if (pendingResumePlay) {
                    pendingResumePlay = false;
                    mainHandler.post(() -> doPlay());
                }
            } else {
                log("LOGIN GAGAL arg1=" + message.arg1
                        + " (-604000 password salah, -604025 user tidak ada, -100000 EE_ERROR generik)");
                // Persis D4.c.OnFunSDKResult retry: kode -99988/-99993/-99987, seq<2 -> ulang seq+1.
                int retryCode = message.arg1;
                int seq = mc != null ? mc.seq : 0;
                if ((retryCode == -99988 || retryCode == -99993 || retryCode == -99987)
                        && seq < 2 && lastUserEnc != null) {
                    int r = FunSDK.SysGetDevList(hUser, lastUserEnc, lastPass, seq + 1);
                    log("RETRY SysGetDevList seq=" + (seq + 1) + " ret=" + r);
                }
            }
        } else if (message.what == MSG_SYS_GET_CURRENT_USER_DEV_LIST) {
            log("Daftar device (format mentah di atas) arg1=" + message.arg1);
            extractDevIdCandidate(mc);
        } else if (message.what == MSG_DEV_PTZ_CONTROL) {
            log("Hasil PTZ arg1=" + message.arg1);
        }
        return 0;
    }

    private void extractDevIdCandidate(MsgContent mc) {
        // JANGAN pakai mc.str sebagai sumber SN: isinya string user-info
        // (name=/uaes=/paes=/sysUserName=) — token pertamanya fragmen username,
        // itu bug v2 yang bikin RealPlay/OFFLINE dengan serial yang salah.
        // SN yang benar ada di pData (struct SDBDeviceInfo dari msg 5093/5000).
        String pHex = mc != null && mc.pData != null ? printableStrings(mc.pData, 200) : "";
        List<String> candidates = new ArrayList<String>();
        Matcher m = Pattern.compile("[A-Za-z0-9][A-Za-z0-9\\-]{3,31}").matcher(pHex);
        while (m.find()) {
            String tok = m.group();
            if (!candidates.contains(tok)) candidates.add(tok);
        }
        log("Kandidat SN dari pData device: " + candidates);

        String sn = null;
        // 1) SN kamera XM pada device user: 16 karakter hex di pData.
        Matcher hex = Pattern.compile("\\b[0-9a-fA-F]{16}\\b").matcher(pHex);
        if (hex.find()) sn = hex.group();
        // 2) Fallback paling bisa dipercaya: file config SDK dibuat dari
        //    data device login: <external>/CSee/.ConfigPath/XConfigFiles/.<SN>_dev_info_modification_record.txt
        if (sn == null) {
            File ext = getExternalFilesDir(null);
            if (ext != null) {
                File dir = new File(ext, "CSee/.ConfigPath/XConfigFiles");
                File[] files = dir.listFiles();
                if (files != null) {
                    Pattern fn = Pattern.compile("^\\.?(.+)_dev_info_modification_record\\.txt$");
                    for (File f : files) {
                        Matcher fm = fn.matcher(f.getName());
                        if (fm.find()) { sn = fm.group(1); break; }
                    }
                }
            }
        }
        if (sn != null) {
            devEt.setText(sn);
            currentDevId = sn;
            log("DevID terisi dari data device: " + sn + " (koreksi manual di field bila ada >1 kamera)");
            // Auto-play: login device di dalam RealPlayEx memakan ±6 detik
            // (terukur di log native), jadi mulai segera setelah SN diketahui
            // agar gambar langsung muncul tanpa tap Play manual.
            if (!playRequested && playerHandle < 0) {
                playRequested = true;
                if (surfaceSized) startPlay();
                else log("auto-play: menunggu surfaceChanged");
            }
        } else {
            log("SN tidak ditemukan otomatis — isi manual field Device SN dari iCSee.");
        }
    }

    private static String trunc(String s, int max) {
        if (s == null) return "null";
        return s.length() > max ? s.substring(0, max) + "..." : s;
    }

    // ------------------------------------------------------------------ surface / lifecycle

    @Override public void surfaceCreated(SurfaceHolder holder) {
        surfaceReady = true;
        log("surfaceCreated");
    }

    @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        // Mulai play setelah ukuran surface terpasang (viewWidth/Height
        // GLSurfaceView20 terisi di onSurfaceChanged GL-nya) — meniru app
        // asli yang RealPlay setelah window terpasang di layout.
        if (width > 0 && height > 0) {
            surfaceSized = true;
            if (playRequested && playerHandle < 0) startPlay();
        }
    }

    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        surfaceReady = false;
        surfaceSized = false;
        stopPlayer();
    }

    // Stop player agar drawer/tekstur GL tidak basi melewati context loss:
    // app background -> EGL context mati; saat foreground context baru
    // dibuat tapi field ukuran tekstur drawer lama tetap menunjuk tekstur
    // invalid -> glError 0x502 tiap frame -> layar hijau permanen.
    // App asli stop di pause (XMMediaPlayer.u). Restart otomatis terjadi
    // di surfaceChanged bila playRequested.
    private void stopPlayer() {
        stopTalk();
        stopFollowMove();
        followSmooth = null;
        mainHandler.removeCallbacks(streamWatchdog);
        mainHandler.removeCallbacks(aiGrab);
        grabInFlight = false;
        if (surfaceView instanceof AiOverlayView) {
            ((AiOverlayView) surfaceView).personBoxes = new float[0][];
            ((AiOverlayView) surfaceView).motionBoxes = new float[0][];
        }
        try {
            if (playerHandle >= 0) {
                if (soundOn) FunSDK.MediaSetSound(playerHandle, 0, 0);
                FunSDK.MediaStop(playerHandle);
                playerHandle = -1;
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        stopPlayer();
        // Catatan: TIDAK SysLogout di sini — supaya token auto-login awet.
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (surfaceView != null) surfaceView.onResume();
    }

    @Override
    protected void onPause() {
        if (lastPtzType >= 0) ptz(lastPtzType, 1, lastPtzSpeed);
        stopPlayer();
        if (surfaceView != null) surfaceView.onPause();
        super.onPause();
    }

    // ---------------------------------------------------------- recovery -11302
    // -11302 (EMSG_START_PLAY/5501) = LOGIN_USER_NOEXIST level-device:
    // MediaRealPlayEx login ke kamera memakai token device yang di-cache
    // SDK di USER_PWD_DB (password.txt) + CSFile.db. Bila cache itu basi
    // (kredensial device berubah / sesi lama mati paksa), login cloud XM
    // tetap BERHASIL dan SysGetDevEncToken tetap ret=0, tapi login RPS
    // gagal terus. App asli tidak kena karena DB lokalnya sendiri sehat.
    // Recovery: stop loop watchdog, SysLogout, hapus DB token device
    // lokal (token akun di prefs dipertahankan), auto-login ulang agar
    // SysGetDevEncToken mengambil token segar, lalu resume play.
    // Dibatasi 1x per 2 menit agar tidak hammering server RPS.
    // Manual equivalent: pm clear sample.ptzsample lalu login manual.
    private void recoverStaleDeviceToken() {
        long now = System.currentTimeMillis();
        if (recovery11302InProgress) return;
        if (now - lastRecovery11302Ms < 120000) {
            log("BUG-11302: masih dalam jeda recovery, tidak mengulang play");
            playRequested = false;
            mainHandler.removeCallbacks(streamWatchdog);
            return;
        }
        recovery11302InProgress = true;
        lastRecovery11302Ms = now;
        mainHandler.post(new Runnable() {
            @Override public void run() {
                try {
                    log("BUG-11302 terdeteksi (LOGIN_USER_NOEXIST): reset token device lokal...");
                    pendingResumePlay = playRequested;
                    playRequested = false;
                    mainHandler.removeCallbacks(streamWatchdog);
                    stopPlayer();
                    try {
                        log("recovery11302: SysLogout ret=" + FunSDK.SysLogout(hUser, 0));
                    } catch (Throwable ignored) {
                    }
                    File pwd = new File(getFilesDir(), "CSee/.ConfigPath/password.txt");
                    boolean d1 = pwd.exists() && pwd.delete();
                    File ext = getExternalFilesDir(null);
                    boolean d2 = false;
                    if (ext != null) {
                        File cs = new File(ext, "CSee/CSFile.db");
                        d2 = cs.exists() && cs.delete();
                        new File(ext, "CSee/CSFile.db-wal").delete();
                        new File(ext, "CSee/CSFile.db-shm").delete();
                        new File(ext, "CSee/CSFile.db-journal").delete();
                    }
                    log("recovery11302: password.txt dihapus=" + d1 + " CSFile.db dihapus=" + d2);
                    recovery11302InProgress = false;
                    String saved = prefs != null ? prefs.getString("cur_params", "") : "";
                    if (saved != null && saved.length() > 0) {
                        log("recovery11302: auto-login ulang dengan token tersimpan...");
                        tryAutoLogin();
                    } else {
                        pendingResumePlay = false;
                        log("recovery11302: tidak ada token akun tersimpan — login manual XM sekarang, lalu Play Live.");
                    }
                } catch (Throwable th) {
                    recovery11302InProgress = false;
                    log("recovery11302 gagal: " + th);
                }
            }
        });
    }

    // ---------------------------------------------------------- simpan login
    // Tiruan AutoLoginManager asli: token disimpan dari
    // FunSDK.SysGetCurLoginParams() (format "accessToken=..&&refreshToken=..&&..",
    // diparsing AutoLoginManager.w), BUKAN password plaintext.
    // Saat start: SysInitBasicInfo({msg:at_basic_info, accesstoken, refreshtoken,
    // logintype:""}) seperti MyApplication.S(), lalu SysInitLocal(CSFile.db)
    // + SysGetDevList(hUser,"","",0) seperti D4.c.r()/consumer loginByLocal.

    private static String extractField(String str, String key) {
        if (str == null || key == null) return "";
        for (String part : str.split("&&")) {
            if (part.startsWith(key + "=")) return part.substring(key.length() + 1);
        }
        return "";
    }

    private void saveLoginParams() {
        try {
            String cur = FunSDK.SysGetCurLoginParams();
            if (cur == null || cur.length() == 0) {
                log("saveLogin: SysGetCurLoginParams kosong, skip");
                return;
            }
            SharedPreferences.Editor e = prefs.edit();
            e.putString("cur_params", cur);
            if (lastUserPlain != null) e.putString("username", lastUserPlain);
            else if (userEt.getText().length() > 0) e.putString("username", userEt.getText().toString().trim());
            String sn = devId();
            if (sn.length() > 0) e.putString("sn", sn);
            e.apply();
            log("saveLogin: params tersimpan (len=" + cur.length() + ", nilai tidak di-log)");
        } catch (Throwable th) {
            log("saveLogin gagal: " + th);
        }
    }

    private void tryAutoLogin() {
        try {
            String saved = prefs.getString("cur_params", "");
            if (saved == null || saved.length() == 0) {
                log("auto-login: belum ada params tersimpan (login manual dulu)");
                return;
            }
            String access = extractField(saved, "accessToken");
            String refresh = extractField(saved, "refreshToken");
            if (access.length() == 0) {
                log("auto-login: accessToken tidak ditemukan di params tersimpan, manual saja");
                return;
            }
            org.json.JSONObject basic = new org.json.JSONObject();
            basic.put("msg", "at_basic_info");
            basic.put("accesstoken", access);
            basic.put("refreshtoken", refresh);
            basic.put("logintype", "");
            FunSDK.SysInitBasicInfo(basic.toString());
            log("auto-login: SysInitBasicInfo dipasang (accessLen=" + access.length()
                    + " refreshLen=" + refresh.length() + ")");
            File ext = getExternalFilesDir(null);
            String csDb = ext != null ? new File(ext, "CSee/CSFile.db").getAbsolutePath() : "CSFile.db";
            log("auto-login: SysInitLocal ret=" + FunSDK.SysInitLocal(csDb));
            int r = FunSDK.SysGetDevList(hUser, "", "", 0);
            log("auto-login: SysGetDevList(\"\",\"\") ret=" + r + " (tunggu msg 5000)");
        } catch (Throwable th) {
            log("auto-login gagal: " + th + " (fallback login manual)");
        }
    }
}
