package com.mobiinfer.demo;

import android.content.Context;
import java.io.File;
import java.security.SecureRandom;
import android.util.Base64;

// Keep upstream JNI names independent of applicationId.
final class LlamaEngineKt {
    static native void nativeSetFilesDir(String path);
}

final class LlamaEngine {
    private native void init(String libs, boolean htp, String probe);
    private native String nativeGetActiveBackend();
    private native int load(String model, String experts, int budgetMb, int context);
    private native int prepare();
    private native String lastErrorNative();
    private native int startLocalApiWithHostNative(String host, int port, String key);
    private native void stopLocalApiNative();
    native String getLocalApiTelemetryJsonNative();
    private native void unload();
    private void onPrefillProgressFromNative(int done, int total, int stage, long time) {}
    private boolean initialized, loaded;

    static final class Session {
        final String baseUrl;
        final String bearer;
        Session(int port, String key) {
            baseUrl = "http://127.0.0.1:" + port + "/v1";
            bearer = key;
        }
    }

    private void requireNpu() {
        String backend = nativeGetActiveBackend();
        if (!"NPU_HEXAGON".equals(backend))
            throw new IllegalStateException("Hexagon NPU required. Available backend: " + backend);
    }

    Session start(Context app, File root) {
        if (loaded) throw new IllegalStateException("Model already loaded");
        if (!initialized) {
            System.loadLibrary("mobiinfer");
            LlamaEngineKt.nativeSetFilesDir(app.getFilesDir().getPath());
            init(app.getApplicationInfo().nativeLibraryDir, true, "");
            initialized = true;
        }
        requireNpu();
        loaded = true;
        try {
            int rc = load(new File(root, BundleImport.MODEL).getPath(),
                          new File(root, BundleImport.EXPERTS).getPath(), 10200, 4096);
            if (rc != 0 || prepare() != 0) throw new IllegalStateException(lastErrorNative());
            requireNpu();
            byte[] random = new byte[24];
            new SecureRandom().nextBytes(random);
            String key = Base64.encodeToString(random, Base64.NO_WRAP | Base64.URL_SAFE);
            int port = startLocalApiWithHostNative("127.0.0.1", 8080, key);
            if (port <= 0) throw new IllegalStateException("API error " + port);
            return new Session(port, key);
        } catch (RuntimeException | LinkageError e) {
            stop();
            throw e;
        }
    }

    void stop() {
        if (loaded) {
            stopLocalApiNative();
            unload();
            loaded = false;
        }
    }
}
