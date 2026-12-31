package com.mobiinfer.demo;

import android.content.Context;
import org.json.JSONObject;
import java.security.SecureRandom;
import android.util.Base64;

// Keep upstream JNI names independent of applicationId.
final class LlamaEngineKt {
    static native void nativeSetFilesDir(String path);
}

final class LlamaEngine {
    private native void init(String libs, boolean htp, String probe);
    private native String nativeGetActiveBackend();
    private native int load(String model, String experts, int budgetMb, int context, boolean speculative);
    private native int prepare();
    native String nativeMoeStats();
    native int getDmaPaceModeNative();
    native void nativeSetElasticCoResident(boolean value);
    native void nativePressureNotify(long timeMs);
    native long[] nativePressureStep(int low, int high, int need, int cooldown, long timeMs);
    native void resetPerformanceStatsNative();
    native double[] readPerformanceStatsNative();
    native void nativeCancelGeneration();
    native int processUserPrompt(String prompt, int length);
    native String generateNextToken();
    native void setSamplingTemperatureNative(float temperature);
    native String nativeReadLastRequestDiagnostics();
    private native void nativeSetCacheDir(String path);
    private native void setElasticResizeEnabledNative(boolean enabled);
    native void setDmaPaceModeNative(int mode);
    native void fullReset();
    native int setResidualProjectionNative(String path, float scale);
    native void setEnableThinkingNative(boolean enabled);
    private native void nativeConfigureKvSnapshots(String path, boolean enabled, long limit);
    native boolean nativeClearKvSnapshots();
    native long[] nativeGetKvSnapshotStats();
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
        final String modelId, modelName, backend, draftFamily;
        final int context;
        Session(int port, String key, String id, String name, int contextSize, String device, String draft) {
            draftFamily = draft;
            modelId = id;
            modelName = name;
            context = contextSize;
            backend = device;
            baseUrl = "http://127.0.0.1:" + port + "/v1";
            bearer = key;
        }
    }

    private void requireNpu() {
        String backend = nativeGetActiveBackend();
        if (!"NPU_HEXAGON".equals(backend))
            throw new IllegalStateException("Hexagon NPU required. Available backend: " + backend);
    }

    Session start(Context app, String id, String name, String model, String experts,
                  int budget, int requested, boolean elastic, boolean dma, boolean thinking,
                  String snapshots, boolean saveCache, boolean speculative,
                  String projection, float scale) throws Exception {
        if (loaded) throw new IllegalStateException("Model already loaded");
        if (!initialized) {
            System.loadLibrary("mobiinfer");
            LlamaEngineKt.nativeSetFilesDir(app.getFilesDir().getPath());
            init(app.getApplicationInfo().nativeLibraryDir, true, "");
            initialized = true;
        }
        requireNpu();
        nativeSetCacheDir(app.getCacheDir().getAbsolutePath());
        nativeConfigureKvSnapshots(snapshots, saveCache, 2560L << 20);
        setElasticResizeEnabledNative(elastic);
        setDmaPaceModeNative(dma ? 3 : 0);
        setEnableThinkingNative(thinking);
        loaded = true;
        try {
            int rc = load(model, experts, budget, requested, speculative);
            if (rc != 0 || prepare() != 0) throw new IllegalStateException(lastErrorNative());
            requireNpu();
            setEnableThinkingNative(thinking);
            if (projection != null && setResidualProjectionNative(projection, scale) != 0)
                throw new IllegalStateException("Движок отклонил адаптер Uncensored");
            JSONObject stats = new JSONObject(nativeMoeStats());
            int actual = stats.getInt("context_size");
            if (actual <= 0) throw new IllegalStateException("Missing runtime context size");
            byte[] random = new byte[24];
            new SecureRandom().nextBytes(random);
            String key = Base64.encodeToString(random, Base64.NO_WRAP | Base64.URL_SAFE);
            int port = startLocalApiWithHostNative("127.0.0.1", 8080, key);
            if (port <= 0) throw new IllegalStateException("API error " + port);
            return new Session(port, key, id, name, actual, nativeGetActiveBackend(),
                    stats.optString("active_draft_family"));
        } catch (Exception | LinkageError e) {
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
