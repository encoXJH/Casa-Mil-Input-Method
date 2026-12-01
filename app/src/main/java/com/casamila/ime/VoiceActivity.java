package com.casamila.ime;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.speech.RecognizerIntent;
import android.widget.Toast;

import java.util.List;

/**
 * 语音识别中转页（透明、无界面）。
 *
 * 为什么需要它：InputMethodService 不是 Activity，不能 startActivityForResult；
 * 而旧的 EXTRA_RESULTS_PENDINGINTENT 回传方式很多手机的系统引擎并不实现，
 * 用户选「系统引擎」就会报错。改由本 Activity 用最标准的方式调起识别、接结果，
 * 再转交给输入法上屏，兼容性和可靠性最好。
 *
 * 本应用仍不录音、不联网、不打包任何模型：录音与识别全由系统语音服务完成。
 */
public class VoiceActivity extends Activity {
    private static final int REQ_VOICE = 1001;
    private static final String PREFS = "casamila_voice";
    private static final String KEY_TEXT = "pending_text";
    private static final String KEY_ERR = "voice_error";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent ir = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        ir.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        ir.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN");
        ir.putExtra(RecognizerIntent.EXTRA_PROMPT, "请说话，说完自动上屏");
        ir.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
        ir.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false);
        try {
            startActivityForResult(ir, REQ_VOICE);
        } catch (Throwable t) {
            saveErr("本机没有可用的语音识别服务");
            Toast.makeText(this, "本机没有可用的语音识别服务", Toast.LENGTH_SHORT).show();
            finish();
        }
    }

    @Override
    protected void onActivityResult(int req, int result, Intent data) {
        super.onActivityResult(req, result, data);
        if (req != REQ_VOICE) { finish(); return; }

        if (result == RESULT_OK && data != null) {
            List<String> r = null;
            try {
                r = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
            } catch (Throwable ignored) {}
            String text = (r == null || r.isEmpty()) ? null : r.get(0);
            if (text != null && !text.trim().isEmpty()) {
                SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
                sp.edit().putString(KEY_TEXT, text.trim()).remove(KEY_ERR).apply();
                notifyIme();
                finish();
                return;
            }
            saveErr("没听清，请再说一次");
        } else {
            String msg = "已取消";
            if (data != null) {
                try {
                    String e = data.getStringExtra("android.speech.extra.ERROR_MESSAGE");
                    if (e != null && !e.trim().isEmpty()) msg = e;
                } catch (Throwable ignored) {}
            }
            saveErr(msg);
        }
        finish();
    }

    private void saveErr(String msg) {
        try {
            getSharedPreferences(PREFS, MODE_PRIVATE)
                    .edit().putString(KEY_ERR, msg).remove(KEY_TEXT).apply();
            notifyIme();
        } catch (Throwable ignored) {}
    }

    private void notifyIme() {
        try { CasamilaIME.onVoiceResult(); } catch (Throwable ignored) {}
    }
}
