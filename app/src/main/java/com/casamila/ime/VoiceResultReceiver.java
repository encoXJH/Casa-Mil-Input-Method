package com.casamila.ime;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.speech.RecognizerIntent;

import java.util.ArrayList;
import java.util.List;

/**
 * 接收手机自带语音服务回传的识别结果。
 *
 * 流程：长按空格 → 输入法调起 RecognizerIntent（带本 Receiver 的 PendingIntent）
 *      → 用户说话 → 系统语音服务把结果 send 回本 Receiver
 *      → 结果暂存到 SharedPreferences → 输入法回到输入框时上屏。
 *
 * 本类不录音、不联网、不申请麦克风权限，录音与识别全部由系统语音服务完成。
 */
public class VoiceResultReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) return;
        String text = extract(intent);
        if (text == null || text.trim().isEmpty()) return;
        SharedPreferences sp = context.getSharedPreferences("casamila_voice", Context.MODE_PRIVATE);
        sp.edit().putString("pending_text", text.trim()).apply();
        CasamilaIME.onVoiceResult();   // 输入法还活着就立刻上屏
    }

    private static String extract(Intent intent) {
        try {
            Object raw = intent.getExtras() == null
                    ? null : intent.getExtras().get(RecognizerIntent.EXTRA_RESULTS);
            if (raw instanceof ArrayList) {
                List<?> list = (List<?>) raw;
                for (Object o : list) {
                    if (o instanceof String && !((String) o).trim().isEmpty()) {
                        return (String) o;
                    }
                }
            } else if (raw instanceof String) {
                return (String) raw;
            }
            // 少数 ROM 把结果放在自定义 key 里，兜底取第一个字符串
            android.os.Bundle b = intent.getExtras();
            if (b != null) {
                for (String key : b.keySet()) {
                    if (!key.startsWith("android.speech")) continue;
                    Object v = b.get(key);
                    if (v instanceof String && !((String) v).trim().isEmpty()) return (String) v;
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }
}
