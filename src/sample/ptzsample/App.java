package sample.ptzsample;

import android.app.Application;
import android.os.Build;
import android.util.Log;

import com.basic.G;
import com.lib.FunSDK;
import com.lib.sdk.struct.SInitParam;

import org.json.JSONObject;

import java.io.File;
import java.io.FileWriter;
import java.util.Locale;

/**
 * FunSDK bootstrap — disalin semirip mungkin dari iCSee
 * com.mobile.main.MyApplication (onCreate/u/x/v) + PathManager + o3.f,
 * tanpa ads/push/analytics. Versi 1 sampel melewatkan langkah-langkah
 * ini dan login balas EE_ERROR (-100000); semua langkah di bawah
 * sekarang di-log return value-nya ke sample.log.
 */
public class App extends Application {
    private static final String TAG = "PTZSAMPLE";

    private File sampleLogFile;

    private synchronized void ilog(String s) {
        Log.i(TAG, s);
        try {
            if (sampleLogFile != null) {
                FileWriter w = new FileWriter(sampleLogFile, true);
                w.write(s + "\n");
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }

    private static void mkdirs(File dir) {
        if (dir != null && !dir.exists()) dir.mkdirs();
    }

    @Override
    public void onCreate() {
        super.onCreate();

        File extFiles = getExternalFilesDir(null);
        if (extFiles == null) extFiles = getFilesDir();
        File outDir = new File(extFiles, "icsee-sample");
        mkdirs(outDir);
        sampleLogFile = new File(outDir, "sample.log");

        // --- PathManager (M/N/j): base = f.w(ctx) = externalFilesDir, root folder "CSee"
        String base = extFiles.getAbsolutePath();
        String t = base + "/CSee";
        String configPath = t + "/.ConfigPath/";                       // attr 2  CONFIG_PATH
        String tempPath = t + "/.FilesTemp/";                          // attr 9  TEMP_FILES_PATH
        String upgradePath = t + "/UpgradeFiles/";                     // attr 3  UPDATE_FILE_PATH
        String userPwdDb = getFilesDir().getAbsolutePath()
                + "/CSee/.ConfigPath/password.txt";                    // attr 10 USER_PWD_DB (PathManager.N: f.L = filesDir)
        String logDir = t + "/log/";
        mkdirs(new File(t));
        mkdirs(new File(configPath));
        mkdirs(new File(tempPath));
        mkdirs(new File(upgradePath));
        mkdirs(new File(t + "/snapshot"));
        mkdirs(new File(t + "/videorecord"));
        mkdirs(new File(logDir));
        mkdirs(new File(userPwdDb).getParentFile());
        ilog("paths config=" + configPath + " temp=" + tempPath + " upgrade=" + upgradePath
                + " pwdDb=" + userPwdDb);

        try {
            FunSDK.SetApplication(this);

            String lang = Locale.getDefault().getLanguage();
            String langFile = "en.txt";
            try {
                getAssets().open("language/" + lang + ".txt").close();
                langFile = lang + ".txt";
            } catch (Throwable ignored) {
            }
            ilog("InitLanguage language/" + langFile + " ret=" +
                    FunSDK.InitLanguage(getAssets(), "language/" + langFile));

            // MyApplication.u(): SInitParam appType=5, source=xmshop
            SInitParam param = new SInitParam();
            param.st_0_nAppType = 5;
            G.SetValue(param.st_1_nSource, "xmshop");
            String country = Locale.getDefault().getCountry();
            if (country == null || country.length() == 0) country = "ID";
            // Akun dengan token tersimpan terikat region asal loginnya
            // (di sini ID): locale perangkat container/emulator (US/en)
            // membuat query cloud ditolak ("Incorrect username/password").
            try {
                String savedParams = getSharedPreferences("sample_login", MODE_PRIVATE)
                        .getString("cur_params", "");
                if (savedParams != null && savedParams.length() > 0) country = "ID";
            } catch (Throwable ignored) {
            }
            if ("zh".equalsIgnoreCase(lang)
                    && ("TW".equalsIgnoreCase(country) || "HK".equalsIgnoreCase(country))) {
                G.SetValue(param.st_2_language, country.toLowerCase(Locale.US));
            } else {
                G.SetValue(param.st_2_language, lang);
            }
            ilog("FunSDK.Init ret=" + FunSDK.Init(0, G.ObjToBytes(param)));
            ilog("FunSDK version=" + FunSDK.GetVersionInfo());
            ilog("SysInitNet ret=" + FunSDK.SysInitNet("", 0));

            // MyApplication.u(): XMCloundPlatformInit(f.A, f.B, f.C, f.D)
            // iCSee 7.9.5: g3.f B/C membaca appKey/appSecret dari JSON hasil
            // FunSDK.hello(pkg, versionCode, "", payload) atas asset
            // banner_res/ic_banner_main.png (g3.f.t/u1/K/E), A="xmeye", D=2.
            // hello() di-key oleh (package, versionCode) build asal asset —
            // sampel memakai pasangan iCSee 7.9.5_G (com.xm.csee/79531) yang
            // asset + .so-nya dibundel build.sh. Fallback: CloudConfig.java.
            String[] cloud = resolveCloudConfig();
            ilog("XMCloundPlatformInit ret=" + FunSDK.XMCloundPlatformInit(
                    "xmeye", cloud[0], cloud[1], 2));
            FunSDK.MyInitNetSDK();

            // AreaCodeUtils.initLanguage(CountryItem): SysInitBasicInfo + SysSetLoginCountryCode.
            // CountryItem lokal device ini: index dari locale (ID), sesuai
            // loadLocalCountry() yang membaca pref "NewRegisterCountryItem"
            // (kosong di instalasi baru -> di app asli negara dipilih dari
            // daftar server SysGetPhoneSupportAreaCodeAndUrl 5206).
            JSONObject basic = new JSONObject();
            basic.put("msg", "at_basic_info");
            basic.put("region", country);
            basic.put("language", lang);
            basic.put("country", country);
            basic.put("model", Build.BRAND + "_" + Build.MODEL);
            FunSDK.SysInitBasicInfo(basic.toString());
            ilog("SysInitBasicInfo json=" + basic.toString());
            ilog("SysSetLoginCountryCode(" + country + ") ret=" +
                    FunSDK.SysSetLoginCountryCode(0, country, 0));

            // MyApplication.v(): str attr path + int attr (EFUN_ATTR)
            ilog("SetFunStrAttr(3 UPDATE_FILE_PATH) ret=" + FunSDK.SetFunStrAttr(3, upgradePath));
            ilog("SetFunStrAttr(2 CONFIG_PATH) ret=" + FunSDK.SetFunStrAttr(2, configPath));
            ilog("SetFunStrAttr(9 TEMP_FILES_PATH) ret=" + FunSDK.SetFunStrAttr(9, tempPath));
            ilog("SetFunStrAttr(10 USER_PWD_DB) ret=" + FunSDK.SetFunStrAttr(10, userPwdDb));
            boolean p2pEnc = true; // pref asli "P2P_Data_Encrypt_Enable_new" default 1
            ilog("SetFunIntAttr(22 SUP_RPS_VIDEO_DEFAULT=1) ret=" + FunSDK.SetFunIntAttr(22, 1));
            ilog("SetFunIntAttr(26 SET_RPS_DATA_ENCRYPT_ENABLE=" + (p2pEnc ? 1 : 0) + ") ret=" +
                    FunSDK.SetFunIntAttr(26, p2pEnc ? 1 : 0));
            FunSDK.SetP2PDataEncryptEnable(p2pEnc ? 1 : 0);
            ilog("SetFunIntAttr(45 SET_DEVSN_QUERY_STATUS_TYPE_MASK_VALUE=169) ret=" +
                    FunSDK.SetFunIntAttr(45, 169));
            ilog("SetFunIntAttr(44 SET_RECV_ALARM_PUSH_ALL_INFO=1) ret=" + FunSDK.SetFunIntAttr(44, 1));
            ilog("SetFunIntAttr(16 LOGIN_SUP_RSA_ENC=1) ret=" + FunSDK.SetFunIntAttr(16, 1));

            FunSDK.SysInitUserAgentInfo("sample_iCSee_android");
            String sdkLogFile = logDir + "log.txt";
            FunSDK.LogInit(0, "", 0, sdkLogFile, 2);
            FunSDK.SetLogFileMaxLen(10485760);
            ilog("LogInit file=" + sdkLogFile + " level=2 maxLen=10485760");

            // MyApplication.a: thread laten SysInitVerificationCodeSize(ATDevFrameworkType.FLUTTER="6")
            new Thread(new Runnable() {
                @Override public void run() {
                    FunSDK.SysInitVerificationCodeSize("6");
                }
            }).start();
        } catch (Throwable th) {
            ilog("FunSDK init gagal: " + th);
            Log.e(TAG, "FunSDK init gagal", th);
        }
    }

    // Tiruan g3.f.u1(): baca asset teks UTF-8, gabung baris tanpa newline, trim.
    private String readAssetText(String path) {
        try {
            java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.InputStreamReader(getAssets().open(path),
                            java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
            r.close();
            return sb.toString().trim();
        } catch (Throwable th) {
            ilog("readAssetText(" + path + ") gagal: " + th);
            return null;
        }
    }

    // Tiruan g3.f.t()+K()+E(): hello() -> JSON {cnAndroid:{appKey,appSecret}}.
    // Nilai secret TIDAK pernah di-log (hanya panjang + sumber kebenaran).
    private String[] resolveCloudConfig() {
        String payload = readAssetText("banner_res/ic_banner_main.png");
        if (payload != null && payload.length() > 0) {
            String[][] keys = {
                    {"com.xm.csee", "79531"},        // paket+vc iCSee 7.9.5_G asal asset/.so
                    {getPackageName(), "1"},          // fallback paket sampel sendiri
            };
            for (String[] k : keys) {
                try {
                    String json = FunSDK.hello(k[0], k[1], "", payload);
                    if (json == null || json.length() == 0) {
                        ilog("hello(" + k[0] + ") kosong");
                        continue;
                    }
                    JSONObject cn = new JSONObject(json).optJSONObject("cnAndroid");
                    String appKey = cn != null ? cn.optString("appKey", "") : "";
                    String appSecret = cn != null ? cn.optString("appSecret", "") : "";
                    ilog("hello(" + k[0] + "," + k[1] + ") ok appKeyLen=" + appKey.length()
                            + " appSecretLen=" + appSecret.length());
                    if (appKey.length() > 0 && appSecret.length() > 0) {
                        return new String[]{appKey, appSecret};
                    }
                } catch (Throwable th) {
                    ilog("hello(" + k[0] + ") gagal: " + th);
                }
            }
        }
        ilog("resolveCloudConfig fallback ke CloudConfig.java");
        return new String[]{CloudConfig.APP_KEY, CloudConfig.APP_SECRET};
    }
}
