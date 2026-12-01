package com.casamila.ime;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.widget.Toast;

import java.util.ArrayList;

/**
 * M6.19 接收系统分享（ACTION_SEND）：微信等 App 里「分享」文字或文件到米拉之家。
 * - 纯文字：直接存进资料库。
 * - 文件（TXT/MD/DOCX/PDF）：后台解析成纯文本再存。
 * 全程本地完成，不联网、不上传。用完即关，显示一个 Toast 告知结果。
 */
public class ShareTargetActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent intent = getIntent();
        if (intent == null) { finish(); return; }

        String action = intent.getAction();
        String type = intent.getType() == null ? "" : intent.getType();
        if (!Intent.ACTION_SEND.equals(action)) { finish(); return; }

        final StringBuilder text = new StringBuilder();
        String name = "";

        // ① 纯文字分享
        String shared = intent.getStringExtra(Intent.EXTRA_TEXT);
        if (shared != null && !shared.trim().isEmpty()) {
            text.append(shared.trim());
            String subject = intent.getStringExtra(Intent.EXTRA_SUBJECT);
            name = (subject == null || subject.trim().isEmpty())
                    ? "分享文字 " + stamp()
                    : subject.trim();
        }

        // ② 文件分享（content:// Uri）
        Uri stream = intent.getParcelableExtra(Intent.EXTRA_STREAM);
        if (text.length() == 0 && stream != null) {
            DocParser.Result r = DocParser.parse(getApplicationContext(), stream);
            if (r.text != null) text.append(r.text.trim());
            name = DocParser.nameOf(getApplicationContext(), stream);
        }

        if (text.length() == 0) {
            Toast.makeText(this, "没收到可保存的文字或文件", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }

        final String finalName = name.isEmpty() ? "分享资料 " + stamp() : name;
        final String finalText = text.toString();

        // 2.2：四个按钮各有独立资料库——让用户在系统分享时直接选归到哪个按钮，
        // 不混进一个共享池。选好后后台存库 + 记录。
        final String[] titles = DeepSeekClient.rwTitles(getApplicationContext());
        new android.app.AlertDialog.Builder(this)
            .setTitle("存到哪个按钮的资料库？")
            .setItems(titles, (d, which) -> saveIntoBank(which, titles, finalName, finalText))
            .setOnCancelListener(d -> finish())
            .show();
    }

    /** 把分享内容存到指定按钮的独立资料库（后台做，避免卡住分享） */
    private void saveIntoBank(final int bank, final String[] titles,
                              final String finalName, final String finalText) {
        new Thread(() -> {
            final int id = DocBank.add(getApplicationContext(), bank, finalName, finalText);
            ShareInbox.add(getApplicationContext(), finalName, finalText.length());
            runOnUiThread(() -> {
                if (id > 0) {
                    Toast.makeText(getApplicationContext(),
                            "已存入「" + titles[bank] + "」的资料库：" + finalName
                                    + "（" + finalText.length() + " 字）",
                            Toast.LENGTH_LONG).show();
                } else {
                    Toast.makeText(getApplicationContext(), "存入失败，请重试", Toast.LENGTH_SHORT).show();
                }
                finish();
            });
        }, "casamila-share-in").start();
    }

    private static String stamp() {
        return new java.text.SimpleDateFormat("MMdd-HHmm", java.util.Locale.CHINA)
                .format(new java.util.Date());
    }
}
