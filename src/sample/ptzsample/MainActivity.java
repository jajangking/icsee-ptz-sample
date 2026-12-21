package sample.ptzsample;

import android.app.Activity;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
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
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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
    private String playingDevId = "";
    private int lastPtzType = -1;
    private int lastPtzSpeed = 1;

    private int hUser = 0;
    private int playerHandle = -1;
    private boolean surfaceReady = false;
    private boolean surfaceSized = false;
    private boolean playRequested = false;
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

        surfaceView = new GLSurfaceView20(this);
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

        hUser = FunSDK.GetId(hUser, this);
        log("GetId -> hUser=" + hUser);
        // D4.c.initAccountLogin memanggil SysInitNet lagi di halaman login.
        log("SysInitNet (login page) ret=" + FunSDK.SysInitNet("", 0));
        tryAutoLogin();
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
                        ptz(type, 0, speed);
                        v.setPressed(true);
                        return true;
                    } else if (e.getAction() == MotionEvent.ACTION_UP
                            || e.getAction() == MotionEvent.ACTION_CANCEL) {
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
            log("MediaSetFluency(3) ret=" + FunSDK.MediaSetFluency(ph, 3, 0));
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
        }
        int r = FunSDK.DevPTZControl(hUser, dev, 0, controlType, startStop, Math.max(1, speed), 0);
        log("DevPTZControl type=" + controlType + " startStop=" + startStop + " speed=" + speed + " ret=" + r);
    }

    // ------------------------------------------------------------------ SDK callback

    @Override
    public int OnFunSDKResult(Message message, MsgContent mc) {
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

        if (message.what == 5507) {
            // MediaSnapImage selesai: mc.str = path jpg. Hanya untuk tombol
            // SNAPSHOT manual — live view tidak lagi memakai jalur ini
            // (sebelumnya polling snapshot tiap 300 ms ke ImageView).
            log("MediaSnapImage selesai path=" + (mc != null ? mc.str : null));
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
        try {
            if (playerHandle >= 0) {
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
