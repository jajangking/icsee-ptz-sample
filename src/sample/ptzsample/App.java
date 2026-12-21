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
            if ("zh".equalsIgnoreCase(lang)
                    && ("TW".equalsIgnoreCase(country) || "HK".equalsIgnoreCase(country))) {
                G.SetValue(param.st_2_language, country.toLowerCase(Locale.US));
            } else {
                G.SetValue(param.st_2_language, lang);
            }
            ilog("FunSDK.Init ret=" + FunSDK.Init(0, G.ObjToBytes(param)));
            ilog("FunSDK version=" + FunSDK.GetVersionInfo());
            ilog("SysInitNet ret=" + FunSDK.SysInitNet("", 0));

            // MyApplication.u(): XMCloundPlatformInit(f.z, f.A, f.B, f.C)
            // o3.f z/A/B/C membaca D(0..3) dari Base64 string di o3.f.D()
            // ("xmeye;<appKey>;<appSecret>;2"). Nilai lokal ada di
            // CloudConfig.java (gitignored, lihat .example).
            ilog("XMCloundPlatformInit ret=" + FunSDK.XMCloundPlatformInit(
                    CloudConfig.UUID, CloudConfig.APP_KEY,
                    CloudConfig.APP_SECRET, CloudConfig.MOVE_CARD));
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
}
