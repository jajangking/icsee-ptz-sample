package sample.ptzsample;

import android.app.Activity;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.opengl.GLSurfaceView;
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
import android.widget.ImageView;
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
 *  - live player a7.b -> FunSDK.MediaRealPlayEx(hUser, devId, channel, streamType, shared, surfaceView, 0)
 *    return value = player handle.
 *  - snapshot XMMediaPlayer.i/j -> FunSDK.MediaSnapImage(player, path.jpg, 0)
 *  - record XMMediaPlayer -> FunSDK.MediaStartRecord(player, path.mp4, 0) / MediaStopRecord(player, 0)
 *  - PTZ MonitorBottomPresenter.W -> FunSDK.DevPTZControl(hUser, devId, channel, controlType, startStop, speed, 0)
 *    controlType dari SDKCONST.PTZ_ControlType; speed horizontal = 4, vertikal = 2 (Y=1.0).
 *  - callback: daftar via FunSDK.GetId(0, this), pesan masuk ke OnFunSDKResult(msg, MsgContent).
 */
public class MainActivity extends Activity implements IFunSDKResult, SurfaceHolder.Callback {
    private static final String TAG = "PTZSAMPLE";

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
    private ImageView snapView;
    private boolean snapInFlight = false;
    private long snapRequestMs = 0;
    private String playingDevId = "";
    private int lastPtzType = -1;
    private int lastPtzSpeed = 1;
    private long lastSnapDoneMs = 0;
    private int snapDoneCount = 0;

    private int hUser = 0;
    private int playerHandle = -1;
    private boolean surfaceReady = false;
    private boolean playRequested = false;
    private boolean recording = false;
    private boolean devListRequested = false;
    private String lastUserEnc = null;
    private String lastPass = null;
    private String lastUserPlain = null;
    private SharedPreferences prefs;
    private int mediaStatCount = 0;

    // Polling snapshot untuk ImageView: MediaSnapImage async,
    // selesai di-callback msg 5507 (str = path file).
    private final Runnable snapPoll = new Runnable() {
        @Override public void run() {
            if (!playRequested || playerHandle < 0) return;
            long now = System.currentTimeMillis();
            if (snapInFlight && now - snapRequestMs > 3000) snapInFlight = false;
            if (!snapInFlight) {
                snapInFlight = true;
                snapRequestMs = now;
                File tmp = new File(outDir, "live_snapshot.jpg");
                int r = FunSDK.MediaSnapImage(playerHandle, tmp.getAbsolutePath(), 0);
                if (r < 0) {
                    snapInFlight = false;
                    log("snapPoll MediaSnapImage ret=" + r);
                }
            }
            mainHandler.postDelayed(this, 300);
        }
    };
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
        root.setPadding(24, 24, 24, 24);

        TextView title = new TextView(this);
        title.setText("iCSee FunSDK — sampel PTZ + gambar");
        title.setTextSize(18);
        root.addView(title);

        userEt = new EditText(this);
        userEt.setHint("Username/email/nomor XM");
        root.addView(userEt);

        passEt = new EditText(this);
        passEt.setHint("Password XM");
        passEt.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        root.addView(passEt);

        Button loginBtn = new Button(this);
        loginBtn.setText("Login akun XM");
        loginBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { doLogin(); }
        });
        root.addView(loginBtn);

        devEt = new EditText(this);
        devEt.setHint("Device SN/ID (otomatis dari login, atau isi manual)");
        root.addView(devEt);

        Button playBtn = new Button(this);
        playBtn.setText("Play live");
        playBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { doPlay(); }
        });
        root.addView(playBtn);

        surfaceView = new GLSurfaceView20(this);
        surfaceView.getHolder().addCallback(this);
        surfaceView.setBackgroundColor(Color.BLACK);
        // Asli: WHEN_DIRTY + ReDraw() native per frame. Paksa CONTINUOUS
        // untuk sampel ini supaya tidak bergantung pada ReDraw/JNI timing.
        surfaceView.setRenderMode(GLSurfaceView.RENDERMODE_CONTINUOUSLY);
        prefs = getSharedPreferences("sample_login", MODE_PRIVATE);
        String savedUser = prefs.getString("username", "");
        if (savedUser.length() > 0) userEt.setText(savedUser);
        String savedSn = prefs.getString("sn", "");
        if (savedSn.length() > 0) devEt.setText(savedSn);
        LinearLayout.LayoutParams svParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 420);
        surfaceView.setLayoutParams(svParams);
        // Kotak video: GLSurfaceView20 (drawer native) di bawah,
        // ImageView dari MediaSnapImage di atasnya sebagai jalur tampil
        // yang terbukti jalan di sampel ini (GL drawer SDK di device ini
        // tidak kunjung menggambar walau decode/texture setup OK).
        FrameLayout videoBox = new FrameLayout(this);
        videoBox.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 420));
        surfaceView.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        videoBox.addView(surfaceView);
        snapView = new ImageView(this);
        snapView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        snapView.setBackgroundColor(Color.BLACK);
        snapView.setVisibility(View.INVISIBLE);
        videoBox.addView(snapView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        root.addView(videoBox);

        // Baris PTZ: ▲ / ◀ ▶ / ▼ — speed 1 (paling pelan): sekali tap =
        // langkah kecil. Presenter asli: speed = Y*4 horizontal (Y=0.25 -> 1).
        root.addView(ptzRow(new int[]{TILT_UP}, new String[]{"▲"}, new int[]{1}));
        root.addView(ptzRow(new int[]{PAN_LEFT, PAN_RIGHT}, new String[]{"◀", "▶"}, new int[]{1, 1}));
        root.addView(ptzRow(new int[]{TILT_DOWN}, new String[]{"▼"}, new int[]{1}));
        root.addView(ptzRow(new int[]{ZOOM_OUT, ZOOM_IN}, new String[]{"Zoom −", "Zoom +"}, new int[]{1, 1}));
        root.addView(ptzRow(new int[]{FOCUS_NEAR, FOCUS_FAR}, new String[]{"Focus −", "Focus +"}, new int[]{1, 1}));
        Button stopBtn = new Button(this);
        stopBtn.setText("■ STOP PTZ");
        stopBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (lastPtzType >= 0) {
                    ptz(lastPtzType, 0, lastPtzSpeed);
                    log("STOP PTZ manual type=" + lastPtzType);
                } else {
                    log("STOP PTZ: belum ada arah terakhir");
                }
            }
        });
        root.addView(stopBtn);

        LinearLayout row = new LinearLayout(this);
        Button snapBtn = new Button(this);
        snapBtn.setText("Snapshot JPG");
        snapBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { doSnapshot(); }
        });
        snapBtn.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        recordBtn = new Button(this);
        recordBtn.setText("Record MP4");
        recordBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { toggleRecord(); }
        });
        recordBtn.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        row.addView(snapBtn);
        row.addView(recordBtn);
        root.addView(row);

        logTv = new TextView(this);
        logTv.setTextSize(11);
        logTv.setTextColor(Color.DKGRAY);
        ScrollView logScroll = new ScrollView(this);
        logScroll.addView(logTv);
        logScroll.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        root.addView(logScroll);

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

    private LinearLayout ptzRow(final int[] types, String[] labels, final int[] speeds) {
        LinearLayout row = new LinearLayout(this);
        for (int i = 0; i < types.length; i++) {
            final int type = types[i];
            final int speed = speeds[i];
            Button b = new Button(this);
            b.setText(labels[i]);
            b.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            b.setOnTouchListener(new View.OnTouchListener() {
                @Override public boolean onTouch(View v, MotionEvent e) {
                    if (e.getAction() == MotionEvent.ACTION_DOWN) {
                        ptz(type, 1, speed);
                        v.setPressed(true);
                        return true;
                    } else if (e.getAction() == MotionEvent.ACTION_UP
                            || e.getAction() == MotionEvent.ACTION_CANCEL) {
                        ptz(type, 0, speed);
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
        if (surfaceReady) startPlay();
        else log("Surface belum siap, play menunggu surfaceCreated...");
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
            // Urutan a7.b.x2() + MonitorActivity.h1(fullscreen) yang wajib
            // ada supaya CYUVDrawer benar-benar menggambar frame:
            // tanpa play_view attr (render_enable) gambar hitam walau
            // stream/decode/GL texture semua jalan.
            int rv = FunSDK.MediaSetPlayView(ph, surfaceView, 0);
            log("MediaSetPlayView ret=" + rv);
            String attr = "{\"play_view\":{\"coord_vertices\":{\"left\":0,\"right\":1,\"top\":1,\"bottom\":0},\"render_enable\":true}}";
            int ra = FunSDK.MediaSetPlayViewAttr(ph, surfaceView, attr);
            log("MediaSetPlayViewAttr(fullscreen,render_enable=true) ret=" + ra);
            log("SetIntAttr(10020 SET_PLAYER_USER=" + hUser + ") ret=" + FunSDK.SetIntAttr(ph, 10020, hUser));
            log("SetIntAttr(10015 visual=1) ret=" + FunSDK.SetIntAttr(ph, 10015, 1));
            log("SetIntAttr(10012 volume=100) ret=" + FunSDK.SetIntAttr(ph, 10012, 100));
            snapView.setVisibility(View.VISIBLE);
            mainHandler.removeCallbacks(snapPoll);
            mainHandler.post(snapPoll);
            log("snapPoll mulai (tampil via MediaSnapImage -> ImageView)");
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
            recordBtn.setText(recording ? "Stop record" : "Record MP4");
            log("MediaStartRecord ret=" + r + " path=" + out.getAbsolutePath());
            mainHandler.postDelayed(new Runnable() {
                @Override public void run() {
                    log("Record file (masih rekam/baru stop) exists=" + out.exists() + " size=" + out.length());
                }
            }, 1500);
        } else {
            int r = FunSDK.MediaStopRecord(playerHandle, 0);
            recording = false;
            recordBtn.setText("Record MP4");
            log("MediaStopRecord ret=" + r);
        }
    }

    private void ptz(int controlType, int startStop, int speed) {
        String dev = devId();
        if (dev.length() == 0) {
            log("PTZ: Device SN kosong.");
            return;
        }
        if (startStop == 1) {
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
            // MediaSnapImage selesai: mc.str = path jpg. Decode di thread
            // lain, tampilkan di ImageView.
            snapInFlight = false;
            snapDoneCount++;
            long nowMs = System.currentTimeMillis();
            if (lastSnapDoneMs > 0 && snapDoneCount % 20 == 0) {
                log("snap display: " + snapDoneCount + " frame, interval terakhir "
                        + (nowMs - lastSnapDoneMs) + " ms");
            }
            lastSnapDoneMs = nowMs;
            final String path = mc != null ? mc.str : null;
            if (path != null && path.length() > 0) {
                new Thread(new Runnable() {
                    @Override public void run() {
                        final Bitmap bmp = BitmapFactory.decodeFile(path);
                        if (bmp != null) {
                            mainHandler.post(new Runnable() {
                                @Override public void run() {
                                    if (snapView != null) snapView.setImageBitmap(bmp);
                                }
                            });
                        }
                    }
                }).start();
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
        if (playRequested) startPlay();
    }

    @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
    }

    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        surfaceReady = false;
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        mainHandler.removeCallbacks(snapPoll);
        try {
            if (playerHandle >= 0) {
                FunSDK.MediaStop(playerHandle);
                playerHandle = -1;
            }
            // dulu SysLogout di sini — dihapus supaya token auto-login awet
        } catch (Throwable ignored) {
        }
        // Catatan: TIDAK SysLogout di sini — supaya token auto-login awet.
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (surfaceView != null) surfaceView.onResume();
    }

    @Override
    protected void onPause() {
        if (lastPtzType >= 0) ptz(lastPtzType, 0, lastPtzSpeed);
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
