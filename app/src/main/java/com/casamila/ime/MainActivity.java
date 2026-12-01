package com.casamila.ime;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.InputMethodInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 桌面入口：引导启用 / 切换输入法、词库导入导出、排障诊断。
 * M3.1：新增「导出词库」与「从文档提取新词」。
 */
public class MainActivity extends Activity {
    private ProjectUi projectUi;
    private static final int REQ_IMPORT = 1001;
    private static final int REQ_EXPORT = 1002;
    private static final int REQ_EXTRACT = 1003;
    private static final int REQ_TOUCH_EXPORT = 1004;
    private static final int REQ_TOUCH_IMPORT = 1005;
    private static final int REQ_DOC_FILE = 1006;       // M6.19：给资料框/资料库选文件
    // M6.19：文件导入回调后要回填的目标（dialog 的编辑框）与所在按钮，null 表示导入到资料库
    private EditText docImportTargetEt = null;
    private TextView docImportTargetBtn = null;
    private String[] docImportVals = null;
    private int docImportIdx = -1;
    private int docImportBankIdx = 0;   // 2.2：文件导入到资料库时，归到哪个按钮的独立库（0~3）

    private TextView diagView;
    private TextView dictView;
    private TextView resultView;
    private TextView memView;
    private TextView voiceStateView;
    private TextView aiStatView;
    private TextView autoDictView;
    private LinearLayout docBankBody;    // M6.19 资料库列表容器

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        installCrashHandler();
        try { MiraTheme.applyTheme(getApplicationContext()); } catch (Throwable ignored) {}
        projectUi = new ProjectUi(this);
        pageDarkApplied = MiraTheme.isDark;
        try {
            getWindow().setBackgroundDrawableResource(android.R.color.transparent);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP)
                getWindow().setStatusBarColor(MiraTheme.PAGE_TITLE);
        } catch (Throwable ignored) {}
        try {
            buildMainUi(savedInstanceState);
        } catch (Throwable t) {
            // M3.8：设置页任意一个控件出问题都不再让 app 直接闪退。
            // 改成一个极简「安全模式」页面，并把异常原因显示出来（可截图发我）。
            saveCrash(t);
            showSafeMode(t);
        }
        projectUi.restore(savedInstanceState);
        openProjectsFromIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        openProjectsFromIntent(intent);
    }

    private void openProjectsFromIntent(Intent intent) {
        if (intent != null && intent.getBooleanExtra("capture_results", false)) {
            final String projectId = intent.getStringExtra("project_id");
            intent.removeExtra("capture_results");
            intent.removeExtra("project_id");
            intent.removeExtra("open_projects");
            getWindow().getDecorView().post(() -> {
                if (!isFinishing() && !isDestroyed() && projectUi != null) projectUi.openCaptureResults(projectId);
            });
            return;
        }
        if (intent != null && intent.getBooleanExtra("open_projects", false)) {
            intent.removeExtra("open_projects");
            getWindow().getDecorView().post(() -> {
                if (!isFinishing() && !isDestroyed() && projectUi != null) projectUi.openProjects();
            });
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        if (projectUi != null) projectUi.save(state);
        super.onSaveInstanceState(state);
    }

    @Override
    protected void onDestroy() {
        if (projectUi != null) projectUi.close();
        super.onDestroy();
    }

    /** 全局崩溃兜底：把堆栈写进本机文件，下次打开 app 能在诊断区看到 */
    private void installCrashHandler() {
        final Thread.UncaughtExceptionHandler old = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, ex) -> {
            try { saveCrash(ex); } catch (Throwable ignored) {}
            if (old != null) old.uncaughtException(thread, ex);
        });
    }

    private void saveCrash(Throwable t) {
        try {
            java.io.StringWriter sw = new java.io.StringWriter();
            t.printStackTrace(new java.io.PrintWriter(sw));
            java.io.FileOutputStream fos = openFileOutput("last_crash.txt", MODE_PRIVATE);
            fos.write((new java.util.Date() + "\n" + sw).getBytes("UTF-8"));
            fos.close();
        } catch (Throwable ignored) {}
    }

    private String readCrash() {
        try {
            java.io.FileInputStream fis = openFileInput("last_crash.txt");
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] b = new byte[4096];
            int n;
            while ((n = fis.read(b)) > 0) bos.write(b, 0, n);
            fis.close();
            return bos.toString("UTF-8");
        } catch (Throwable ignored) { return ""; }
    }

    private void showSafeMode(Throwable t) {
        try {
            ScrollView sv = new ScrollView(this);
            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setPadding(dp(20), dp(28), dp(20), dp(20));
            TextView h = new TextView(this);
            h.setText("米拉之家 · 安全模式");
            h.setTextSize(22);
            h.setTextColor(MiraTheme.PAGE_TITLE);
            box.addView(h);
            TextView tip = new TextView(this);
            tip.setText("设置页启动时遇到一个问题，已阻止闪退。\n"
                    + "输入法本身不受影响，可以继续使用。\n"
                    + "把下面这段截图发给我，就能一次修好：\n\n"
                    + t.getClass().getName() + ": " + t.getMessage());
            tip.setTextSize(14);
            tip.setTextColor(MiraTheme.PAGE_INK);
            tip.setPadding(0, dp(16), 0, dp(12));
            box.addView(tip);
            Button b1 = mkButton("① 去系统设置，启用「米拉之家输入法」");
            b1.setOnClickListener(v -> {
                try { startActivity(new Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)); }
                catch (Exception e) { toast("打开设置失败：" + e.getMessage()); }
            });
            box.addView(b1, lp(dp(8)));
            Button b2 = mkButton("② 直接选择 / 切换输入法");
            b2.setOnClickListener(v -> {
                InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null) imm.showInputMethodPicker();
            });
            box.addView(b2, lp(dp(8)));
            Button b3 = mkButton("复制错误详情");
            b3.setOnClickListener(v -> {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                String c = readCrash();
                if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("casamila-crash",
                        c.isEmpty() ? String.valueOf(t) : c));
                toast("已复制，粘贴发给我即可");
            });
            box.addView(b3, lp(dp(8)));
            sv.addView(box);
            setContentView(sv);
        } catch (Throwable ignored) {}
    }

    // =====================================================================
    // 高迪风格设置页（M6.11）
    // 曲线圆角卡片 + 顶部马赛克装饰条 + 真实高迪马赛克作品裁切的圆形图标。
    // 布局：标题 → 主题 → AI 改写说明（展开）→ 改写按钮自定义（展开）
    //       → 词库 / 联想与纠错 / 按键纠错学习（三个折叠）→ DeepSeek 设置（折叠，最末）。
    // 已移除：大 logo、版本号副标题、状态诊断框、复制诊断信息、"打字全程不联网"
    // 文案、麦克风授权按钮、底部测试输入框、【怎么用】、启用米拉之家框、本地语音说明块。
    // =====================================================================

    /** 高迪马赛克拼贴装饰条（trencadís）：不规则彩色瓷片 */
    private LinearLayout gaudiMosaic() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL | Gravity.CENTER_HORIZONTAL);
        int[] cols = {
            0xFFC27242, 0xFF3E5149, 0xFFB5651E, 0xFFD9A869,
            0xFF7E7364, 0xFFB23A2E, 0xFFD9CBB1, 0xFFAE5B1C
        };
        for (int i = 0; i < 12; i++) {
            View tile = new View(this);
            GradientDrawable gd = new GradientDrawable();
            gd.setColor(cols[i % cols.length]);
            if (i % 4 == 0) gd.setShape(GradientDrawable.OVAL);   // 圆瓷片
            else gd.setCornerRadius(dp(3));                          // 方瓷片
            tile.setBackground(gd);
            int w = (i % 4 == 0) ? dp(11) : dp(12 + (i % 5) * 7);
            bar.addView(tile, new LinearLayout.LayoutParams(w, dp(9)));
        }
        bar.setTag("gaudi_skip");
        return bar;
    }

    /** 高迪圆角暖色卡片 */
    private LinearLayout gaudiCard() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(MiraTheme.PAGE_SURFACE);
        gd.setCornerRadius(dp(18));
        gd.setStroke(dp(1), MiraTheme.PAGE_LINE);
        c.setBackground(gd);
        c.setPadding(dp(14), dp(12), dp(14), dp(14));
        c.setTag("gaudi_card");
        return c;
    }

    private TextView gaudiSection(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(18);
        t.setTextColor(MiraTheme.PAGE_TITLE);
        t.setPadding(0, dp(2), 0, dp(8));
        t.setTag("gaudi_skip");
        return t;
    }

    private TextView gaudiHint(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(12);
        t.setTextColor(MiraTheme.PAGE_SUB);
        t.setTag("gaudi_skip");
        return t;
    }

    /**
     * 圣家堂彩绘玻璃图标（高迪 vitral / 玫瑰窗）：
     * 深色铅条窗棂 + 四格宝石色对角渐变玻璃（缝即铅条）+ 中央金色玫瑰圆窗 + 白色符号。
     * 用对角渐变模拟阳光透过彩窗的层次，铅条缝把色块分隔开，是圣家堂花窗的标志语言。
     * @param glyph   中央符号（如 📚 ✨ 🎯）
     * @param base    备用主色（保留参数兼容旧调用）
     */
    private View gaudiGlassIcon(String glyph, int base) {
        int S = dp(48);
        FrameLayout fl = new FrameLayout(this);
        fl.setTag("gaudi_skip");

        // ① 铅条窗框：深色基底 + 一圈金色窗棂
        GradientDrawable frame = new GradientDrawable();
        frame.setColor(0xFF20232E);
        frame.setCornerRadius(dp(12));
        frame.setStroke(dp(2), 0xFFD9A869);
        fl.setBackground(frame);

        // ② 四格彩绘玻璃：青蓝 / 琥珀金 / 绯红 / 翡翠绿，各自对角渐变
        int[][] glass = {
            { 0xFF57C1DE, 0xFF1B4F8A },   // 左上 天青 → 深蓝
            { 0xFFF7D774, 0xFFC8621E },   // 右上 蜜金 → 赭橙
            { 0xFFEE7B54, 0xFF9B1B30 },   // 左下 绯红 → 酒红
            { 0xFF74D39A, 0xFF146B57 },   // 右下 翠绿 → 墨绿
        };
        GradientDrawable.Orientation[] ori = {
            GradientDrawable.Orientation.TL_BR, GradientDrawable.Orientation.TR_BL,
            GradientDrawable.Orientation.BL_TR, GradientDrawable.Orientation.BR_TL
        };
        LinearLayout grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.VERTICAL);
        int t = dp(20);
        for (int r = 0; r < 2; r++) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            for (int c = 0; c < 2; c++) {
                int k = r * 2 + c;
                View pane = new View(this);
                GradientDrawable gd = new GradientDrawable(ori[k], glass[k]);
                gd.setCornerRadius(dp(3));
                pane.setBackground(gd);
                LinearLayout.LayoutParams pp = new LinearLayout.LayoutParams(t, t);
                pp.setMargins(dp(1), dp(1), dp(1), dp(1));  // 缝隙露出深色底 = 铅条
                row.addView(pane, pp);
            }
            grid.addView(row, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        }
        fl.addView(grid, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER));

        // ③ 中央玫瑰窗：金色渐变圆 + 深色铅圈，压在四格交汇处
        GradientDrawable rose = new GradientDrawable(
            GradientDrawable.Orientation.TL_BR, new int[]{ 0xFFFCEBB0, 0xFFC88A2C });
        rose.setShape(GradientDrawable.OVAL);
        rose.setStroke(dp(2), 0xFF20232E);
        View roseV = new View(this);
        roseV.setBackground(rose);
        fl.addView(roseV, new FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER));

        // ④ 中央符号：白字 + 深色描边阴影，保证在花窗上清晰
        TextView g = new TextView(this);
        g.setText(glyph);
        g.setTextSize(17);
        g.setTextColor(Color.WHITE);
        g.setGravity(Gravity.CENTER);
        g.setShadowLayer(dp(3), 0, 0, 0xCC000000);
        g.setTag("gaudi_skip");
        fl.addView(g, new FrameLayout.LayoutParams(S, S, Gravity.CENTER));
        return fl;
    }

    /**
     * 高迪折叠模块：圣家堂彩绘玻璃图标 + 标题 + 副标题 + 展开箭头，点标题行展开/收起。
     * 折叠头带一层暖→冷的淡彩玻璃渐变，模拟花窗透光。
     * @return 内容容器（初始收起），调用方往里 addView。
     */
    private LinearLayout gaudiFold(LinearLayout parent, String icon, int iconColor,
                                   String title, String sub) {
        LinearLayout card = gaudiCard();
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(dp(10), dp(6), dp(4), dp(6));
        GradientDrawable headBg = new GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            new int[]{ 0x22C8621E, 0x14D9A869, 0x221B4F8A });
        headBg.setCornerRadius(dp(12));
        head.setBackground(headBg);
        head.setTag("gaudi_skip");

        head.addView(gaudiGlassIcon(icon, iconColor), new LinearLayout.LayoutParams(dp(48), dp(48)));

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(this);
        t.setText(title); t.setTextSize(17); t.setTextColor(MiraTheme.PAGE_TITLE);
        t.setTag("gaudi_skip");
        texts.addView(t);
        TextView s = new TextView(this);
        s.setText(sub); s.setTextSize(12); s.setTextColor(MiraTheme.PAGE_SUB);
        s.setTag("gaudi_skip");
        texts.addView(s, lp(0));
        head.addView(texts, new LinearLayout.LayoutParams(0,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView arrow = new TextView(this);
        arrow.setText("▸");
        arrow.setTextSize(22);
        arrow.setTextColor(MiraTheme.ACCENT);
        arrow.setTag("gaudi_skip");
        head.addView(arrow, new LinearLayout.LayoutParams(dp(32), dp(32)));

        final LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setVisibility(android.view.View.GONE);
        body.setPadding(dp(2), dp(8), dp(2), dp(2));
        final TextView arrowF = arrow;
        head.setOnClickListener(v -> {
            boolean open = body.getVisibility() == android.view.View.VISIBLE;
            body.setVisibility(open ? android.view.View.GONE : android.view.View.VISIBLE);
            arrowF.setText(open ? "▸" : "▾");
        });

        card.addView(head);
        card.addView(body);
        parent.addView(card, lp(dp(12)));
        return body;
    }

    /**
     * M6.11 真实高迪马赛克图标版折叠模块：图标直接用高迪作品裁切的 PNG（drawable），
     * 不再用代码手绘彩窗。其余交互与 gaudiFold 一致。
     * @param iconRes drawable 资源 ID（真实高迪马赛克图案）
     */
    private LinearLayout gaudiFoldRes(LinearLayout parent, int iconRes,
                                      String title, String sub) {
        LinearLayout card = gaudiCard();
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(dp(10), dp(6), dp(4), dp(6));
        GradientDrawable headBg = new GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            new int[]{ 0x22C8621E, 0x14D9A869, 0x221B4F8A });
        headBg.setCornerRadius(dp(12));
        head.setBackground(headBg);
        head.setTag("gaudi_skip");

        // 真实高迪马赛克圆形图标（PNG 已是圆形+金边，直接缩放）
        ImageView ico = new ImageView(this);
        try { ico.setImageResource(iconRes); } catch (Throwable ignored) {}
        ico.setScaleType(ImageView.ScaleType.FIT_CENTER);
        ico.setTag("gaudi_skip");
        head.addView(ico, new LinearLayout.LayoutParams(dp(48), dp(48)));

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(this);
        t.setText(title); t.setTextSize(17); t.setTextColor(MiraTheme.PAGE_TITLE);
        t.setTag("gaudi_skip");
        texts.addView(t);
        TextView s = new TextView(this);
        s.setText(sub); s.setTextSize(12); s.setTextColor(MiraTheme.PAGE_SUB);
        s.setTag("gaudi_skip");
        texts.addView(s, lp(0));
        head.addView(texts, new LinearLayout.LayoutParams(0,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView arrow = new TextView(this);
        arrow.setText("▸");
        arrow.setTextSize(22);
        arrow.setTextColor(MiraTheme.ACCENT);
        arrow.setTag("gaudi_skip");
        head.addView(arrow, new LinearLayout.LayoutParams(dp(32), dp(32)));

        final LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setVisibility(android.view.View.GONE);
        body.setPadding(dp(2), dp(8), dp(2), dp(2));
        final TextView arrowF = arrow;
        head.setOnClickListener(v -> {
            boolean open = body.getVisibility() == android.view.View.VISIBLE;
            body.setVisibility(open ? android.view.View.GONE : android.view.View.VISIBLE);
            arrowF.setText(open ? "▸" : "▾");
        });

        card.addView(head);
        card.addView(body);
        parent.addView(card, lp(dp(12)));
        return body;
    }

    private void buildMainUi(Bundle savedInstanceState) {
        try { TouchModel.init(getApplicationContext()); } catch (Throwable ignored) {}

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(MiraTheme.PAGE_BG);
        int pad = dp(18);
        root.setPadding(pad, dp(14), pad, dp(28));

        // ---------------- 顶部：马赛克 + 标题（无大 logo）----------------
        root.addView(gaudiMosaic());
        TextView title = new TextView(this);
        title.setText("米拉之家输入法");
        title.setTextSize(24);
        title.setTextColor(MiraTheme.PAGE_TITLE);
        title.setGravity(Gravity.CENTER);
        title.setTag("gaudi_skip");
        root.addView(title, lp(dp(10)));

        root.addView(gaudiMosaic(), lp(dp(10)));

        // ---------------- 操作结果提示（各模块复用）----------------
        resultView = new TextView(this);
        resultView.setTextSize(13);
        resultView.setTextColor(MiraTheme.PAGE_OK);
        resultView.setPadding(dp(10), dp(8), dp(10), dp(8));
        resultView.setTag("gaudi_skip");
        root.addView(resultView, lp(dp(4)));

        // ---------------- 外观主题（2.7：4 套主题 + 深浅模式手动切换）----------------
        LinearLayout themeCard = gaudiCard();
        themeCard.addView(gaudiSection("外观主题"));
        themeCard.addView(gaudiHint("当前：" + MiraTheme.name(MiraTheme.current) + " · "
                + (MiraTheme.isDark ? "深色模式" : "浅色模式")
                + "。色板与深浅会同步到键盘和 AI 面板。"));

        // 4 套主题，2×2 网格（对齐参考图）
        int[] themeIds = {MiraTheme.THEME_MILA, MiraTheme.THEME_DUNHUANG,
                MiraTheme.THEME_MORANDI, MiraTheme.THEME_CLASSIC};
        String[] themeNames = {"米拉之家", "敦煌", "莫兰迪", "经典"};
        final Button[] themeBtns = new Button[4];
        for (int r = 0; r < 2; r++) {
            LinearLayout trow = new LinearLayout(this);
            trow.setOrientation(LinearLayout.HORIZONTAL);
            for (int c = 0; c < 2; c++) {
                final int ti = r * 2 + c;
                final int idx = themeIds[ti];
                Button tb = mkButton(themeNames[ti]);
                LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, dp(46), 1f);
                tlp.setMargins(c == 0 ? 0 : dp(6), dp(3), 0, 0);
                tb.setLayoutParams(tlp);
                tb.setTag(idx);
                tb.setOnClickListener(v -> {
                    MiraTheme.setTheme(getApplicationContext(), idx);
                    toast("已切换到「" + MiraTheme.name(idx) + "」主题");
                    buildMainUi(null);   // 整体重建换肤，卡片/图标/马赛克全部按新主题重绘
                });
                themeBtns[ti] = tb;
                trow.addView(tb);
            }
            themeCard.addView(trow, lp(dp(2)));
        }
        for (Button bb : themeBtns) {
            boolean on = bb.getTag() != null && (Integer) bb.getTag() == MiraTheme.current;
            GradientDrawable gd = new GradientDrawable();
            gd.setColor(on ? MiraTheme.ACCENT : MiraTheme.PAGE_SURFACE);
            gd.setCornerRadius(dp(10));
            gd.setStroke(1, MiraTheme.PAGE_LINE);
            bb.setBackground(gd);
            bb.setTextColor(on ? Color.WHITE : MiraTheme.PAGE_TITLE);
        }

        // 深浅模式：跟随系统（自动适配）/ 强制浅色 / 强制深色
        themeCard.addView(gaudiSection("深色模式"), lp(dp(10)));
        themeCard.addView(gaudiHint("默认跟随手机系统自动切换；也可以手动锁定浅色或深色。"));
        LinearLayout modeRow = new LinearLayout(this);
        modeRow.setOrientation(LinearLayout.HORIZONTAL);
        String[] modeNames = {"跟随系统", "浅色", "深色"};
        final int[] modeIds = {MiraTheme.MODE_FOLLOW, MiraTheme.MODE_LIGHT, MiraTheme.MODE_DARK};
        final Button[] modeBtns = new Button[3];
        for (int mi = 0; mi < 3; mi++) {
            final int mode = modeIds[mi];
            Button mb = mkButton(modeNames[mi]);
            LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(0, dp(42), 1f);
            mlp.setMargins(mi == 0 ? 0 : dp(6), 0, 0, 0);
            mb.setLayoutParams(mlp);
            mb.setTag(mode);
            mb.setOnClickListener(v -> {
                MiraTheme.setDarkMode(getApplicationContext(), mode);
                pageDarkApplied = MiraTheme.isDark;   // 同步，避免 onResume 误判再次重建
                toast("深色模式：" + MiraTheme.darkModeName(mode));
                buildMainUi(null);
            });
            modeBtns[mi] = mb;
            modeRow.addView(mb);
        }
        themeCard.addView(modeRow, lp(dp(4)));
        for (Button mb : modeBtns) {
            boolean on = mb.getTag() != null && (Integer) mb.getTag() == MiraTheme.darkMode;
            GradientDrawable gd = new GradientDrawable();
            gd.setColor(on ? MiraTheme.ACCENT : MiraTheme.PAGE_SURFACE);
            gd.setCornerRadius(dp(10));
            gd.setStroke(1, MiraTheme.PAGE_LINE);
            mb.setBackground(gd);
            mb.setTextColor(on ? Color.WHITE : MiraTheme.PAGE_TITLE);
        }

        final CheckBox freqCb = new CheckBox(this);
        freqCb.setText("字母键按打字频率深浅上色（打得越多越深）");
        freqCb.setTextSize(14);
        freqCb.setTextColor(MiraTheme.PAGE_INK);
        freqCb.setChecked(MiraTheme.freqColorOn);
        freqCb.setOnCheckedChangeListener((v, on) -> MiraTheme.setFreqColor(getApplicationContext(), on));
        themeCard.addView(freqCb, lp(dp(8)));
        root.addView(themeCard, lp(dp(12)));

        // ---------------- AI 文段改写（DeepSeek）：后台最常用，直接展开、不收纳 ----------------
        LinearLayout aiCard = gaudiCard();
        aiCard.addView(gaudiSection("AI 文段改写 · DeepSeek"));
        aiCard.addView(gaudiHint("键盘顶栏点「⚡」把已上屏段落显示在键盘上方改写，可用键盘继续编辑，最后下拉回填。Key 只存本机，以圆点隐藏。"));

        final EditText aiKey = new EditText(this);
        aiKey.setHint("DeepSeek API Key（sk-...）");
        aiKey.setTextSize(14);
        aiKey.setSingleLine(true);
        aiKey.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_PASSWORD
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        aiKey.setText(DeepSeekClient.getKey(this));
        aiCard.addView(aiKey, lp(dp(6)));

        final EditText aiUrl = new EditText(this);
        aiUrl.setHint("接口地址（默认 " + DeepSeekClient.DEF_URL + "）");
        aiUrl.setTextSize(13);
        aiUrl.setSingleLine(true);
        aiUrl.setText(DeepSeekClient.getUrl(this));
        aiCard.addView(aiUrl, lp(dp(4)));

        final EditText aiModel = new EditText(this);
        aiModel.setHint("模型（默认 " + DeepSeekClient.DEF_MODEL + "）");
        aiModel.setTextSize(13);
        aiModel.setSingleLine(true);
        aiModel.setText(DeepSeekClient.getModel(this));
        aiCard.addView(aiModel, lp(dp(4)));

        aiCard.addView(gaudiHint("截图分析输出额度（tokens）"), lp(dp(8)));
        final EditText analysisTokens = new EditText(this);
        analysisTokens.setHint("留空为自动，按当前模型的默认额度生成");
        analysisTokens.setInputType(InputType.TYPE_CLASS_NUMBER);
        analysisTokens.setTextSize(13);
        analysisTokens.setSingleLine(true);
        aiCard.addView(analysisTokens, lp(dp(4)));
        final TextView analysisTokensHint = gaudiHint("");
        aiCard.addView(analysisTokensHint, lp(dp(4)));
        final String[] analysisSettingBinding = {""};
        final Runnable reloadAnalysisSetting = () -> {
            String endpoint = DeepSeekClient.normalizeUrl(aiUrl.getText().toString());
            String model = DeepSeekClient.normalizeModel(aiModel.getText().toString());
            try {
                String binding = ProjectAnalysisTokenPolicy.settingKey(endpoint, model);
                if (!binding.equals(analysisSettingBinding[0])) {
                    analysisSettingBinding[0] = binding;
                    analysisTokens.setText(ProjectAnalysisSettings.loadText(this, endpoint, model));
                }
                int knownMaximum = ProjectAnalysisTokenPolicy.knownMaxTokens(endpoint, model);
                analysisTokensHint.setText("仅影响截图与工程聊天分析。清空恢复自动，点「保存 AI 设置」生效；不同接口和模型分别保存。"
                        + (knownMaximum > 0 ? "当前模型可填写 1–" + knownMaximum + "。"
                        : "自定义数值请按对应服务商支持的范围填写。"));
            } catch (IllegalArgumentException e) {
                analysisSettingBinding[0] = "";
                analysisTokens.setText("");
                analysisTokensHint.setText("请先填写有效的接口地址和模型，再设置截图分析额度。");
            }
        };
        android.text.TextWatcher analysisTargetWatcher = new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(android.text.Editable s) { reloadAnalysisSetting.run(); }
        };
        aiUrl.addTextChangedListener(analysisTargetWatcher);
        aiModel.addTextChangedListener(analysisTargetWatcher);
        reloadAnalysisSetting.run();

        final Switch aiSwitch = new Switch(this);
        aiSwitch.setText("启用 AI 改写");
        aiSwitch.setTextSize(14);
        aiSwitch.setChecked(DeepSeekClient.prefs(this).getBoolean(DeepSeekClient.K_ON, true));
        aiCard.addView(aiSwitch, lp(dp(4)));

        Button saveAi = mkButton("保存 AI 设置");
        saveAi.setOnClickListener(v -> {
            try {
                ProjectAnalysisSettings.save(this, DeepSeekClient.normalizeUrl(aiUrl.getText().toString()),
                        DeepSeekClient.normalizeModel(aiModel.getText().toString()), analysisTokens.getText().toString());
            } catch (IllegalArgumentException | IllegalStateException e) {
                analysisTokens.setError(e.getMessage());
                analysisTokens.requestFocus();
                return;
            }
            DeepSeekClient.save(this,
                    aiKey.getText().toString(),
                    aiUrl.getText().toString(),
                    aiModel.getText().toString(),
                    aiSwitch.isChecked());
            toast("AI 设置已保存");
            resultView.setText("AI 设置已保存。截图分析可回微信下滑空格，点击「重新分析」；顶栏「⚡」继续用于文段改写。");
        });
        aiCard.addView(saveAi, lp(dp(6)));

        final TextView aiTestView = new TextView(this);
        aiTestView.setTextSize(13);
        aiTestView.setTextColor(MiraTheme.PAGE_INK);
        aiTestView.setPadding(dp(2), dp(4), dp(2), dp(4));
        aiTestView.setText("「获取模型列表」按接口地址请求 /models 列出该 Key 可用的模型供点选；不支持的服务商仍可手动填模型名。");

        // 对齐接口说明：自动拉取模型列表并点选，兼容任意 OpenAI 格式接口
        Button fetchModelsBtn = mkButton("⇩ 获取模型列表");
        fetchModelsBtn.setOnClickListener(v -> {
            final String k = aiKey.getText().toString().trim();
            if (k.isEmpty()) {
                aiTestView.setTextColor(MiraTheme.PAGE_ERR);
                aiTestView.setText("❌ 请先填 API Key，才能拉取模型列表。");
                return;
            }
            aiTestView.setTextColor(MiraTheme.PAGE_SUB);
            aiTestView.setText("⏳ 正在获取模型列表…");
            fetchModelsBtn.setEnabled(false);
            new Thread(() -> {
                final DeepSeekClient.ModelList r = DeepSeekClient.fetchModels(getApplicationContext());
                runOnUiThread(() -> {
                    fetchModelsBtn.setEnabled(true);
                    if (!r.ok) {
                        aiTestView.setTextColor(MiraTheme.PAGE_ERR);
                        aiTestView.setText("❌ 获取失败：" + r.error);
                        return;
                    }
                    final String[] items = r.models.toArray(new String[0]);
                    new android.app.AlertDialog.Builder(MainActivity.this)
                            .setTitle("选择模型（共 " + items.length + " 个）")
                            .setItems(items, (d, which) -> {
                                aiModel.setText(items[which]);
                                aiTestView.setTextColor(MiraTheme.PAGE_OK);
                                aiTestView.setText("✅ 已选模型：" + items[which] + "，记得点「保存 AI 设置」。");
                            })
                            .setNegativeButton("取消", null)
                            .show();
                });
            }, "casamila-ai-models").start();
        });
        aiCard.addView(fetchModelsBtn, lp(dp(4)));

        Button testAi = mkButton("⚡ 测试连接（不保存也能测）");
        testAi.setOnClickListener(v -> {
            final String k = aiKey.getText().toString().trim();
            final String u = aiUrl.getText().toString().trim();
            final String m = aiModel.getText().toString().trim();
            if (k.isEmpty()) {
                aiTestView.setTextColor(MiraTheme.PAGE_ERR);
                aiTestView.setText("❌ 还没填 API Key。请先粘贴 sk- 开头的 Key。");
                return;
            }
            aiTestView.setTextColor(MiraTheme.PAGE_SUB);
            aiTestView.setText("⏳ 正在连接 DeepSeek…");
            testAi.setEnabled(false);
            new Thread(() -> {
                final String[] r = DeepSeekClient.testConnection(
                        getApplicationContext(), k, u, m);
                runOnUiThread(() -> {
                    testAi.setEnabled(true);
                    if ("1".equals(r[0])) {
                        aiTestView.setTextColor(MiraTheme.PAGE_OK);
                        aiTestView.setText("✅ " + r[1] + "\n测试通过，记得点「保存 AI 设置」。");
                        aiSwitch.setChecked(true);
                    } else {
                        aiTestView.setTextColor(MiraTheme.PAGE_ERR);
                        aiTestView.setText("❌ 没通：" + r[1]);
                    }
                });
            }, "casamila-ai-test").start();
        });
        aiCard.addView(testAi, lp(dp(4)));
        aiCard.addView(aiTestView, lp(dp(2)));
        // M6.11：DeepSeek 设置这块用按钮收纳到最下方，不直接挂 root（见文件末尾 apiFold）。

        // ---------------- 改写按钮自定义（2.7：提示词按键收纳 + AI检测配色区分）----------------
        LinearLayout rwCard = gaudiCard();
        rwCard.addView(gaudiSection("改写按钮自定义"));
        rwCard.addView(gaudiHint("前两项是改写面板里的两个小按钮，点「提示词」展开/收起长提示词；\n"
                + "「改写」按你上传的资料改正措辞与事实；「问答」把你写的文字当成问题，只按资料回答。\n"
                + "「多人」按项目管理手册、微信聊天和沟通缺口分析；\n"
                + "「AI检测」不改写正文，对应键盘工具条上的「测」键，点开只把检测点与"
                + "对方可能怎么回列在键盘上给你看。为和改写按钮区分，这一档单独用蓝青色。"));

        String[] rwTitles = DeepSeekClient.rwTitles(this);
        String[] rwPrompts = DeepSeekClient.rwPrompts(this);
        final String[] rwDocVals = DeepSeekClient.rwDocs(this);
        // 槽位 0=改写、1=问答、3=AI检测；槽 2「分点」隐藏保留，老 prefs 不会被顶掉。
        final int[] slots = { 0, 1, 3 };
        final int DETECT_TINT = 0xFF1F7A8C;      // 2.7：AI检测专用蓝青色，和改写两档明显区分
        final EditText[] rwTi = new EditText[slots.length];
        final EditText[] rwPi = new EditText[slots.length];
        final TextView[] rwDocBtn = new TextView[slots.length];

        for (int r = 0; r < slots.length; r++) {
            final int idx = slots[r];
            if (idx == 3) rwCard.addView(projectUi.entryRow(), lp(dp(8)));
            final boolean isDetect = (idx == 3);
            final int tint = isDetect ? DETECT_TINT : MiraTheme.PAGE_TITLE;

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(android.view.Gravity.CENTER_VERTICAL);
            row.setPadding(dp(6), dp(4), dp(6), dp(4));
            if (isDetect) {
                // 2.7：AI检测整行淡蓝青底 + 蓝青描边，颜色上与改写/问答分开
                GradientDrawable rowBg = new GradientDrawable();
                rowBg.setColor(0x1A1F7A8C);
                rowBg.setCornerRadius(dp(10));
                rowBg.setStroke(1, DETECT_TINT);
                row.setBackground(rowBg);
            }

            EditText ti = new EditText(this);
            ti.setText(rwTitles[idx]);
            ti.setHint("标题");
            ti.setTextSize(14);
            ti.setTextColor(tint);
            ti.setHintTextColor(isDetect ? DETECT_TINT : MiraTheme.PAGE_SUB);
            ti.setSingleLine(true);
            ti.setMaxEms(6);
            row.addView(ti, new LinearLayout.LayoutParams(dp(76),
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT));

            // 2.7：提示词默认收起，用按键展开/收纳，长文本不再一进设置页就铺满屏
            TextView promptBtn = new TextView(this);
            promptBtn.setText("提示词 ▾");
            promptBtn.setTextSize(12);
            promptBtn.setTextColor(tint);
            promptBtn.setGravity(android.view.Gravity.CENTER);
            promptBtn.setPadding(dp(8), dp(10), dp(8), dp(10));
            GradientDrawable pbg = new GradientDrawable();
            pbg.setColor(isDetect ? 0x331F7A8C : MiraTheme.PAGE_SURFACE);
            pbg.setCornerRadius(dp(8));
            pbg.setStroke(1, isDetect ? DETECT_TINT : MiraTheme.PAGE_LINE);
            promptBtn.setBackground(pbg);
            row.addView(promptBtn, new LinearLayout.LayoutParams(dp(78),
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT));

            TextView docBtn = new TextView(this);
            docBtn.setText(docLabel(rwDocVals[idx]));
            docBtn.setTextSize(12);
            docBtn.setTextColor(tint);
            docBtn.setGravity(android.view.Gravity.CENTER);
            docBtn.setPadding(dp(8), dp(10), dp(8), dp(10));
            GradientDrawable docBg = new GradientDrawable();
            docBg.setColor(isDetect ? 0x331F7A8C : MiraTheme.PAGE_SURFACE);
            docBg.setCornerRadius(dp(8));
            docBg.setStroke(1, isDetect ? DETECT_TINT : MiraTheme.PAGE_LINE);
            docBtn.setBackground(docBg);
            docBtn.setOnClickListener(v -> showRwDocDialog(idx, ti, docBtn, rwDocVals));
            row.addView(docBtn, new LinearLayout.LayoutParams(dp(62),
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT));

            rwTi[r] = ti; rwDocBtn[r] = docBtn;
            rwCard.addView(row, lp(dp(4)));

            // 提示词输入框放在整行下方，默认隐藏；点「提示词」按钮切换显示
            EditText pi = new EditText(this);
            pi.setText(rwPrompts[idx]);
            pi.setHint("这段按钮的提示词");
            pi.setTextSize(13);
            pi.setTextColor(MiraTheme.PAGE_INK);
            pi.setMinHeight(dp(88));
            pi.setGravity(android.view.Gravity.TOP);
            pi.setPadding(dp(8), dp(6), dp(8), dp(6));
            GradientDrawable piBg = new GradientDrawable();
            piBg.setColor(MiraTheme.PAGE_SURFACE);
            piBg.setCornerRadius(dp(8));
            piBg.setStroke(1, isDetect ? DETECT_TINT : MiraTheme.PAGE_LINE);
            pi.setBackground(piBg);
            pi.setVisibility(android.view.View.GONE);
            final EditText piFinal = pi;
            promptBtn.setOnClickListener(v -> {
                boolean open = piFinal.getVisibility() != android.view.View.VISIBLE;
                piFinal.setVisibility(open ? android.view.View.VISIBLE : android.view.View.GONE);
                promptBtn.setText(open ? "提示词 ▴" : "提示词 ▾");
            });
            rwPi[r] = piFinal;
            rwCard.addView(piFinal, lp(dp(4)));
        }

        Button saveRw = mkButton("保存改写按钮");
        saveRw.setOnClickListener(v -> {
            // 先拿现值打底，隐藏槽（分点）原样保留，不被空值重置掉
            String[] ts = rwTitles.clone(), ps = rwPrompts.clone();
            for (int r = 0; r < slots.length; r++) {
                ts[slots[r]] = rwTi[r].getText().toString();
                ps[slots[r]] = rwPi[r].getText().toString();
            }
            DeepSeekClient.saveRwButtons(this, ts, ps, rwDocVals);
            resultView.setText("已保存。键盘点 ⚡ 用「改写 / 问答」；工具条「测」用 AI检测；微信空格右滑进入项目聊天分析。");
            toast("已保存");
        });
        rwCard.addView(saveRw, lp(dp(6)));

        Button resetRw = mkButton("恢复默认设置");
        resetRw.setOnClickListener(v -> {
            DeepSeekClient.resetRwButtons(this);
            String[] dt = DeepSeekClient.rwTitles(this), dp2 = DeepSeekClient.rwPrompts(this);
            for (int r = 0; r < slots.length; r++) {
                rwTi[r].setText(dt[slots[r]]);
                rwPi[r].setText(dp2[slots[r]]);
                rwDocVals[slots[r]] = "";
                rwDocBtn[r].setText(docLabel(""));
            }
            toast("已恢复默认（记得点保存）");
        });
        rwCard.addView(resetRw, lp(dp(6)));
        root.addView(rwCard, lp(dp(12)));

        // 2.3：已移除独立的「📚 资料库」入口——资料统一在上方「改写按钮自定义」的 📎资料 按钮里管理。
        // 老资料与微信分享资料仍保留在 DocBank，mergedFor() 改写时照常读取，不丢数据。

        // ---------------- 折叠：词库 ----------------
        LinearLayout dictBody = gaudiFoldRes(root, R.drawable.gaudi_tile_dict, "词库", "导入 · 导出 · 自造词");
        dictView = new TextView(this);
        dictView.setTextSize(13);
        dictView.setTextColor(MiraTheme.PAGE_INK);
        dictView.setBackgroundColor(MiraTheme.PAGE_SURFACE);
        dictView.setPadding(dp(12), dp(10), dp(12), dp(10));
        dictBody.addView(dictView, lp(dp(2)));

        Button importBtn = mkButton("＋ 导入词库文件（.txt）");
        importBtn.setOnClickListener(v -> pickDictFile());
        dictBody.addView(importBtn, lp(dp(6)));
        Button clearBtn = mkButton("清空所有导入的词库");
        clearBtn.setOnClickListener(v -> clearImported());
        dictBody.addView(clearBtn, lp(dp(6)));
        Button exportBtn = mkButton("⬇ 导出全部词库（.txt）");
        exportBtn.setOnClickListener(v -> exportDict());
        dictBody.addView(exportBtn, lp(dp(6)));
        Button extractBtn = mkButton("📄 从文档提取新词（AI 注音）");
        extractBtn.setOnClickListener(v -> pickTextFile());
        dictBody.addView(extractBtn, lp(dp(6)));

        autoDictView = new TextView(this);
        autoDictView.setTextSize(13);
        autoDictView.setTextColor(MiraTheme.PAGE_INK);
        autoDictView.setBackgroundColor(MiraTheme.PAGE_SURFACE);
        autoDictView.setPadding(dp(12), dp(10), dp(12), dp(10));
        dictBody.addView(autoDictView, lp(dp(8)));

        Button addWordBtn = mkButton("＋ 手动加一个词（自己注音）");
        addWordBtn.setOnClickListener(v -> showAddWordDialog());
        dictBody.addView(addWordBtn, lp(dp(4)));
        Button manageWordBtn = mkButton("管理自造词（查看 / 删除）");
        manageWordBtn.setOnClickListener(v -> showAutoWordManager());
        dictBody.addView(manageWordBtn, lp(dp(6)));

        TextView fmt = new TextView(this);
        fmt.setTextSize(12);
        fmt.setTextColor(MiraTheme.PAGE_SUB);
        fmt.setText(
            "支持的词库格式（每行一条，# 开头为注释）：\n"
          + "  ① 聊天<TAB>liao tian        ← 词在前，推荐\n"
          + "  ② liaotian<TAB>聊天|聊天室   ← 拼音在前\n"
          + "  ③ 聊天 liao tian 1000       ← 空格分隔，词频可省\n"
          + "  ④ 聊天                      ← 只有词，自动按单字注音\n"
          + "搜狗/百度/rime 导出的词库多为「词 TAB 拼音」，可直接导入。"
        );
        dictBody.addView(fmt, lp(dp(8)));

        // ---------------- 折叠：联想与纠错 ----------------
        LinearLayout smartBody = gaudiFoldRes(root, R.drawable.gaudi_tile_assoc, "联想与纠错", "输入记忆 · 模糊音");
        memView = new TextView(this);
        memView.setTextSize(13);
        memView.setTextColor(MiraTheme.PAGE_INK);
        memView.setBackgroundColor(MiraTheme.PAGE_SURFACE);
        memView.setPadding(dp(12), dp(10), dp(12), dp(10));
        smartBody.addView(memView, lp(dp(2)));

        Switch fuzzySwitch = new Switch(this);
        fuzzySwitch.setText("模糊音：z/zh、c/ch、s/sh、n/l、f/h、an/ang、in/ing");
        fuzzySwitch.setTextSize(14);
        fuzzySwitch.setPadding(dp(2), dp(8), dp(2), dp(8));
        fuzzySwitch.setChecked(PinyinEngine.isFuzzyEnabled());
        fuzzySwitch.setOnCheckedChangeListener((btn, checked) -> {
            PinyinEngine.setFuzzy(getApplicationContext(), checked);
            refreshSmart();
            toast(checked ? "模糊音已开启，zang 也能打出「张」" : "模糊音已关闭");
        });
        smartBody.addView(fuzzySwitch, lp(dp(4)));

        Button clearMem = mkButton("清空输入记忆（候选恢复默认顺序）");
        clearMem.setOnClickListener(v -> {
            PinyinEngine.clearMemory();
            refreshSmart();
            toast("记忆已清空");
            resultView.setText("已清空输入记忆。打过的词不再被提前，候选回到默认词频顺序。");
        });
        smartBody.addView(clearMem, lp(dp(6)));

        // ---------------- 折叠：按键纠错学习 ----------------
        LinearLayout touchBody = gaudiFoldRes(root, R.drawable.gaudi_tile_touch, "按键纠错学习", "落点记忆 · 手指画像");
        touchBody.addView(gaudiHint("手指落下就定键并显示气泡；同时记住你的落点偏移，点偏一点也能命中。只存统计、不存文字。"));
        final TextView touchStat = new TextView(this);
        touchStat.setTextSize(13);
        touchStat.setTextColor(MiraTheme.PAGE_INK);
        touchStat.setBackgroundColor(MiraTheme.PAGE_SURFACE);
        touchStat.setPadding(dp(12), dp(10), dp(12), dp(10));
        touchBody.addView(touchStat, lp(dp(4)));
        refreshTouchStat(touchStat);

        final Switch touchSwitch = new Switch(this);
        touchSwitch.setText("启用按键纠错学习");
        touchSwitch.setTextSize(14);
        boolean touchOn;
        try { touchOn = TouchModel.isEnabled(); } catch (Throwable t) { touchOn = false; }
        touchSwitch.setChecked(touchOn);
        touchSwitch.setOnCheckedChangeListener((btn, checked) -> {
            TouchModel.setEnabled(getApplicationContext(), checked);
            toast(checked ? "已开启：越用越顺手" : "已关闭：不再学习新的落点");
        });
        touchBody.addView(touchSwitch, lp(dp(4)));

        // M6.18：按键震动反馈开关
        final Switch hapticSwitch = new Switch(this);
        hapticSwitch.setText("按键震动反馈（打字时轻震一下）");
        hapticSwitch.setTextSize(14);
        boolean hapticOn;
        try { hapticOn = HapticHelper.isEnabled(getApplicationContext()); } catch (Throwable t) { hapticOn = true; }
        hapticSwitch.setChecked(hapticOn);
        hapticSwitch.setOnCheckedChangeListener((btn, checked) -> {
            HapticHelper.setEnabled(getApplicationContext(), checked);
            if (checked) { try { HapticHelper.tick(getApplicationContext()); } catch (Throwable ignored) {} }
            toast(checked ? "已开启按键震动" : "已关闭按键震动");
        });
        touchBody.addView(hapticSwitch, lp(dp(4)));

        Button touchShow = mkButton("看看学到了什么");
        touchShow.setOnClickListener(v -> {
            List<String> keys = TouchModel.describe(8);
            List<String> corr = TouchModel.topCorrections(5);
            StringBuilder sb = new StringBuilder();
            if (keys.isEmpty()) {
                sb.append("还没有学到东西。用米拉之家正常打几十个字，这里就会长出来。");
            } else {
                sb.append("你每个键的落点偏移（越接近 0 越准）：\n");
                for (String s : keys) sb.append("  ").append(s).append("\n");
                if (!corr.isEmpty()) {
                    sb.append("\n最常纠正：\n");
                    for (String s : corr) sb.append("  ").append(s).append("\n");
                }
            }
            resultView.setText(sb.toString());
            refreshTouchStat(touchStat);
        });
        touchBody.addView(touchShow, lp(dp(4)));

        Button touchExport = mkButton("⬇ 导出「手指画像」（.json）");
        touchExport.setOnClickListener(v -> exportTouch());
        touchBody.addView(touchExport, lp(dp(6)));
        Button touchImport = mkButton("⬆ 导入「手指画像」（.json）");
        touchImport.setOnClickListener(v -> pickTouchFile());
        touchBody.addView(touchImport, lp(dp(6)));
        Button touchClear = mkButton("清空按键学习数据");
        touchClear.setOnClickListener(v -> new AlertDialog.Builder(this)
                .setTitle("清空按键学习数据？")
                .setMessage("会删除所有落点统计与纠正记录，键盘的按键热区回到初始状态。词库和输入记忆不受影响。")
                .setPositiveButton("清空", (d, w) -> {
                    TouchModel.clear();
                    refreshTouchStat(touchStat);
                    toast("已清空按键学习数据");
                })
                .setNegativeButton("取消", null)
                .show());
        touchBody.addView(touchClear, lp(dp(6)));

        // ---------------- M6.11：DeepSeek 设置用按钮收纳，置于最下方 ----------------
        LinearLayout apiFoldBody = gaudiFoldRes(root, R.drawable.gaudi_tile_api,
                "DeepSeek 设置", "Key · 接口 · 模型 · 连接测试");
        apiFoldBody.addView(aiCard, lp(0));

        ScrollView sv = new ScrollView(this);
        sv.addView(root);
        setContentView(sv);

        new Thread(() -> {
            try { PinyinEngine.load(getApplicationContext()); } catch (Throwable ignored) {}
            runOnUiThread(() -> {
                try { refreshDict(); } catch (Throwable ignored) {}
                try { refreshSmart(); } catch (Throwable ignored) {}
            });
        }, "casamila-dict-ui").start();

        if (getIntent() != null && getIntent().getBooleanExtra("open_dict", false)) {
            sv.post(() -> {
                sv.fullScroll(ScrollView.FOCUS_DOWN);
                toast("点「词库」模块展开后导入文件");
            });
        }
    }

    // =========================================================
    // 词库导入
    // =========================================================
    private void pickDictFile() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
            "text/plain", "text/*", "application/octet-stream"});
        try {
            startActivityForResult(i, REQ_IMPORT);
        } catch (Throwable t) {
            toast("无法打开文件选择器：" + t.getMessage());
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (projectUi != null && projectUi.onActivityResult(requestCode, resultCode, data)) return;
        if (data == null || data.getData() == null) return;
        if (resultCode != RESULT_OK) return;
        Uri uri = data.getData();
        if (requestCode == REQ_IMPORT) {
            doImport(uri);
        } else if (requestCode == REQ_EXPORT) {
            doExport(uri);
        } else if (requestCode == REQ_EXTRACT) {
            doExtract(uri);
        } else if (requestCode == REQ_TOUCH_EXPORT) {
            doTouchExport(uri);
        } else if (requestCode == REQ_TOUCH_IMPORT) {
            doTouchImport(uri);
        } else if (requestCode == REQ_DOC_FILE) {
            handleDocFile(uri);
        }
    }

    // =========================================================
    // M6.19：资料文件导入（TXT / MD / Word / PDF）→ 纯文本
    // =========================================================
    private void pickDocFile() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                "text/plain", "text/markdown", "application/msword",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                "application/pdf", "application/octet-stream"});
        try {
            startActivityForResult(i, REQ_DOC_FILE);
        } catch (Throwable t) {
            toast("无法打开文件选择器：" + t.getMessage());
            resetDocImportTarget();
        }
    }

    /** 文件选好后：解析成纯文本，回填到资料编辑框，或存入资料库 */
    private void handleDocFile(final Uri uri) {
        new Thread(() -> {
            final DocParser.Result res = DocParser.parse(getApplicationContext(), uri);
            final String name = DocParser.nameOf(getApplicationContext(), uri);
            runOnUiThread(() -> {
                String text = res.text == null ? "" : res.text.trim();
                if (!text.isEmpty()) {
                    if (docImportTargetEt != null) {
                        // 回填到「按钮附加资料」编辑框
                        String cur = docImportTargetEt.getText().toString();
                        if (!cur.trim().isEmpty()) cur = cur + "\n\n";
                        String merged = cur + text;
                        if (merged.length() > 20000) merged = merged.substring(0, 20000);
                        docImportTargetEt.setText(merged);
                        if (docImportVals != null && docImportIdx >= 0 && docImportIdx < 4) {
                            docImportVals[docImportIdx] = merged;
                        }
                        toast("已导入「" + name + "」· " + text.length() + " 字，记得点保存资料");
                    } else {
                        // 2.2：导入到「指定按钮」的独立资料库，不再混到一个共享池
                        int bank = docImportBankIdx;
                        int id = DocBank.add(this, bank, name, text);
                        String btnName = DeepSeekClient.rwTitles(this)[bank < 0 || bank > 3 ? 0 : bank];
                        if (id > 0) toast("已加入「" + btnName + "」的资料库：「" + name + "」· " + text.length() + " 字");
                        else toast("加入资料库失败");
                        refreshDocBankCard();
                    }
                    if (!res.note.isEmpty()) toast(res.note);
                } else {
                    toast(res.note.isEmpty() ? "没读到文字" : res.note);
                }
                resetDocImportTarget();
            });
        }, "casamila-doc-import").start();
    }

    private void resetDocImportTarget() {
        docImportTargetEt = null;
        docImportTargetBtn = null;
        docImportVals = null;
        docImportIdx = -1;
        docImportBankIdx = 0;
    }

    /** 2.2 重绘资料库卡片：四个改写按钮各自独立一个库，互不混用。
     *  每个分区：从文件添加（归到本按钮）+ 列出本按钮资料 + 移到其他按钮 + 删除。 */
    private void refreshDocBankCard() {
        if (docBankBody == null) return;
        try {
            docBankBody.removeAllViews();

            TextView hint = new TextView(this);
            hint.setTextSize(12);
            hint.setTextColor(MiraTheme.PAGE_SUB);
            hint.setText("四个改写按钮各有独立资料库，互不混用：点哪个按钮改写，就只带它自己库里的资料。"
                    + "每份最多 " + DocBank.MAX_DOC_CHARS + " 字，全部只存本机。");
            docBankBody.addView(hint, lp(dp(2)));

            final String[] titles = DeepSeekClient.rwTitles(this);
            for (int b = 0; b < 4; b++) {
                final int bank = b;
                docBankBody.addView(bankSection(titles, bank), lp(dp(8)));
            }

            Button addShare = mkButton("📥 查看通过「分享」收到的资料");
            addShare.setOnClickListener(v -> showSharedInbox());
            docBankBody.addView(addShare, lp(dp(4)));
        } catch (Throwable t) {
            toast("资料库显示失败：" + t.getMessage());
        }
    }

    /** 单个按钮的资料库分区 */
    private LinearLayout bankSection(final String[] titles, final int bank) {
        LinearLayout sec = new LinearLayout(this);
        sec.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable secBg = new GradientDrawable();
        secBg.setColor(MiraTheme.PAGE_SURFACE);
        secBg.setCornerRadius(dp(10));
        secBg.setStroke(1, MiraTheme.PAGE_LINE);
        sec.setBackground(secBg);
        sec.setPadding(dp(10), dp(10), dp(10), dp(10));

        java.util.List<DocBank.Doc> docs = DocBank.list(this, bank);
        TextView head = new TextView(this);
        head.setTextSize(14);
        head.setTextColor(MiraTheme.PAGE_TITLE);
        head.setText("【" + titles[bank] + "】的资料库 · " + docs.size() + " 份");
        sec.addView(head, lp(0));

        Button addFile = mkButton("＋ 从文件添加到「" + titles[bank] + "」（TXT / MD / Word / PDF）");
        addFile.setOnClickListener(v -> {
            docImportTargetEt = null;   // 存进资料库，不回填按钮资料框
            docImportBankIdx = bank;    // 归到本按钮的独立库
            pickDocFile();
        });
        sec.addView(addFile, lp(dp(6)));

        if (docs.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setTextSize(12);
            empty.setTextColor(MiraTheme.PAGE_SUB);
            empty.setText("还没有资料。从文件添加，或在微信里把文字/文件「分享」到米拉之家后再移进来。");
            sec.addView(empty, lp(dp(6)));
            return sec;
        }

        for (final DocBank.Doc d : docs) {
            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.VERTICAL);
            GradientDrawable itemBg = new GradientDrawable();
            itemBg.setColor(MiraTheme.PAGE_BG);
            itemBg.setCornerRadius(dp(8));
            item.setBackground(itemBg);
            item.setPadding(dp(8), dp(8), dp(8), dp(8));

            TextView name = new TextView(this);
            name.setTextSize(12);
            name.setTextColor(MiraTheme.PAGE_INK);
            name.setText("📄 " + d.name + "（" + d.text.length() + " 字）");
            item.addView(name, lp(0));

            LinearLayout ops = new LinearLayout(this);
            ops.setOrientation(LinearLayout.HORIZONTAL);
            Button move = new Button(this);
            move.setText("移到…");
            move.setTextSize(12);
            move.setOnClickListener(v -> showMoveDocDialog(bank, d, titles));
            ops.addView(move, new LinearLayout.LayoutParams(0,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            Button del = new Button(this);
            del.setText("删除");
            del.setTextSize(12);
            del.setOnClickListener(v -> {
                DocBank.remove(this, bank, d.id);
                refreshDocBankCard();
                toast("已删除资料");
            });
            ops.addView(del, new LinearLayout.LayoutParams(0,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            item.addView(ops, lp(dp(4)));
            sec.addView(item, lp(dp(6)));
        }
        return sec;
    }

    /** 把某份资料移到另一个按钮的资料库 */
    private void showMoveDocDialog(final int fromBank, final DocBank.Doc doc, final String[] titles) {
        CharSequence[] items = new CharSequence[3];
        final int[] targets = new int[3];
        int k = 0;
        for (int b = 0; b < 4 && k < 3; b++) {
            if (b == fromBank) continue;
            items[k] = titles[b];
            targets[k] = b;
            k++;
        }
        new AlertDialog.Builder(this)
            .setTitle("把「" + doc.name + "」移到哪个按钮的资料库？")
            .setItems(items, (d, which) -> {
                int to = targets[which];
                DocBank.move(this, fromBank, to, doc.id);
                refreshDocBankCard();
                toast("已移到「" + titles[to] + "」的资料库");
            })
            .setNegativeButton("取消", null)
            .show();
    }

    /** 查看通过系统「分享」送进来的资料记录 */
    private void showSharedInbox() {
        String inbox = ShareInbox.raw(this);
        ScrollView sv = new ScrollView(this);
        TextView tv = new TextView(this);
        tv.setTextSize(14);
        tv.setTextColor(MiraTheme.PAGE_INK);
        tv.setPadding(dp(6), dp(6), dp(6), dp(6));
        if (inbox.trim().isEmpty()) {
            tv.setText("还没有收到分享。\n\n用法：在微信里长按消息 → 多选 → 分享，"
                    + "或在文件里点分享，选「米拉之家」，内容会自动存进这里的资料库。");
        } else {
            tv.setText(inbox);
        }
        sv.addView(tv);
        new AlertDialog.Builder(this)
            .setTitle("📥 分享收到的资料")
            .setView(sv)
            .setPositiveButton("知道了", null)
            .setNeutralButton("清空记录", (d, w) -> {
                ShareInbox.clear(this);
                toast("记录已清空（已加入资料库的资料不受影响）");
            })
            .show();
    }

    // =========================================================
    // 导出词库 / 从文档提取新词
    // =========================================================
    private void exportDict() {
        if (!PinyinEngine.loaded) { toast("词库还在加载，请稍等几秒"); return; }
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("text/plain");
        String name = "米拉之家词库-"
                + new SimpleDateFormat("yyyyMMdd-HHmm", Locale.CHINA).format(new Date()) + ".txt";
        i.putExtra(Intent.EXTRA_TITLE, name);
        try {
            startActivityForResult(i, REQ_EXPORT);
        } catch (Throwable t) {
            toast("无法打开保存面板：" + t.getMessage());
        }
    }

    private void doExport(Uri uri) {
        resultView.setText("正在导出词库…");
        new Thread(() -> {
            String msg;
            try {
                OutputStream out = getContentResolver().openOutputStream(uri);
                if (out == null) throw new Exception("无法写入目标文件");
                BufferedWriter bw = new BufferedWriter(new OutputStreamWriter(out, "UTF-8"), 16384);
                int n;
                try {
                    bw.write("# 米拉之家词库导出 " + new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA)
                            .format(new Date()) + "\n");
                    bw.write("# 格式：拼音<TAB>词，可直接用「导入词库文件」恢复\n");
                    n = PinyinEngine.exportTo(bw);
                } finally {
                    try { bw.close(); } catch (Throwable ignored) {}
                }
                msg = "✅ 已导出 " + n + " 条词，保存为 txt。\n   换手机时用「导入词库文件」选它即可恢复。";
            } catch (Throwable t) {
                msg = "❌ 导出失败：" + t.getClass().getSimpleName()
                        + (t.getMessage() == null ? "" : " · " + t.getMessage());
            }
            final String m = msg;
            runOnUiThread(() -> resultView.setText(m));
        }, "casamila-export").start();
    }

    private void pickTextFile() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
            "text/plain", "text/*", "application/octet-stream"});
        try {
            startActivityForResult(i, REQ_EXTRACT);
        } catch (Throwable t) {
            toast("无法打开文件选择器：" + t.getMessage());
        }
    }

    /** 读文档 → AI 提取新词（不可用时本地统计兜底）→ 确认后入库 */
    private void doExtract(Uri uri) {
        resultView.setText("正在读取文档…");
        new Thread(() -> {
            String text;
            try {
                text = readText(uri, 400_000);
            } catch (Throwable t) {
                runOnUiThread(() -> resultView.setText("❌ 读取失败：" + t.getMessage()));
                return;
            }
            if (text == null || text.trim().length() < 20) {
                runOnUiThread(() -> resultView.setText("❌ 文档内容太少，没东西可提取"));
                return;
            }
            final boolean byAi = DeepSeekClient.isEnabled(getApplicationContext());
            if (byAi) {
                runOnUiThread(() -> resultView.setText("AI 正在阅读并提取新词（约 10~30 秒）…"));
            } else {
                runOnUiThread(() -> resultView.setText("未启用 AI，正在用本地统计提取…"));
            }
            List<String[]> words = new ArrayList<>();
            if (byAi) {
                try { words = DeepSeekClient.extractWords(getApplicationContext(), text); }
                catch (Throwable ignored) {}
            }
            if (words.isEmpty()) words = localExtract(text);

            // 只留词库里还没有的
            List<String[]> fresh = new ArrayList<>();
            try {
                for (String[] w : words) {
                    if (w == null || w.length == 0) continue;
                    if (!PinyinEngine.hasWord(w[0])) fresh.add(w);
                }
            } catch (Throwable ignored) {}

            final List<String[]> list = fresh;
            final boolean ai = byAi && !words.isEmpty();
            runOnUiThread(() -> {
                if (list.isEmpty()) {
                    resultView.setText("没有发现新词（文档里的词词库里已经有了）。");
                } else {
                    showExtractConfirm(list, ai);
                }
            });
        }, "casamila-extract").start();
    }

    private String readText(Uri uri, int maxBytes) throws Exception {
        InputStream in = getContentResolver().openInputStream(uri);
        if (in == null) throw new Exception("无法打开文件");
        BufferedReader br = new BufferedReader(new InputStreamReader(in, "UTF-8"), 8192);
        StringBuilder sb = new StringBuilder();
        try {
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line).append('\n');
                if (sb.length() >= maxBytes) break;    // 只读前 400KB，够提取了
            }
        } finally {
            try { br.close(); } catch (Throwable ignored) {}
        }
        return sb.toString();
    }

    private void showExtractConfirm(List<String[]> words, boolean byAi) {
        StringBuilder sb = new StringBuilder();
        sb.append("共 ").append(words.size()).append(" 个新词（")
          .append(byAi ? "AI 提取" : "本地统计").append("）：\n");
        int show = Math.min(24, words.size());
        for (int i = 0; i < show; i++) {
            if (i > 0) sb.append("、");
            sb.append(words.get(i)[0]);
        }
        if (words.size() > show) sb.append(" …");
        sb.append("\n\n加入后可直接用拼音打出来，也可随时在「管理自造词」里删除。");
        new AlertDialog.Builder(this)
            .setTitle("加入我的词库？")
            .setMessage(sb.toString())
            .setPositiveButton("全部加入", (d, w) -> addExtracted(words))
            .setNegativeButton("取消", null)
            .show();
    }

    private void addExtracted(List<String[]> words) {
        resultView.setText("正在写入词库…");
        new Thread(() -> {
            int ok = 0, fail = 0;
            for (String[] w : words) {
                try {
                    String py = (w.length > 1 && w[1] != null && !w[1].isEmpty()) ? w[1] : null;
                    if (PinyinEngine.addUserWord(w[0], py)) ok++; else fail++;
                } catch (Throwable ignored) { fail++; }
            }
            final int a = ok, b = fail;
            runOnUiThread(() -> {
                resultView.setText("✅ 已新增 " + a + " 个词"
                        + (b > 0 ? "（" + b + " 个已存在或注音失败被跳过）" : "")
                        + "\n现在可以直接打这些词的拼音试试。");
                refreshDict();
            });
        }, "casamila-addwords").start();
    }

    /**
     * 本地兜底提取（未配置 AI 时）：统计 2~4 字片段的出现频次。
     * 不做语义理解，只挑"反复出现的中文串"，足够补专业词汇的骨架。
     */
    private List<String[]> localExtract(String text) {
        final Map<String, Integer> freq = new HashMap<>();
        StringBuilder han = new StringBuilder();
        for (int i = 0; i <= text.length(); i++) {
            char c = i < text.length() ? text.charAt(i) : '\n';
            if (c >= 0x4E00 && c <= 0x9FFF) {
                han.append(c);
            } else {
                collectNgrams(han.toString(), freq);
                han.setLength(0);
            }
        }
        List<Map.Entry<String, Integer>> list = new ArrayList<>(freq.entrySet());
        list.sort((a, b) -> {
            int d = Integer.compare(scoreNgram(b.getKey(), b.getValue()),
                                    scoreNgram(a.getKey(), a.getValue()));
            return d != 0 ? d : a.getKey().compareTo(b.getKey());
        });
        List<String[]> out = new ArrayList<>();
        for (Map.Entry<String, Integer> e : list) {
            if (out.size() >= 40) break;
            if (e.getValue() < 2) break;           // 排序后分数递减，低于两次的不用看
            String w = e.getKey();
            if (PinyinEngine.hasWord(w)) continue;
            out.add(new String[]{w, ""});
        }
        return out;
    }

    private void collectNgrams(String seg, Map<String, Integer> freq) {
        if (seg.length() < 2) return;
        // 超长无标点段落会生成海量片段：切成 200 字窗口，内存可控
        if (seg.length() > 200) {
            for (int i = 0; i < seg.length(); i += 180) {
                collectNgrams(seg.substring(i, Math.min(seg.length(), i + 200)), freq);
            }
            return;
        }
        if (freq.size() > 30000) return;
        // 同一段内去重，避免一句话里的重复片段被反复计数
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        for (int len = 2; len <= 4; len++) {
            for (int i = 0; i + len <= seg.length(); i++) {
                String g = seg.substring(i, i + len);
                if (!isGoodNgram(g)) continue;
                seen.add(g);
            }
        }
        for (String g : seen) {
            Integer n = freq.get(g);
            freq.put(g, n == null ? 1 : n + 1);
        }
    }

    private static final String BAD_CHARS = "的了是在和也就都而与之其这那有不我你他她它们个中上下要会能说去来对把被从到为以于过着又好还但很更最";

    private boolean isGoodNgram(String g) {
        if (BAD_CHARS.indexOf(g.charAt(0)) >= 0) return false;
        if (BAD_CHARS.indexOf(g.charAt(g.length() - 1)) >= 0) return false;
        return true;
    }

    private int scoreNgram(String g, int f) {
        if (f < 2) return 0;                       // 只出现一次的不算"术语"
        int lenBonus = g.length() == 3 ? 14 : g.length() == 4 ? 10 : 0;
        return f * 10 + lenBonus - g.length() * 2;
    }

    private void doImport(Uri uri) {
        resultView.setText("正在导入…");
        new Thread(() -> {
            String msg;
            try {
                String name = queryName(uri);
                String safe = name.replaceAll("[^0-9A-Za-z_\\-\u4e00-\u9fff.]", "_");
                if (safe.isEmpty()) safe = "dict_" + System.currentTimeMillis();
                if (!safe.toLowerCase().endsWith(".txt")) safe = safe + ".txt";

                File dir = new File(getFilesDir(), "dicts");
                if (!dir.exists() && !dir.mkdirs()) throw new Exception("无法创建目录");
                File dst = new File(dir, safe);

                int total = 0, valid = 0;
                InputStream in = getContentResolver().openInputStream(uri);
                if (in == null) throw new Exception("无法读取文件");
                BufferedReader br = new BufferedReader(new InputStreamReader(in, "UTF-8"), 8192);
                BufferedWriter bw = new BufferedWriter(new OutputStreamWriter(
                    new FileOutputStream(dst), "UTF-8"), 8192);
                try {
                    String line;
                    while ((line = br.readLine()) != null) {
                        if (line.trim().isEmpty()) continue;
                        total++;
                        bw.write(line);
                        bw.write('\n');
                        if (line.charAt(0) != '#' && containsChinese(line)) valid++;
                    }
                } finally {
                    try { br.close(); } catch (Throwable ignored) {}
                    try { bw.close(); } catch (Throwable ignored) {}
                }

                if (valid == 0) {
                    dst.delete();
                    msg = "❌ 没有识别到有效词条（需要含中文，一行一条）。文件：" + name;
                } else {
                    PinyinEngine.reloadUserDicts(getApplicationContext());
                    msg = "✅ 已导入「" + safe + "」\n   共 " + total + " 行，其中含中文词条 " + valid + " 行"
                        + "\n   已即时生效，可直接在输入法里试打。";
                }
            } catch (Throwable t) {
                msg = "❌ 导入失败：" + t.getClass().getSimpleName()
                    + (t.getMessage() == null ? "" : " · " + t.getMessage());
            }
            final String m = msg;
            runOnUiThread(() -> {
                resultView.setText(m);
                refreshDict();
            });
        }, "casamila-import").start();
    }

    private boolean containsChinese(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0x4E00 && c <= 0x9FFF) return true;
        }
        return false;
    }

    private String queryName(Uri uri) {
        String name = null;
        try {
            android.database.Cursor c = getContentResolver().query(uri, null, null, null, null);
            if (c != null) {
                int idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                if (c.moveToFirst() && idx >= 0) name = c.getString(idx);
                c.close();
            }
        } catch (Throwable ignored) {}
        if (name == null) {
            String p = uri.getLastPathSegment();
            name = p == null ? "dict.txt" : p;
        }
        return name;
    }

    private void clearImported() {
        try {
            File dir = new File(getFilesDir(), "dicts");
            File[] files = dir.listFiles();
            int n = 0;
            if (files != null) {
                for (File f : files) {
                    // 自造词单独管理：这里只清"导入"的，别顺手删掉用户攒下的词
                    if (PinyinEngine.AUTO_DICT.equals(f.getName())) continue;
                    if (f.delete()) n++;
                }
            }
            resultView.setText("已删除 " + n + " 个导入词库文件（自造词保留）。\n重启输入法（或重新打开任意输入框）后完全生效。");
            refreshDict();
        } catch (Throwable t) {
            resultView.setText("❌ 清空失败：" + t.getMessage());
        }
    }

    private void refreshDict() {
        if (dictView == null) return;
        int files = 0;
        long bytes = 0;
        try {
            File dir = new File(getFilesDir(), "dicts");
            File[] fs = dir.listFiles();
            if (fs != null) {
                for (File f : fs) {
                    if (f.isFile() && f.getName().endsWith(".txt")) { files++; bytes += f.length(); }
                }
            }
        } catch (Throwable ignored) {}

        StringBuilder sb = new StringBuilder();
        sb.append("内置词库：").append(PinyinEngine.loaded
            ? "✅ " + PinyinEngine.builtinWords + " 条"
            : "⏳ 加载中 / " + PinyinEngine.loadError).append("\n");
        sb.append("导入词库：").append(files > 0
            ? files + " 个文件 / " + (bytes / 1024) + " KB"
            : "暂无").append("\n");
        sb.append("简拼组合：").append(PinyinEngine.abbrGroups() + " 组（lt=聊天 / nh=你好）").append("\n");
        sb.append("模糊容错：").append(PinyinEngine.fuzzyGroups() + " 条索引（pyin=拼音 / zang=张）");
        dictView.setText(sb.toString());

        if (autoDictView != null) {
            java.util.List<String[]> auto = PinyinEngine.autoWords();
            StringBuilder ab = new StringBuilder();
            ab.append("我的词库（自造词）：").append(auto.isEmpty() ? "暂无" : auto.size() + " 个").append("\n");
            if (auto.isEmpty()) {
                ab.append("采纳一次 AI 猜的新词，它就会自动注音进这里，以后能直接用拼音打出来。");
            } else {
                ab.append("最近：");
                int shown = Math.min(auto.size(), 6);
                for (int i = 0; i < shown; i++) {
                    if (i > 0) ab.append(" · ");
                    ab.append(auto.get(auto.size() - 1 - i)[0]);
                }
                if (auto.size() > shown) ab.append(" 等");
                ab.append("\n打拼音就能出这些词，不再依赖 AI。");
            }
            autoDictView.setText(ab.toString());
        }
    }

    /** M6.1：资料按钮文案——没资料显示「📎资料」，有资料显示字数提示 */
    private String docLabel(String doc) {
        if (doc == null || doc.trim().isEmpty()) return "📎资料";
        int n = doc.trim().length();
        return "📎" + (n > 999 ? "999+" : n) + "字";
    }

    /** M6.1：编辑某个改写按钮的附加资料，点开一个可粘贴长文的框，保存即时落盘。 */
    private void showRwDocDialog(final int idx, final EditText titleEt,
                                 final TextView docBtn, final String[] docVals) {

        try {
            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setPadding(dp(18), dp(10), dp(18), dp(4));

            TextView tip = new TextView(this);
            String t = titleEt.getText().toString().trim();
            if (t.isEmpty()) t = "这个";
            tip.setText("给「" + t + "」按钮附加资料。把产品说明、术语表等文字粘贴进来，"
                    + "点这个按钮改写时，AI 会一并参考。留空就是不带资料。");
            tip.setTextSize(13);
            tip.setTextColor(MiraTheme.PAGE_SUB);
            tip.setPadding(0, 0, 0, dp(8));
            box.addView(tip);

            final EditText docEt = new EditText(this);
            docEt.setText(docVals[idx] == null ? "" : docVals[idx]);
            docEt.setHint("在这里粘贴文字，或点下面的按钮从文件导入（最多 20000 字）");
            docEt.setTextSize(14);
            docEt.setMinHeight(dp(150));
            docEt.setGravity(android.view.Gravity.TOP);
            docEt.setBackgroundColor(MiraTheme.PAGE_SURFACE);
            docEt.setPadding(dp(10), dp(10), dp(10), dp(10));
            ScrollView sv = new ScrollView(this);
            sv.addView(docEt);
            box.addView(sv);

            // M6.19：从文件导入（TXT/MD/Word/PDF）——导入内容追加进上面的编辑框
            Button importBtn = mkButton("📂 从文件导入（TXT / MD / Word / PDF）");
            importBtn.setOnClickListener(v -> {
                docImportTargetEt = docEt;
                docImportTargetBtn = null;
                docImportVals = docVals;
                docImportIdx = idx;
                pickDocFile();
            });
            box.addView(importBtn, lp(dp(8)));

            new AlertDialog.Builder(this)
                .setTitle("📎 " + t + " · 附加资料")
                .setView(box)
                .setPositiveButton("保存资料", (d, w) -> {
                    String val = docEt.getText().toString();
                    if (val.length() > 20000) val = val.substring(0, 20000);
                    docVals[idx] = val;
                    DeepSeekClient.saveRwDoc(this, idx, val);
                    docBtn.setText(docLabel(val));
                    toast(val.trim().isEmpty() ? "已清空资料" : "资料已保存（" + val.length() + " 字），改写时带上");
                })
                .setNegativeButton("取消", null)
                .show();
        } catch (Throwable t) {
            toast("打开资料框失败：" + t.getMessage());
        }
    }

    /** 手动添加自造词：拼音可留空，留空时按单字读音自动注音 */
    private void showAddWordDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(6), dp(16), dp(2));

        final EditText wordEt = new EditText(this);
        wordEt.setHint("词（如 幻异星球 / Kallen）");
        wordEt.setTextSize(16);
        wordEt.setSingleLine(true);
        box.addView(wordEt, lp(0));

        final EditText pyEt = new EditText(this);
        pyEt.setHint("拼音连写（可留空，自动注音）");
        pyEt.setTextSize(15);
        pyEt.setSingleLine(true);
        box.addView(pyEt, lp(0));

        new AlertDialog.Builder(this)
            .setTitle("添加自造词")
            .setView(box)
            .setPositiveButton("添加", (d, w) -> {
                String word = wordEt.getText().toString().trim();
                String py = pyEt.getText().toString().trim();
                boolean ok = PinyinEngine.addUserWord(word, py.isEmpty() ? null : py);
                toast(ok ? "已加入：" + word : "没加成（可能已存在 / 太长 / 有字没有读音）");
                refreshDict();
            })
            .setNegativeButton("取消", null)
            .show();
    }

    /** 自造词管理：点一项可删除 */
    private void showAutoWordManager() {
        final java.util.List<String[]> list = PinyinEngine.autoWords();
        if (list.isEmpty()) {
            toast("还没有自造词");
            return;
        }
        String[] items = new String[list.size()];
        for (int i = 0; i < list.size(); i++) {
            items[i] = list.get(i)[0] + "　" + list.get(i)[1];
        }
        new AlertDialog.Builder(this)
            .setTitle("自造词（点一项可删除）")
            .setItems(items, (d, which) -> {
                final String word = list.get(which)[0];
                new AlertDialog.Builder(this)
                    .setTitle("删除「" + word + "」？")
                    .setMessage("删除后，打这个拼音就不会再出它了。")
                    .setPositiveButton("删除", (dd, ww) -> {
                        boolean ok = PinyinEngine.removeAutoWord(word);
                        refreshDict();
                        toast(ok ? "已删除：" + word : "删除失败");
                    })
                    .setNegativeButton("取消", null)
                    .show();
            })
            .setNegativeButton("关闭", null)
            .show();
    }

    // =========================================================
    // 状态诊断
    // =========================================================
    private Button mkButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(15);
        android.graphics.drawable.GradientDrawable gd = new android.graphics.drawable.GradientDrawable();
        gd.setColor(MiraTheme.PAGE_SURFACE);
        gd.setCornerRadius(dp(10));
        gd.setStroke(1, MiraTheme.PAGE_LINE);
        b.setBackground(gd);
        b.setTextColor(MiraTheme.PAGE_TITLE);
        b.setPadding(dp(10), dp(10), dp(10), dp(10));
        return b;
    }

    /** M6.3：切换主题后递归刷新当前页控件配色（不重建视图，避免闪烁） */
    private void applyPageColors(android.view.View v) {
        if (v == null) return;
        try {
            if (v instanceof LinearLayout) {
                ((LinearLayout) v).setBackgroundColor(MiraTheme.PAGE_BG);
            } else if (v instanceof Button) {
                Button b = (Button) v;
                // 带 theme tag 的是主题按钮，高亮已在点击处单独设置，跳过
                if (b.getTag() == null) {
                    GradientDrawable gd = new GradientDrawable();
                    gd.setColor(MiraTheme.PAGE_SURFACE);
                    gd.setCornerRadius(dp(10));
                    gd.setStroke(1, MiraTheme.PAGE_LINE);
                    b.setBackground(gd);
                    b.setTextColor(MiraTheme.PAGE_TITLE);
                }
            } else if (v instanceof EditText) {
                ((EditText) v).setBackgroundColor(MiraTheme.PAGE_SURFACE);
            } else if (v instanceof TextView && !(v instanceof Button)) {
                ((TextView) v).setTextColor(MiraTheme.PAGE_INK);
            }
            if (v instanceof android.view.ViewGroup) {
                android.view.ViewGroup g = (android.view.ViewGroup) v;
                for (int i = 0; i < g.getChildCount(); i++) applyPageColors(g.getChildAt(i));
            }
        } catch (Throwable ignored) {}
    }

    /** 记录上次页面的明暗状态，系统切深色/浅色后回来时重建换肤 */
    private static Boolean pageDarkApplied = null;

    @Override
    protected void onResume() {
        super.onResume();
        // 跟随系统明暗：重算配色，若明暗变了就整页重建换肤
        try { MiraTheme.applyTheme(getApplicationContext()); } catch (Throwable ignored) {}
        if (pageDarkApplied != null && pageDarkApplied != MiraTheme.isDark) {
            pageDarkApplied = MiraTheme.isDark;
            buildMainUi(null);
            if (projectUi != null) projectUi.resume();
            return;
        }
        pageDarkApplied = MiraTheme.isDark;
        try { refreshDict(); } catch (Throwable ignored) {}
        try { refreshSmart(); } catch (Throwable ignored) {}
        try { refreshDocBankCard(); } catch (Throwable ignored) {}
        if (projectUi != null) projectUi.resume();
    }

    private void refreshSmart() {
        if (memView == null) return;
        int n = PinyinEngine.memorySize();
        StringBuilder sb = new StringBuilder();
        sb.append("输入记忆：").append(n > 0 ? "已学习 " + n + " 个词" : "暂无（打过就会自动记住）").append("\n");
        if (n > 0) {
            java.util.List<String> top = PinyinEngine.topWords(8);
            sb.append("最常用：");
            for (int i = 0; i < top.size(); i++) {
                if (i > 0) sb.append(" · ");
                sb.append(top.get(i)).append("(").append(PinyinEngine.hitsOfWord(top.get(i))).append(")");
            }
            sb.append("\n");
        }
        sb.append("模糊纠错：").append(PinyinEngine.isFuzzyEnabled() ? "已开启" : "已关闭")
          .append("　容错索引 ").append(PinyinEngine.fuzzyGroups()).append(" 条\n");
        sb.append("效果：pyin→拼音 · zang→张 · nianxi→联系 · lx 常用词自动前移");
        memView.setText(sb.toString());

        refreshAiStat();
    }

    /** AI 学习面板：命中率 + 本地搭配规模 + 能不能关 AI 的建议 */
    private void refreshAiStat() {
        if (aiStatView == null) return;
        int sug = PinyinEngine.aiSuggested();
        int acc = PinyinEngine.aiAccepted();
        StringBuilder ab = new StringBuilder();
        ab.append("AI 建议：").append(sug).append(" 次 · 采纳 ").append(acc).append(" 次");
        if (sug > 0) ab.append(" · 命中率 ").append(PinyinEngine.aiAccuracy()).append("%");
        ab.append("\n");
        ab.append("本地搭配：").append(PinyinEngine.transSize()).append(" 条（")
          .append(PinyinEngine.transPrevCount()).append(" 个前词）\n");
        if (PinyinEngine.readyToDisableAi()) {
            ab.append("✅ 本地已经学得差不多，可以关掉「启用 AI 预测」，打字照样顺手。");
        } else if (sug < 20) {
            ab.append("建议先开着 AI 用一阵（20 次以上），把经验攒够再关。");
        } else {
            ab.append("还差一点：本地搭配不够多，暂时留着 AI 更稳。");
        }
        aiStatView.setText(ab.toString());
    }

    /** 状态诊断框已在高迪风格改版中移除，保留空实现以兼容旧调用。 */
    private void refreshDiag() { }

    // ---------------- 按键纠错学习：统计 / 导出 / 导入 ----------------

    private void refreshTouchStat(TextView tv) {
        if (tv == null) return;
        // M3.9：TouchModel 若初始化失败会抛 NoClassDefFoundError（Error，非 Exception）。
        // 这一行过去是 app 点开就闪退的直接触发点，必须整体兜住。
        try { refreshTouchStatImpl(tv); }
        catch (Throwable t) { tv.setText("纠错统计暂不可用（不影响打字）"); }
    }

    private void refreshTouchStatImpl(TextView tv) {
        long n = TouchModel.totalSamples();
        if (n <= 0) {
            tv.setText("还没开始学习。正常打字即可，数据只存在本机。");
            return;
        }
        tv.setText("已学习 " + TouchModel.learnedKeys() + " 个键 · 共 " + n
                + " 次落点 · " + TouchModel.correctionCount() + " 次改错记录");
    }

    private void exportTouch() {
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("application/json");
        String name = "米拉之家手指画像-"
                + new SimpleDateFormat("yyyyMMdd-HHmm", Locale.CHINA).format(new Date()) + ".json";
        i.putExtra(Intent.EXTRA_TITLE, name);
        try {
            startActivityForResult(i, REQ_TOUCH_EXPORT);
        } catch (Throwable t) {
            toast("无法打开保存面板：" + t.getMessage());
        }
    }

    private void pickTouchFile() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                "application/json", "text/plain", "text/*"});
        try {
            startActivityForResult(i, REQ_TOUCH_IMPORT);
        } catch (Throwable t) {
            toast("无法打开文件选择器：" + t.getMessage());
        }
    }

    private void doTouchExport(Uri uri) {
        try (OutputStreamWriter w = new OutputStreamWriter(
                getContentResolver().openOutputStream(uri), "UTF-8")) {
            w.write(TouchModel.exportToJson());
            w.flush();
            resultView.setText("✅ 已导出「手指画像」。换手机后用「导入」恢复，不用重新学。");
        } catch (Throwable t) {
            resultView.setText("❌ 导出失败：" + t.getMessage());
        }
    }

    private void doTouchImport(Uri uri) {
        try {
            String text = readText(uri, 512 * 1024);
            if (TouchModel.importFromJson(text)) {
                resultView.setText("✅ 已导入「手指画像」，键盘会按你原来的习惯工作。");
                toast("导入成功");
            } else {
                resultView.setText("❌ 这个文件里没有可用的按键数据。");
            }
        } catch (Throwable t) {
            resultView.setText("❌ 导入失败：" + t.getMessage());
        }
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
            getResources().getDisplayMetrics());
    }

    private LinearLayout.LayoutParams lp(int topMargin) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        p.topMargin = topMargin;
        return p;
    }
}
