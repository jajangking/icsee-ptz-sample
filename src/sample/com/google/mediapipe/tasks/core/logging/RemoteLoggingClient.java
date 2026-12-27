package com.google.mediapipe.tasks.core.logging;

import android.content.Context;

import com.google.mediapipe.proto.MediaPipeLoggingProto;

/**
 * Stub pengganti RemoteLoggingClient asli tasks-core 1.5.0.
 * Versi asli mereferensikan datatransport-runtime baru yang bentrok
 * dengan versi lama yang sudah ter-bundle di dex iCSee (classloader
 * memilih definisi dari dex iCSee). Logging remote dinonaktifkan.
 */
public class RemoteLoggingClient implements LoggingClient {
    public RemoteLoggingClient(Context context) {
    }

    @Override
    public void logEvent(MediaPipeLoggingProto.MediaPipeLogExtension event) {
    }
}
