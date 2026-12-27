package com.lib;

import android.app.Application;
import android.content.res.AssetManager;

/**
 * Compile-time stub only. Signatures copied from decompiled
 * com.lib.FunSDK (iCSee classes4.dex). Real impl + native methods
 * come from the original iCSee dex files bundled in the sample APK.
 */
public class FunSDK {
    public static void SetApplication(Application application) {}
    public static native int InitLanguage(AssetManager assetManager, String str);
    public static native int Init(int i10, byte[] bArr);
    public static native int SysInitNet(String str, int i10);
    public static void MyInitNetSDK() {}
    public static native void Log(String str);
    public static native void SysInitUserAgentInfo(String str);
    public static native int SetP2PDataEncryptEnable(int i10);
    public static native String GetVersionInfo();

    public static int GetId(int i10, IFunSDKResult iFunSDKResult) { return 0; }
    public static int RegUser(IFunSDKResult iFunSDKResult) { return 0; }
    public static void UnRegUser(int i10) {}

    public static native int SysGetDevList(int i10, String str, String str2, int i11);
    public static native int SysGetCurrentUserDevList(int i10, int i11);
    public static native int SysGetDevEncToken(int i10, String str, int i11);
    public static native int SysLogout(int i10, int i11);
    public static native int GetDevAbility(String str, String str2);

    public static native int MediaRealPlayEx(int i10, String str, int i11, int i12, boolean z9, Object obj, int i13);
    public static native int MediaSetPlayView(int i10, Object obj, int i11);
    public static native int MediaSetPlayViewAttr(int i10, Object obj, String str);
    public static native int SetIntAttr(int i10, int i11, int i12);
    public static native int MediaSetFluency(int i10, int i11, int i12);
    public static native int MediaSetSound(int i10, int i11, int i12);

    // Voice talk (push-to-talk): DevStarTalk mengembalikan handle,
    // DevSendTalkData mengirim PCM mentah, DevStopTalk(handle) berhenti.
    public static native int DevStarTalk(int i10, String str, int i11, int i12, int i13);
    public static native int DevSendTalkData(String str, byte[] bArr, int i10);
    public static native void DevStopTalk(int i10);
    public static native int MediaSnapImage(int i10, String str, int i11);
    public static native int MediaStartRecord(int i10, String str, int i11);
    public static native int MediaStopRecord(int i10, int i11);
    public static native int MediaStop(int i10);

    public static native int DevPTZControl(int i10, String str, int i11, int i12, int i13, int i14, int i15);

    public static native int XMCloundPlatformInit(String str, String str2, String str3, int i10);
    public static native int SetFunStrAttr(int i10, String str);
    public static native int SetFunIntAttr(int i10, int i11);
    public static native void SysInitBasicInfo(String str);
    public static native int SysSetLoginCountryCode(int i10, String str, int i11);
    public static native void LogInit(int i10, String str, int i11, String str2, int i12);
    public static native void SysInitVerificationCodeSize(String str);
    public static native void SetLogFileMaxLen(int i10);
    public static native String SysGetCurLoginParams();
    public static native int SysInitLocal(String str);
    public static native String hello(String str, String str2, String str3, String str4);
}
