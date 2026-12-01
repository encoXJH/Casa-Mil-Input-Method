package com.casamila.ime;

import android.content.Context;
import android.util.Log;

import com.k2fsa.sherpa.onnx.FeatureConfig;
import com.k2fsa.sherpa.onnx.OfflineModelConfig;
import com.k2fsa.sherpa.onnx.OfflineParaformerModelConfig;
import com.k2fsa.sherpa.onnx.OfflineRecognizer;
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig;
import com.k2fsa.sherpa.onnx.OfflineRecognizerResult;
import com.k2fsa.sherpa.onnx.OfflineStream;

/**
 * 离线中文语音识别引擎（sherpa-onnx + Paraformer-zh-small）。
 * 完全本地推理，不调用系统识别、不联网、不上传音频。
 *
 * 模型文件位于 assets/asr/：
 *   model.int8.onnx + tokens.txt
 */
public final class AsrEngine {
    private static final String TAG = "MeiyanAsr";

    private static final Object LOCK = new Object();
    private static OfflineRecognizer recognizer = null;
    private static volatile boolean ready = false;
    private static volatile boolean failed = false;
    private static volatile String lastError = "";

    private AsrEngine() {}

    /** 首次调用会加载 79MB 模型（约 1~3 秒），必须放在后台线程。 */
    public static boolean init(Context ctx) {
        synchronized (LOCK) {
            if (ready) return true;
            if (failed) return false;
            try {
                FeatureConfig feat = new FeatureConfig();
                feat.setSampleRate(16000);
                feat.setFeatureDim(80);

                OfflineParaformerModelConfig para = new OfflineParaformerModelConfig();
                para.setModel("model.int8.onnx");

                OfflineModelConfig mc = new OfflineModelConfig();
                mc.setParaformer(para);
                mc.setTokens("tokens.txt");
                mc.setNumThreads(2);
                mc.setDebug(false);
                mc.setProvider("cpu");

                OfflineRecognizerConfig cfg = new OfflineRecognizerConfig();
                cfg.setFeatConfig(feat);
                cfg.setModelConfig(mc);
                cfg.setDecodingMethod("greedy_search");

                // AssetManager 版本：模型路径相对 assets
                recognizer = new OfflineRecognizer(ctx.getAssets(), cfg);
                ready = true;
                Log.i(TAG, "sherpa-onnx 初始化成功");
                return true;
            } catch (Throwable t) {
                failed = true;
                lastError = t.getClass().getSimpleName() + ": " + t.getMessage();
                Log.e(TAG, "初始化失败", t);
                return false;
            }
        }
    }

    /**
     * 识别一段 16kHz 单声道浮点音频（取值范围 -1f ~ 1f）。
     * @return 识别文本，失败返回空串
     */
    public static String recognize(float[] samples, int sampleRate) {
        if (samples == null || samples.length == 0) return "";
        // 实时预览线程和松手后的最终识别可能同时调用；sherpa 的 recognizer
        // 不保证可重入，这里串行化，宁可多等一会也不能崩。
        synchronized (LOCK) {
            if (recognizer == null) return "";
            OfflineStream stream = null;
            try {
                stream = recognizer.createStream();
                stream.acceptWaveform(samples, sampleRate);
                recognizer.decode(stream);
                OfflineRecognizerResult r = recognizer.getResult(stream);
                return r != null && r.getText() != null ? r.getText().trim() : "";
            } catch (Throwable t) {
                Log.e(TAG, "识别失败", t);
                return "";
            } finally {
                if (stream != null) {
                    try { stream.release(); } catch (Throwable ignored) {}
                }
            }
        }
    }

    public static boolean isReady() { return ready; }
    public static boolean isFailed() { return failed; }
    public static String error() { return lastError; }
}
