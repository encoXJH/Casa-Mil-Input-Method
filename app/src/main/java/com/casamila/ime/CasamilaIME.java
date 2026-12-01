package com.casamila.ime;

import android.Manifest;
import android.app.PendingIntent;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.inputmethodservice.InputMethodService;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.speech.RecognizerIntent;
import android.text.TextUtils;
import android.text.Html;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.casamila.ime.lib.ChatLibrary;
import com.casamila.ime.lib.LocalPredictor;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * 「米拉之家」M2.2 —— 拼音行与候选行分离 + 简拼/联想。
 *
 * 相对 M2.1 的改动：
 *   1) 界面：拼音串独占一行，候选词组独占下一行，不再挤在同一个输入框里。
 *   2) 联想：引擎支持全拼、首字母简拼（lt → 聊天）、前缀补全、尾字续写联想。
 *   3) 词库：三层来源（内置 / 内置扩展包 / 用户导入），支持多格式文本导入。
 *
 * 设计底线：零 native、onCreateInputView 只构建 View，绝不加载库/读文件。
 * AI 美化与语音仍为占位。
 */
public class CasamilaIME extends InputMethodService {
    private static final String TAG = "CasamilaIME";
    public static final String VERSION = "2.11.4 分析额度兼容版";

    /** 语音结果回传时主动上屏用（同进程静态引用） */
    private static volatile CasamilaIME sInstance = null;

    private final Handler main = new Handler(Looper.getMainLooper());

    // ---------------- 配色（米拉之家统一色卡 M6.2）----------------
    private static int C_BG       = MiraTheme.KB_BG;        // 键盘底 · 深墨
    private static int C_KEY      = MiraTheme.KEY;          // 字母键 · 暖米白石片
    private static int C_FUNC     = MiraTheme.FUNC;         // 功能键 · 赭橙
    private static int C_ICON     = MiraTheme.ICON_BG;      // 图标底
    private static int C_TEXT     = MiraTheme.KEY_TEXT;     // 石片深墨字
    private static int C_SUB      = MiraTheme.CARD_SUB;     // 次文字
    private static int C_ACCENT   = MiraTheme.ACCENT;       // 发送/强调底 · 墨绿
    private static int C_STROKE   = MiraTheme.STROKE;       // 描边
    // M6.2：强调底上的浅字 / 浅色候选框上的强调字（深墨底不能再用深墨绿当文字）
    private static int C_ON_ACCENT = MiraTheme.ACCENT_TEXT; // 墨绿/赭橙底上的浅字
    private static int C_HI        = MiraTheme.CARD_HI;     // 米纸卡片上的强调字(深赭橙)
    private static int C_CARD      = MiraTheme.CARD;        // 拼音/候选米纸卡片

    /* M6.3 主题：记录已应用到本地常量的主题索引，切换后重建键盘 */
    private static int themeApplied = -1;
    /* 2.1：记录已应用的明暗状态，系统切深色/浅色后下次弹键盘也换肤 */
    private static boolean darkApplied = false;

    /** 把 MiraTheme 当前主题的色值刷进本地常量；返回是否发生了变化 */
    private static boolean refreshTheme() {
        boolean changed = (themeApplied != MiraTheme.current) || (darkApplied != MiraTheme.isDark);
        C_BG=MiraTheme.KB_BG; C_KEY=MiraTheme.KEY; C_FUNC=MiraTheme.FUNC;
        C_ICON=MiraTheme.ICON_BG; C_TEXT=MiraTheme.KEY_TEXT; C_SUB=MiraTheme.CARD_SUB;
        C_ACCENT=MiraTheme.ACCENT; C_STROKE=MiraTheme.STROKE;
        C_ON_ACCENT=MiraTheme.ACCENT_TEXT; C_HI=MiraTheme.CARD_HI; C_CARD=MiraTheme.CARD;
        themeApplied = MiraTheme.current;
        darkApplied = MiraTheme.isDark;
        return changed;
    }

    // ---------------- 状态 ----------------
    private enum Layout { QWERTY, NINEKEY }
    private Layout layout = Layout.QWERTY;
    /** M4.0：记住中文态布局，英文态强制全键盘；切回中文时恢复这个布局（九键↔全键互不串） */
    private Layout cnLayout = Layout.QWERTY;
    private boolean english = false;
    /**
     * M5.0 语言清单伏笔：把"中/英二选一"抽象为语言序列，为以后加法语/日语留插槽。
     * 当前 english 布尔仍是主判断，此清单只读、不改变任何现有行为。
     * 以后加语言：在此扩展 + toggleLang 改为循环清单即可，输入主链不必重写。
     */
    private static final String[] LANGS = { "中", "英" };   // 预留：后续追加 "法","日"
    private boolean englishHintShown = false;   // 误开英文模式时只提示一次
    private boolean shiftOn = false;            // 单击：临时大写，打一个字母后自动解除
    private boolean capsLock = false;           // 双击：固定大写，再双击解除
    // M4.0 Shift 三态：独立时间戳 + 双击判定，不再借用 nineLastTime
    private long shiftTapTime = 0;
    private static final long SHIFT_DOUBLE_MS = 350L;
    private enum Panel { KEYBOARD, SYMBOL, NUMPAD, EMOJI, PHRASE, CLIPBOARD }
    private Panel panel = Panel.KEYBOARD;

    private LinearLayout root;
    private FrameLayout topRow;         // 顶部合并行：工具条 / 拼音栏 二选一显示
    private View toolBarView;           // 空闲时：输入设置按钮栏
    private View composeRowView;        // 有输入/联想时：拼音栏（覆盖工具条）
    private TextView pinyinView;        // 第一行：拼音串 / 状态
    private TextView clearBtn;          // 拼音行右侧：清空
    private LinearLayout candRow;       // 第二行：候选词 / 联想栏
    private HorizontalScrollView candScroll;
    private TextView langKey;
    private TextView shiftKey;          // 大小写键：三态外观
    private FrameLayout keyboardArea;
    // 2.7：书写模式已删除，画板 / 书写候选栏相关字段一并移除。

    // ---------- 按键纠错学习（M3.2）：落下即定键 + 气泡 + 个人热区 ----------
    private final java.util.Map<String, TextView> letterKeys = new java.util.LinkedHashMap<>();
    private final java.util.Map<String, Rect> keyRects = new java.util.HashMap<>();
    private TextView keyBubble;             // 按下时显示在键上方的字母气泡
    private String downKey = "";            // 本次按下落在哪个键
    private float downPx, downPy;           // 按下点相对键盘区的坐标
    private boolean keyMoved = false;       // 手指是否滑出了本键
    /** 最近一次按键时刻：用于避免「按键瞬间被宿主重建键盘」打断输入 */
    private long lastKeyAt = 0;
    private long lastDownAt = 0;            // 上次按下时间，防止一次按下被两条通道各上一次屏
    private final java.util.ArrayDeque<String> klog = new java.util.ArrayDeque<>();
    private String lastTouchKey = "";       // 最近一次落点的键与归一化偏移（供删错重打复用）
    private double lastTouchNx = 0, lastTouchNy = 0;
    private String lastDeletedKey = "";     // 刚被删掉、等待「改打邻键」的字母
    private long lastDeletedAt = 0;
    private double[] lastDeletedPos = null;
    private static final long CORRECT_WINDOW_MS = 3000L;   // 删除后 3 秒内改打邻键才算纠错
    private final Runnable saveTouchRunnable = () -> {
        try { TouchModel.save(); } catch (Throwable ignored) {}
    };

    // ---------- AI检测提示：独立于改写，按下只提示，不改写任何文字 ----------
    private FrameLayout riskPanel;
    private LinearLayout riskBody;
    private TextView riskHeadTitle;
    private long riskSeq = 0;

    // 截图结果使用独立输入法层；右滑选工程、左滑截图、下滑查看，不占用「测」。
    private ChatCaptureImePanel captureImePanel;
    private FrameLayout projectPanel;
    private LinearLayout projectBody;
    private final ProjectCaptureSession projectCapture = new ProjectCaptureSession();
    private final ProjectAutoImportState projectImport = new ProjectAutoImportState();
    private final ProjectResultDisplayPolicy projectDisplay = new ProjectResultDisplayPolicy();
    private boolean projectClipChanged;
    private boolean projectDestroyed;
    private boolean projectPickerVisible;
    private long projectCollectSeq;
    private String projectCapturePackage = "";
    private String projectClipboardStatus = "等待复制新的微信聊天文字";
    private String projectClipboardWarning = "";
    private boolean startCaptureAfterProjectSelection;

    // ---------- 候选展开：盖住键盘看更多词 ----------
    private FrameLayout bottomArea;
    private FrameLayout expandPanel;
    private TextView expandBtn;
    private boolean candidatesExpanded = false;
    private long lastAutoExpandAt = 0L;   // M6.15 横滑自动展开的冷却时间戳

    // ---------- M6.4 逗号键长按三气泡：。！？ / .!? ----------
    private static final String[] POP_PUNCT_CN = { "。", "？", "@" };
    private static final String[] POP_PUNCT_EN = { ".", "?", "@" };
    private LinearLayout punctPopRow;              // 常驻气泡条（只改 alpha/位置，不重建视图）
    private final TextView[] punctPopBtns = new TextView[3];
    private boolean punctPopShowing = false;
    private int punctPopSelected = -1;
    private String punctPopChosen = null;
    private String punctPopNormal = "，";
    private String[] punctPopValues = null;
    private TextView punctPopKey = null;
    private float punctPopDownX, punctPopDownY;
    private Runnable punctPopRunnable = null;

    // ---------- 剪贴板：刚复制的内容可在联想栏一键粘贴 ----------
    private ClipboardManager clipMgr;
    private ClipboardManager.OnPrimaryClipChangedListener clipListener;
    private String lastClipText = "";      // 已提示过的剪贴内容（去重用）
    private String clipText = "";          // 当前待展示的剪贴内容
    private long clipShownAt = 0;          // 展示时刻，用于"刚刚复制"时效
    private static final long CLIP_TTL_MS = 90_000L;   // 90 秒内有效
    private static final int CLIP_PREVIEW_CHARS = 16;  // 候选行预览最多显示字数
    private static final int CLIP_MAX_CHARS = 200;     // 超过这个长度不当剪贴候选

    // ---------- M4.0 剪贴板历史：最近 5 段，独立存本地，供「剪贴板」面板读取 ----------
    private static final String CLIP_HISTORY_PREFS = "casamila_clip_history";
    private static final String CLIP_HISTORY_KEY = "list";
    private static final int CLIP_HISTORY_MAX = 5;

    // ---------- 常用语 ----------
    private static final String PHRASE_PREFS = "casamila_phrase";
    private static final String PHRASE_KEY = "list";
    // 2.8：添加常用语原本弹系统 AlertDialog。输入法是 Service，没有 Activity 窗口令牌，
    //       弹窗会被 WindowManager 拒绝（BadTokenException），异常又被 try/catch 吞掉，
    //       用户看到的就是「点了没反应」。改为键盘内录入态：录入条 + 主键盘 + 自建缓冲。
    private boolean phraseEditing = false;
    private final StringBuilder phraseBuf = new StringBuilder();
    private View phraseEditPanel;
    private TextView phraseEditView;
    // 2.8：内联确认卡片层，替代删除常用语 / 删除剪贴记录 / 按键自检三处系统弹窗。
    private FrameLayout imeDialogLayer;
    private TextView imeDlgTitle, imeDlgMsg, imeDlgOkBtn, imeDlgCancelBtn;
    private Runnable imeDlgOk;

    // 语音识别结果：由系统语音服务通过 PendingIntent 回传
    private static final String VOICE_PREFS = "casamila_voice";
    private static final String VOICE_KEY = "pending_text";

    // ---------- M6.14 高迪键帽会话种子 ----------
    // 只在「键盘重新弹出 / 换输入框」时刷新；切面板、切中英不动它，
    // 保证同一会话内键帽形状稳定、打字途中绝不抖动。
    private long gaudiSessionSeed = 1L;

    // ---------- 本地离线语音（sherpa-onnx + Paraformer）----------
    private static final int VOICE_SR = 16000;
    private volatile boolean voiceRecording = false;
    private volatile boolean voiceBusy = false;      // 加载模型 / 识别中
    private AudioRecord audioRecord = null;
    private final Object voiceLock = new Object();
    private final ByteArrayOutputStream voicePcm = new ByteArrayOutputStream();
    // ---------- M6.0 AI 文段改写：改写态把落字终点从宿主输入框切到段落框 ----------
    private boolean rewriteActive = false;          // 改写态：键盘落字进段落框，不进宿主输入框
    private final StringBuilder rwText = new StringBuilder();   // 段落框当前文字（可键盘编辑 / AI 改写替换）
    private String rwOriginal = "";                 // 会话锁定的原文，永不随改写结果变化
    private int rwSrcLen = 0;                       // 唤醒时输入框里原文长度，回填时删除用
    private String rwLastOutput = "";               // 上次整段回填结果（判断同一会话）
    private int rwWakeCount = 0;                    // 同一原文第几次唤醒
    private volatile int rwSeq = 0;                 // 改写请求序号，丢弃过期结果
    private int[] rwModeIdx = { 0, 0, 0, 0 };      // 每个改写按钮生成到第几版
    private View rewritePanel;                      // 键盘顶部的段落框容器（GONE/VISIBLE）
    private View rwPaper;                           // 玻璃卡片本体（下拉动画用）
    private TextView rwTextView, rwTag, rwLock, rwHint;
    private LinearLayout rwTools;
    private final TextView[] rwModeBtns = new TextView[4];
    private float rwDragStartY = 0f;
    private boolean rwDragging = false;

    // ---------- M6.10 强制夸夸模式 ----------
    // 提示词写死在代码里，后台设置页没有任何编辑入口（无法人工修改）。
    private static final String PRAISE_PROMPT =
        "你是「强制夸夸模式」的文案润色助手。请把用户输入的任意文字，改写成一段礼貌、真诚、"
        + "得体的赞美与鼓励用语，语气温暖克制、不浮夸、不谄媚，适合直接发给对方。"
        + "要求：1) 只输出改写后的最终文案，不要解释、不要引号、不要任何前后缀或标题；"
        + "2) 保留原文涉及的对象与关键信息，把抱怨、平淡或负面表述转成积极、体贴、赞赏的表达；"
        + "3) 长度与原文相近，不超过原文的两倍；4) 一律使用简体中文。";
    private static final String PRAISE_PREFS = "casamila_praise";
    private static final String PRAISE_KEY   = "enabled";
    private boolean praiseMode = false;                     // 强制夸夸模式开关
    private final StringBuilder praiseText = new StringBuilder();  // 夸夸框里的「原文」
    private volatile int praiseSeq = 0;                    // 润色请求序号，丢弃过期结果
    private FrameLayout praisePopLayer;                    // 顶栏上方的气泡层（常驻，不重建窗口）
    private TextView praisePopBubble, praiseStatusBar, praiseLogoBtn;
    private boolean praisePopShowing = false, praisePopChosen = false;
    private float praisePopDownX = 0f, praisePopDownY = 0f;
    private Runnable praisePopRunnable;

    private final StringBuilder composing = new StringBuilder();
    private List<String> candidates = new ArrayList<>();
    private boolean assocMode = false;  // 当前候选是否为「上屏后联想」
    private boolean passwordMode = false;
    private boolean noLearnMode = false;   // 无痕 / 不个性化输入框：不学习、不改键
    /** 渐进组词：先定下的第一个字（已真正上屏）。只用于把后面的候选显示成完整词 */
    private String prefixLock = "";
    // M6.12 P0 删除降权：最近一次上屏的词与时间，用于"选了又马上删"的负反馈
    private long lastCommitAt = 0L;
    private String lastCommitWord = null;

    private final Handler spaceHandler = new Handler(Looper.getMainLooper());
    private Runnable longPressVoice;
    private float spaceDownX, spaceDownY;
    private boolean spaceLongPressed, spaceSwiped, spaceSwipeUp, spaceSwipeDown, spaceSwipeRight, spaceSwipeLeft;
    private volatile boolean voiceStopPending = false;   // 松手时引擎还在加载，等开录后立即停
    private boolean voicePrewarmed = false;              // 语音模型是否已在后台预热过
    /** 边说边识别：录音过程中定期把当前整段送去识别，实时显示在输入框里 */
    private volatile String voiceLiveText = "";
    private volatile boolean voiceLiveStop = false;
    private Thread voiceLiveThread = null;
    /** 实时预览最多处理这么长的音频；再长就停预览，松手后整段识别 */
    private static final int VOICE_LIVE_MAX_SEC = 10;

    private String nineLastKey = "";
    private int nineTapCount = 0;
    private long nineLastTime = 0;

    // ---------- 九键 T9：数字串 → 拼音（详见 NineKey）----------
    // 九键中文输入时 composing 里存的是数字（一次点击 = 一个字母位），
    // 真正要显示/上屏的拼音由 NineKey 解析出来，缓存在下面两个字段里。
    /** 当前数字串解析出的拼音，如 64426 → nihao */
    private String ninePy = "";
    /** ninePy 对应的数字串，作为缓存键；数字变了就重解析 */
    private String ninePyDigits = "";
    /** 渐进组词时锁定的读音（点「你」后只剩 hao，不许再被解析成别的） */
    private String nineForcePy = "";
    /** 上面那套读音对应的数字串；数字一变，锁定自动失效，不必在每个清空点都记得手动清 */
    private String nineForceDigits = "";
    /** 候选 → 它来自哪套读音。渐进组词要用它吃掉正确的那一节 */
    private final Map<String, String> nineCandPy = new HashMap<>();
    /** 宿主输入框的动作：发送 / 搜索 / 完成 …（决定回车键文字） */
    private int imeAction = EditorInfo.IME_ACTION_UNSPECIFIED;

    private static final String[] Q1 = {"q","w","e","r","t","y","u","i","o","p"};
    private static final String[] Q2 = {"a","s","d","f","g","h","j","k","l"};
    private static final String[] Q3 = {"z","x","c","v","b","n","m"};

    private static final String[] NINE_NUM   = {"1","2","3","4","5","6","7","8","9"};
    private static final String[] NINE_LETTER= {"","abc","def","ghi","jkl","mno","pqrs","tuv","wxyz"};

    private static final String[] EMOJI = {
        "😀","😄","😊","😍","🥰","😘","😎","🤩","😜","🤔",
        "😴","😭","😡","🥺","😱","🤗","👍","👎","👏","🙌",
        "🙏","💪","🤝","✌️","❤️","💕","🔥","✨","🎉","🌹",
        "🌞","🌈","🐱","🐶","🍀","☕","🍎","🚀","💡","🎁"
    };

    // M6.1：中文状态显示中文常用标点；英文状态显示英文常用标点。
    // 中文表里保留一个半角英文句号 "."（中文里作小数点很常用），仅此一个半角为重合项。
    // 两套都固定 30 项（3 行 × 10），保持原键盘行高与手感。
    private static final String[] PUNCT_CN = {
        "，","。","！","？","、","；","：","…","·","～",
        "“","”","‘","’","（","）","《","》","【","】",
        "—","＋","－","×","÷","＝","％","@",".","￥"   // M6.4：@ 必须半角 U+0040，全角＠微信不认
    };
    private static final String[] PUNCT_EN = {
        ".",",","!","?",";",":","'","\"","(",")",
        "[","]","{","}","<",">","-","_","=","+",
        "/","\\","|","@","#","$","%","&","*","^"
    };

    // =========================================================
    // 生命周期
    // =========================================================
    @Override
    public void onCreate() {
        super.onCreate();
        sInstance = this;
        try { MiraTheme.applyTheme(getApplicationContext()); } catch (Throwable ignored) {}
        refreshTheme();
        try {
            PinyinEngine.init(getApplicationContext());       // 恢复用户记忆
            PinyinEngine.initFuzzy(this);                     // 恢复模糊音开关
            TouchModel.init(getApplicationContext());         // 恢复按键纠错学习数据
        } catch (Throwable ignored) {}
        // 剪贴板：复制后可在联想栏一键粘贴
        try {
            clipMgr = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (clipMgr != null) {
                clipListener = this::onClipChanged;
                clipMgr.addPrimaryClipChangedListener(clipListener);
            }
        } catch (Throwable ignored) {}
        new Thread(() -> {
            try { PinyinEngine.load(getApplicationContext()); }
            catch (Throwable t) { Log.w(TAG, "词库加载异常（不影响键盘）", t); }
            main.post(this::updateComposing);
        }, "casamila-dict").start();
    }

    @Override
    public View onCreateInputView() {
        if (captureImePanel != null) captureImePanel.close();
        captureImePanel = null;
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(C_BG);
        root.setClipChildren(false);   // 允许按键气泡浮出键盘顶部
        // 硬保险：给输入视图一个固定最小高度（40 + 46 + 234 = 320dp）。
        // 无论内部测量出现什么异常，输入法窗口都不会塌缩成 0 高度（表现为「键盘缩没」）。
        root.setMinimumHeight(dp(320));

        try {
            // M6.0 AI 文段改写：段落框浮在键盘正上方（撑高输入法窗口、把键盘往下推），
            // 键盘本身完整保留、可继续用来编辑段落文字，绝不盖住键盘。
            // 初始 GONE；打开/关闭只切 VISIBLE/GONE，绝不增删子 View 或重建键盘
            // —— 吸取 M3.3~M3.8「按键瞬间重建视图导致按了没字/键盘缩没」的教训。
            rewritePanel = buildRewritePanel();
            rewritePanel.setVisibility(View.GONE);
            // M6.1：从 150dp 加到 210dp——原来四个按钮 + ⚙ 竖排在窄屏下显示不全。
            // R15：按钮减到两个（改写 / 问答），高度保持不变，免得动输入法窗口尺寸。
            root.addView(rewritePanel, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(210)));

            // 2.8：常用语录入条，与段落框同级；GONE 时不占高度，不影响正常键盘尺寸。
            phraseEditPanel = buildPhraseEditBar();
            phraseEditPanel.setVisibility(View.GONE);
            root.addView(phraseEditPanel, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(56)));

            // M2.6：顶部行只有工具条一层；拼音区已嵌进工具条中间，不再单独覆盖整行。
            // 「言」字与强制夸夸模式已删除，故不再挂载气泡层。
            topRow = new FrameLayout(this);
            toolBarView = buildToolsBar();
            topRow.addView(toolBarView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

            root.addView(topRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(40)));

            // 联想/候选行：上移到原先拼音栏的位置
            root.addView(buildCandidateRow(), new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(46)));

            // 键盘：多出的 36dp 全部给键盘，按键更高、间隙更大，容错率更高
            keyboardArea = new FrameLayout(this);
            keyboardArea.setBackgroundColor(C_BG);
            keyboardArea.setClipChildren(false);   // 气泡可浮到键上方，不被键盘边界裁掉

            // 底部容器：展开的联想面板会盖在键盘上，收起后露出键盘
            bottomArea = new FrameLayout(this);
            bottomArea.setClipChildren(false);   // 第一行按键气泡要能浮到联想栏之上
            bottomArea.addView(keyboardArea, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

            expandPanel = new FrameLayout(this);
            expandPanel.setVisibility(View.GONE);
            bottomArea.addView(expandPanel, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

            // AI检测层：独立于改写，盖住键盘只做提示。默认隐藏，点工具条「测」才显示。
            // 用 VISIBLE/GONE 切换，不增删键盘 View —— 与 expandPanel 同一套做法。
            riskPanel = new FrameLayout(this);
            riskPanel.setVisibility(View.GONE);
            riskPanel.setClickable(true);      // 吞掉空白区点击，避免误触底下的键盘
            riskPanel.setFocusable(true);
            bottomArea.addView(riskPanel, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

            projectPanel = new FrameLayout(this);
            projectPanel.setVisibility(View.GONE);
            projectPanel.setClickable(true);
            bottomArea.addView(projectPanel, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

            // 截图分析是独立层，不复用「测」、改写或工程选择的内容与状态。
            FrameLayout captureResultPanel = new FrameLayout(this);
            captureResultPanel.setVisibility(View.GONE);
            captureResultPanel.setClickable(true);
            bottomArea.addView(captureResultPanel, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
            captureImePanel = new ChatCaptureImePanel(this, captureResultPanel, this::canShowProject,
                    C_CARD, C_TEXT, C_HI, C_SUB, MiraTheme.PAGE_ERR);

            // M6.4：逗号键长按三气泡 —— 常驻 View，只靠 alpha 显隐，绝不 add/remove 触发窗口重排。
            // 建在 bottomArea 里（与 keyBubble 同层），可浮到候选栏之上。
            punctPopRow = new LinearLayout(this);
            punctPopRow.setOrientation(LinearLayout.HORIZONTAL);
            punctPopRow.setGravity(Gravity.CENTER);
            for (int i = 0; i < punctPopBtns.length; i++) {
                TextView bub = new TextView(this);
                bub.setTextSize(20);
                bub.setTextColor(MiraTheme.BUBBLE_TEXT);
                bub.setGravity(Gravity.CENTER);
                bub.setBackground(roundBg(MiraTheme.BUBBLE_BG, dp(11)));
                LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(dp(52), dp(48));
                bp.setMargins(dp(5), 0, dp(5), 0);
                bub.setLayoutParams(bp);
                bub.setClickable(false);
                bub.setFocusable(false);
                punctPopBtns[i] = bub;
                punctPopRow.addView(bub);
            }
            punctPopRow.setAlpha(0f);
            punctPopRow.setClickable(false);
            punctPopRow.setFocusable(false);
            bottomArea.addView(punctPopRow, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, dp(48)));
            punctPopRow.bringToFront();

            // 2.8：内联确认卡片层（盖住键盘区域），彻底替代系统 AlertDialog。
            imeDialogLayer = buildImeDialogLayer();
            bottomArea.addView(imeDialogLayer, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
            imeDialogLayer.bringToFront();

            root.addView(bottomArea, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(234)));
            renderKeyboard();
            // M2.6：「言」字与强制夸夸模式已删除。清掉历史存档，确保老用户升级后不再被带进夸夸模式。
            praiseMode = false;
            try { savePraiseMode(false); } catch (Throwable ignored) {}
        } catch (Throwable t) {
            // M3.8：以前这里 removeAllViews() 把整个视图树换成一个「简化键盘」按钮，
            // 于是 pinyinView / candRow 这些字段仍指向被摘掉的旧 View —— 中文从此
            // 既看不到拼音也看不到候选，而英文直接 commitText 照常可用。
            // 现在只兜底键盘区，保留已建好的顶栏与候选栏。
            Log.e(TAG, "构建键盘异常，保留顶栏只兜底键盘区", t);
            klog("键盘构建异常：" + t);
            try {
                if (keyboardArea == null) {
                    keyboardArea = new FrameLayout(this);
                    root.addView(keyboardArea, new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, dp(234)));
                }
                keyboardArea.removeAllViews();
                keyboardArea.addView(fallbackView(), new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
            } catch (Throwable ignored) {}
        }
        return root;
    }

    private View fallbackView() {
        TextView t = new TextView(this);
        t.setText("米拉之家 · 简化键盘（点此输入）");
        t.setTextColor(C_TEXT);
        t.setBackgroundColor(C_KEY);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(12), dp(12), dp(12), dp(12));
        t.setOnClickListener(v -> {
            InputConnection ic = getCurrentInputConnection();
            if (ic != null) ic.commitText(" ", 1);
        });
        return t;
    }

    // =========================================================
    // 顶栏
    // =========================================================
    private View buildToolsBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(C_BG);
        bar.setPadding(dp(6), dp(2), dp(6), dp(2));

        // M2.6：「言」字与它绑定的强制夸夸模式已删除；原来的位置改为「键盘模式选择」入口。
        bar.addView(iconBtn("⌨", v -> showLayoutChooser()));

        // M2.6：拼音区嵌进工具条中间（模式键 ↔「测」之间），工具条常驻不再被拼音整行遮盖。
        composeRowView = buildComposeRow();
        bar.addView(composeRowView, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.MATCH_PARENT, 1f));

        // AI检测提示入口：固定显示「测」，按下只弹提示、不改写。
        bar.addView(iconBtn("测", v -> toggleRiskPanel()));
        // M6.11：emoji 按钮改无颜色简笔画风格。U+263A 后面加 U+FE0E（VS15）
        // 强制「文本呈现」，避免被系统渲染成黄色彩色 emoji；大小保持 dp(34) 不变。
        bar.addView(iconBtn("\u263A\uFE0E", v -> setPanel(Panel.EMOJI)));
        bar.addView(iconBtn("常", v -> setPanel(Panel.PHRASE)));
        bar.addView(iconBtn("贴", v -> setPanel(Panel.CLIPBOARD)));
        bar.addView(iconBtn("⌄", v -> requestHideSelf(0)));
        return bar;
    }

    private TextView iconBtn(String text, View.OnClickListener l) {
        TextView b = new TextView(this);
        b.setText(text);
        b.setTextColor(C_TEXT);
        b.setTextSize(15);
        b.setGravity(Gravity.CENTER);
        b.setBackground(roundBg(C_ICON, dp(16)));
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(dp(34), dp(34));
        p.setMargins(dp(2), 0, dp(2), 0);
        b.setLayoutParams(p);
        b.setOnClickListener(l);
        return b;
    }

    // =========================================================
    // 第一行：拼音 / 状态
    // =========================================================
    private View buildComposeRow() {
        // M2.6：改成工具条中间的一段小卡片（不再满宽覆盖工具条），拼音只在模式键与「测」之间显示。
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.HORIZONTAL);
        wrap.setGravity(Gravity.CENTER_VERTICAL);
        wrap.setPadding(dp(2), dp(1), dp(2), dp(1));

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable bd = new GradientDrawable();
        bd.setColor(C_CARD);
        bd.setCornerRadius(dp(8));
        bd.setStroke(1, C_STROKE);
        box.setBackground(bd);
        box.setPadding(dp(10), 0, dp(4), 0);

        pinyinView = new TextView(this);
        pinyinView.setTextColor(C_SUB);
        pinyinView.setTextSize(13);
        pinyinView.setSingleLine(true);
        pinyinView.setEllipsize(TextUtils.TruncateAt.START);
        pinyinView.setGravity(Gravity.CENTER_VERTICAL);
        box.addView(pinyinView, new LinearLayout.LayoutParams(0,
            LinearLayout.LayoutParams.MATCH_PARENT, 1f));

        clearBtn = new TextView(this);
        clearBtn.setText("✕");
        clearBtn.setTextColor(C_SUB);
        clearBtn.setTextSize(14);
        clearBtn.setGravity(Gravity.CENTER);
        clearBtn.setVisibility(View.GONE);
        clearBtn.setOnClickListener(v -> clearComposing());
        box.addView(clearBtn, new LinearLayout.LayoutParams(dp(26),
            LinearLayout.LayoutParams.MATCH_PARENT));

        wrap.addView(box, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.MATCH_PARENT));
        return wrap;
    }

    // =========================================================
    // 第二行：候选词
    // =========================================================
    private View buildCandidateRow() {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.HORIZONTAL);
        wrap.setGravity(Gravity.CENTER_VERTICAL);
        wrap.setBackgroundColor(C_BG);
        wrap.setPadding(dp(8), dp(1), dp(8), dp(3));

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable bd = new GradientDrawable();
        bd.setColor(C_CARD);
        bd.setCornerRadius(dp(8));
        bd.setStroke(1, C_STROKE);
        box.setBackground(bd);

        candScroll = new HorizontalScrollView(this);
        candScroll.setHorizontalScrollBarEnabled(false);
        // M6.15：横滑到最右端且候选较多时，自动展开全部网格，解决「滑到底就没了」的感受。
        // 只在未展开、且用户确实向右滑过头时触发一次；手动收起后不立刻重弹（带冷却时间）。
        candScroll.setOnScrollChangeListener((v, scrollX, scrollY, oldScrollX, oldScrollY) -> {
            if (candidatesExpanded || scrollX <= oldScrollX) return;   // 已展开 / 向左滑不触发
            if (System.currentTimeMillis() - lastAutoExpandAt < 1200) return; // 冷却期
            View child = candScroll.getChildAt(0);
            if (child == null) return;
            int maxScroll = child.getWidth() - candScroll.getWidth();
            if (maxScroll <= 0) return;
            // 滑到距离右端 24dp 以内，且列表确实超出首屏 14 个 → 展开
            if (scrollX >= maxScroll - dp(24) && candidates.size() > 14) {
                lastAutoExpandAt = System.currentTimeMillis();
                toggleExpand();
            }
        });
        candRow = new LinearLayout(this);
        candRow.setOrientation(LinearLayout.HORIZONTAL);
        candRow.setGravity(Gravity.CENTER_VERTICAL);
        candRow.setPadding(dp(6), 0, dp(6), 0);
        candScroll.addView(candRow, new HorizontalScrollView.LayoutParams(
            HorizontalScrollView.LayoutParams.WRAP_CONTENT,
            HorizontalScrollView.LayoutParams.MATCH_PARENT));
        box.addView(candScroll, new LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.MATCH_PARENT, 1f));

        // M6.16 B：展开按钮从「小灰图标」改为醒目的「更多 N」数量按钮，
        // 让人一眼看出还有多少候选，直接解决「以为只有十几个」的体感问题。
        expandBtn = new TextView(this);
        expandBtn.setText("更多");
        expandBtn.setTextSize(14);
        expandBtn.setTextColor(C_HI);
        expandBtn.setGravity(Gravity.CENTER);
        expandBtn.setVisibility(View.GONE);
        expandBtn.setOnClickListener(v -> toggleExpand());
        box.addView(expandBtn, new LinearLayout.LayoutParams(dp(58),
            LinearLayout.LayoutParams.MATCH_PARENT));

        wrap.addView(box, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.MATCH_PARENT));
        return wrap;
    }

    // =========================================================
    // 键盘区
    // =========================================================
    private void renderKeyboard() {
        if (keyboardArea == null) return;
        keyboardArea.removeAllViews();
        hidePunctPop();               // M6.4：键盘重建前先收起逗号气泡，避免指向旧 View
        punctPopKey = null;
        if (punctPopRunnable != null) { main.removeCallbacks(punctPopRunnable); punctPopRunnable = null; }
        keyBubble = null;
        letterKeys.clear();
        keyRects.clear();
        shiftKey = null;
        View view;
        switch (panel) {
            case SYMBOL: view = buildSymbolPanel(); break;
            case NUMPAD: view = buildNumPad();      break;
            case EMOJI:  view = buildEmojiPanel();  break;
            case PHRASE: view = buildPhrasePanel(); break;
            case CLIPBOARD: view = buildClipboardPanel(); break;
            default:
                switch (layout) {
                    case NINEKEY:   view = buildNineKey(); break;
                    default:        view = buildQwerty(); break;
                }
        }
        keyboardArea.addView(view, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        if (!letterKeys.isEmpty()) {
            // 只有 QWERTY 字母键才需要气泡与热区表；布局完成后再量各键位置
            ensureBubble();
            keyboardArea.post(this::refreshKeyRects);
        }
    }

    /**
     * 宿主重新绑定输入框时的重建：如果刚刚按过键，就延后到 400ms 后再做。
     * 按键瞬间重建视图会把手指正按着的键从窗口里摘掉，表现就是「按了没字 / 键盘闪一下」。
     */
    private void renderKeyboardSafe() {
        long since = System.currentTimeMillis() - lastKeyAt;
        if (lastKeyAt > 0 && since >= 0 && since < 400) {
            main.postDelayed(this::renderKeyboard, 420 - since);
        } else {
            renderKeyboard();
        }
    }

    private void setPanel(Panel p) {
        hideProjectPanel();
        stopPhraseEdit();      // 2.8：切面板即退出常用语录入，缓冲不跨面板残留
        closeImeDialog();      // 2.8：切面板即收起内联确认卡片
        collapseExpand();
        closeRiskPanel();
        panel = p;
        renderKeyboard();
    }

    /**
     * M4.0 布局切换规则：
     * - 九键只支持中文（英文态不允许九键）。
     * - 在中文态下记住用户选的布局到 cnLayout；切到英文一律全键盘；
     *   从英文切回中文时，恢复 cnLayout（九键用户回到九键中文，不会变全键盘中文）。
     */
    private void setLayout(Layout l) {
        if (l == Layout.NINEKEY && english) {
            // 英文态点九键：先退回中文再切九键，保证「九键只支持中文」
            english = false;
            if (langKey != null) { langKey.setText("中"); langKey.setTextColor(C_TEXT); }
            englishHintShown = false;
        }
        // 切布局时把组合态「换个存法」，别让另一套键盘拿到不认识的串：
        // 九键→26 键：数字换回拼音；26 键→九键：拼音换成数字。
        if (composing.length() > 0 && layout != l) {
            if (layout == Layout.NINEKEY && l != Layout.NINEKEY) {
                String letters = inputLetters();
                composing.setLength(0);
                composing.append(letters);
                nineForcePy = "";
                nineForceDigits = "";
                nineCandPy.clear();   // 旧映射只在九键内有效，别带到 26 键去
            } else if (l == Layout.NINEKEY && layout != Layout.NINEKEY) {
                String d = NineKey.digitsOf(composing.toString());
                if (!d.isEmpty()) {
                    composing.setLength(0);
                    composing.append(d);
                }
            }
        }
        layout = l;
        if (!english) cnLayout = l;   // 记住中文态布局
        panel = Panel.KEYBOARD; nineLastKey = "";
        renderKeyboard();
        updateComposing();   // 选完布局回到空闲态：顶部恢复工具条
    }

    /**
     * 顶部行二选一：空闲显示工具条，有输入/联想时用拼音栏覆盖工具条。
     * 这样省下原来独立的一行，把空间让给键盘。
     *
     * M3.5：切换用 INVISIBLE 而不是 GONE。
     * GONE 会让 FrameLayout 跳过这个子 View 的测量，行内测量结果随之变化，
     * 部分 ROM 会因此重算输入法窗口尺寸（表现为键盘「缩」一下甚至收起）。
     * INVISIBLE 不绘制、不接收触摸，但仍然占位，布局尺寸恒定不变。
     */
    private void updateTopRow() {
        // M2.6：拼音区已嵌在工具条中间，整条顶栏始终可见、可点，不再互相切换遮盖。
        if (toolBarView != null && toolBarView.getVisibility() != View.VISIBLE) {
            toolBarView.setVisibility(View.VISIBLE);
        }
    }

    private void showLayoutChooser() {
        if (captureImePanel != null) captureImePanel.hide();
        panel = Panel.KEYBOARD;
        if (candRow == null) return;
        // 2.7：拼音栏不再显示「选择键盘布局」等提示文字，留白即可（布局选项直接列在下面）
        setPinyinLine("", C_SUB, 13);
        candRow.removeAllViews();
        // 2.7：书写模式已删除，布局只保留「全键盘 / 九键」两项。
        String[] names = {"⌨ 全键盘", "九键"};
        final Layout[] ls = {Layout.QWERTY, Layout.NINEKEY};
        for (int i = 0; i < names.length; i++) {
            final Layout l = ls[i];
            TextView b = new TextView(this);
            b.setText(names[i]);
            b.setTextSize(17);
            b.setTextColor(C_TEXT);
            b.setGravity(Gravity.CENTER);
            b.setPadding(dp(16), 0, dp(16), 0);
            b.setOnClickListener(v -> setLayout(l));
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(38));
            p.setMargins(0, 0, dp(4), 0);
            candRow.addView(b, p);
        }
    }

    // ---------------- 全键盘 ----------------
    private View buildQwerty() {
        LinearLayout kb = keyboard();
        kb.addView(rowOf(Q1, 0), rowLp());
        LinearLayout r2 = rowOf(Q2, 0);
        r2.setPadding(dp(16), 0, dp(16), 0);
        kb.addView(r2, rowLp());

        LinearLayout r3 = new LinearLayout(this);
        r3.setOrientation(LinearLayout.HORIZONTAL);
        TextView shift = funcKey("⇧");
        shiftKey = shift;
        styleShiftKey();
        addFixed(r3, shift, 44);
        shift.setOnClickListener(v -> toggleShift());
        LinearLayout letters = new LinearLayout(this);
        letters.setOrientation(LinearLayout.HORIZONTAL);
        letters.setLayoutParams(new LinearLayout.LayoutParams(0,
            LinearLayout.LayoutParams.MATCH_PARENT, 1f));
        for (String k : Q3) addWeight(letters, alphaKey(k), letterWeight(k), k);
        r3.addView(letters);
        TextView del = funcKey("⌫");
        addFixed(r3, del, 44);
        del.setOnClickListener(v -> handleDelete());
        attachRepeatDelete(del);
        kb.addView(r3, rowLp());

        kb.addView(buildBottomRow(), rowLp());
        return kb;
    }

    /**
     * M6.2 按键宽度自适应：按手指画像的偏移幅度给每个字母键算权重。
     * - 偏得越多（落点离标准位越远）→ 键越宽；偏得少 → 保持标准宽度。
     * - 只在渲染键盘时读一次画像；打字落点记忆不重建视图，守住 M3.x 稳定性底线。
     * - 画像关闭 / 无数据 / 任何异常 → 返回 1.0 标准等宽，绝不影响输入。
     * - 权重温和限制在 0.90~1.40，避免把窄键挤到按不到。
     */
    private float letterWeight(String letter) {
        try {
            if (!safeTouchEnabled() || letter == null || letter.length() != 1) return 1f;
            double[] off = TouchModel.offsetOf(letter);
            if (off == null || off.length < 2) return 1f;
            double mag = Math.sqrt(off[0] * off[0] + off[1] * off[1]); // 归一化偏移幅度
            if (!Double.isFinite(mag) || mag <= 0.02) return 1f;
            float w = (float) (1.0 + Math.min(0.40, mag * 0.85));
            return Math.max(0.90f, Math.min(1.40f, w));
        } catch (Throwable t) {
            return 1f;   // 画像任何异常都降级为标准键盘，绝不拖垮打字
        }
    }

    private LinearLayout rowOf(String[] keys, int paddingDp) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        if (paddingDp > 0) row.setPadding(dp(paddingDp), 0, dp(paddingDp), 0);
        for (String k : keys) addWeight(row, alphaKey(k), letterWeight(k), k);
        return row;
    }

    private TextView alphaKey(String letter) {
        long freq = 0;
        try { freq = MiraTheme.letterFreq(letter, TouchModel.countOf(letter)); } catch (Throwable ignored) {}
        int bg = MiraTheme.freqColor(freq);
        int fg = MiraTheme.freqText(freq);
        TextView b = baseKey(letter.toUpperCase(), bg, fg, 19);
        b.setTypeface(Typeface.DEFAULT);
        b.setTag(letter);
        b.setClickable(true);
        b.setLongClickable(false);
        // M3.5：上屏改在 ACTION_DOWN 里直接完成（落下即定），
        // 不再依赖 OnClick —— 只要手指碰上去字就出去了，任何路径都抢不走。
        b.setOnTouchListener((v, e) -> onLetterTouch((TextView) v, letter, e));
        letterKeys.put(letter, b);
        return b;
    }

    // =========================================================
    // 按键纠错学习：落下即定键、气泡、个人热区
    // =========================================================

    /**
     * 字母键触摸（M3.5「落下即定」）。
     *
     * 为什么不等 ACTION_UP 再走点击回调：
     * 输入法窗口在按键瞬间最容易被宿主 App 抢焦点或重建输入视图，
     * 一旦 UP / OnClick 被吞掉，用户看到的就是「按了没字」。
     * 所以在 DOWN 就直接完成上屏，并自己消费事件（return true），
     * 保证一次按下只上一次屏，且不依赖系统点击通道。
     */
    private boolean onLetterTouch(TextView v, String letter, MotionEvent e) {
        try {
            final int act = e.getActionMasked();
            if (act == MotionEvent.ACTION_DOWN) {
                long now = System.currentTimeMillis();
                if (now - lastDownAt < 20) return true;   // 同一次按下被重复投递，忽略
                lastDownAt = now;
                lastKeyAt = now;
                downKey = letter;
                keyMoved = false;
                if (keyboardArea != null) {
                    int[] a = new int[2];
                    keyboardArea.getLocationOnScreen(a);
                    downPx = e.getRawX() - a[0];
                    downPy = e.getRawY() - a[1];
                }
                try { v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP); } catch (Throwable ignored) {}
                performKeyVibration();   // M6.18：可控震动（后台开关）

                String k = safeDecode(letter);
                showBubble(k);
                klog("按下 " + k);

                // 落下即上屏：这是唯一的上屏路径
                try {
                    safeLearn(k);
                    handleLetter(k);
                    klog("上屏 " + k + (composing.length() > 0 ? (" · " + composing) : "")
                            + (english ? " · 英文模式" : ""));
                } catch (Throwable t) {
                    // 中文模式下绝不用「把字母直接打出去」来收场：
                    // 那等于把中文输入悄悄降级成英文，用户只会觉得输入法坏了。
                    Log.e(TAG, "字母上屏异常", t);
                    klog("异常 " + k + "：" + t);
                    if (english) safeCommit(k);
                }
                return true;      // 自己消费，避免系统再走一次点击通道造成双字
            }
            if (act == MotionEvent.ACTION_MOVE) {
                float w = Math.max(v.getWidth(), 1), h = Math.max(v.getHeight(), 1);
                if (Math.abs(e.getX() - w / 2f) > w * 0.62f
                        || Math.abs(e.getY() - h / 2f) > h * 0.62f) {
                    keyMoved = true;
                    hideBubble();
                }
                return true;
            }
            if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
                hideBubble();
                return true;
            }
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "字母键触摸异常", t);
            klog("触摸异常：" + t);
            try { hideBubble(); } catch (Throwable ignored) {}
            return true;
        }
    }

    /** 按键事件日志：长按左上角「言」查看，用来定位「按了没字」这类问题 */
    private void klog(String s) {
        try {
            klog.addLast(new java.text.SimpleDateFormat("HH:mm:ss",
                    java.util.Locale.getDefault()).format(new java.util.Date()) + "  " + s);
            while (klog.size() > 14) klog.removeFirst();
        } catch (Throwable ignored) {}
    }

    /** M6.18：按键震动反馈（后台可关，异常静默） */
    private void performKeyVibration() {
        try { HapticHelper.tick(this); } catch (Throwable ignored) {}
    }

    private void showKeyLog() {
        try {
            StringBuilder sb = new StringBuilder();
            sb.append("— 词库：").append(PinyinEngine.loaded
                    ? ("就绪 · " + PinyinEngine.stats())
                    : ("未就绪 · " + (PinyinEngine.loadError.isEmpty()
                        ? "加载中" : PinyinEngine.loadError)))
              .append("\n— 自检：").append(PinyinEngine.selfTest.isEmpty()
                    ? "未跑" : PinyinEngine.selfTest)
              .append(PinyinEngine.builtinFallback ? "（内置兜底字典）" : "")
              .append("\n— 模式：").append(english ? "英文" : "中文")
              .append(" · 布局：").append(layout)
              .append(" · 密码框：").append(passwordMode ? "是" : "否")
              .append("\n— 当前输入：").append(composing.length() == 0 ? "（空）" : composing)
              .append(" · 候选数：").append(candidates.size())
              .append("\n— 组合态：").append(imeComposingActive ? "生效（拼音在输入框）" : "无")
              .append(" · 视图：").append(
                  (pinyinView != null && pinyinView.getParent() != null) ? "正常" : "失效")
              .append("\n\n");
            if (klog.isEmpty()) sb.append("（还没有按键记录：先打几个字再查看）");
            for (String s : klog) sb.append(s).append("\n");
            showImeDialog("按键自检 · " + VERSION, sb.toString(), "知道了", null);
        } catch (Throwable t) {
            toast("自检信息显示失败");
        }
    }

    /** 热区解码：模型出错也不能影响按键基本功能 */
    private String safeDecode(String fallback) {
        try {
            return decodeKey(fallback, downPx, downPy);
        } catch (Throwable t) {
            Log.e(TAG, "热区解码异常", t);
            return fallback;
        }
    }

    /**
     * M3.9 隔离层：TouchModel 是否启用。
     * 教训：M3.2~M3.8 里 TouchModel.isEnabled() 有数次直接在输入主链上调用且不在 try 内，
     * 一旦该类初始化失败（NoClassDefFoundError，属于 Error 不是 Exception），中文分支
     * 会在判断处就被打断，表现为「按字母完全没反应」。统一走这里：任何异常都当未启用，
     * 代价只是丧失纠错学习，绝不拖垮打字。
     */
    private boolean safeTouchEnabled() {
        try { return TouchModel.isEnabled(); } catch (Throwable t) { return false; }
    }

    /** 落点学习：出错只丢样本，不影响这次输入 */
    private void safeLearn(String key) {
        try {
            learnTouch(key);
        } catch (Throwable t) {
            Log.e(TAG, "落点学习异常", t);
        }
    }

    /** 中心区锁定 + 个人偏移修正，返回这次真正想按的键。 */
    private String decodeKey(String fallback, float px, float py) {
        if (!safeTouchEnabled() || passwordMode || noLearnMode || letterKeys.isEmpty()) return fallback;
        if (keyRects.isEmpty()) refreshKeyRects();
        if (keyRects.isEmpty()) return fallback;

        // ① 中心区锁定：落在某个键正中间，一定算这个键，模型不得抢
        for (java.util.Map.Entry<String, Rect> en : keyRects.entrySet()) {
            Rect r = en.getValue();
            if (r.width() <= 0 || r.height() <= 0) continue;
            if (Math.abs(px - r.centerX()) <= r.width() * 0.30f
                    && Math.abs(py - r.centerY()) <= r.height() * 0.28f) {
                return en.getKey();
            }
        }
        // ② 边缘区：数据够多才用个人偏移改键，否则保持用户按下的键
        //    （冷启动时模型还不可信，绝不能把用户明确按的键抢走）
        if (TouchModel.totalSamples() < 30) return fallback;

        String best = fallback;
        double bestD = Double.MAX_VALUE;
        for (java.util.Map.Entry<String, Rect> en : keyRects.entrySet()) {
            Rect r = en.getValue();
            if (r.width() <= 0 || r.height() <= 0) continue;
            double[] off = TouchModel.offsetOf(en.getKey());
            double nx = (px - r.centerX()) / (r.width() / 2.0) - off[0];
            double ny = (py - r.centerY()) / (r.height() / 2.0) - off[1];
            double d = nx * nx + ny * ny;
            if (en.getKey().equals(fallback)) d -= 0.20;   // 按下的键有先验优势
            if (d < bestD) { bestD = d; best = en.getKey(); }
        }
        return best;
    }

    /** 记录本次落点（密码框不学）。 */
    private void learnTouch(String key) {
        if (passwordMode || noLearnMode || !safeTouchEnabled()) return;
        Rect r = keyRects.get(key);
        if (r == null || r.width() <= 0 || r.height() <= 0) return;
        double nx = (downPx - r.centerX()) / (r.width() / 2.0);
        double ny = (downPy - r.centerY()) / (r.height() / 2.0);
        TouchModel.record(key, nx, ny);
        lastTouchKey = key;
        lastTouchNx = nx;
        lastTouchNy = ny;
        scheduleSaveTouch();
    }

    private void scheduleSaveTouch() {
        main.removeCallbacks(saveTouchRunnable);
        main.postDelayed(saveTouchRunnable, 2000);
    }

    /** 量出每个字母键相对键盘区的位置，供解码与气泡定位。 */
    private void refreshKeyRects() {
        keyRects.clear();
        if (keyboardArea == null || letterKeys.isEmpty()) return;
        int[] a = new int[2];
        keyboardArea.getLocationOnScreen(a);
        for (java.util.Map.Entry<String, TextView> en : letterKeys.entrySet()) {
            TextView v = en.getValue();
            int w = v.getWidth(), h = v.getHeight();
            if (w <= 0 || h <= 0) continue;
            int[] b = new int[2];
            v.getLocationOnScreen(b);
            keyRects.put(en.getKey(), new Rect(
                    b[0] - a[0], b[1] - a[1],
                    b[0] - a[0] + w, b[1] - a[1] + h));
        }
    }

    private void ensureBubble() {
        if (keyboardArea == null) return;
        keyBubble = new TextView(this);
        keyBubble.setTextColor(MiraTheme.BUBBLE_TEXT);
        keyBubble.setTextSize(22);
        keyBubble.setGravity(Gravity.CENTER);
        keyBubble.setBackground(roundBg(MiraTheme.BUBBLE_BG, dp(9)));
        // 常驻但透明：绝不用 GONE/VISIBLE 切换。
        // 切换可见性会让父容器重新测量，输入法窗口跟着重排，部分 ROM 会把键盘整体收起。
        keyBubble.setAlpha(0f);
        keyBubble.setClickable(false);
        keyBubble.setFocusable(false);
        keyboardArea.addView(keyBubble, new FrameLayout.LayoutParams(dp(44), dp(54)));
    }

    private void showBubble(String key) {
        if (keyBubble == null || key == null) return;
        Rect r = keyRects.get(key);
        if (r == null || r.width() <= 0) return;
        keyBubble.setText(key.toUpperCase());
        // 气泡永远在键的正上方（M3.5）。
        // 第一行 qwertyuiop 上方就是联想栏，气泡会「浮到联想栏之上」显示，
        // 因为 keyboardArea / bottomArea / root 都关了裁剪，而键盘后添加、绘制在上层。
        float x = r.centerX() - dp(22);
        if (keyboardArea != null) {
            int limit = keyboardArea.getWidth() - dp(44);
            if (limit > 0) x = Math.max(0, Math.min(x, limit));
        }
        keyBubble.setX(x);
        keyBubble.setY(r.top - dp(54));
        keyBubble.setAlpha(1f);     // 只改透明度：不触发 requestLayout
    }

    private void hideBubble() {
        if (keyBubble != null) keyBubble.setAlpha(0f);
    }

    // =========================================================
    // M6.4 逗号键长按上滑三气泡：中文 。！？ / 英文 .!?
    // 长按 320ms 在键正上方展开三个气泡，滑到哪个松手就输入哪个；
    // 没滑到任何气泡就输入逗号本身。全程只改 alpha/位置，不重建键盘。
    // =========================================================

    /** 123 键：单按进标点界面，向右滑进九宫格数字小键盘 */
    private void attachNumKeyGesture(TextView key) {
        final float[] down = new float[2];
        key.setOnTouchListener((v, e) -> {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    down[0] = e.getRawX();
                    down[1] = e.getRawY();
                    v.setAlpha(0.6f);
                    return true;
                case MotionEvent.ACTION_UP:
                    v.setAlpha(1f);
                    float dx = e.getRawX() - down[0];
                    float dy = e.getRawY() - down[1];
                    // 向右滑足够距离且以水平为主 → 数字键盘；否则视为单按 → 标点界面
                    if (dx > dp(36) && dx > Math.abs(dy) * 1.3f) setPanel(Panel.NUMPAD);
                    else setPanel(Panel.SYMBOL);
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    v.setAlpha(1f);
                    return true;
            }
            return false;
        });
    }

    private void attachCommaBubbles(TextView key, String normal) {
        attachCommaBubbles(key, normal, null);
    }

    /** tapAction 非空时，轻点执行它（如底部逗号键打开标点面板），否则输入 normal */
    private void attachCommaBubbles(TextView key, String normal, final Runnable tapAction) {
        key.setOnTouchListener((v, e) -> {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    hidePunctPop();
                    punctPopKey = key;
                    punctPopNormal = normal;
                    punctPopValues = english ? POP_PUNCT_EN : POP_PUNCT_CN;
                    punctPopDownX = e.getRawX();
                    punctPopDownY = e.getRawY();
                    if (punctPopRunnable != null) main.removeCallbacks(punctPopRunnable);
                    punctPopRunnable = () -> showPunctPop();
                    main.postDelayed(punctPopRunnable, 320);
                    v.setAlpha(0.6f);
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (punctPopShowing) {
                        int idx = punctPopIndexAt(e.getRawX(), e.getRawY());
                        punctPopChosen = idx >= 0 ? punctPopValues[idx] : null;
                        if (idx != punctPopSelected) {
                            punctPopSelected = idx;
                            for (int i = 0; i < punctPopBtns.length; i++) {
                                punctPopBtns[i].setAlpha(i == idx ? 1f : 0.5f);
                                punctPopBtns[i].setTextColor(i == idx
                                    ? C_HI : MiraTheme.BUBBLE_TEXT);
                            }
                        }
                    } else if (punctPopRunnable != null
                            && (Math.abs(e.getRawX() - punctPopDownX) > dp(30)
                             || Math.abs(e.getRawY() - punctPopDownY) > dp(30))) {
                        // 手指明显移动 = 不想长按，取消气泡
                        main.removeCallbacks(punctPopRunnable);
                        punctPopRunnable = null;
                        v.setAlpha(1f);
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    v.setAlpha(1f);
                    if (punctPopRunnable != null) {
                        main.removeCallbacks(punctPopRunnable);
                        punctPopRunnable = null;
                    }
                    if (punctPopShowing && punctPopChosen != null) {
                        handlePunct(punctPopChosen);   // 滑到气泡 → 输入对应标点
                        hidePunctPop();
                    } else if (tapAction != null) {
                        hidePunctPop();
                        tapAction.run();               // 未选气泡：轻点动作（如打开标点面板）
                    } else {
                        hidePunctPop();
                        handlePunct(punctPopNormal);   // 普通轻点 = 逗号本身
                    }
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    v.setAlpha(1f);
                    if (punctPopRunnable != null) {
                        main.removeCallbacks(punctPopRunnable);
                        punctPopRunnable = null;
                    }
                    hidePunctPop();
                    return true;
            }
            return false;
        });
    }

    /** 在逗号键正上方展开气泡；只改 setX/setY 与 alpha，不 setLayoutParams、不触发 requestLayout */
    private void showPunctPop() {
        try {
            if (punctPopRow == null || punctPopKey == null || punctPopValues == null) return;
            for (int i = 0; i < punctPopBtns.length; i++) {
                punctPopBtns[i].setText(punctPopValues[i]);
                punctPopBtns[i].setAlpha(0.6f);
                punctPopBtns[i].setTextColor(MiraTheme.BUBBLE_TEXT);
            }
            punctPopRow.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
            int w = punctPopRow.getMeasuredWidth();
            if (w <= 0) w = dp(192);
            int[] k = new int[2];
            punctPopKey.getLocationOnScreen(k);
            int[] a = new int[2];
            bottomArea.getLocationOnScreen(a);
            float cx = k[0] - a[0] + punctPopKey.getWidth() / 2f;
            float top = k[1] - a[1] - dp(56);
            float x = Math.max(0, Math.min(cx - w / 2f, bottomArea.getWidth() - w));
            punctPopRow.setX(x);
            punctPopRow.setY(top);
            punctPopRow.setAlpha(1f);
            punctPopRow.bringToFront();
            punctPopShowing = true;
            punctPopSelected = -1;
            punctPopChosen = null;
            try { punctPopKey.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP); } catch (Throwable ignored) {}
        } catch (Throwable ignored) {}
    }

    /** 命中检测：气泡左右各放宽 8dp、上下各放宽 16dp，方便手指滑动 */
    private int punctPopIndexAt(float rawX, float rawY) {
        if (!punctPopShowing) return -1;
        for (int i = 0; i < punctPopBtns.length; i++) {
            TextView b = punctPopBtns[i];
            int[] loc = new int[2];
            b.getLocationOnScreen(loc);
            if (rawX >= loc[0] - dp(8) && rawX <= loc[0] + b.getWidth() + dp(8)
                && rawY >= loc[1] - dp(16) && rawY <= loc[1] + b.getHeight() + dp(16)) {
                return i;
            }
        }
        return -1;
    }

    private void hidePunctPop() {
        punctPopShowing = false;
        punctPopSelected = -1;
        punctPopChosen = null;
        if (punctPopRow != null) punctPopRow.setAlpha(0f);
        for (TextView b : punctPopBtns) {
            if (b != null) b.setAlpha(1f);
        }
    }

    /** 两个字母是否在 QWERTY 同一行左右相邻。 */
    private boolean adjacentLetter(String a, String b) {
        if (a == null || b == null || a.length() != 1 || b.length() != 1) return false;
        String[] rows = {"qwertyuiop", "asdfghjkl", "zxcvbnm"};
        for (String row : rows) {
            int i = row.indexOf(a), j = row.indexOf(b);
            if (i >= 0 && j >= 0) return Math.abs(i - j) == 1;
        }
        return false;
    }

    /** 大小写键三态：灰底=小写，深灰=临时大写，橙底白字=大写锁定 */
    private void styleShiftKey() {
        if (shiftKey == null) return;
        if (capsLock) {
            shiftKey.setText("⇧•");
            shiftKey.setBackground(gaudiBg(C_ACCENT, "shift"));
            shiftKey.setTextColor(MiraTheme.ACCENT_TEXT);
        } else if (shiftOn) {
            shiftKey.setText("⇧");
            shiftKey.setBackground(gaudiBg(MiraTheme.SHIFT_TEMP_BG, "shift"));
            shiftKey.setTextColor(MiraTheme.SHIFT_TEMP_I);
        } else {
            shiftKey.setText("⇧");
            shiftKey.setBackground(gaudiBg(C_FUNC, "shift"));
            shiftKey.setTextColor(C_TEXT);
        }
    }

    // ---------------- 九键 ----------------
    private View buildNineKey() {
        LinearLayout kb = keyboard();
        for (int r = 0; r < 3; r++) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            for (int c = 0; c < 3; c++) {
                int idx = r * 3 + c;
                TextView b = nineKeyView(NINE_NUM[idx], NINE_LETTER[idx]);
                final String num = NINE_NUM[idx];
                b.setOnClickListener(v -> handleNineKey(num));
                addWeight(row, b, 1f, null);
            }
            kb.addView(row, rowLp());
        }
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        TextView sym = funcKey("符");
        sym.setOnClickListener(v -> setPanel(Panel.SYMBOL));
        addWeight(row, sym, 1f, null);
        // 0 键：单击上屏「0」，长按 320ms 弹出 。？@ 气泡（复用逗号键那套，只改 alpha，不重建视图）。
        // 原来九键没有任何数字入口，打个「0」都要进「符」面板翻一页。
        TextView zero = baseKey("0", C_KEY, C_TEXT, 18);
        attachCommaBubbles(zero, "0", () -> {
            if (composing.length() > 0) commitFirst(false);   // 还有半截拼音先定掉，别把数字塞进拼音里
            commitText("0");
        });
        addWeight(row, zero, 0.9f, null);
        TextView space = spaceKeyLabeled();   // M2.6：标注「上划AI · 长按语音」
        attachSpaceGesture(space);
        addWeight(row, space, 2f, null);
        final TextView lang = funcKey(english ? "英" : "中");
        langKey = lang;
        lang.setTextColor(english ? C_ON_ACCENT : C_TEXT);
        lang.setOnClickListener(v -> { toggleLang(); lang.setText(english ? "英" : "中"); });
        addWeight(row, lang, 1f, null);
        TextView del = funcKey("⌫");
        del.setOnClickListener(v -> handleDelete());
        attachRepeatDelete(del);
        addWeight(row, del, 1f, null);
        kb.addView(row, rowLp());
        return kb;
    }

    private TextView nineKeyView(String num, String letters) {
        TextView b = new TextView(this);
        b.setText(letters.isEmpty() ? num : num + "\n" + letters);
        b.setTextColor(C_TEXT);
        b.setTextSize(letters.isEmpty() ? 18 : 13);
        b.setGravity(Gravity.CENTER);
        b.setLineSpacing(0, 0.9f);
        b.setBackground(gaudiBg(C_KEY, num + letters));
        return b;
    }

    // 2.7：书写模式已删除（画板、识别候选栏、懒加载模板整段移除）。

    // ---------------- 底部功能行 ----------------
    private View buildBottomRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);

        TextView num = funcKey("123");
        // 单按 → 标点界面；向右滑 → 九宫格数字小键盘
        attachNumKeyGesture(num);
        addWeight(row, num, 1.3f, null);

        TextView comma = baseKey("，", C_KEY, C_TEXT, 17);
        // 轻点 → 输入逗号本身；长按 → 三气泡（。？@）滑选
        attachCommaBubbles(comma, "，");
        addWeight(row, comma, 1f, null);

        TextView space = spaceKeyLabeled();   // 2.7：全键盘 / 九键 / 标点面板统一标注
        attachSpaceGesture(space);
        addWeight(row, space, 3.6f, null);

        langKey = funcKey(english ? "英" : "中");
        langKey.setTextColor(english ? C_ON_ACCENT : C_TEXT);
        langKey.setOnClickListener(v -> toggleLang());
        addWeight(row, langKey, 1.15f, null);

        TextView enter = baseKey(enterLabel(), C_ACCENT, C_ON_ACCENT, 16);
        enter.setTypeface(Typeface.DEFAULT_BOLD);
        enter.setOnClickListener(v -> handleEnter());
        addWeight(row, enter, 1.35f, null);
        return row;
    }

    /** 回车键跟随输入框语义：微信里是「发送」，搜索框是「搜索」 */
    private String enterLabel() {
        switch (imeAction) {
            case EditorInfo.IME_ACTION_SEND:    return "发送";
            case EditorInfo.IME_ACTION_SEARCH:  return "搜索";
            case EditorInfo.IME_ACTION_GO:      return "前往";
            // 2.2：完成键改为换行（显示与功能一致）；发送/搜索等仍按宿主语义显示
            case EditorInfo.IME_ACTION_DONE:    return "换行";
            case EditorInfo.IME_ACTION_NEXT:    return "下一项";
            case EditorInfo.IME_ACTION_PREVIOUS:return "上一项";
            default:                            return "换行";
        }
    }

    // ---------------- 九宫格数字小键盘（123 键调出）----------------
    private View buildNumPad() {
        LinearLayout kb = keyboard();
        String[][] grid = {{"1","2","3"},{"4","5","6"},{"7","8","9"}};
        for (String[] rowNums : grid) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            for (String n : rowNums) {
                TextView b = baseKey(n, C_KEY, C_TEXT, 20);
                final String v = n;
                b.setOnClickListener(x -> { clearAssoc(); commitText(v); });
                addWeight(row, b, 1f, null);
            }
            kb.addView(row, rowLp());
        }
        // 基本标点行：. + - * /（数字键盘里不放空格）
        LinearLayout pRow = new LinearLayout(this);
        pRow.setOrientation(LinearLayout.HORIZONTAL);
        for (String p : new String[]{".", "+", "-", "*", "/"}) {
            final String v = p;
            TextView b = baseKey(v, C_KEY, C_TEXT, 18);
            b.setOnClickListener(x -> { clearAssoc(); commitText(v); });
            addWeight(pRow, b, 1f, null);
        }
        kb.addView(pRow, rowLp());
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        TextView back = funcKey("返回");
        back.setOnClickListener(v -> setPanel(Panel.KEYBOARD));
        addWeight(row, back, 1.3f, null);
        TextView zero = baseKey("0", C_KEY, C_TEXT, 20);
        zero.setOnClickListener(x -> { clearAssoc(); commitText("0"); });
        addWeight(row, zero, 1f, null);
        TextView del = funcKey("⌫");
        del.setOnClickListener(v -> handleDelete());
        attachRepeatDelete(del);
        addWeight(row, del, 1.3f, null);
        kb.addView(row, rowLp());
        return kb;
    }

    // ---------------- 标点面板 ----------------
    private View buildSymbolPanel() {
        LinearLayout kb = keyboard();
        LinearLayout nrow = new LinearLayout(this);
        nrow.setOrientation(LinearLayout.HORIZONTAL);
        String[] nums = {"1","2","3","4","5","6","7","8","9","0"};
        for (String n : nums) {
            TextView b = baseKey(n, C_KEY, C_TEXT, 17);
            final String v = n;
            // M3.5：数字一律直接上屏。原来中文模式下走 handleLetter，
            // 被当成拼音串塞进拼音栏，是「按数字键盘就缩回」的根源。
            b.setOnClickListener(x -> { clearAssoc(); commitText(v); });
            addWeight(nrow, b, 1f, null);
        }
        kb.addView(nrow, rowLp());

        // M6.1：按当前语言选标点表——中文显示中文标点（含半角小数点），英文显示英文标点。
        String[] puncts = english ? PUNCT_EN : PUNCT_CN;
        for (int i = 0; i < puncts.length; i += 10) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            for (int j = i; j < Math.min(i + 10, puncts.length); j++) {
                final String p = puncts[j];
                TextView b = baseKey(p, C_KEY, C_TEXT, 15);
                // M6.4：逗号键长按上滑展开三气泡（。！？ / .!?），其余标点保持轻点上屏
                if ("，".equals(p) || ",".equals(p)) {
                    attachCommaBubbles(b, p);
                } else {
                    b.setOnClickListener(x -> handlePunct(p));
                }
                addWeight(row, b, 1f, null);
            }
            kb.addView(row, rowLp());
        }

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        TextView back = funcKey("返回");
        back.setOnClickListener(v -> setPanel(Panel.KEYBOARD));
        addWeight(row, back, 1.3f, null);
        TextView space = spaceKeyLabeled();   // M2.6：标注「上划AI · 长按语音」
        attachSpaceGesture(space);   // M6.4：上划打开 AI 改写
        addWeight(row, space, 3.4f, null);
        TextView del = funcKey("⌫");
        del.setOnClickListener(v -> handleDelete());
        addWeight(row, del, 1.4f, null);
        kb.addView(row, rowLp());
        return kb;
    }

    // ---------------- Emoji 面板 ----------------
    private View buildEmojiPanel() {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setBackgroundColor(C_BG);

        ScrollView sv = new ScrollView(this);
        LinearLayout grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.VERTICAL);
        grid.setPadding(dp(3), dp(3), dp(3), dp(3));
        int cols = 8;
        for (int i = 0; i < EMOJI.length; i += cols) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            for (int j = i; j < Math.min(i + cols, EMOJI.length); j++) {
                final String e = EMOJI[j];
                TextView b = new TextView(this);
                b.setText(e);
                b.setTextSize(20);
                b.setGravity(Gravity.CENTER);
                b.setBackground(gaudiBg(C_KEY, e));
                LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, dp(40), 1f);
                p.setMargins(dp(1), dp(1), dp(1), dp(1));
                b.setLayoutParams(p);
                b.setOnClickListener(v -> commitText(e));
                row.addView(b);
            }
            grid.addView(row, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(42)));
        }
        sv.addView(grid);
        wrap.addView(sv, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        TextView back = funcKey("⌨ 返回键盘");
        back.setOnClickListener(v -> setPanel(Panel.KEYBOARD));
        addWeight(row, back, 1f, null);
        TextView del = funcKey("⌫");
        del.setOnClickListener(v -> handleDelete());
        addWeight(row, del, 1f, null);
        wrap.addView(row, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(44)));
        return wrap;
    }

    // ---------------- 常用语面板 ----------------
    private View buildPhrasePanel() {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setBackgroundColor(C_BG);

        List<String> list = loadPhrases();
        ScrollView sv = new ScrollView(this);
        LinearLayout grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.VERTICAL);
        grid.setPadding(dp(3), dp(3), dp(3), dp(3));

        if (list.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("还没有常用语\n点下方「＋ 添加常用语」创建");
            empty.setTextSize(13);
            empty.setTextColor(C_SUB);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(dp(12), dp(16), dp(12), dp(16));
            grid.addView(empty);
        } else {
            for (String p : list) {
                TextView b = new TextView(this);
                b.setText(p);
                b.setTextSize(14);
                b.setTextColor(C_TEXT);
                b.setGravity(Gravity.CENTER_VERTICAL);
                b.setSingleLine(true);
                b.setEllipsize(TextUtils.TruncateAt.END);
                b.setBackground(gaudiBg(C_KEY, p));
                b.setPadding(dp(12), 0, dp(12), 0);
                b.setOnClickListener(v -> {
                    commitText(p);
                    panel = Panel.KEYBOARD;     // 上屏后回到键盘，继续输入
                    renderKeyboard();
                    updateComposing();
                });
                // 长按删除
                b.setOnLongClickListener(v -> { confirmDeletePhrase(p); return true; });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(44));
                lp.setMargins(dp(1), dp(2), dp(1), dp(2));
                grid.addView(b, lp);
            }
        }
        sv.addView(grid);
        wrap.addView(sv, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        TextView add = funcKey("＋ 添加常用语");
        add.setTextColor(C_ON_ACCENT);
        add.setOnClickListener(v -> startPhraseEdit());   // 2.8：不再弹系统弹窗，改键盘内录入
        addWeight(row, add, 1.4f, null);
        TextView back = funcKey("⌨ 返回键盘");
        back.setOnClickListener(v -> setPanel(Panel.KEYBOARD));
        addWeight(row, back, 1f, null);
        TextView del = funcKey("⌫");
        del.setOnClickListener(v -> handleDelete());
        addWeight(row, del, 0.8f, null);
        wrap.addView(row, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(44)));
        return wrap;
    }

    // ---------------- M4.0 剪贴板面板：键盘位置显示最近 5 段，点条目直接粘贴 ----------------
    private View buildClipboardPanel() {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setBackgroundColor(C_BG);

        // 顶部标题行
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = new TextView(this);
        title.setText("剪贴板 · 最近 5 段");
        title.setTextSize(14);
        title.setTextColor(C_SUB);
        title.setGravity(Gravity.CENTER_VERTICAL);
        addWeight(head, title, 1f, null);
        TextView clear = funcKey("清空");
        clear.setTextColor(C_SUB);
        clear.setOnClickListener(v -> {
            try {
                saveClipHistory(new ArrayList<>());
                setPanel(Panel.CLIPBOARD);   // 重建面板
                toast("剪贴板记录已清空");
            } catch (Throwable ignored) {}
        });
        head.addView(clear, new LinearLayout.LayoutParams(dp(52), dp(34)));
        wrap.addView(head, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(34)));

        List<String> list = loadClipHistory();
        ScrollView sv = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(3), dp(2), dp(3), dp(2));

        if (list.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("还没有剪贴记录\n复制一段文字后，这里会显示最近 5 段");
            empty.setTextSize(13);
            empty.setTextColor(C_SUB);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(dp(12), dp(16), dp(12), dp(16));
            box.addView(empty);
        } else {
            for (int i = 0; i < list.size(); i++) {
                final String text = list.get(i);
                LinearLayout card = new LinearLayout(this);
                card.setOrientation(LinearLayout.HORIZONTAL);
                card.setGravity(Gravity.CENTER_VERTICAL);
                card.setBackground(roundBg(C_KEY, dp(8)));
                card.setPadding(dp(10), 0, dp(4), 0);

                TextView item = new TextView(this);
                String preview = text.replace('\n', ' ').replace('\r', ' ');
                item.setText((i + 1) + ". " + preview);
                item.setTextSize(14);
                item.setTextColor(C_TEXT);
                item.setGravity(Gravity.CENTER_VERTICAL);
                item.setSingleLine(true);
                item.setEllipsize(TextUtils.TruncateAt.END);
                item.setOnClickListener(v -> {
                    commitText(text);            // 点条目 = 粘贴整段
                    panel = Panel.KEYBOARD;
                    renderKeyboard();
                    updateComposing();
                });
                addWeight(card, item, 1f, null);

                TextView more = new TextView(this);
                more.setText("⋮");
                more.setTextSize(18);
                more.setTextColor(C_SUB);
                more.setGravity(Gravity.CENTER);
                more.setPadding(dp(8), 0, dp(8), 0);
                more.setOnClickListener(v -> confirmDeleteClip(text));
                card.addView(more, new LinearLayout.LayoutParams(dp(34), dp(42)));

                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(42));
                lp.setMargins(dp(1), dp(2), dp(1), dp(2));
                box.addView(card, lp);
            }
        }
        sv.addView(box);
        wrap.addView(sv, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        TextView back = funcKey("⌨ 返回键盘");
        back.setOnClickListener(v -> setPanel(Panel.KEYBOARD));
        addWeight(row, back, 1f, null);
        TextView del = funcKey("⌫");
        del.setOnClickListener(v -> handleDelete());
        addWeight(row, del, 0.7f, null);
        wrap.addView(row, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(44)));
        return wrap;
    }

    private void confirmDeleteClip(String text) {
        showImeDialog("删除这条剪贴记录", clipPreview(text), "删除", () -> {
            List<String> list = loadClipHistory();
            list.remove(text);
            saveClipHistory(list);
            setPanel(Panel.CLIPBOARD);
        });
    }

    private List<String> loadPhrases() {
        List<String> out = new ArrayList<>();
        try {
            String raw = getSharedPreferences(PHRASE_PREFS, MODE_PRIVATE)
                    .getString(PHRASE_KEY, "");
            if (raw != null && !raw.isEmpty()) {
                for (String line : raw.split("\n")) {
                    String s = line.trim();
                    if (!s.isEmpty() && !out.contains(s)) out.add(s);
                }
            }
        } catch (Throwable ignored) {}
        return out;
    }

    private void savePhrases(List<String> list) {
        try {
            StringBuilder sb = new StringBuilder();
            for (String s : list) sb.append(s.trim()).append('\n');
            getSharedPreferences(PHRASE_PREFS, MODE_PRIVATE)
                    .edit().putString(PHRASE_KEY, sb.toString()).apply();
        } catch (Throwable ignored) {}
    }

    // =========================================================
    // 2.8 常用语录入：不弹系统弹窗，键盘上方一条录入条 + 主键盘打字 + 自建缓冲
    // =========================================================
    /** 录入条：左边实时显示已输入的常用语，右边「取消 / 保存」。 */
    private View buildPhraseEditBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(C_CARD);
        bar.setPadding(dp(10), dp(4), dp(8), dp(4));

        phraseEditView = new TextView(this);
        phraseEditView.setText("（用下面键盘输入常用语）");
        phraseEditView.setTextSize(14);
        phraseEditView.setTextColor(C_TEXT);
        phraseEditView.setSingleLine(true);
        phraseEditView.setEllipsize(TextUtils.TruncateAt.END);
        phraseEditView.setGravity(Gravity.CENTER_VERTICAL);
        bar.addView(phraseEditView, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, 1f));

        TextView cancel = imeDlgBtn("取消", C_SUB);
        cancel.setOnClickListener(v -> { stopPhraseEdit(); setPanel(Panel.PHRASE); });
        bar.addView(cancel);

        TextView save = imeDlgBtn("保存", C_ACCENT);
        save.setOnClickListener(v -> savePhraseFromEditor());
        bar.addView(save);
        return bar;
    }

    /** 小文字按钮，录入条与内联确认卡片共用。 */
    private TextView imeDlgBtn(String text, int color) {
        TextView b = new TextView(this);
        b.setText(text);
        b.setTextSize(13);
        b.setTextColor(color);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(10), dp(8), dp(10), dp(8));
        b.setBackground(roundBg(C_KEY, dp(8)));
        return b;
    }

    /** 2.8：点「＋ 添加常用语」→ 进入录入态。键盘保持主键盘，落字全部改道进 phraseBuf。 */
    private void startPhraseEdit() {
        if (captureImePanel != null) captureImePanel.hide();
        try {
            if (rewriteActive) closeRewrite(false);   // 与改写态互斥，避免两套改道打架
            closeImeDialog();
            phraseBuf.setLength(0);
            phraseEditing = true;
            panel = Panel.KEYBOARD;      // 不走 setPanel（它会 stopPhraseEdit）
            renderKeyboard();
            if (phraseEditPanel != null) phraseEditPanel.setVisibility(View.VISIBLE);
            phraseRefresh();
            updateComposing();
            toast("用键盘输入常用语，点右侧「保存」");
        } catch (Throwable t) {
            stopPhraseEdit();
            toast("录入栏打开失败，请收起键盘再重开");
        }
    }

    private void stopPhraseEdit() {
        phraseEditing = false;
        phraseBuf.setLength(0);
        if (phraseEditPanel != null) phraseEditPanel.setVisibility(View.GONE);
    }

    private void phraseAppend(String s) {
        if (s == null) return;
        phraseBuf.append(s);
        if (phraseBuf.length() > 200) phraseBuf.setLength(200);
        phraseRefresh();
    }

    private void phraseRefresh() {
        if (phraseEditView == null) return;
        phraseEditView.setText(phraseBuf.length() == 0
                ? "（用下面键盘输入常用语）" : phraseBuf.toString());
    }

    private void savePhraseFromEditor() {
        String s = phraseBuf.toString().trim();
        if (s.isEmpty()) { toast("还没输入内容"); return; }
        if (s.length() > 200) s = s.substring(0, 200);
        List<String> list = loadPhrases();
        if (!list.contains(s)) { list.add(0, s); savePhrases(list); }
        stopPhraseEdit();
        setPanel(Panel.PHRASE);
        toast("已添加常用语");
    }

    // =========================================================
    // 2.8 内联确认卡片：替代所有系统 AlertDialog
    // =========================================================
    private FrameLayout buildImeDialogLayer() {
        FrameLayout layer = new FrameLayout(this);
        layer.setBackgroundColor(0xAA000000);
        layer.setClickable(true);        // 吞掉卡片外点击，避免误触底下键盘
        layer.setVisibility(View.GONE);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(roundBg(C_CARD, dp(14)));
        card.setPadding(dp(16), dp(14), dp(16), dp(10));
        FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT);
        cp.gravity = Gravity.CENTER;
        cp.setMargins(dp(20), 0, dp(20), 0);
        layer.addView(card, cp);

        imeDlgTitle = new TextView(this);
        imeDlgTitle.setTextSize(16);
        imeDlgTitle.setTextColor(C_TEXT);
        card.addView(imeDlgTitle, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        ScrollView sc = new ScrollView(this);
        imeDlgMsg = new TextView(this);
        imeDlgMsg.setTextSize(13);
        imeDlgMsg.setTextColor(C_SUB);
        imeDlgMsg.setPadding(0, dp(8), 0, dp(8));
        sc.addView(imeDlgMsg);
        card.addView(sc, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(120)));

        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setGravity(Gravity.END);
        imeDlgCancelBtn = imeDlgBtn("取消", C_SUB);
        imeDlgCancelBtn.setOnClickListener(v -> closeImeDialog());
        btns.addView(imeDlgCancelBtn);
        imeDlgOkBtn = imeDlgBtn("确定", C_ACCENT);
        imeDlgOkBtn.setOnClickListener(v -> {
            Runnable r = imeDlgOk;
            closeImeDialog();
            if (r != null) r.run();
        });
        btns.addView(imeDlgOkBtn);
        card.addView(btns, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        return layer;
    }

    private void showImeDialog(String title, String msg, String okText, Runnable ok) {
        if (captureImePanel != null) captureImePanel.hide();
        if (imeDialogLayer == null) { toast("提示框未就绪，请收起键盘再重开"); return; }
        try { closeRiskPanel(); } catch (Throwable ignored) {}
        imeDlgTitle.setText(title);
        imeDlgMsg.setText(msg == null ? "" : msg);
        imeDlgOkBtn.setText(okText == null ? "确定" : okText);
        imeDlgCancelBtn.setVisibility(ok == null ? View.GONE : View.VISIBLE);
        imeDlgOk = ok;
        imeDialogLayer.setVisibility(View.VISIBLE);
        imeDialogLayer.bringToFront();
    }

    private void closeImeDialog() {
        if (imeDialogLayer != null) imeDialogLayer.setVisibility(View.GONE);
        imeDlgOk = null;
    }

    private void confirmDeletePhrase(String p) {
        showImeDialog("删除常用语", p, "删除", () -> {
            List<String> list = loadPhrases();
            list.remove(p);
            savePhrases(list);
            setPanel(Panel.PHRASE);
            toast("已删除常用语");
        });
    }

    // =========================================================
    // 输入逻辑
    // =========================================================
    private void handleLetter(String k) {
        InputConnection ic = getCurrentInputConnection();
        // 2.8：常用语录入态不依赖宿主输入框，暂时没有输入连接也能继续录入。
        if (ic == null && !phraseEditing) { klog("无输入连接，丢弃 " + k); return; }
        // 删错重打：刚删了相邻键、又在窗口期内改打当前键 → 记一次纠正
        if (!passwordMode && !noLearnMode && safeTouchEnabled() && !lastDeletedKey.isEmpty()
                && System.currentTimeMillis() - lastDeletedAt <= CORRECT_WINDOW_MS
                && adjacentLetter(lastDeletedKey, k)) {
            TouchModel.noteCorrection(lastDeletedKey, k);
            // 那次落点是「被否定的」：从统计里撤销，避免教歪模型
            if (lastDeletedPos != null) {
                TouchModel.discount(lastDeletedKey, lastDeletedPos[0], lastDeletedPos[1]);
            }
            scheduleSaveTouch();
            lastDeletedKey = "";
            lastDeletedPos = null;
        }
        clipText = "";          // 开始打字就放弃剪贴提示
        collapseExpand();       // 要打字了，把展开的候选收起，露出键盘
        try {
            if (english || shiftOn || capsLock) {
                // M4.0：Shift 生效时，中英文状态都直接上屏大写字母（单击临时 / 双击固定）。
                // 只用 styleShiftKey 改大小写键外观，绝不在按键处理链里 renderKeyboard。
                boolean upper = shiftOn || capsLock;
                String ch = upper ? k.toUpperCase() : k;
                clearAssoc();
                // M6.0 改写态：英文字母也落进段落框，不写宿主输入框
                if (phraseEditing) phraseAppend(ch);
                else if (rewriteActive) rwAppend(ch);
                else ic.commitText(ch, 1);
                if (shiftOn && !capsLock) { shiftOn = false; styleShiftKey(); }
                // 中文用户误开英文模式后往往以为「输入法坏了」，第一次提示一下怎么切回
                if (english && !upper && !englishHintShown) {
                    englishHintShown = true;
                    toast("当前是英文模式，点键盘底部「中」可切回中文");
                }
            } else {
                assocMode = false;
                composing.append(k);
                nineLastKey = "";
                // M3.8：候选计算与 UI 渲染彻底解耦。
                // 先把候选算出来（纯逻辑，不碰任何 View），再刷新界面。
                // 这样哪怕拼音栏/候选栏这一层整个失效，按空格/回车依然能上屏中文。
                recomputeCandidates();
                updateComposing();
            }
        } catch (Throwable t) {
            // 中文模式绝不把拼音字母当英文打出去：保住 composing，只在拼音栏说明原因。
            // （这条以前是 safeCommit(k)，一旦候选刷新出错就变成「只能打英文」。）
            if (english) {
                safeCommit(k);
            } else {
                Log.e(TAG, "中文上屏异常", t);
                klog("中文异常：" + t);
                try { setPinyinLine(composing.toString(), C_HI, 13); } catch (Throwable ignored) {}
            }
        }
    }

    private void handleNineKey(String num) {
        try {
            // 英文 / 大写：保持原来的「同键连点」写法不动。
            // 中文才走 T9：一次点击 = 一个字母位，交给词库消歧。
            if (english || shiftOn || capsLock) {
                String letters = nineLetters(num);
                if (letters.isEmpty()) { commitText(num); return; }
                long now = System.currentTimeMillis();
                int count = (num.equals(nineLastKey) && now - nineLastTime < 900) ? nineTapCount + 1 : 1;
                if (count > letters.length()) count = 1;
                char ch = letters.charAt(count - 1);
                nineLastKey = num; nineTapCount = count; nineLastTime = now;

                String s = String.valueOf(ch);
                boolean upper = shiftOn || capsLock;
                commitText(upper ? s.toUpperCase() : s);
                if (shiftOn && !capsLock) { shiftOn = false; styleShiftKey(); }
                return;
            }

            // 密码框：中文候选本来就停用，直接落数字，至少比「按了没反应」有用
            if (passwordMode) { commitText(num); return; }

            // 1 键没有字母，也不该混进拼音串：直接落数字（和 0 键一致）
            if ("1".equals(num)) {
                if (composing.length() > 0) commitFirst(false);
                commitText("1");
                return;
            }

            if (composing.length() >= 24) return;   // 防呆上限，别让长按连点堆出长串

            assocMode = false;
            nineLastKey = "";
            nineForcePy = "";                       // 新按了一个键，之前锁定的读音作废
            composing.append(num);
            // 与 handleLetter 一致：先算候选（纯逻辑），再刷界面
            recomputeCandidates();
            updateComposing();
        } catch (Throwable t) {
            klog("九键异常：" + t);
        }
    }

    /** 九键中文态：composing 存数字，真正当拼音用的是这里解析出来的串 */
    private boolean nineT9() {
        return layout == Layout.NINEKEY && !english && !passwordMode;
    }

    /**
     * 当前输入「当作拼音」是什么。
     * 26 键就是 composing 本身；九键则把数字串解析成拼音（解析结果按数字串缓存，一次按键只算一次）。
     * 词库没就绪时原样返回数字，让拼音行显示「词库加载中 · 64426」，而不是假装能拼。
     */
    private String inputLetters() {
        if (!nineT9() || composing.length() == 0) return composing.toString();
        if (!PinyinEngine.loaded || !NineKey.isReady()) return composing.toString();
        String digits = composing.toString();
        if (!isAllDigits(digits)) return digits;   // 26 键切过来残留的字母，原样当拼音用
        if (!digits.equals(ninePyDigits)) {
            if (nineForcePy != null && !nineForcePy.isEmpty()
                    && digits.equals(nineForceDigits)) {
                ninePy = nineForcePy;
            } else {
                List<String> hyps = NineKey.decode(digits, 4);
                ninePy = hyps.isEmpty() ? NineKey.greedy(digits) : hyps.get(0);
            }
            ninePyDigits = digits;
        }
        return ninePy;
    }

    private static boolean isAllDigits(String s) {
        if (s == null || s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    /** 给九键用：把一段拼音改写成它对应的数字串写回 composing（渐进组词吃掉一节之后） */
    private void setComposingLetters(String letters) {
        composing.setLength(0);
        if (nineT9()) {
            String d = NineKey.digitsOf(letters);
            composing.append(d.isEmpty() ? letters : d);
            nineForcePy = letters;
            nineForceDigits = composing.toString();
            ninePy = letters;
            ninePyDigits = composing.toString();
        } else {
            composing.append(letters);
        }
    }

    private String nineLetters(String num) {
        switch (num) {
            case "2": return "abc";
            case "3": return "def";
            case "4": return "ghi";
            case "5": return "jkl";
            case "6": return "mno";
            case "7": return "pqrs";
            case "8": return "tuv";
            case "9": return "wxyz";
            default: return "";
        }
    }

    /**
     * M4.0 Shift 三态：
     * - 单击：临时大写，打一个字母后自动解除（中英文状态都生效）。
     * - 双击：固定大写，再双击解除。
     * 用独立时间戳判定双击，不再借用 nineLastTime；只改大小写键外观，绝不 renderKeyboard。
     */
    private void toggleShift() {
        long now = System.currentTimeMillis();
        boolean isDouble = (now - shiftTapTime) < SHIFT_DOUBLE_MS;
        shiftTapTime = now;
        if (isDouble) {
            capsLock = !capsLock;
            shiftOn = false;
            shiftTapTime = 0;   // 防止紧接的第三次点击被误算成新双击
            styleShiftKey();
            toast(capsLock ? "固定大写 · 再双击解除" : "已解除固定大写");
        } else {
            if (capsLock) {
                toast("固定大写中 · 双击解除");
            } else {
                shiftOn = !shiftOn;
                styleShiftKey();
                toast(shiftOn ? "大写：下一个字母" : "小写");
            }
        }
    }

    private void toggleLang() {
        english = !english;
        // M4.0：英文态一律全键盘；切回中文恢复用户上次选的中文布局（九键 / 全键盘）
        if (english) {
            layout = Layout.QWERTY;
        } else {
            layout = cnLayout;
        }
        composing.setLength(0);
        assocMode = false;
        nineLastKey = "";
        panel = Panel.KEYBOARD;
        // 布局可能变化（九键中文 → 全键盘英文 → 九键中文），必须重建键盘
        renderKeyboard();
        if (langKey != null) {
            langKey.setText(english ? "英" : "中");
            // 英文模式用橙色标出来，避免「以为输入法坏了，其实是英文档」
            langKey.setTextColor(english ? C_ON_ACCENT : C_TEXT);
        }
        updateComposing();
        toast(english ? "英文输入 · 全键盘" : "中文拼音");
    }

    private void handleDelete() {
        try {
            // 2.8：常用语录入态——有拼音先退拼音，否则删录入缓冲，绝不删宿主输入框内容
            if (phraseEditing) {
                if (assocMode) { clearAssoc(); return; }
                if (composing.length() > 0) {
                    composing.deleteCharAt(composing.length() - 1);
                    if (composing.length() == 0) prefixLock = "";
                    recomputeCandidates();
                    updateComposing();
                } else if (phraseBuf.length() > 0) {
                    phraseBuf.deleteCharAt(phraseBuf.length() - 1);
                    phraseRefresh();
                }
                return;
            }
            // M6.0 改写态：删除段落框文字（有拼音先退拼音），绝不删宿主输入框内容
            if (rewriteActive) {
                if (assocMode) { clearAssoc(); return; }
                if (composing.length() > 0) {
                    composing.deleteCharAt(composing.length() - 1);
                    if (composing.length() == 0) prefixLock = "";
                    recomputeCandidates();
                    updateComposing();
                } else if (rwText.length() > 0) {
                    rwText.deleteCharAt(rwText.length() - 1);
                    rwRefreshText();
                    rwTagSet("已人工编辑");
                }
                return;
            }
            // M6.11 夸夸模式：框内还有内容（拼音/原文/联想）时只删框内；
            // 框已空（例如文案刚上屏）时必须穿透到下面的宿主删除逻辑，
            // 否则上屏后删除键被这里 return 拦截、 seemingly 失效（用户反馈的 bug）。
            if (praiseMode) {
                if (assocMode) { clearAssoc(); return; }
                if (composing.length() > 0) {
                    composing.deleteCharAt(composing.length() - 1);
                    if (composing.length() == 0) prefixLock = "";
                    recomputeCandidates();
                    updateComposing();
                    return;
                } else if (praiseText.length() > 0) {
                    praiseText.deleteCharAt(praiseText.length() - 1);
                    praiseRefresh();
                    rwTagSet("夸夸框 · 已记 " + praiseText.length() + " 字");
                    return;
                }
                // 框空 → 不 return，穿透到宿主输入框删除
            }
            InputConnection ic = getCurrentInputConnection();
            if (ic == null) return;
            nineLastKey = "";
            if (assocMode) {                        // 联想状态下删除 = 收起联想
                clearAssoc();
                return;
            }
            if (composing.length() > 0) {
                char del = composing.charAt(composing.length() - 1);
                composing.deleteCharAt(composing.length() - 1);
                if (composing.length() == 0) prefixLock = "";
                // 九键：composing 里是数字，删一格 = 删一个字母位，
                // 之前锁定的读音随之作废，剩下的数字要重新解析。
                nineForcePy = "";
                // 记下这次删除：若 3 秒内改打相邻键，就当作一次「其实想按那个键」的纠错样本
                if (!passwordMode && !noLearnMode && safeTouchEnabled() && del >= 'a' && del <= 'z') {
                    lastDeletedKey = String.valueOf(del);
                    lastDeletedAt = System.currentTimeMillis();
                    lastDeletedPos = lastTouchKey.equals(lastDeletedKey)
                            ? new double[]{lastTouchNx, lastTouchNy} : null;
                }
                updateComposing();
            } else {
                // M6.4：文本全选时 deleteSurroundingText(1,0) 只删光标前 1 个字，
                // 选中的整段纹丝不动 —— 用户感觉「删除键坏了，只能一个字一个字删」。
                // 先探测选区，有选区就用空串替换，一次删干净。
                boolean selHandled = false;
                try {
                    CharSequence sel = ic.getSelectedText(0);
                    if (sel != null && sel.length() > 0) {
                        ic.commitText("", 1);
                        selHandled = true;
                    }
                } catch (Throwable ignored) {}
                if (!selHandled) {
                    try {
                        // 部分输入框 getSelectedText 返回 null，再用提取文本兜底判断选区
                        android.view.inputmethod.ExtractedText et = ic.getExtractedText(
                            new android.view.inputmethod.ExtractedTextRequest(), 0);
                        if (et != null && et.selectionEnd > et.selectionStart) {
                            ic.commitText("", 1);
                            selHandled = true;
                        }
                    } catch (Throwable ignored) {}
                }
                if (!selHandled) ic.deleteSurroundingText(1, 0);
                // M6.12 P0：2 秒内删掉刚上屏的中文词 → 认为"选错了"，降权
                if (!passwordMode && !noLearnMode && lastCommitWord != null
                        && System.currentTimeMillis() - lastCommitAt <= 2000L) {
                    try { PinyinEngine.noteDeleteRecent(lastCommitWord); } catch (Throwable ignored) {}
                    lastCommitWord = null;
                }
            }
        } catch (Throwable ignored) {}
    }

    private void clearComposing() {
        composing.setLength(0);
        prefixLock = "";
        assocMode = false;
        updateComposing();
    }

    private void handleEnter() {
        // 2.8：常用语按单行保存，回车只收尾拼音、不换行也不触发宿主动作
        if (phraseEditing) {
            if (composing.length() > 0) commitFirst(false);
            return;
        }
        // M6.0 改写态：回车 = 段落内换行，绝不触发发送/搜索等宿主动作
        if (rewriteActive) {
            if (composing.length() > 0) commitFirst(false);
            rwAppend("\n");
            return;
        }
        // M6.10 夸夸模式：回车只在夸夸框内换行，绝不触发发送/搜索等宿主动作
        if (praiseMode) {
            if (composing.length() > 0) commitFirst(false);
            praiseAppend("\n");
            return;
        }
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return;
        if (composing.length() > 0) commitFirst(false);
        // 2.2：完成键（IME_ACTION_DONE）改为换行——很多普通输入框给的是 DONE，
        // 用户按它想换行，触发 sendDefaultEditorAction 却没反应。发送/搜索/前往/
        // 下一项/上一项这些明确动作仍走宿主动作，保留微信「发送」等原有语义。
        boolean actionKey = imeAction != EditorInfo.IME_ACTION_UNSPECIFIED
            && imeAction != EditorInfo.IME_ACTION_NONE
            && imeAction != EditorInfo.IME_ACTION_DONE;
        if (actionKey) {
            try { sendDefaultEditorAction(true); } catch (Throwable ignored) {}
        } else {
            ic.commitText("\n", 1);
            // M5.0：换行 = 列举结束，退出序号状态机
            try { SeqAssoc.deactivate(this); } catch (Throwable ignored) {}
        }
    }

    private void handleSpace() {
        // 2.8：常用语录入态——空格只作用于录入条（有拼音先上屏首选）
        if (phraseEditing) {
            if (composing.length() > 0) { commitFirst(false); return; }
            clearAssoc();
            phraseAppend(" ");
            return;
        }
        // M6.0 改写态：空格只作用于段落框（有拼音先上屏首选），不写宿主输入框
        if (rewriteActive) {
            if (composing.length() > 0) { commitFirst(false); return; }
            clearAssoc();
            rwAppend(" ");
            return;
        }
        // M6.10 夸夸模式：空格只作用于夸夸框
        if (praiseMode) {
            if (composing.length() > 0) { commitFirst(false); return; }
            clearAssoc();
            praiseAppend(" ");
            return;
        }
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return;
        if (composing.length() > 0) { commitFirst(true); return; }
        clearAssoc();
        ic.commitText(" ", 1);
    }

    private void handlePunct(String p) {
        if (composing.length() > 0) commitFirst(false);
        clearAssoc();
        commitText(p);
        // M5.0 序号联想：标点上屏后判断序号状态并给候选。全程 try 隔离，失败不影响标点直出。
        try { maybeSeqAssoc(p); } catch (Throwable ignored) {}
    }

    /**
     * M5.0 序号联想挂接。
     *  ① 敲"序号收尾标点"（、，．等）→ 识别光标前文本是否为序号 → 给句末标点候选；
     *  ② 处于列举中又敲了句末标点（；。，）→ 给下一个序号候选。
     * 只在空闲态（无 composing）显示，绝不干扰拼音输入；只改候选列表，不碰键盘。
     */
    private void maybeSeqAssoc(String justPunct) {
        if (phraseEditing || rewriteActive || english || passwordMode || composing.length() > 0) return;
        String before = contextBeforeCursor(80);
        if (before == null || before.isEmpty()) return;

        // ② 列举中敲句末标点 → 下一个序号
        boolean isEnd = "；".equals(justPunct) || "。".equals(justPunct) || "，".equals(justPunct);
        if (isEnd && SeqAssoc.isActive(this)) {
            List<String> next = SeqAssoc.onEndPunct(justPunct, this);
            if (next != null && !next.isEmpty()) {
                showSeqCandidates(next, "↳ 下一个序号");
                return;
            }
        }

        // ① 刚敲的标点可能是序号收尾 → 识别整段
        List<String> puncts = SeqAssoc.onCommit(before, this);
        if (puncts != null && !puncts.isEmpty()) {
            showSeqCandidates(puncts, "↳ 句末标点");
        }
    }

    /** 把序号联想候选显示到候选栏（复用现有渲染通道，不改键盘） */
    private void showSeqCandidates(List<String> list, String tip) {
        if (phraseEditing || rewriteActive) return;   // 改写 / 常用语录入：候选栏留给打字，不弹联想
        candidates = new ArrayList<>();
        for (String c : list) if (c != null && !c.isEmpty() && !candidates.contains(c)) candidates.add(c);
        if (candidates.isEmpty()) return;
        assocMode = true;
        setPinyinLine("", C_SUB, 13);   // 2.7：拼音栏不显示联想来源等提示文字
        if (clearBtn != null) clearBtn.setVisibility(View.VISIBLE);
        updateTopRow();
        renderCandidates();
    }

    /** 空格/换行上屏首选；spaceCommit=true 时上屏后给联想 */
    private void commitFirst(boolean withAssoc) {
        if (candidates.isEmpty() && composing.length() == 0) return;
        // 中文模式下没有候选却按了空格：确实只能原样上屏，但必须说清楚原因，
        // 否则用户会以为「这个输入法只会打英文」。
        if (!english && !passwordMode && candidates.isEmpty() && composing.length() > 0) {
            toast("词库未就绪，先按原样上屏");
        }
        String word = firstCommitWord();
        commitText(word);
        composing.setLength(0);
        prefixLock = "";
        nineLastKey = "";
        assocMode = false;
        updateComposing();
        if (withAssoc) showAssocFor(word);
    }

    /**
     * 空格上屏取哪个词：优先第一个中文候选。
     * 候选里如果只有「原样拼音」，那是单字母时故意放在最后的兜底项，
     * 不能让它变成首选 —— 否则空格一按就是英文字母。
     */
    private String firstCommitWord() {
        if (candidates.isEmpty()) return inputLetters();
        String raw = inputLetters();
        for (String c : candidates) {
            if (c == null || c.isEmpty()) continue;
            if (c.equals(raw)) continue;
            return c;
        }
        return candidates.get(0);
    }

    private void selectCandidate(String c) {
        // 渐进组词：多音节输入时点首音节的单字（doubao → 豆），
        // 只吃掉第一段拼音，剩下的 bao 继续候选，而不是一次逼用户定完整个词。
        if (!assocMode && composing.length() > 0) {
            // 九键：候选可能来自「另一套读音」，必须用它自己的拼音切，
            // 否则点「你」（来自 nihao）却拿 mihao 去切，剩下的就不是 hao 了。
            // 26 键不能碰这张表——里面可能留着上次九键的旧映射。
            String py = (nineT9() && nineCandPy.containsKey(c)) ? nineCandPy.get(c) : inputLetters();
            if (PinyinEngine.isFirstSegChar(py, c)) {
                String rest = PinyinEngine.restAfterFirstSeg(py);
                if (!rest.isEmpty()) {
                    commitText(c);            // 首字真正上屏（后面的候选会带这个前缀显示）
                    prefixLock = c;
                    nineForcePy = rest;       // 剩下的这一节锁定，不许重新解析成别的读音
                    setComposingLetters(rest);
                    assocMode = false;
                    // 第二字候选在 recomputeCandidates() 里统一生成：
                    // prefixLock 非空时只出剩余拼音的单字，并按"首字+字"是否成词重排
                    // （选「校」后「名」排前，因为「校名」是词库常用词）
                    updateComposing();
                    return;
                }
            }
        }
        commitText(c);
        composing.setLength(0);
        prefixLock = "";
        nineLastKey = "";
        nineForcePy = "";
        assocMode = false;
        updateComposing();
        showAssocFor(c);
    }

    /** 上屏后给本地联想（纯本地习惯 + 末字续词，全程不联网）。M6.0 已删除 AI 自动补词。 */
    private void showAssocFor(String word) {
        if (phraseEditing || rewriteActive || english || passwordMode || word == null || word.isEmpty()) return;
        // M5.0 序号优先：序号候选上屏后，走"句末标点"联想而非语义联想。
        // 只在上屏内容本身就是序号时接管，绝不干扰普通中文词的语义联想。
        try {
            List<String> seqPunct = SeqAssoc.onCommit(word, this);
            if (seqPunct != null && !seqPunct.isEmpty()) {
                showSeqCandidates(seqPunct, "↳ 句末标点");
                return;
            }
        } catch (Throwable ignored) {}
        // ① 本地上下文搭配：这是 AI 教出来、但已属于本地的经验（关 AI 也在，不依赖词库加载）
        List<String> localPred = new ArrayList<>();
        try { localPred = PinyinEngine.predictLocal(word); } catch (Throwable ignored) {}
        // ② 字符联想兜底：以末字开头的常用词（这个需要词库）
        List<String> assoc = new ArrayList<>();
        if (PinyinEngine.loaded) {
            try { assoc = PinyinEngine.assoc(word.charAt(word.length() - 1)); } catch (Throwable ignored) {}
        }
        LinkedHashSet<String> merged = new LinkedHashSet<>(localPred);
        merged.addAll(assoc);
        merged.remove(word);              // 别把刚打的词又推一遍
        // M6.7：联想候选不许带上已输入的词——"聊天"后面只推"室"，不推"聊天室"。
        // 候选若以刚上屏的 word 开头，就截掉这段前缀，只留接续部分；点击后直接上屏接续部分。
        if (!merged.isEmpty() && word != null && !word.isEmpty()) {
            List<String> trimmed = new ArrayList<>();
            for (String c : merged) {
                if (c == null || c.isEmpty()) continue;
                String t = c;
                if (c.startsWith(word) && c.length() > word.length()) {
                    t = c.substring(word.length());   // 聊天室 → 室
                }
                if (t.isEmpty() || t.equals(word)) continue;
                if (!trimmed.contains(t)) trimmed.add(t);
            }
            merged.clear();
            merged.addAll(trimmed);
        }
        // M6.15 P0：修「十六 → 六个 → 十六六个」重复后缀 bug。
        // 数词短语（十六/三十/第一…）的末字只是数词的一部分，不能再整个续上去。
        // 精确判定：词长≥2、末字是中文数字、且前面有数字/第/约/初修饰。
        // 处理办法：末字续词只保留「接续部分」（六个→个、六年→年），
        // 于是点「个」得到「十六个」，既不会拼成「十六六个」，又保留了联想能力。
        // 单字「六」上屏不走这里——它前面的 M6.7 trim 已把「六个」截成「个」，行为一致。
        if (isNumberPhrase(word)) {
            char last = word.charAt(word.length() - 1);
            List<String> kept = new ArrayList<>();
            for (String c : merged) {
                if (c != null && c.length() >= 2 && c.charAt(0) == last) {
                    String rest = c.substring(1);          // 六个 → 个
                    if (!rest.isEmpty() && !kept.contains(rest)) kept.add(rest);
                } else {
                    kept.add(c);
                }
            }
            merged.clear();
            merged.addAll(kept);
        }
        if (!merged.isEmpty()) {
            candidates = new ArrayList<>(merged);
            assocMode = true;
            setPinyinLine("", C_SUB, 13);   // 2.7：联想来源提示文字全部留白
            if (clearBtn != null) clearBtn.setVisibility(View.VISIBLE);
            updateTopRow();
            renderCandidates();
        }
    }

    /**
     * M6.15：判断一个词是不是「数词短语」——末字是中文数字，且它前面还有数字/第/约/初
     * 这类修饰字。这类词的末字不能脱离前面的字独立续词，否则会出现「十六 + 六个」。
     * 只认纯中文数字串，避免误伤「朋友」「石榴」这类末字非数字的词。
     */
    private static boolean isNumberPhrase(String w) {
        if (w == null || w.length() < 2) return false;
        final String digits = "零〇一二三四五六七八九十百千万亿两";
        char last = w.charAt(w.length() - 1);
        if (digits.indexOf(last) < 0) return false;
        for (int i = 0; i < w.length() - 1; i++) {
            char c = w.charAt(i);
            if (digits.indexOf(c) >= 0 || c == '第' || c == '约' || c == '初') return true;
        }
        return false;
    }

    private void clearAssoc() {
        if (!assocMode) return;
        assocMode = false;
        candidates = new ArrayList<>();
        updateComposing();
    }

    /** 取光标前 n 个字符（序号联想 / AI 改写取原文都用它）。异常返回空串，绝不抛。 */
    private String contextBeforeCursor(int n) {
        try {
            InputConnection ic = getCurrentInputConnection();
            CharSequence s = ic != null ? ic.getTextBeforeCursor(n, 0) : null;
            return s == null ? "" : s.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    // =========================================================
    // 剪贴板：刚复制的内容 → 联想栏一键粘贴
    // =========================================================
    private void onClipChanged() {
        projectClipChanged = true;
        main.post(this::scheduleProjectCollection);
        if (passwordMode) return;
        main.post(this::checkClipboard);
    }

    /** 读取当前剪贴板；只在"刚复制且内容变化"时生成候选 */
    private void checkClipboard() {
        if (passwordMode) return;
        try {
            ClipboardManager cm = clipMgr;
            if (cm == null) cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null || !cm.hasPrimaryClip()) return;
            ClipData clip = cm.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) return;
            CharSequence cs = clip.getItemAt(0).coerceToText(this);
            String text = cs == null ? "" : cs.toString().trim();
            if (text.isEmpty()) { clipText = ""; return; }
            // M4.0：任何复制都记入历史（联想栏是否显示是另一回事），供剪贴板面板读取
            pushClipHistory(text);
            if (text.length() > CLIP_MAX_CHARS) { clipText = ""; return; }
            if (text.equals(lastClipText)) return;     // 已提示过，不重复
            lastClipText = text;
            clipText = text;
            clipShownAt = System.currentTimeMillis();
            if (composing.length() == 0) renderCandidates();
        } catch (Throwable ignored) {}
    }

    // ---------- M4.0 剪贴板历史：最近 5 段，本地持久化 ----------
    private List<String> loadClipHistory() {
        List<String> out = new ArrayList<>();
        try {
            String raw = getSharedPreferences(CLIP_HISTORY_PREFS, MODE_PRIVATE)
                    .getString(CLIP_HISTORY_KEY, "");
            if (raw != null && !raw.isEmpty()) {
                for (String line : raw.split("\n")) {
                    String s = line.trim();
                    if (s.isEmpty()) continue;
                    s = s.replace("\\n", "\n").replace("\\r", "\r");
                    if (!out.contains(s)) out.add(s);
                }
            }
        } catch (Throwable ignored) {}
        return out;
    }

    private void saveClipHistory(List<String> list) {
        try {
            StringBuilder sb = new StringBuilder();
            for (String s : list) {
                // 用单行转义存，避免内容里的换行破坏按行解析
                sb.append(s.replace("\n", "\\n").replace("\r", "\\r")).append('\n');
            }
            getSharedPreferences(CLIP_HISTORY_PREFS, MODE_PRIVATE)
                    .edit().putString(CLIP_HISTORY_KEY, sb.toString()).apply();
        } catch (Throwable ignored) {}
    }

    /** 新复制的内容插到最前，去重，只留最近 5 段 */
    private void pushClipHistory(String text) {
        if (text == null || text.isEmpty()) return;
        try {
            List<String> list = loadClipHistory();
            list.remove(text);
            list.add(0, text);
            while (list.size() > CLIP_HISTORY_MAX) list.remove(list.size() - 1);
            saveClipHistory(list);
        } catch (Throwable ignored) {}
    }

    /** 剪贴候选是否仍然有效（未过期、无拼音输入、非密码框） */
    private boolean clipActive() {
        return !clipText.isEmpty()
            && composing.length() == 0
            && !passwordMode
            && System.currentTimeMillis() - clipShownAt < CLIP_TTL_MS;
    }

    /** 剪贴预览：单行、超长截断（超出的长度不显示） */
    private String clipPreview(String s) {
        String one = s.replace('\n', ' ').replace('\r', ' ').trim();
        if (one.length() <= CLIP_PREVIEW_CHARS) return one;
        return one.substring(0, CLIP_PREVIEW_CHARS) + "…";
    }

    private void commitText(String s) {
        if (s == null || s.isEmpty()) return;
        // 2.8：常用语录入态——所有落字改道进录入条，绝不写进宿主输入框。
        // 放在总出口最前面 = 一处隔离全覆盖（候选/标点/符号/emoji/剪贴板/语音都走这里）。
        if (phraseEditing) { phraseAppend(s); return; }
        // M6.10 强制夸夸模式：所有落字改道进夸夸框（框里显示原文），绝不写进宿主输入框。
        // 与改写态一样放在总出口最前面，一处隔离全覆盖。
        if (praiseMode) { praiseAppend(s); return; }
        // M6.0 改写态：所有落字（候选/标点/符号/emoji/剪贴板/常用语/语音）都改道进段落框，
        // 绝不写进宿主输入框（微信）。这样"AI 改写后用键盘继续人工编辑"才成立。
        // 放在总出口最前面 = 一处隔离全覆盖，不用改几十个落字点。
        if (rewriteActive) { rwAppend(s); return; }
        InputConnection ic = getCurrentInputConnection();
        if (ic != null) {
            if (imeComposingActive) {
                // 组合态里是拼音：先替换成中文词再落地，
                // 直接 commitText 在部分输入框会把拼音留下变成英文字母。
                try {
                    ic.setComposingText(s, 1);
                    ic.finishComposingText();
                    imeComposingActive = false;
                } catch (Throwable t) {
                    try { ic.commitText(s, 1); } catch (Throwable ignored) {}
                    imeComposingActive = false;
                }
            } else {
                try { ic.commitText(s, 1); } catch (Throwable ignored) {}
            }
        }
        if (passwordMode) return;           // 密码框不学任何东西
        try {
            // 只记本地词频与搭配（M6.0：AI 补词反馈闭环已整体删除）
            PinyinEngine.noteCommit(s);
            lastCommitAt = System.currentTimeMillis();
            lastCommitWord = s;
        } catch (Throwable ignored) {}
        // 纯英文词上屏 → 记一次英文词频，下次混排排更前（M5.0）
        if (isPureAsciiWord(s)) {
            try { MixedInput.noteUse(s, this); } catch (Throwable ignored) {}
        }
        // 标点、数字、字母、换行 = 一句话结束，断开上下文链
        if (!hasHan(s)) {
            try { PinyinEngine.breakContext(); } catch (Throwable ignored) {}
        }
    }

    /** 是否是纯 ASCII 字母词（英文混排判定用，不用正则） */
    private static boolean isPureAsciiWord(String s) {
        if (s == null || s.length() < 2) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z'))) return false;
        }
        return true;
    }

    private static boolean hasHan(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0x4E00 && c <= 0x9FFF) return true;
        }
        return false;
    }

    private void safeCommit(String s) {
        try { commitText(s); } catch (Throwable ignored) {}
    }

    // =========================================================
    // 拼音行 / 候选行渲染
    // =========================================================
    private void updateComposing() {
        try {
            // M3.8：输入框组合态是中文输入的「主通道」，与自绘界面完全独立。
            // 它走的是和英文 commitText 同一个 InputConnection，必然可见。
            // 必须放进 try：任何异常冒到 handleLetter 都会被吞掉，中文又会静默。
            syncImeComposing();
        } catch (Throwable t) {
            klog("组合态同步异常：" + t);
        }
        try {
            updateComposingImpl();
        } catch (Throwable t) {
            // 绝不把异常往上抛：冒到 handleLetter 会被当成「上屏失败」而把字母直接打出去，
            // 用户看到的就是「中文输入法只会打英文」。
            Log.e(TAG, "候选刷新异常", t);
            klog("候选异常：" + t);
            try {
                if (pinyinView != null) setPinyinLine(composing.toString(), C_HI, 13);
            } catch (Throwable ignored) {}
        }
    }

    private void updateComposingImpl() {
        // M3.8：以前这里有一行 `if (pinyinView == null) return;`。
        // 一旦拼音栏 View 失效，中文就会彻底静默：候选不算、拼音栏不刷、候选栏不刷，
        // 而英文分支直接 commitText 不受影响 —— 正是「英文能用、中文按字母没反应」的根因。
        // 现在：先保证视图可用，再无条件走完整套逻辑；各 View 操作本身都自带判空。
        scheduleUiHeal();
        updateTopRow();

        boolean hasComposing = composing.length() > 0;

        if (passwordMode) {
            setPinyinLine("", C_SUB, 13);   // 2.7：密码输入也不写状态提示，留白
        } else if (hasComposing) {
            if (english) { composing.setLength(0); setPinyinLine(idleText(), C_SUB, 13); }
            else if (!PinyinEngine.loaded) {
                ensureDict();
                // 2.7：词库加载中 / 异常都不写提示文字，拼音栏只显示用户正在输入的拼音本身
                setPinyinLine(composing.toString(), C_HI, 18);
            } else {
                // 九键：显示解析出来的拼音（ni'hao），不是那串数字——
                // 用户按的是 64426，但心里想的是 "nihao"，给他看数字等于让他自己去拼。
                String letters = inputLetters();
                String pretty = nineT9() ? NineKey.pretty(letters) : letters;
                // 渐进组词时带上已上屏的首字，让用户看清「豆 · bao」
                String shown = (prefixLock == null || prefixLock.isEmpty())
                        ? pretty
                        : prefixLock + " · " + pretty;
                setPinyinLine(shown, C_HI, 18);
            }
        } else if (assocMode) {
            // 联想状态由 showAssocFor 设置，这里不覆盖
        } else {
            setPinyinLine(idleText(), C_SUB, 13);
        }

        if (clearBtn != null) {
            clearBtn.setVisibility((hasComposing || assocMode) ? View.VISIBLE : View.GONE);
        }

        recomputeCandidates();
        renderCandidates();
    }

    /** 输入框里是否正由我们维持着一段组合态（拼音） */
    private boolean imeComposingActive = false;

    /**
     * M3.8：把拼音串写进输入框的组合态（带下划线的临时文字）。
     *
     * 这是拼音输入法的标准做法（Gboard / 搜狗都是这样）：按字母时输入框里
     * 立刻出现拼音，点候选或按空格后被替换成汉字。
     * 关键在于它只依赖 InputConnection —— 英文模式能 commitText 成功，
     * 就证明这条通道在真机上是通的，中文因此不会再「按了完全没反应」。
     */
    private void syncImeComposing() {
        // M6.0 改写态 / 2.8 常用语录入态：拼音只用于取候选，绝不写进宿主输入框的组合态，
        // 否则用户编辑段落或录入常用语时会把拼音/候选污染到微信输入框里。
        if (phraseEditing || rewriteActive) {
            if (imeComposingActive) {
                InputConnection ic0 = getCurrentInputConnection();
                if (ic0 != null) { try { ic0.setComposingText("", 0); ic0.finishComposingText(); } catch (Throwable ignored) {} }
                imeComposingActive = false;
            }
            return;
        }
        if (english || passwordMode) { clearImeComposing(); return; }
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return;
        try {
            if (composing.length() == 0) {
                if (imeComposingActive) clearImeComposing();
            } else {
                // 九键不能把数字写进宿主输入框（会显示 64426）：写解析后的拼音。
                ic.setComposingText(inputLetters(), 1);
                imeComposingActive = true;
            }
        } catch (Throwable t) {
            klog("组合态写入异常：" + t);
        }
    }

    /** 撤销组合态：用空串覆盖后收尾，绝不能把拼音留在输入框里变成英文字母 */
    private void clearImeComposing() {
        if (!imeComposingActive) return;
        imeComposingActive = false;
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return;
        try {
            ic.setComposingText("", 0);
            ic.finishComposingText();
        } catch (Throwable ignored) {}
    }

    /**
     * M3.8 中文输入核心：根据 composing 计算候选词。
     *
     * 这是纯逻辑方法：不读取、不修改任何 View，也不因为 View 为 null 而提前退出。
     * 只要字母进了 composing，候选就一定会被算出来，按空格/回车/点候选就能上屏中文。
     * 这条链路与键盘界面完全解耦，是中文输入「永远不会整体失效」的保底。
     */
    private void recomputeCandidates() {
        if (english || passwordMode || composing.length() == 0) {
            if (!assocMode) candidates = new ArrayList<>();
            return;
        }
        if (!PinyinEngine.loaded) {
            ensureDict();       // 8 秒节流重试，词库恢复后自动可用
            candidates = new ArrayList<>();
            return;
        }
        try {
            // 九键的 composing 是数字，拼音要从这里换出来；26 键原样返回，行为不变。
            String letters = inputLetters();
            // 渐进组词态（首字已上屏、prefixLock 记录着它）：第二字只出剩余拼音的单字，
            // 并按"首字+字"是否成词重排——选「校」后「名」排前（校名是常用词）。
            if (prefixLock != null && !prefixLock.isEmpty()) {
                candidates = PinyinEngine.secondCharCandidates(letters, prefixLock);
                if (nineT9() && composing.length() > 0) {
                    nineCandPy.clear();
                    for (String c : candidates) nineCandPy.put(c, letters);
                }
            } else if (nineT9() && composing.length() > 0) {
                candidates = nineCandidates(letters);
            } else {
                candidates = PinyinEngine.candidates(letters);
            }
        } catch (Throwable t) {
            candidates = new ArrayList<>();
            klog("候选异常：" + t);
        }
        if (candidates == null) candidates = new ArrayList<>();
        assocMode = false;
        // M5.0 中英混排：在中文候选算完之后，追加/提前英文词。
        // 全部包在 try 里，任何异常都退回纯中文候选，绝不拖垮主输入链。
        mergeEnglishCandidates(inputLetters());
    }

    /**
     * 九键候选：把数字串的几套读音各自的候选轮转合并。
     *
     * 为什么要合并而不是只取最优读音：9426 既是 xiao（小/笑）也是 zhan（站/战），
     * 只取一套必然有一半候选永远出不来。轮转是「每套读音的第 1 名先碰头，再第 2 名」，
     * 这样每套读法的高频字都能挤进前几屏，不用横滑到底去找。
     */
    private List<String> nineCandidates(String first) {
        nineCandPy.clear();
        List<String> hyps = new ArrayList<>();
        hyps.add(first);
        boolean forced = nineForcePy != null && !nineForcePy.isEmpty()
                && composing.toString().equals(nineForceDigits);
        if (!forced) {
            try {
                for (String h : NineKey.decode(composing.toString(), 4)) {
                    if (h == null || h.equals(first)) continue;
                    hyps.add(h);
                    if (hyps.size() >= 3) break;
                }
            } catch (Throwable ignored) {}
        }

        List<List<String>> lists = new ArrayList<>(hyps.size());
        for (String h : hyps) {
            List<String> l;
            try {
                l = PinyinEngine.candidates(h);
            } catch (Throwable t) {
                l = null;
            }
            if (l == null || l.isEmpty()) continue;
            lists.add(l);
            for (String c : l) {
                if (c != null && !nineCandPy.containsKey(c)) nineCandPy.put(c, h);
            }
        }

        LinkedHashSet<String> merged = new LinkedHashSet<>();
        int max = 0;
        for (List<String> l : lists) max = Math.max(max, l.size());
        outer:
        for (int i = 0; i < max; i++) {
            for (List<String> l : lists) {
                if (i >= l.size()) continue;
                merged.add(l.get(i));
                if (merged.size() >= 64) break outer;
            }
        }
        return new ArrayList<>(merged);
    }

    /**
     * M5.0 中英混排 A/B/C 三层分流。
     * 只调整 candidates 列表内容，不碰任何 View、不重建键盘。
     *  - C 类 单字母：直接返回，不加英文（保住中文手感）；
     *  - A 类 非拼音英文词（ok/no/the）：中文无精确全拼 → 英文词放到最前；
     *  - B 类 拼音英文同形（ai/an/man）：中文有精确全拼 → 英文词追加在后。
     */
    private void mergeEnglishCandidates(String py) {
        try {
            if (english || passwordMode || py == null || py.length() < 2) return;
            java.util.Locale loc = java.util.Locale.ROOT;
            String low = py.toLowerCase(loc);
            // 只处理纯字母串
            boolean pure = true;
            for (int i = 0; i < low.length(); i++) {
                char c = low.charAt(i);
                if (c < 'a' || c > 'z') { pure = false; break; }
            }
            if (!pure) return;

            List<String> en = MixedInput.match(low, this, 3);
            if (en == null || en.isEmpty()) return;

            boolean exactPinyin;
            try { exactPinyin = PinyinEngine.hasExactPinyin(low); } catch (Throwable t) { exactPinyin = true; }

            if (!exactPinyin) {
                // A 类：中文无精确全拼词，英文整词可提前（ok/no/the…）
                for (int i = en.size() - 1; i >= 0; i--) {
                    String w = en.get(i);
                    if (!candidates.contains(w)) candidates.add(0, w);
                }
            } else {
                // B 类：同形词，英文追加在中文候选之后，不抢中文首位
                for (String w : en) {
                    if (!candidates.contains(w)) candidates.add(w);
                }
            }
        } catch (Throwable t) {
            klog("英文混排异常：" + t);
            // 失败即维持原中文候选，绝不外抛
        }
    }

    /** 视图层自愈：只在下一次消息循环里做，绝不在按键的 ACTION_DOWN 中重建视图（会闪/收起键盘） */
    private long lastUiHealAt = 0;
    private void scheduleUiHeal() {
        // 视图还从未被创建（键盘没弹出）：交给系统按生命周期创建，不主动 setInputView
        if (root == null) return;
        boolean broken = pinyinView == null || candRow == null
                || composeRowView == null || toolBarView == null
                || pinyinView.getParent() == null || candRow.getParent() == null;
        if (!broken) return;
        long now = System.currentTimeMillis();
        if (now - lastUiHealAt < 3000) return;
        lastUiHealAt = now;
        klog("输入视图失效 → 安排重建");
        main.post(() -> {
            try {
                setInputView(onCreateInputView());
                klog("输入视图已重建");
                updateComposing();
            } catch (Throwable t) {
                klog("重建失败：" + t);
            }
        });
    }

    private String idleText() {
        // 2.7：拼音输入栏空闲态不再显示「9673词 / 版本 / 自检 / 词库加载中 / 英文模式」
        // 等任何统计或引导提示文字，一律留白。正在输入的拼音本身照常显示。
        return "";
    }

    /** 候选为空时留白（2.7：不再写「无候选 / 自检 / 长按言」等提示文字） */
    private String dictStateText() {
        return "";
    }

    private void setPinyinLine(String text, int color, float sp) {
        if (pinyinView == null) return;
        pinyinView.setText(text);
        pinyinView.setTextColor(color);
        pinyinView.setTextSize(sp);
    }

    private void renderCandidates() {
        if (candRow == null) return;
        candRow.removeAllViews();
        if (candScroll != null) candScroll.scrollTo(0, 0);

        boolean clipOn = clipActive();

        if (expandBtn != null) {
            boolean hasAny = candidates.size() > 14 || clipOn;
            expandBtn.setVisibility(hasAny ? View.VISIBLE : View.GONE);
            expandBtn.setText(candidatesExpanded ? "收起" : ("更多 " + candidates.size()));
        }
        if (candidatesExpanded) renderExpandPanel();   // 候选变了，展开面板同步刷新

        if (clipOn) addClipCandidate();

        if (candidates.isEmpty()) {
            if (assocMode && !clipOn) {
                // 2.7：联想空态一律留白，不再写「没有更多联想」等提示文字
            } else if (composing.length() > 0 && !clipOn && !english && !passwordMode) {
                // 没有候选时把「为什么没有」直接写在候选行上，而不是一片空白让用户猜。
                TextView t = new TextView(this);
                t.setText(dictStateText());
                t.setTextSize(13);
                t.setTextColor(C_SUB);
                t.setGravity(Gravity.CENTER_VERTICAL);
                t.setPadding(dp(10), 0, 0, 0);
                candRow.addView(t);
            }
            return;
        }

        // 2.7：不再显示「联想」标签，候选词直接列出

        // M6.16 B：首屏 10→14 个，缓解「看着只有十几个」的体感；横滑到底自动展开全部。
        // 其余候选仍收进「更多 ⤢ 展开全部」，横滑与展开面板可遍历全部同音字（含第 18 位的「迪」）。
        final int firstPage = 14;
        for (int i = 0; i < candidates.size() && i < firstPage; i++) {
            final String c = candidates.get(i);
            // 渐进组词：前 3 个候选显示成完整词（豆 + 包 → 豆包），点它实际只上屏后半截
            String shown = c;
            if (!assocMode && prefixLock != null && !prefixLock.isEmpty()
                    && i < 3 && !c.startsWith(prefixLock)) {
                shown = prefixLock + c;
            }
            TextView b = new TextView(this);
            b.setText(shown);
            b.setTextSize(20);
            b.setTextColor(i == 0 && !assocMode ? C_HI : C_TEXT);
            b.setGravity(Gravity.CENTER);
            b.setPadding(dp(14), 0, dp(14), 0);
            b.setBackground(roundBg(0x00000000, dp(6)));
            b.setOnClickListener(v -> selectCandidate(c));
            candRow.addView(b, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(42)));
        }
    }

    /** 展开 / 收起：候选铺满键盘区，看更多词；选中后自动收起 */
    private void toggleExpand() {
        if (candidates.isEmpty()) return;
        if (captureImePanel != null) captureImePanel.hide();
        candidatesExpanded = !candidatesExpanded;
        if (expandBtn != null) expandBtn.setText(candidatesExpanded ? "收起"
                : ("更多 " + candidates.size()));
        renderExpandPanel();
    }

    private void collapseExpand() {
        if (!candidatesExpanded) return;
        candidatesExpanded = false;
        if (expandBtn != null) expandBtn.setText("更多 " + candidates.size());
        if (expandPanel != null) {
            expandPanel.removeAllViews();
            expandPanel.setVisibility(View.GONE);
        }
    }

    private void renderExpandPanel() {
        if (expandPanel == null) return;
        expandPanel.removeAllViews();
        if (!candidatesExpanded || candidates.isEmpty()) {
            candidatesExpanded = false;
            expandPanel.setVisibility(View.GONE);
            return;
        }
        expandPanel.setVisibility(View.VISIBLE);
        expandPanel.setBackgroundColor(C_CARD);

        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setBackgroundColor(C_CARD);
        wrap.setPadding(dp(4), dp(3), dp(4), dp(3));

        // 标题行：数量 + 收起
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = new TextView(this);
        title.setText((assocMode ? "联想" : "候选") + " · 共 " + candidates.size() + " 个");
        title.setTextSize(12);
        title.setTextColor(C_SUB);
        head.addView(title, new LinearLayout.LayoutParams(0, dp(24), 1f));
        TextView close = new TextView(this);
        close.setText("⤡ 收起");
        close.setTextSize(12);
        close.setTextColor(C_HI);
        close.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
        close.setOnClickListener(v -> collapseExpand());
        head.addView(close, new LinearLayout.LayoutParams(dp(66), dp(24)));
        wrap.addView(head, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(26)));

        ScrollView sv = new ScrollView(this);
        sv.setVerticalScrollBarEnabled(false);
        LinearLayout grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.VERTICAL);

        final int cols = 5;
        LinearLayout row = null;
        for (int i = 0; i < candidates.size(); i++) {
            final String c = candidates.get(i);
            if (i % cols == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                grid.addView(row, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(42)));
            }
            String shown = c;
            if (!assocMode && prefixLock != null && !prefixLock.isEmpty()
                    && i < 3 && !c.startsWith(prefixLock)) {
                shown = prefixLock + c;
            }
            TextView b = new TextView(this);
            b.setText(shown);
            b.setTextSize(17);
            b.setTextColor(C_TEXT);
            b.setGravity(Gravity.CENTER);
            b.setSingleLine(true);
            b.setEllipsize(TextUtils.TruncateAt.END);
            b.setBackground(roundBg(MiraTheme.CARD_CELL, dp(6)));
            b.setOnClickListener(v -> {
                collapseExpand();
                selectCandidate(c);
            });
            addWeight(row, b, 1f, null);
        }
        sv.addView(grid, new ScrollView.LayoutParams(
            ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        wrap.addView(sv, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        expandPanel.addView(wrap, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
    }

    /** 在候选行最前面插入「📋 粘贴」条目，点击上屏完整剪贴内容 */
    private void addClipCandidate() {
        final String full = clipText;
        TextView b = new TextView(this);
        b.setText("📋 " + clipPreview(full));
        b.setTextSize(15);
        b.setTextColor(C_HI);
        b.setGravity(Gravity.CENTER_VERTICAL);
        b.setSingleLine(true);
        b.setPadding(dp(10), 0, dp(10), 0);
        b.setBackground(roundBg(MiraTheme.PAGE_CHIP, dp(6)));
        b.setOnClickListener(v -> {
            clipText = "";
            commitText(full);
            assocMode = false;
            candidates = new ArrayList<>();
            updateComposing();
        });
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, dp(38));
        p.setMargins(0, 0, dp(6), 0);
        candRow.addView(b, p);
    }

    // =========================================================
    // 空格手势：轻点=空格/上屏首选；按住=说话，松手=结束识别
    // =========================================================
    private void attachSpaceGesture(TextView space) {
        final SpaceSwipeGesture gesture = new SpaceSwipeGesture(dp(8), dp(28), dp(44), dp(22));
        space.setOnTouchListener((v, e) -> {
            switch (e.getAction()) {
                case MotionEvent.ACTION_DOWN:
                    gesture.down(e.getX(), e.getY());
                    spaceLongPressed = false;
                    if (longPressVoice != null) spaceHandler.removeCallbacks(longPressVoice);
                    longPressVoice = () -> {
                        if (!gesture.holdAllowed()) return;
                        spaceLongPressed = true;
                        if (composing.length() > 0) commitFirst(true);
                        else onVoiceHoldStart();
                    };
                    spaceHandler.postDelayed(longPressVoice, 250);
                    v.setAlpha(0.3f);
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (!spaceLongPressed) {
                        gesture.move(e.getX(), e.getY());
                        if (gesture.moved() && longPressVoice != null) spaceHandler.removeCallbacks(longPressVoice);
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    v.setAlpha(1f);
                    if (longPressVoice != null) spaceHandler.removeCallbacks(longPressVoice);
                    SpaceSwipeGesture.Direction direction = gesture.release(e.getX(), e.getY());
                    if (spaceLongPressed) onVoiceHoldEnd();
                    else switch (direction) {
                        case LEFT: startFloatingCapture(); break;
                        case RIGHT: startCaptureAfterProjectSelection = false; openProjectPicker(); break;
                        case UP: onAiBeautify(); break;
                        case DOWN: openCaptureResults(); break;
                        default: if (!gesture.moved()) handleSpace();
                    }
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    v.setAlpha(1f);
                    gesture.cancel();
                    if (longPressVoice != null) spaceHandler.removeCallbacks(longPressVoice);
                    if (spaceLongPressed) onVoiceHoldEnd();
                    return true;
            }
            return false;
        });
    }

    /** 按住空格开始说话 */
    private void onVoiceHoldStart() {
        if (voiceBusy || voiceRecording) return;   // 正在加载/识别，忽略重复触发
        voiceStopPending = false;
        startVoice();
    }

    /** 松开空格结束说话：已开录就立刻停；引擎还在加载则标记"开录后立即停" */
    private void onVoiceHoldEnd() {
        if (voiceRecording) {
            stopVoiceAndRecognize();
        } else if (voiceBusy) {
            voiceStopPending = true;               // 首次加载模型时松手，别让录音一直跑
        }
    }

    private void attachRepeatDelete(TextView del) {
        final Handler h = new Handler(Looper.getMainLooper());
        final Runnable[] rep = new Runnable[1];
        del.setOnTouchListener((v, e) -> {
            switch (e.getAction()) {
                case MotionEvent.ACTION_DOWN:
                    handleDelete();
                    rep[0] = new Runnable() {
                        public void run() { handleDelete(); h.postDelayed(this, 110); }
                    };
                    h.postDelayed(rep[0], 400);
                    v.setAlpha(0.7f);
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (rep[0] != null) h.removeCallbacks(rep[0]);
                    v.setAlpha(1f);
                    return true;
            }
            return false;
        });
    }

    // =========================================================
    // 语音输入：本地离线识别（sherpa-onnx + Paraformer），完全不调用系统
    // 按住空格说话，松开自动识别上屏。🎤 图标只做提示，不再是开关。
    // =========================================================
    /** 点 🎤 只给提示，真正的入口是「长按语音」 */
    private void hintVoiceHold() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            setPinyinLine("🎤 需麦克风权限：去系统设置→应用→米拉之家→允许录音", C_SUB, 13);
            toast("去系统设置给米拉之家开启录音权限");
            return;
        }
        setPinyinLine("🎤 按住说话，松手结束", C_SUB, 13);
        toast("按住说话，松手自动识别");
    }

    private void onVoice() {
        if (voiceBusy) { toast("语音处理中，请稍候…"); return; }
        if (voiceRecording) { stopVoiceAndRecognize(); return; }
        startVoice();
    }

    private void startVoice() {
        if (captureImePanel != null) captureImePanel.hide();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            setPinyinLine("🎤 需麦克风权限：去系统设置→应用→米拉之家→允许录音", C_SUB, 13);
            toast("去系统设置给米拉之家开启录音权限");
            return;
        }
        voiceBusy = true;
        setPinyinLine("🎤 正在准备语音引擎…", C_SUB, 13);
        if (candRow != null) candRow.removeAllViews();
        new Thread(() -> {
            final boolean ok = AsrEngine.init(getApplicationContext());
            if (!ok) {
                voiceBusy = false;
                main.post(() -> setPinyinLine("🎤 语音引擎加载失败：" + AsrEngine.error(), C_SUB, 13));
                return;
            }
            if (!startAudioRecord()) {
                voiceBusy = false;
                main.post(() -> setPinyinLine("🎤 无法打开麦克风（被占用？）", C_SUB, 13));
                return;
            }
            voiceBusy = false;
            voiceRecording = true;
            // 加载期间用户已经松手 → 立即收尾，不留残余录音
            if (voiceStopPending) {
                voiceStopPending = false;
                main.post(() -> setPinyinLine("🎤 松手太快，请按住说话", C_SUB, 13));
                try { if (audioRecord != null) audioRecord.stop(); } catch (Throwable ignored) {}
                try { if (audioRecord != null) audioRecord.release(); } catch (Throwable ignored) {}
                audioRecord = null;
                voiceRecording = false;
                return;
            }
            main.post(() -> setPinyinLine("🎤 正在听…（松手结束）", C_HI, 13));
            voiceLiveText = "";
            voiceLiveStop = false;
            startVoiceLiveLoop();
            recordLoop();
        }, "casamila-voice").start();
    }

    /**
     * 边说边识别：录音线程只负责收音频，这里每隔约 1.2 秒把"当前整段"
     * 送一次离线识别，实时用 setComposingText 显示在输入框里。
     * 这样说到五六个字就能看到文字，不用等松手。
     */
    private void startVoiceLiveLoop() {
        Thread old = voiceLiveThread;
        if (old != null && old.isAlive()) return;
        Thread t = new Thread(() -> {
            long lastBytes = 0;
            while (voiceRecording && !voiceLiveStop) {
                try { Thread.sleep(350); } catch (Throwable ignored) {}
                if (!voiceRecording || voiceLiveStop) break;
                byte[] pcm;
                synchronized (voiceLock) { pcm = voicePcm.toByteArray(); }
                if (pcm.length == 0) continue;
                int samples = pcm.length / 2;
                // 音频超过上限就不再重跑（越长越慢），保留已显示的文字
                if (samples > VOICE_SR * VOICE_LIVE_MAX_SEC) break;
                // 新增不足 1.2 秒不做新识别，避免频繁空转
                if (pcm.length - lastBytes < VOICE_SR * 2 * 12 / 10) continue;
                lastBytes = pcm.length;
                float[] f = pcmToFloat(pcm);
                String text = AsrEngine.recognize(f, VOICE_SR);
                if (text == null || text.isEmpty() || text.equals(voiceLiveText)) continue;
                voiceLiveText = text;
                main.post(() -> showVoiceLive(text));
            }
        }, "casamila-asr-live");
        voiceLiveThread = t;
        t.start();
    }

    /** 实时预览：文字直接显示在输入框（组合态）+ 拼音行，松手后定稿 */
    private void showVoiceLive(String text) {
        if (!voiceRecording) return;
        InputConnection ic = getCurrentInputConnection();
        if (ic != null) {
            try { ic.setComposingText(text, 1); } catch (Throwable ignored) {}
        }
        setPinyinLine("🎤 " + text, C_HI, 15);
    }

    /** PCM16 小端字节 -> [-1,1] 浮点 */
    private static float[] pcmToFloat(byte[] pcm) {
        int samples = pcm.length / 2;
        float[] f = new float[samples];
        for (int i = 0; i < samples; i++) {
            short s = (short) (((pcm[2 * i + 1] & 0xFF) << 8) | (pcm[2 * i] & 0xFF));
            f[i] = s / 32768.0f;
        }
        return f;
    }

    private boolean startAudioRecord() {
        try {
            int minBuf = AudioRecord.getMinBufferSize(VOICE_SR,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (minBuf <= 0) minBuf = VOICE_SR;
            audioRecord = new AudioRecord(MediaRecorder.AudioSource.MIC, VOICE_SR,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf * 4);
            if (audioRecord.getState() != AudioRecord.STATE_INITIALIZED) {
                try { audioRecord.release(); } catch (Throwable ignored) {}
                audioRecord = null;
                return false;
            }
            audioRecord.startRecording();
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "AudioRecord 打开失败", t);
            audioRecord = null;
            return false;
        }
    }

    /** 后台录音循环，最长 60 秒；PCM16 小端写入 voicePcm */
    private void recordLoop() {
        synchronized (voiceLock) { voicePcm.reset(); }
        short[] buf = new short[1600];   // 100ms @16k
        long start = System.currentTimeMillis();
        try {
            while (voiceRecording && System.currentTimeMillis() - start < 60000) {
                int n = audioRecord.read(buf, 0, buf.length);
                if (n > 0) {
                    synchronized (voiceLock) {
                        for (int i = 0; i < n; i++) {
                            voicePcm.write(buf[i] & 0xFF);
                            voicePcm.write((buf[i] >> 8) & 0xFF);
                        }
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "录音异常", t);
        } finally {
            try { if (audioRecord != null) audioRecord.stop(); } catch (Throwable ignored) {}
            try { if (audioRecord != null) audioRecord.release(); } catch (Throwable ignored) {}
            audioRecord = null;
        }
    }

    private void stopVoiceAndRecognize() {
        voiceRecording = false;
        voiceLiveStop = true;
        voiceBusy = true;
        setPinyinLine("🎤 正在识别…", C_HI, 13);
        new Thread(() -> {
            try { Thread.sleep(180); } catch (Throwable ignored) {}   // 等录音线程收尾
            byte[] pcm;
            synchronized (voiceLock) { pcm = voicePcm.toByteArray(); voicePcm.reset(); }
            int samples = pcm.length / 2;
            if (samples < VOICE_SR / 4) {          // 不足 0.25 秒
                voiceBusy = false;
                main.post(() -> {
                    clearVoiceComposing();
                    setPinyinLine("🎤 说话太短，请再试", C_SUB, 13);
                });
                return;
            }
            String text = AsrEngine.recognize(pcmToFloat(pcm), VOICE_SR);
            // 整段识别偶尔会输给已经显示的实时结果（模型抖动），用非空的那个
            if ((text == null || text.isEmpty()) && voiceLiveText != null) text = voiceLiveText;
            final String result = text == null ? "" : text.trim();
            voiceBusy = false;
            main.post(() -> {
                if (!result.isEmpty()) {
                    commitText(result);        // commitText 会替换掉实时预览的组合态文字
                    setPinyinLine("🎤 " + result, C_SUB, 13);
                    showAssocFor(result);
                } else {
                    clearVoiceComposing();
                    setPinyinLine("🎤 没听清，请再说一次", C_SUB, 13);
                }
            });
        }, "casamila-asr").start();
    }

    /** 清掉语音实时预览留下的组合态文字（识别失败时避免残留） */
    private void clearVoiceComposing() {
        try {
            InputConnection ic = getCurrentInputConnection();
            if (ic == null) return;
            if (voiceLiveText != null && !voiceLiveText.isEmpty()) {
                ic.setComposingText("", 1);
                ic.finishComposingText();
            }
        } catch (Throwable ignored) {}
        voiceLiveText = "";
    }

    /** 语音结束后回到输入框：成功则上屏，失败则显示原因（只消费一次） */
    private void consumeVoiceResult() {
        try {
            SharedPreferences sp = getApplicationContext().getSharedPreferences(VOICE_PREFS, 0);
            String text = sp.getString(VOICE_KEY, null);
            String err = sp.getString("voice_error", null);
            if (text == null && err == null) return;
            sp.edit().remove(VOICE_KEY).remove("voice_error").apply();
            if (text != null && !text.isEmpty()) {
                commitText(text);
                setPinyinLine("🎤 " + text, C_SUB, 13);
            } else if (err != null) {
                setPinyinLine("🎤 " + err, C_SUB, 13);
                toast("语音：" + err);
            }
        } catch (Throwable ignored) {}
    }

    // =========================================================
    // M6.0 · AI 文段改写（⚡）—— 按 UI 原型 v4 落地
    //   段落框浮在键盘上方（不遮挡键盘）→ 框内右侧两字按钮改写 →
    //   键盘可继续编辑段落文字 → 下拉整段回填微信输入框、面板消失。
    //   设计底线：不重建键盘、不用正则、原文会话级锁定、全程 try 隔离。
    // =========================================================

    /** ⚡ 唤起 / 关闭 AI 文段改写面板。 */
    private void onAiBeautify() {
        if (captureImePanel != null) captureImePanel.hide();
        try {
            // M6.10：夸夸模式与 AI 改写态互斥，避免两套落字改道打架
            if (praiseMode) { toast("夸夸模式下请先退出，再用 AI 改写"); return; }
            if (rewriteActive) { closeRewrite(false); return; }
            openRewrite();
        } catch (Throwable t) {
            Log.w(TAG, "改写面板异常", t);
            toast("改写面板打开失败，不影响打字");
        }
    }

    /** 构建悬浮段落框：半透明弧边卡片 + 框内右侧四个两字按钮 + 底部下拉把手。只建一次，切显隐。 */
    private View buildRewritePanel() {
        FrameLayout wrap = new FrameLayout(this);
        wrap.setBackgroundColor(0x00000000);
        wrap.setPadding(dp(10), dp(8), dp(10), dp(8));

        LinearLayout paper = new LinearLayout(this);
        paper.setOrientation(LinearLayout.HORIZONTAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(MiraTheme.RW_GLASS);                 // 半透明磨砂白，模拟玻璃
        bg.setCornerRadius(dp(20));
        bg.setStroke(1, MiraTheme.RW_BORDER);             // 细高光边
        paper.setBackground(bg);
        paper.setPadding(dp(12), dp(9), dp(9), dp(7));
        FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
        wrap.addView(paper, plp);
        rwPaper = paper;

        // ---- 左：状态行 + 可滚动文字 + 下拉把手 ----
        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        LinearLayout tagRow = new LinearLayout(this);
        tagRow.setOrientation(LinearLayout.HORIZONTAL);
        tagRow.setGravity(Gravity.CENTER_VERTICAL);

        rwTag = new TextView(this);
        rwTag.setText("已上屏段落");
        rwTag.setTextSize(11);
        rwTag.setTextColor(C_SUB);
        tagRow.addView(rwTag);

        rwLock = new TextView(this);
        rwLock.setText("原文锁定");
        rwLock.setTextSize(10);
        rwLock.setTextColor(MiraTheme.CARD_HI);
        rwLock.setBackground(roundBg(MiraTheme.RW_BTN_ON, dp(9)));
        rwLock.setPadding(dp(6), dp(1), dp(6), dp(1));
        LinearLayout.LayoutParams lockLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lockLp.setMargins(dp(6), 0, 0, 0);
        tagRow.addView(rwLock, lockLp);

        // ⟳ 手动把输入框当前文字设为新原文
        TextView refresh = rwMiniBtn("⟳");
        refresh.setOnClickListener(v -> rwSetNewOriginal());
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(dp(22), dp(22));
        rLp.setMargins(dp(6), 0, 0, 0);
        tagRow.addView(refresh, rLp);
        left.addView(tagRow, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        rwTextView = new TextView(this);
        rwTextView.setTextSize(14);
        rwTextView.setTextColor(MiraTheme.RW_INK);
        rwTextView.setLineSpacing(dp(2), 1f);
        rwTextView.setPadding(0, dp(6), dp(4), dp(4));
        ScrollView sc = new ScrollView(this);
        sc.setFillViewport(true);
        sc.addView(rwTextView, new ScrollView.LayoutParams(
            ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        left.addView(sc, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // 下拉把手区（整个条可拖 / 可点，触发整段回填）
        LinearLayout grab = new LinearLayout(this);
        grab.setOrientation(LinearLayout.HORIZONTAL);
        grab.setGravity(Gravity.CENTER);
        grab.setBackgroundColor(0x00000000);
        View bar = new View(this);
        bar.setBackground(roundBg(MiraTheme.STROKE, dp(2)));
        bar.setAlpha(0.18f);
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(dp(34), dp(3));
        grab.addView(bar, barLp);
        rwHint = new TextView(this);
        rwHint.setText("↓ 下拉整段回填");
        rwHint.setTextSize(10);
        rwHint.setTextColor(C_SUB);
        rwHint.setPadding(dp(8), 0, 0, 0);
        grab.addView(rwHint);
        grab.setOnClickListener(v -> { if (praiseMode) praiseAccept(); else rwAccept(); });
        grab.setOnTouchListener((v, ev) -> {
            try {
                if (ev.getAction() == MotionEvent.ACTION_DOWN) {
                    rwDragStartY = ev.getRawY(); rwDragging = true; return true;
                }
                if (ev.getAction() == MotionEvent.ACTION_MOVE && rwDragging) {
                    float dy = Math.max(0f, ev.getRawY() - rwDragStartY);
                    if (rwPaper != null) { rwPaper.setTranslationY(dy); rwPaper.setAlpha(Math.max(.4f, 1 - dy / 240f)); }
                    rwHint.setText(praiseMode
                        ? (dy > dp(60) ? "松手 → 润色上屏" : "↓ 下拉上屏（自动夸夸润色）")
                        : (dy > dp(60) ? "松手 → 整段回填" : "↓ 下拉整段回填"));
                    return true;
                }
                if ((ev.getAction() == MotionEvent.ACTION_UP || ev.getAction() == MotionEvent.ACTION_CANCEL) && rwDragging) {
                    rwDragging = false;
                    float dy = Math.max(0f, ev.getRawY() - rwDragStartY);
                    if (dy > dp(60)) { if (praiseMode) praiseAccept(); else rwAccept(); }
                    else { rwResetPaper(); rwHint.setText(praiseMode
                        ? "↓ 下拉上屏（自动夸夸润色）" : "↓ 下拉整段回填"); }
                    return true;
                }
            } catch (Throwable ignored) {}
            return false;
        });
        LinearLayout.LayoutParams grabLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        grabLp.topMargin = dp(2);
        left.addView(grab, grabLp);

        paper.addView(left, new LinearLayout.LayoutParams(0,
            LinearLayout.LayoutParams.MATCH_PARENT, 1f));

        // ---- 右：改写按钮 + 设置 ----
        // R15：只渲染前 2 个（改写 / 问答）。「分点」已并入「问答」，
        // 「AI检测」已独立成工具条上的提示入口 —— 它不会替换段落框文字，也不会被下拉回填。
        rwTools = new LinearLayout(this);
        rwTools.setOrientation(LinearLayout.VERTICAL);
        rwTools.setGravity(Gravity.CENTER_VERTICAL);
        rwTools.setPadding(dp(8), 0, 0, 0);
        String[] titles = DeepSeekClient.rwTitles(this);
        for (int i = 0; i < 2; i++) {
            final int idx = i;
            TextView b = new TextView(this);
            b.setText(titles[i]);
            b.setTextSize(14);
            b.setTextColor(MiraTheme.RW_BTN_INK);
            b.setGravity(Gravity.CENTER);
            b.setBackground(roundBg(MiraTheme.RW_BTN_BG, dp(11)));
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(dp(48), dp(34));
            blp.setMargins(0, dp(3), 0, dp(3));
            b.setLayoutParams(blp);
            b.setOnClickListener(v -> runRewriteMode(idx));
            rwModeBtns[i] = b;
            rwTools.addView(b);
        }
        TextView gear = rwMiniBtn("⚙");
        gear.setOnClickListener(v -> rwOpenConfig());
        LinearLayout.LayoutParams gLp = new LinearLayout.LayoutParams(dp(46), dp(22));
        gLp.setMargins(0, dp(4), 0, 0);
        rwTools.addView(gear, gLp);
        paper.addView(rwTools, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.MATCH_PARENT));
        return wrap;
    }


    // =========================================================
    // M6.10 · 强制夸夸模式
    //   ① 长按顶栏「言」→ 向上伸出气泡 → 手滑入气泡 = 进入 / 退出模式（toggle）
    //   ② 模式下：所有落字进「夸夸框」（位置与 AI 改写框相同），框里只显示原文
    //   ③ 下拉夸夸框 → 用写死的提示词把原文润色成礼貌赞美，结果【直接上屏】，
    //      不回填框、不预览 —— 用户只有上屏后才看得到 AI 结果
    //   ④ 提示词是代码常量，后台设置页没有任何编辑入口
    // =========================================================

    /** 常驻的气泡层：顶部状态条 + 一个可显隐的气泡。只建一次，切 alpha 不重建视图。 */
    private FrameLayout buildPraisePopLayer() {
        FrameLayout layer = new FrameLayout(this);
        // M6.12 修复：覆盖层绝不能有不透明背景。上一版这里设成 C_BG + MATCH_PARENT，
        // 整层压在 topRow 最上面，把「言/⌨/☺/常/贴/⌄」整条工具条全盖没了。
        // 改为全透明 + 不拦截点击：平时完全看不见、摸不着，只有气泡自身显示时可见。
        layer.setBackgroundColor(0x00000000);   // 全透明（避免额外 import Color）
        layer.setClickable(false);
        layer.setFocusable(false);
        layer.setClipChildren(false);

        praiseStatusBar = new TextView(this);
        praiseStatusBar.setTextSize(12);
        praiseStatusBar.setTextColor(MiraTheme.ACCENT_TEXT);
        praiseStatusBar.setGravity(Gravity.CENTER_VERTICAL);
        praiseStatusBar.setPadding(dp(12), 0, dp(12), 0);
        praiseStatusBar.setAlpha(0f);
        praiseStatusBar.setClickable(false);
        // M6.11：不再常驻占空间——夸夸框本身已显示「夸夸框」状态，状态条保留但默认隐藏。
        layer.addView(praiseStatusBar, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, dp(30), Gravity.TOP));

        praisePopBubble = new TextView(this);
        praisePopBubble.setTextSize(13);
        praisePopBubble.setTextColor(MiraTheme.BUBBLE_TEXT);
        praisePopBubble.setGravity(Gravity.CENTER);
        praisePopBubble.setBackground(roundBg(MiraTheme.BUBBLE_BG, dp(14)));
        praisePopBubble.setPadding(dp(12), dp(3), dp(12), dp(3));
        praisePopBubble.setAlpha(0f);
        praisePopBubble.setClickable(false);
        praisePopBubble.setFocusable(false);
        layer.addView(praisePopBubble, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, dp(40)));
        return layer;
    }

    /** 「言」按钮：短按版本信息；长按 320ms 弹气泡，滑入切换模式，长按未滑入=按键自检。 */
    private void attachPraiseBubble(TextView logo) {
        praiseLogoBtn = logo;
        logo.setOnLongClickListener(null);
        logo.setOnTouchListener((v, e) -> {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    hidePraisePop();
                    praisePopDownX = e.getRawX();
                    praisePopDownY = e.getRawY();
                    if (praisePopRunnable != null) main.removeCallbacks(praisePopRunnable);
                    praisePopRunnable = this::showPraisePop;
                    main.postDelayed(praisePopRunnable, 320);
                    v.setAlpha(0.6f);
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (praisePopShowing) {
                        praisePopChosen = praisePopHit(e.getRawX(), e.getRawY());
                        praisePopBubble.setAlpha(praisePopChosen ? 1f : 0.55f);
                        praisePopBubble.setTextColor(praisePopChosen ? C_HI : MiraTheme.BUBBLE_TEXT);
                    } else if (praisePopRunnable != null
                            && (Math.abs(e.getRawX() - praisePopDownX) > dp(30)
                             || Math.abs(e.getRawY() - praisePopDownY) > dp(30))) {
                        main.removeCallbacks(praisePopRunnable);
                        praisePopRunnable = null;
                        v.setAlpha(1f);
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    v.setAlpha(1f);
                    if (praisePopRunnable != null) {
                        main.removeCallbacks(praisePopRunnable);
                        praisePopRunnable = null;
                    }
                    boolean wasShowing = praisePopShowing;
                    boolean chosen = praisePopChosen;
                    hidePraisePop();
                    if (wasShowing) {
                        if (chosen) togglePraiseMode();
                        else showKeyLog();
                    } else {
                        toast("米拉之家 " + VERSION + " · 词库 " + PinyinEngine.stats());
                    }
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    v.setAlpha(1f);
                    if (praisePopRunnable != null) {
                        main.removeCallbacks(praisePopRunnable);
                        praisePopRunnable = null;
                    }
                    hidePraisePop();
                    return true;
            }
            return false;
        });
    }

    /** 气泡向上伸出，落在「言」按钮正上方；只改坐标与 alpha，不重建键盘。 */
    private void showPraisePop() {
        try {
            if (praisePopBubble == null || praisePopLayer == null || praiseLogoBtn == null) return;
            praisePopBubble.setText("");   // M2.6：夸夸模式已删除，气泡不再显示任何文案
            praisePopBubble.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
            int w = praisePopBubble.getMeasuredWidth();
            int[] k = new int[2];
            praiseLogoBtn.getLocationOnScreen(k);
            int[] a = new int[2];
            praisePopLayer.getLocationOnScreen(a);
            float cx = k[0] - a[0] + praiseLogoBtn.getWidth() / 2f;
            float x = Math.max(0, Math.min(cx - w / 2f, praisePopLayer.getWidth() - w));
            praisePopBubble.setX(x);
            // M6.11：浮层与工具条同高（40dp、无额外空白），气泡上浮到工具条上沿，
            // 用 bringToFront 盖在工具条图标之上，松手即隐，不再占用键盘顶部空间。
            praisePopBubble.setY(-dp(6));
            praisePopBubble.setAlpha(1f);
            praisePopBubble.bringToFront();
            praisePopLayer.bringToFront();
            praisePopShowing = true;
            praisePopChosen = false;
            try { praiseLogoBtn.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP); }
            catch (Throwable ignored) {}
        } catch (Throwable ignored) {}
    }

    /** 命中检测：气泡四周各放宽一点，方便手指从按钮向上滑入。 */
    private boolean praisePopHit(float rawX, float rawY) {
        if (!praisePopShowing || praisePopBubble == null) return false;
        int[] loc = new int[2];
        praisePopBubble.getLocationOnScreen(loc);
        return rawX >= loc[0] - dp(12) && rawX <= loc[0] + praisePopBubble.getWidth() + dp(12)
            && rawY >= loc[1] - dp(20) && rawY <= loc[1] + praisePopBubble.getHeight() + dp(20);
    }

    private void hidePraisePop() {
        praisePopShowing = false;
        praisePopChosen = false;
        if (praisePopBubble != null) {
            praisePopBubble.setAlpha(0f);
            praisePopBubble.setTextColor(MiraTheme.BUBBLE_TEXT);
        }
    }

    private boolean loadPraiseMode() {
        // M2.6：「言」字与强制夸夸模式已删除，恒为关闭；顺手清掉历史存档。
        try {
            getSharedPreferences(PRAISE_PREFS, MODE_PRIVATE)
                .edit().putBoolean(PRAISE_KEY, false).apply();
        } catch (Throwable ignored) {}
        return false;
    }

    private void savePraiseMode(boolean on) {
        try {
            getSharedPreferences(PRAISE_PREFS, MODE_PRIVATE)
                .edit().putBoolean(PRAISE_KEY, on).apply();
        } catch (Throwable ignored) {}
    }

    private void togglePraiseMode() {
        if (praiseMode) {
            praiseMode = false;
            savePraiseMode(false);
            closePraisePanel();
            toast("已退出强制夸夸模式");
        } else {
            praiseMode = true;
            savePraiseMode(true);
            openPraisePanel();
            toast("已开启强制夸夸模式 · 打字进框，下拉上屏");
        }
        updatePraiseStatusBar();
    }

    private void updatePraiseStatusBar() {
        if (praiseStatusBar == null) return;
        if (praiseMode) {
            praiseStatusBar.setText("🌸 强制夸夸模式 · 打字进框，下拉上屏");
            praiseStatusBar.setAlpha(1f);
        } else {
            praiseStatusBar.setAlpha(0f);
        }
    }

    /** 打开夸夸框：复用 AI 改写框的位置（root 第一个子 View，210dp），隐藏改写按钮。 */
    private void openPraisePanel() {
        try {
            if (rewriteActive) closeRewrite(false);
            try { clearImeComposing(); } catch (Throwable ignored) {}
            composing.setLength(0);
            prefixLock = "";
            assocMode = false;
            praiseText.setLength(0);
            if (rewritePanel == null) rewritePanel = buildRewritePanel();
            rwResetPaper();
            rewritePanel.setVisibility(View.VISIBLE);
            if (rwTools != null) rwTools.setVisibility(View.GONE);  // 四个改写按钮 + ⚙ 全部收起
            rwTagSet("夸夸框 · 待上屏原文");
            if (rwLock != null) rwLock.setText("AI 自动润色 · 结果不可预览");
            if (rwHint != null) rwHint.setText("↓ 下拉上屏（自动夸夸润色）");
            praiseRefresh();
            updatePraiseStatusBar();
            try { updateComposing(); } catch (Throwable ignored) {}
        } catch (Throwable ignored) {}
    }

    /** 退出夸夸模式：把面板还原成普通 AI 改写框的初始状态。 */
    private void closePraisePanel() {
        try {
            praiseSeq++;                     // 作废仍在途的润色请求
            if (rewritePanel != null) rewritePanel.setVisibility(View.GONE);
            if (rwTools != null) rwTools.setVisibility(View.VISIBLE);
            if (rwTag != null) rwTag.setText("已上屏段落");
            if (rwLock != null) rwLock.setText("原文锁定");
            if (rwHint != null) rwHint.setText("↓ 下拉整段回填");
            praiseText.setLength(0);
        } catch (Throwable ignored) {}
    }

    /** 框里始终只显示用户打的原文，AI 润色结果绝不写回这里。 */
    private void praiseRefresh() {
        if (rwTextView != null) {
            rwTextView.setText(praiseText.length() == 0
                ? "（夸夸框为空，打字会进这里）" : praiseText.toString());
        }
    }

    /** 落字改道：写进夸夸框，同时清掉宿主输入框里残留的拼音组合态。 */
    private void praiseAppend(String s) {
        if (s == null || s.isEmpty()) return;
        try {
            InputConnection ic = getCurrentInputConnection();
            if (ic != null) { ic.setComposingText("", 0); ic.finishComposingText(); }
            imeComposingActive = false;
        } catch (Throwable ignored) {}
        praiseText.append(s);
        praiseRefresh();
        rwTagSet("夸夸框 · 已记 " + praiseText.length() + " 字");
    }

    /**
     * 下拉夸夸框 → 用写死的提示词润色 → 结果【直接上屏】。
     * 关键：框内不回填、不预览，用户只有上屏后才看得到 AI 润色结果。
     */
    private void praiseAccept() {
        try {
            if (!praiseMode) return;
            final String src = praiseText.toString();
            if (src.trim().isEmpty()) { toast("先打点字，再下拉上屏"); return; }
            if (DeepSeekClient.getKey(this).isEmpty()) {
                toast("还没填 DeepSeek Key · 到「米拉之家」App 设置里填一次即可");
                return;
            }
            if (!DeepSeekClient.isEnabled(this)) {
                toast("AI 已关闭 · 到「米拉之家」App 设置里开启");
                return;
            }
            final int seq = ++praiseSeq;
            rwTagSet("夸夸框 · 润色中…");
            toast("正在润色，稍后自动上屏");
            new Thread(() -> {
                String out = DeepSeekClient.rewriteText(
                    getApplicationContext(), PRAISE_PROMPT, src, "");
                main.post(() -> {
                    if (seq != praiseSeq || !praiseMode) return;  // 已退出/过期，丢弃
                    if (out == null || out.trim().isEmpty()) {
                        rwTagSet("润色失败 · 原文保留");
                        toast("润色没成功：" + DeepSeekClient.lastStatus());
                        return;
                    }
                    // 直接上屏，绕过 commitText 的夸夸拦截（用 ic 而非 commitText）
                    InputConnection ic = getCurrentInputConnection();
                    if (ic != null) {
                        try { ic.setComposingText("", 0); ic.finishComposingText(); }
                        catch (Throwable ignored) {}
                        try { ic.setComposingText(out.trim(), 1); ic.finishComposingText(); }
                        catch (Throwable t) {
                            try { ic.commitText(out.trim(), 1); } catch (Throwable ignored) {}
                        }
                    }
                    praiseText.setLength(0);
                    praiseRefresh();
                    rwTagSet("夸夸框 · 已上屏，可继续打字");
                    toast("已上屏夸夸文案");
                });
            }, "casamila-praise").start();
        } catch (Throwable t) {
            toast("上屏失败，可重试下拉");
        }
    }

    private TextView rwMiniBtn(String t) {
        TextView b = new TextView(this);
        b.setText(t);
        b.setTextSize(13);
        b.setTextColor(C_SUB);
        b.setGravity(Gravity.CENTER);
        return b;
    }

    private void rwResetPaper() {
        if (rwPaper != null) { rwPaper.setTranslationY(0f); rwPaper.setAlpha(1f); }
    }

    /** 读输入框光标前的一段（到最近的换行/句末为界，最长 400 字），逐字扫描，不用正则。 */
    private String rwReadParagraph(int maxChars) {
        String s = contextBeforeCursor(maxChars);
        if (s == null) s = "";
        int cut = -1;
        for (int i = s.length() - 1; i >= 0; i--) {
            char c = s.charAt(i);
            if (c == '\n' || c == '。' || c == '！' || c == '？' || c == '；') { cut = i; break; }
        }
        String seg = cut >= 0 ? s.substring(cut + 1) : s;
        // 去掉首尾空白
        int a = 0, b = seg.length();
        while (a < b && Character.isWhitespace(seg.charAt(a))) a++;
        while (b > a && Character.isWhitespace(seg.charAt(b - 1))) b--;
        return seg.substring(a, b);
    }

    /** 唤醒面板：判断要不要锁定新原文（同一会话原文永远不变，避免越改越偏）。 */
    private void openRewrite() {
        // 先把未上屏的拼音收尾，避免组合态残留
        try { clearImeComposing(); } catch (Throwable ignored) {}
        composing.setLength(0);
        prefixLock = "";
        assocMode = false;

        String cur = rwReadParagraph(400);
        if (rwOriginal == null || rwOriginal.isEmpty()) {
            rwOriginal = cur; rwWakeCount = 1; rwLastOutput = "";
        } else if (cur.equals(rwOriginal) || (!rwLastOutput.isEmpty() && cur.equals(rwLastOutput))) {
            rwWakeCount++;                    // 同一会话：原文不动
        } else {
            rwOriginal = cur; rwWakeCount = 1; rwLastOutput = "";  // 用户写了新东西：换新底片
            rwModeIdx = new int[]{0, 0, 0, 0};
        }
        rwSrcLen = rwOriginal.length();
        rwText.setLength(0);
        rwText.append(rwOriginal);
        rewriteActive = true;
        rwSeq++;                              // 作废可能仍在途的改写请求

        // rewritePanel 已在 onCreateInputView 里建好并挂到 root（只建一次）。
        // 这里绝不 addView 重复挂载（同一 View 有两个父容器会抛异常）。
        if (rewritePanel == null) rewritePanel = buildRewritePanel();
        rwResetPaper();
        rewritePanel.setVisibility(View.VISIBLE);
        String[] titles = DeepSeekClient.rwTitles(this);
        for (int i = 0; i < 4; i++) if (rwModeBtns[i] != null) rwModeBtns[i].setText(titles[i]);
        rwRefreshText();
        rwTagSet("已上屏段落");
        rwLock.setText("原文锁定 · 第 " + rwWakeCount + " 次唤醒");
        for (int i = 0; i < 4; i++) rwSetModeSel(i, false);
        if (rewritePanel != null) rewritePanel.post(() -> { if (rwTextView != null) rwTextView.requestFocus(); });
        toast(cur.isEmpty() ? "输入框还没有文字，可先写一段再点 ⚡" : "段落框已就位 · 键盘仍可编辑");
    }

    /** 关闭面板；commit=true 时执行整段回填，false 直接收起（不改动输入框）。 */
    private void closeRewrite(boolean commit) {
        if (!rewriteActive) return;
        if (commit) rwDoCommit();
        rewriteActive = false;
        rwSeq++;
        rwResetPaper();
        if (rewritePanel != null) rewritePanel.setVisibility(View.GONE);
        composing.setLength(0);
        prefixLock = "";
        assocMode = false;
        candidates = new ArrayList<>();
        try { updateComposing(); } catch (Throwable ignored) {}
    }

    /** 手动把输入框当前文字指定为新原文（⟳）。 */
    private void rwSetNewOriginal() {
        // M6.10：夸夸框里没有「原文锁定」概念，⟳ 按钮在夸夸模式下不可用
        if (praiseMode) { toast("夸夸模式下不需要设置原文"); return; }
        try {
            String cur = rwReadParagraph(400);
            rwOriginal = cur; rwLastOutput = ""; rwWakeCount = 1;
            rwSrcLen = cur.length();
            rwText.setLength(0); rwText.append(cur);
            rwModeIdx = new int[]{0, 0, 0, 0};
            rwSeq++;
            rwRefreshText();
            rwTagSet("已上屏段落");
            rwLock.setText("原文锁定 · 新原文");
            for (int i = 0; i < 4; i++) rwSetModeSel(i, false);
            toast("已把输入框当前文字设为新原文");
        } catch (Throwable ignored) {}
    }

    /** 改写态：所有落字都改道进段落框文字缓冲（键盘编辑段落文字）。 */
    private void rwAppend(String s) {
        if (s == null || s.isEmpty()) return;
        try {
            rwText.append(s);
            rwRefreshText();
            rwTagSet("已人工编辑");
            rwLock.setText("原文仍锁定");
        } catch (Throwable ignored) {}
    }

    private void rwRefreshText() {
        if (rwTextView != null) {
            rwTextView.setText(rwText.length() == 0 ? "（空）" : rwText.toString());
        }
    }

    private void rwTagSet(String s) { if (rwTag != null) rwTag.setText(s); }

    private void rwSetModeSel(int idx, boolean on) {
        if (idx < 0 || idx >= 4 || rwModeBtns[idx] == null) return;
        rwModeBtns[idx].setBackground(roundBg(on ? MiraTheme.RW_BTN_ON : MiraTheme.RW_BTN_BG, dp(11)));
        rwModeBtns[idx].setTextColor(on ? MiraTheme.RW_BTN_ON_I : MiraTheme.RW_BTN_INK);
    }

    /**
     * 点两字按钮：始终以【锁定的原文】为源重新生成，原地替换段落框文字。
     * 2.9：改写(i=0)=把文字按资料改写；问答(i=1)=把这段文字当「问题」，按资料回答。
     * 两者都只带各自按钮的资料库，互不混用；结果都回填段落框，可下拉整段回填。
     */
    private void runRewriteMode(int i) {
        try {
            final boolean isAsk = (i == 1);   // 2.9：问答 = 资料问答，其余 = 改写
            if (rwOriginal == null || rwOriginal.isEmpty()) {
                toast(isAsk ? "先写下你的问题，再点问答" : "先在上屏段落里写点文字再改写");
                return;
            }
            if (DeepSeekClient.getKey(this).isEmpty()) {
                toast("还没填 DeepSeek Key · 到「米拉之家」App 设置里填一次即可");
                return;
            }
            if (!DeepSeekClient.isEnabled(this)) {
                toast("AI 已关闭 · 到「米拉之家」App 设置里开启");
                return;
            }
            final String[] titles = DeepSeekClient.rwTitles(this);
            final String prompt = DeepSeekClient.rwPrompts(this)[i];
            final String source = rwOriginal;           // 改写=原文；问答=用户的问题
            final String doc = DocBank.mergedFor(this, i);  // 2.2：该按钮自己的资料库（不含其他按钮）
            final int seq = ++rwSeq;
            for (int k = 0; k < 4; k++) rwSetModeSel(k, k == i);
            rwTagSet("AI · " + titles[i] + (isAsk ? " · 据资料回答中…" : " · 改写中…"));
            rwLock.setText(doc.isEmpty()
                    ? (isAsk ? "问题已锁定 · 无资料" : "原文仍锁定")
                    : (isAsk ? "问题已锁定 · 带资料" : "原文锁定 · 带资料"));
            toast(isAsk
                    ? (doc.isEmpty() ? "注意：这个按钮还没资料，AI 会提示你先上传" : "AI 正在据资料回答（约 1~2 秒）")
                    : "AI 正在改写（约 1~2 秒）");
            new Thread(() -> {
                String out = isAsk
                        ? DeepSeekClient.answerFromDoc(getApplicationContext(), prompt, source, doc)
                        : DeepSeekClient.rewriteText(getApplicationContext(), prompt, source, doc);
                main.post(() -> {
                    if (seq != rwSeq || !rewriteActive) return;   // 过期/已关闭，丢弃
                    if (out == null || out.isEmpty()) {
                        rwTagSet((isAsk ? "回答" : "改写") + "失败 · 保留原内容");
                        toast((isAsk ? "回答" : "改写") + "没成功：" + DeepSeekClient.lastStatus());
                        return;
                    }
                    rwText.setLength(0); rwText.append(out);
                    rwRefreshText();
                    rwModeIdx[i]++;
                    rwTagSet(isAsk
                            ? ("AI · " + titles[i] + " · 已回答 (" + rwModeIdx[i] + ")")
                            : ("AI · " + titles[i] + " · 第 " + rwModeIdx[i] + " 版"));
                });
            }, "casamila-rewrite").start();
        } catch (Throwable t) {
            toast("AI 处理异常，不影响打字");
        }
    }

    /** 下拉/点把手 → 把段落框最终文字整段回填输入框，面板消失。 */
    private void rwAccept() {
        if (praiseMode) { praiseAccept(); return; }
        try {
            if (!rewriteActive) return;
            closeRewrite(true);
            toast("已整段回填，可编辑或发送");
        } catch (Throwable t) {
            toast("回填失败，可重试下拉");
        }
    }

    /**
     * 整段回填：先删掉输入框里的原文，再一次性写入段落框最终文字。
     * 直接走 InputConnection（绕过改写态的 commitText 短路）；
     * 用 setComposingText→finishComposingText 成对落地，避免部分输入框把内容留下。
     */
    private void rwDoCommit() {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return;
        final String out = rwText.toString();
        try {
            int del = rwSrcLen;
            if (del > 0) {
                try { ic.deleteSurroundingText(del, 0); } catch (Throwable ignored) {}
            }
            // 关掉改写态标记，让下面的上屏走正常通道
            rewriteActive = false;
            ic.setComposingText(out, 1);
            ic.finishComposingText();
            rwLastOutput = out;
        } catch (Throwable t) {
            try { ic.commitText(out, 1); } catch (Throwable ignored) {}
            rwLastOutput = out;
        }
    }

    // =========================================================
    // AI检测提示 · 只提示不改写（与改写通道完全隔离）
    //   ① 工具条「险」→ 盖住键盘弹面板；输入框、段落框一个字都不动
    //   ② 三块内容：引擎怎么读这句 / AI检测点 / 对方可能怎么回
    //   ③ 右上「⌨ 返回键盘」切回；点预演条目才写进输入框（唯一动文字的动作）
    // 这里不读 rwText、不写 rwText、不走 rwDoCommit —— 因此不会出现
    // 「点完AI检测，一下拉把检查清单当正文发出去」那种事。
    // =========================================================

    private void hideProjectPanel() {
        if (captureImePanel != null) captureImePanel.hide();
        projectDisplay.hide();
        projectPickerVisible = false;
        projectBody = null;
        if (projectPanel != null) {
            projectPanel.setVisibility(View.GONE);
            projectPanel.removeAllViews();
        }
    }

    private void cancelProjectCapture() {
        projectCollectSeq++;
        projectCapture.cancel();
        projectImport.clear();
        projectCapturePackage = "";
        projectClipboardStatus = "采集尚未开始，请右滑空格选择项目后复制消息";
        projectClipboardWarning = "";
        projectClipChanged = false;
        hideProjectPanel();
    }

    private String captureProjectId() {
        return projectCapture.active(SystemClock.elapsedRealtime());
    }

    private boolean canShowProject() {
        return !projectDestroyed && isInputViewShown() && !passwordMode && !noLearnMode
                && "com.tencent.mm".equals(riskPkg());
    }

    /** Clipboard availability is retried without opening or restoring a panel. */
    private void scheduleProjectCollection() {
        if (projectDestroyed || captureProjectId().isEmpty()) return;
        final long epoch = ++projectCollectSeq;
        int[] delays = {0, 120, 350, 900};
        for (int delay : delays) {
            main.postDelayed(() -> {
                if (epoch != projectCollectSeq || projectDestroyed) return;
                checkProjectClipboard(projectClipChanged);
            }, delay);
        }
    }

    private boolean canRefreshProjectResults() {
        return !projectDestroyed && (captureImePanel == null || !captureImePanel.isShowing())
                && projectDisplay.canRefresh(isInputViewShown(), riskPkg(), passwordMode || noLearnMode);
    }

    private String projectCollectionPackage() {
        String current = riskPkg();
        // Closing the editor for WeChat's copy menu can temporarily remove EditorInfo.
        return current.isEmpty() ? projectCapturePackage : current;
    }

    private LinearLayout projectPage(String title) {
        hideProjectPanel();
        closeRiskPanel();
        closeImeDialog();
        collapseExpand();
        if (projectPanel == null) return new LinearLayout(this);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setBackgroundColor(C_CARD);
        col.setPadding(dp(10), dp(4), dp(10), dp(6));
        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView heading = new TextView(this);
        heading.setText(title);
        heading.setTextSize(14);
        heading.setTextColor(C_HI);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        heading.setSingleLine(true);
        heading.setEllipsize(TextUtils.TruncateAt.END);
        head.addView(heading, new LinearLayout.LayoutParams(0, dp(36), 1));
        TextView back = imeDlgBtn("返回键盘", C_HI);
        back.setOnClickListener(v -> hideProjectPanel());
        head.addView(back);
        col.addView(head);
        ScrollView scroll = new ScrollView(this);
        projectBody = new LinearLayout(this);
        projectBody.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(projectBody);
        col.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        projectPanel.addView(col, new FrameLayout.LayoutParams(-1, -1));
        projectPanel.setVisibility(View.VISIBLE);
        projectPanel.bringToFront();
        return projectBody;
    }

    private TextView projectText(LinearLayout body, String text, boolean heading) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(heading ? 14 : 13);
        view.setTextColor(heading ? C_HI : C_TEXT);
        view.setPadding(dp(2), dp(5), dp(2), dp(7));
        if (heading) view.setTypeface(Typeface.DEFAULT_BOLD);
        body.addView(view, new LinearLayout.LayoutParams(-1, -2));
        return view;
    }

    private void projectAction(LinearLayout body, String title, Runnable action) {
        TextView button = imeDlgBtn(title, C_HI);
        button.setSingleLine(false);
        button.setMinHeight(dp(40));
        button.setOnClickListener(v -> action.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(0, dp(3), 0, dp(3));
        body.addView(button, lp);
    }

    private void openProjectPicker() {
        if (!"com.tencent.mm".equals(riskPkg())) {
            toast("请在微信聊天输入框右滑空格，选择项目采集消息");
            return;
        }
        if (passwordMode || noLearnMode) { toast("此输入框不支持项目采集"); return; }
        LinearLayout body = projectPage("多人 · 选择工程项目");
        projectPickerVisible = true;
        projectText(body, "先选择工程。左滑空格启动悬浮球，点球展开「截图 / 截图完成」；完成后自动识别并保存到本工程，下滑空格查看分析结果。", false);
        try {
            for (ProjectStore.Project p : ProjectStore.list(this)) {
                projectAction(body, p.name, () -> armProjectCapture(p.id));
            }
        } catch (RuntimeException e) { projectText(body, "项目读取失败：" + e.getMessage(), false); }
        projectAction(body, "打开 App 新建 / 管理项目", () -> {
            cancelProjectCapture();
            Intent intent = new Intent(this, MainActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            intent.putExtra("open_projects", true);
            startActivity(intent);
        });
        if (!captureProjectId().isEmpty()) projectAction(body, "结束本次采集", this::cancelProjectCapture);
    }

    /** Read plain text only, without resolving clipboard URIs. */
    private ClipData projectClipboard() {
        try {
            ClipboardManager manager = clipMgr != null ? clipMgr
                    : (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            return manager == null ? null : manager.getPrimaryClip();
        } catch (RuntimeException e) { return null; }
    }

    private String projectClipText(ClipData clip) {
        if (clip == null || clip.getItemCount() == 0) return "";
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < clip.getItemCount(); i++) {
            CharSequence text = clip.getItemAt(i).getText();
            if (text == null && clip.getItemAt(i).getHtmlText() != null) {
                text = Html.fromHtml(clip.getItemAt(i).getHtmlText(), Html.FROM_HTML_MODE_COMPACT);
            }
            // A WeChat forwarding bundle/URI is not the conversation's text. Never analyze its token as a message.
            if (text == null) return "";
            if (out.length() > 0) out.append('\n');
            out.append(text);
            if (out.length() > ProjectStore.MAX_TEXT_CHARS) break;
        }
        return out.toString().trim();
    }

    private long projectClipStamp(ClipData clip) {
        return Build.VERSION.SDK_INT >= 26 && clip != null ? clip.getDescription().getTimestamp() : 0;
    }

    private void armProjectCapture(String id) {
        try {
            ProjectStore.Project p = ProjectStore.get(this, id);
            if (p == null) { toast("项目已删除，请重新选择"); openProjectPicker(); return; }
            boolean startNow = startCaptureAfterProjectSelection;
            startCaptureAfterProjectSelection = false;
            cancelProjectCapture();
            getSharedPreferences("casamila_project_capture", MODE_PRIVATE).edit().putString("last_project", id).apply();
            if (startNow) { startFloatingCapture(); return; }
            LinearLayout body = projectPage("已选择工程 · " + p.name);
            projectText(body, "左滑空格启动小悬浮球。点击球展开「截图 / 截图完成」；截图后可继续滚动聊天，再点截图。", false);
            projectText(body, "点击「截图完成」后自动识别、保存到本工程并分析。回到输入框，下滑空格查看结果。识别会去除顶部和底部操作区；「测」保持原功能。", false);
            projectAction(body, "启动悬浮截图", this::startFloatingCapture);
            projectAction(body, "查看分析结果", this::openCaptureResults);
            projectAction(body, "换一个工程", this::openProjectPicker);
        } catch (RuntimeException e) { toast("选择项目失败：" + e.getMessage()); }
    }

    private void showProjectWaiting() {
        String id = captureProjectId();
        if (id.isEmpty()) return;
        try {
            ProjectStore.Project p = ProjectStore.get(this, id);
            if (p == null) { cancelProjectCapture(); toast("项目已删除，请重新选择"); return; }
            LinearLayout body = projectPage("已选择 · " + p.name);
            projectText(body, "收起键盘，长按微信聊天消息 → 复制。新复制内容会自动保存到此项目并分析。点回聊天输入框后，左滑空格进入结果面板。", false);
            projectText(body, "结果不会自动弹出；「测」保留原来的内容检测功能。分析未结束时，左滑可查看进度或失败原因。", false);
            projectText(body, "本次采集 10 分钟有效；自动分析会把此项目的聊天和产品手册发送到已配置的 AI 接口。", false);
            projectAction(body, "收起键盘，去复制消息", () -> { hideProjectPanel(); requestHideSelf(0); });
            projectAction(body, "查看分析结果", this::openCaptureResults);
            projectAction(body, "换一个项目", this::openProjectPicker);
            projectAction(body, "结束采集", this::cancelProjectCapture);
        } catch (RuntimeException e) { toast("项目读取失败：" + e.getMessage()); }
    }

    /** Collection is independent of keyboard visibility; only an explicitly opened result view refreshes. */
    private boolean checkProjectClipboard(boolean changed) {
        String pkg = projectCollectionPackage();
        if (!projectDisplay.canCollect(projectDestroyed, pkg, passwordMode || noLearnMode, projectPickerVisible)
                || projectImport.busy()) return false;
        String id = captureProjectId();
        if (id.isEmpty()) return false;
        ClipData clip = projectClipboard();
        if (clip == null) {
            setProjectClipboardState("暂未能读取剪贴板。请复制文字后回到微信输入框，再左滑空格重试读取。", true);
            return false;
        }
        String text = projectClipText(clip);
        long stamp = projectClipStamp(clip);
        if (text.isEmpty()) {
            setProjectClipboardState("当前复制内容没有可读取的文字，可能是微信的转发数据、图片或文件。"
                    + "请尝试长按单条文字消息后点「复制」；多条一起分析时，需先整理为可复制的文字。", true);
            return false;
        }
        if (!projectCapture.offer(pkg, text, stamp, changed, SystemClock.elapsedRealtime())) {
            setProjectClipboardState("尚未检测到选项目之后的新复制文字。若使用微信多选复制，请尝试长按单条文字消息后点「复制」；"
                    + "多选复制可能只有微信内部转发内容。再点回输入框左滑查看。", false);
            return false;
        }
        projectClipChanged = false;
        projectClipboardWarning = "";
        startProjectImport(id, text, stamp, false);
        return true;
    }

    private void setProjectClipboardState(String status, boolean warning) {
        String nextWarning = warning ? status : "";
        boolean changed = !status.equals(projectClipboardStatus) || !nextWarning.equals(projectClipboardWarning);
        projectClipboardStatus = status;
        projectClipboardWarning = nextWarning;
        if (changed) refreshOpenProjectResults();
    }

    private void startProjectImport(String id, String text, long stamp, boolean retry) {
        if (projectImport.busy()) return;
        boolean validTarget = id.equals(captureProjectId())
                || (retry && id.equals(projectImport.projectId()) && projectImport.hasContent());
        if (!validTarget) { toast("本次采集已失效，请右滑空格重新选择项目"); return; }
        try {
            if (ProjectStore.get(this, id) == null) { cancelProjectCapture(); toast("项目已删除，请重新选择"); return; }
        } catch (RuntimeException e) { toast("项目读取失败：" + e.getMessage()); return; }
        final long token = projectImport.begin(id, text, stamp);
        if (token == 0) return;
        projectCapture.consumed(text, stamp);
        if (text.length() > ProjectStore.MAX_TEXT_CHARS) {
            projectImport.complete(token, "", "文字超过单条 20000 字限制，请分段复制。原文尚未保存。", false);
            refreshOpenProjectResults();
            return;
        }
        projectClipboardStatus = "已读取新复制内容，正在保存并分析";
        refreshOpenProjectResults();
        final Context app = getApplicationContext();
        new Thread(() -> {
            ProjectStore.Entry entry = null;
            boolean duplicate = false;
            String failure = "";
            try {
                entry = ProjectStore.addChat(app, id, text);
                duplicate = entry.duplicate;
                if (retry || !entry.duplicate || !"done".equals(entry.status)) ProjectAnalyzer.analyze(app, id, entry.id);
            } catch (RuntimeException e) {
                failure = e.getMessage() == null ? "保存或分析失败" : e.getMessage();
            }
            final String entryId = entry == null ? "" : entry.id;
            final boolean wasDuplicate = duplicate;
            final String err = failure;
            main.post(() -> {
                if (projectDestroyed || !projectImport.complete(token, entryId, err, wasDuplicate)) return;
                projectClipboardStatus = "本次分析已结束，可左滑空格查看结果或失败原因";
                refreshOpenProjectResults();
                scheduleProjectCollection();
            });
        }, "casamila-project-analysis").start();
    }

    private void showProjectAnalysis() {
        if (!canRefreshProjectResults() || !projectImport.hasContent()) return;
        String id = projectImport.projectId();
        try {
            ProjectStore.Project p = ProjectStore.get(this, id);
            if (p == null) { cancelProjectCapture(); toast("项目已删除，请重新选择"); return; }
            LinearLayout body = projectPage("项目分析 · " + p.name);
            projectDisplay.open();
            if (!projectClipboardWarning.isEmpty()) projectText(body,
                    "最近复制内容尚未导入：" + projectClipboardWarning + "\n下面保留的是此前读取内容的分析。", false);
            if (projectImport.busy()) {
                projectText(body, "正在自动保存并分析…", true);
                projectText(body, "可返回键盘继续输入。暂时收起键盘不会丢失分析；点回输入框后左滑空格可再查看。", false);
            } else {
                ProjectStore.Entry entry = projectImport.hasRecord()
                        ? ProjectStore.getEntry(this, id, projectImport.entryId()) : null;
                if (entry != null) {
                    projectText(body, projectImport.duplicate() ? "相同原文已在本项目，未重复保存" : "聊天原文已自动保存到此项目", true);
                    if (!entry.analysis.isEmpty()) projectText(body, entry.analysis, false);
                    if (!entry.error.isEmpty()) projectText(body,
                            "stale".equals(entry.status) ? "分析待更新：" + entry.error : "分析未完成：" + entry.error, false);
                    if (!"done".equals(entry.status) && entry.error.isEmpty() && entry.analysis.isEmpty())
                        projectText(body, "暂未得到分析结果，可以重试。", false);
                } else {
                    projectText(body, projectImport.hasRecord() ? "此聊天记录已被删除，请复制新的聊天消息。"
                            : "自动导入未完成：" + projectImport.error(), false);
                }
                if (!projectImport.error().isEmpty() && entry != null) projectText(body, projectImport.error(), false);
                if ((!projectImport.hasRecord() || entry != null)
                        && projectImport.text().length() <= ProjectStore.MAX_TEXT_CHARS) {
                    projectAction(body, entry != null && "done".equals(entry.status) ? "重新分析" : "重试分析",
                            () -> startProjectImport(id, projectImport.text(), projectImport.stamp(), true));
                }
            }
            String original = projectImport.text();
            if (!original.isEmpty()) {
                TextView source = projectText(body, "原文 · " + original.length() + " 字\n"
                        + (original.length() > 500 ? original.substring(0, 500) + "…" : original), false);
                if (original.length() > 500) {
                    TextView expand = imeDlgBtn("展开完整原文", C_HI);
                    final boolean[] expanded = {false};
                    expand.setOnClickListener(v -> {
                        expanded[0] = !expanded[0];
                        source.setText(expanded[0] ? original : original.substring(0, 500) + "…");
                        expand.setText(expanded[0] ? "收起原文" : "展开完整原文");
                    });
                    body.addView(expand);
                }
            }
            if (captureProjectId().isEmpty()) projectText(body, "本次采集已到期；已有结果仍可查看，右滑空格可重新选择项目继续采集。", false);
            projectAction(body, "继续复制下一条消息", () -> { hideProjectPanel(); requestHideSelf(0); });
            projectAction(body, "换一个项目", this::openProjectPicker);
            projectAction(body, "结束采集", this::cancelProjectCapture);
        } catch (RuntimeException e) { toast("分析记录读取失败：" + e.getMessage()); }
    }

    private void startFloatingCapture() {
        if (!canShowProject()) { toast("请在微信聊天输入框左滑空格启动截图"); return; }
        String id = resultProjectId();
        try {
            if (id.isEmpty() || ProjectStore.get(this, id) == null) {
                startCaptureAfterProjectSelection = true;
                toast("先选择工程，截图文字和分析将保存到这个工程");
                openProjectPicker();
                return;
            }
            cancelProjectCapture();
            LinearLayout body = projectPage("正在启动截图 · " + ProjectStore.get(this, id).name);
            projectText(body, "正在打开系统授权页。悬浮球真正显示后才会返回微信；如果没有跳转，请点下方重试。", false);
            projectText(body, "也可从桌面打开米拉之家 → 多人 → 工程 → 查看截图分析 → 开始新一轮截图。", false);
            projectAction(body, "重新打开截图授权", this::startFloatingCapture);
            Intent intent = new Intent(this, ChatCaptureActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            intent.putExtra("project_id", id);
            startActivity(intent);
        } catch (RuntimeException e) { toast("悬浮截图启动失败：" + e.getMessage()); }
    }

    private void openCaptureResults() {
        if (!canShowProject()) { toast("请在微信聊天输入框下滑空格查看截图分析"); return; }
        String id = resultProjectId();
        hideProjectPanel();
        closeRiskPanel();
        closeImeDialog();
        collapseExpand();
        if (captureImePanel == null) { toast("结果面板尚未就绪，请收起键盘后重新打开"); return; }
        captureImePanel.open(id);
    }

    private String resultProjectId() {
        String id = captureProjectId();
        if (!id.isEmpty()) return id;
        if (!projectImport.projectId().isEmpty()) return projectImport.projectId();
        return getSharedPreferences("casamila_project_capture", MODE_PRIVATE).getString("last_project", "");
    }

    /** Restore the latest stored report after an IME process restart, without activating collection or calling AI. */
    private void restoreLastProjectAnalysis() {
        String id = resultProjectId();
        if (id.isEmpty() || projectImport.hasContent()) return;
        try {
            for (ProjectStore.Entry entry : ProjectStore.listEntries(this, id)) {
                if (!ProjectStore.CHAT.equals(entry.kind)) continue;
                long token = projectImport.begin(id, entry.text, 0);
                if (token != 0) projectImport.complete(token, entry.id, "", false);
                return;
            }
        } catch (RuntimeException e) { projectClipboardStatus = "分析记录读取失败：" + e.getMessage(); }
    }

    private void refreshOpenProjectResults() {
        if (!canRefreshProjectResults()) return;
        if (projectImport.hasContent()) { showProjectAnalysis(); return; }
        String id = resultProjectId();
        ProjectStore.Project project = null;
        try { if (!id.isEmpty()) project = ProjectStore.get(this, id); }
        catch (RuntimeException e) { projectClipboardStatus = "项目读取失败：" + e.getMessage(); }
        LinearLayout body = projectPage(project == null ? "项目分析 · 采集状态" : "项目分析 · " + project.name);
        projectDisplay.open();
        if (id.isEmpty()) projectText(body, "尚未选择项目。请先右滑空格选择项目，再复制微信聊天文字。", true);
        else if (project == null) projectText(body, "上次选择的项目已不存在，请右滑空格重新选择。", true);
        else {
            projectText(body, "尚无本次分析结果", true);
            projectText(body, projectClipboardStatus, false);
            if (captureProjectId().isEmpty()) projectText(body, "采集会话尚未开始或已结束，请右滑空格重新选择项目后复制。", false);
        }
        projectAction(body, "重新读取复制内容", () -> {
            checkProjectClipboard(projectClipChanged);
            refreshOpenProjectResults();
            scheduleProjectCollection();
        });
        projectAction(body, "右滑选项目 / 开始采集", this::openProjectPicker);
        projectAction(body, "结束采集", this::cancelProjectCapture);
    }

    private void toggleRiskPanel() {
        hideProjectPanel();
        if (riskPanel == null) return;
        if (riskPanel.getVisibility() == View.VISIBLE) closeRiskPanel();
        else openRiskPanel();
    }

    private void closeRiskPanel() {
        riskSeq++;
        riskBody = null;
        riskHeadTitle = null;
        if (riskPanel == null) return;
        if (riskPanel.getVisibility() != View.VISIBLE) return;
        riskPanel.animate().cancel();
        riskPanel.setAlpha(1f);
        riskPanel.setVisibility(View.GONE);
        riskPanel.removeAllViews();
    }

    /** 面板判的是哪句话：改写态用锁定原文，否则取光标前最后一行。 */
    private String riskSourceText() {
        try {
            if (rewriteActive && rwOriginal != null && !rwOriginal.trim().isEmpty()) {
                return rwOriginal.trim();
            }
        } catch (Throwable ignored) {}
        try {
            InputConnection ic = getCurrentInputConnection();
            if (ic != null) {
                CharSequence before = ic.getTextBeforeCursor(600, 0);
                String raw = before == null ? "" : before.toString();
                int nl = raw.lastIndexOf('\n');
                if (nl >= 0) raw = raw.substring(nl + 1);
                return raw.trim();
            }
        } catch (Throwable ignored) {}
        return "";
    }

    private String riskPkg() {
        try {
            EditorInfo ei = getCurrentInputEditorInfo();
            if (ei != null && ei.packageName != null) return ei.packageName.toString();
        } catch (Throwable ignored) {}
        return "";
    }

    private void openRiskPanel() {
        if (riskPanel == null) return;
        final String text = riskSourceText();
        if (text.isEmpty()) {
            toast("先在输入框打一句话，再点这里看提示");
            return;
        }
        final long seq = ++riskSeq;
        final Context app = getApplicationContext();

        riskPanel.removeAllViews();
        riskPanel.setAlpha(0f);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setBackgroundColor(C_CARD);

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(dp(12), 0, dp(8), 0);

        riskHeadTitle = new TextView(this);
        riskHeadTitle.setText("AI检测");
        riskHeadTitle.setTextSize(13);
        riskHeadTitle.setTypeface(Typeface.DEFAULT_BOLD);
        riskHeadTitle.setTextColor(C_HI);
        head.addView(riskHeadTitle, new LinearLayout.LayoutParams(0, dp(32), 1f));

        TextView back = new TextView(this);
        back.setText("⌨ 返回键盘");
        back.setTextSize(12);
        back.setTextColor(C_ON_ACCENT);
        back.setGravity(Gravity.CENTER);
        back.setBackground(roundBg(C_ACCENT, dp(11)));
        back.setPadding(dp(10), 0, dp(10), 0);
        back.setOnClickListener(v -> closeRiskPanel());
        head.addView(back, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(24)));
        col.addView(head, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(34)));

        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        riskBody = new LinearLayout(this);
        riskBody.setOrientation(LinearLayout.VERTICAL);
        riskBody.setPadding(dp(12), 0, dp(12), dp(8));
        sv.addView(riskBody, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        col.addView(sv, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        riskPanel.addView(col, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        riskPanel.setVisibility(View.VISIBLE);
        riskPanel.animate().alpha(1f).setDuration(120).start();

        // ---- 即时部分（本地，不等网络）----
        // M2.6：提高对比度——正文用深墨 C_TEXT、强调用 C_HI，不再用偏灰的 C_SUB。
        rkQuote(text);
        String[] intents = LocalPredictor.intentsOf(text);
        if (intents.length > 0) rkRow("读作", rkJoin(intents, " · "), C_TEXT);

        String[] risks = LocalPredictor.risksOf(text);
        riskHeadTitle.setText(risks.length > 0 ? ("AI检测 · " + risks.length + " 处") : "AI检测");
        LinearLayout riskBox = rkSection("AI检测 · 本地规则");
        if (risks.length == 0) rkFill(riskBox, new String[]{ "没发现明显问题" }, C_TEXT);
        else rkFill(riskBox, risks, C_HI);

        // ---- 预演（本地引擎，后台算）—— M2.6：只读罗列，不上屏 ----
        LinearLayout pvBox = rkSection("对方可能说：");
        rkFill(pvBox, new String[]{ "计算中…" }, C_TEXT);

        new Thread(() -> {
            String[] items = null;
            String err = null;
            try {
                String id = ChatLibrary.activeId(app);
                if (ChatLibrary.isAuto(app)) {
                    String r = ChatLibrary.resolve(app, riskPkg(), text);
                    if (r != null && !r.isEmpty()) id = r;
                }
                items = ChatLibrary.localPredict(app, id, text);
            } catch (Throwable t) {
                err = t.getClass().getSimpleName();
            }
            final String[] fi = items;
            final String fe = err;
            main.post(() -> {
                if (seq != riskSeq || riskBody == null) return;
                rkFillPredict(pvBox, fi, fe);
            });
        }, "casamila-risk-pv").start();
        // M2.6：删除原「AI 检查」整块（含提示词调用与网络等待）。
    }

    private void rkQuote(String text) {
        if (riskBody == null) return;
        TextView t = new TextView(this);
        t.setText("原文  " + text);
        t.setTextSize(12);
        t.setTextColor(C_TEXT);   // M2.6：深墨字，浅底上更清晰
        t.setMaxLines(2);
        t.setEllipsize(TextUtils.TruncateAt.END);
        t.setPadding(0, dp(2), 0, dp(4));
        riskBody.addView(t);
    }

    private void rkRow(String label, String value, int color) {
        if (riskBody == null) return;
        TextView t = new TextView(this);
        t.setText(label + "  " + value);
        t.setTextSize(12);
        t.setTextColor(color);
        t.setPadding(0, 0, 0, dp(4));
        riskBody.addView(t);
    }

    /** 小标题 + 返回可填充的内容容器 */
    private LinearLayout rkSection(String title) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        if (riskBody == null) return box;
        TextView h = new TextView(this);
        h.setText(title);
        h.setTextSize(12);
        h.setTextColor(C_HI);     // M2.6：小标题用深赭橙，和浅米底拉开对比
        h.setTypeface(Typeface.DEFAULT_BOLD);
        h.setPadding(0, dp(6), 0, dp(3));
        riskBody.addView(h);
        riskBody.addView(box, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        return box;
    }

    private void rkFill(LinearLayout box, String[] lines, int color) {
        if (box == null) return;
        box.removeAllViews();
        for (String s : lines) {
            TextView t = new TextView(this);
            t.setText("· " + s);
            t.setTextSize(12);
            t.setTextColor(color);
            t.setPadding(dp(2), dp(1), 0, dp(1));
            box.addView(t);
        }
    }

    /** M2.6：对方可能说——只读罗列，点它不上屏、不改输入框。 */
    private void rkFillPredict(LinearLayout box, String[] items, String err) {
        if (box == null) return;
        box.removeAllViews();
        if (items == null || items.length == 0) {
            rkFill(box, new String[]{
                    err == null ? "这次没算出来，换个说法再试" : ("算失败：" + err)
            }, C_TEXT);
            return;
        }
        for (String raw : items) {
            if (raw == null || raw.isEmpty()) continue;
            String type = "";
            String body = raw;
            int cut = raw.indexOf('：');
            if (cut < 0) cut = raw.indexOf(':');
            if (cut > 0 && cut <= 6) {
                type = raw.substring(0, cut);
                body = raw.substring(cut + 1);
            }
            final String send = body.trim();
            if (send.isEmpty()) continue;

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBackground(roundBg(C_BG, dp(8)));
            row.setPadding(dp(8), dp(5), dp(8), dp(5));

            if (!type.isEmpty()) {
                TextView tag = new TextView(this);
                tag.setText(type);
                tag.setTextSize(11);
                tag.setTextColor(C_ON_ACCENT);
                tag.setGravity(Gravity.CENTER);
                tag.setBackground(roundBg(C_ACCENT, dp(8)));
                tag.setPadding(dp(6), dp(1), dp(6), dp(1));
                row.addView(tag);
            }

            TextView tv = new TextView(this);
            tv.setText(send);
            tv.setTextSize(13);
            tv.setTextColor(C_TEXT);   // M2.6：深墨字，浅底上清晰（原来是近白字）
            tv.setPadding(dp(6), 0, 0, 0);
            row.addView(tv, new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            // M2.6：删除原点击上屏逻辑——这里只展示对方可能说，绝不动输入框。

            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, dp(2), 0, dp(2));
            box.addView(row, lp);
        }
    }

    private String rkJoin(String[] a, String sep) {
        StringBuilder sb = new StringBuilder();
        for (String s : a) {
            if (sb.length() > 0) sb.append(sep);
            sb.append(s);
        }
        return sb.toString();
    }

    /** ⚙ 跳到「米拉之家」App 设置页，自定义三个按钮（改写 / 问答 / AI检测）的标题与提示词。 */
    private void rwOpenConfig() {
        try {
            Intent it = new Intent(this, MainActivity.class);
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            it.putExtra("open_rewrite_cfg", true);
            startActivity(it);
        } catch (Throwable t) {
            toast("请打开「米拉之家」App 的「AI 改写」设置");
        }
    }

    /** 打开词库管理（在 App 主界面导入） */
    private void openDictManager() {
        try {
            android.content.Intent i = new android.content.Intent(this, MainActivity.class);
            i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                | android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP);
            i.putExtra("open_dict", true);
            startActivity(i);
        } catch (Throwable t) {
            toast("请打开「米拉之家」App 的「词库」页");
        }
    }

    // =========================================================
    // 控件工厂
    // =========================================================
    private TextView baseKey(String text, int bg, int fg, float sp) {
        TextView b = new TextView(this);
        b.setText(text);
        b.setTextColor(fg);
        b.setTextSize(sp);
        b.setGravity(Gravity.CENTER);
        // M6.13：键盘按键一律用高迪曲线外衣；文字作为形状种子，键键不同且稳定
        b.setBackground(gaudiBg(bg, text));
        return b;
    }

    private TextView funcKey(String text) {
        return baseKey(text, C_FUNC, C_TEXT, 15);
    }

    private LinearLayout keyboard() {
        LinearLayout kb = new LinearLayout(this);
        kb.setOrientation(LinearLayout.VERTICAL);
        kb.setBackgroundColor(C_BG);
        kb.setPadding(dp(3), dp(3), dp(3), dp(3));
        return kb;
    }

    private LinearLayout.LayoutParams rowLp() {
        return new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
    }

    /** 2.7：所有键盘的空格键统一只显示「上划AI，长按语音」，
     *  不再出现旧键名，也不再用波浪线或间隔点之类符号；形状种子用同一串文字，保持稳定。 */
    private TextView spaceKeyLabeled() {
        final boolean wechat = "com.tencent.mm".equals(riskPkg());
        final String label = wechat ? "左滑截图 · 下滑结果\n上划AI · 长按语音" : "上划AI，长按语音";
        TextView b = baseKey(label, C_KEY, C_TEXT, 12);
        b.setText(label);
        b.setTextSize(wechat ? 9.5f : 11.5f);
        b.setContentDescription(label);
        b.setSingleLine(!wechat);
        b.setMaxLines(wechat ? 2 : 1);
        return b;
    }

    private void addWeight(LinearLayout row, View v, float weight, String tag) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.MATCH_PARENT, weight);
        p.setMargins(dp(3), dp(4), dp(3), dp(4));
        row.addView(v, p);
    }

    private void addFixed(LinearLayout row, View v, int widthDp) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
            dp(widthDp), LinearLayout.LayoutParams.MATCH_PARENT);
        p.setMargins(dp(3), dp(4), dp(3), dp(4));
        row.addView(v, p);
    }

    /**
     * M6.14 高迪有机曲线键帽背景（有凹有凸 + 热点关联 + 会话微变）。
     * - 只负责「画外衣」：Drawable 的 bounds 由 View 决定，不改 View 尺寸/布局参数，
     *   所以点击热区（keyRects / LinearLayout 分配区）完全不变。
     * - 骨架由键名 hash 决定（每个键不同、稳定）；会话种子只做轻微扰动，
     *   每次键盘重新弹出换一批凹凸组合，切面板/切中英时不换（同一会话保持稳定）。
     * - 热点关联：手指落点偏向哪边，那条边就向外凸一点迎向手指、对边相应内凹，
     *   打得越多越明显（log 压缩封顶）；只字母键有热点数据，其余键不受影响。
     * - 整体先内缩一圈再起伏，保证「外凸」也留在 bounds 内，不被相邻键裁成直线。
     * - 每次 draw 按当前 bounds 实算，键盘缩放 / letterWeight 权重变化都能跟着变。
     * - 异常降级为原来的圆角矩形，绝不拖垮输入。
     */
    private static class GaudiKeyDrawable extends android.graphics.drawable.Drawable {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float[] r = new float[12];     // 键名骨架（稳定）
        private final float[] disp = new float[4];   // 四边中点位移：>0 内凹 / <0 外凸

        GaudiKeyDrawable(int bgColor, String seed, long sessionSeed) {
            fill.setStyle(Paint.Style.FILL);
            fill.setColor(bgColor);
            line.setStyle(Paint.Style.STROKE);
            line.setStrokeWidth(1.5f);
            line.setColor(C_STROKE);
            // FNV-1a 64 位散列：把键名变成稳定骨架种子
            long h = 1469598103934665603L;
            String s = (seed == null || seed.isEmpty()) ? "key" : seed;
            for (int i = 0; i < s.length(); i++) {
                h ^= s.charAt(i);
                h *= 1099511628211L;
            }
            java.util.Random rand = new java.util.Random(h);
            for (int i = 0; i < r.length; i++) r[i] = rand.nextFloat() * 2f - 1f;

            // 会话扰动：同一会话固定，重新弹出时轻微换一批凹凸方向
            java.util.Random srand = new java.util.Random(h ^ (sessionSeed * 1099511628211L));
            float[] sess = new float[4];
            for (int i = 0; i < 4; i++) sess[i] = srand.nextFloat() * 2f - 1f;

            // 热点关联：偏向哪边哪边外凸、对边内凹；次数用 log 压缩，40 次封顶
            float hx = 0f, hy = 0f, strength = 0f;
            try {
                double[] off = TouchModel.offsetOf(s);
                hx = clampD(off[0], -1.0, 1.0);
                hy = clampD(off[1], -1.0, 1.0);
                long cnt = TouchModel.countOf(s);
                strength = cnt <= 0 ? 0f : (float) (Math.log(1 + cnt) / Math.log(41.0));
                if (strength > 1f) strength = 1f;
            } catch (Throwable ignored) {}

            // 合成：骨架 0.55 + 会话 0.30 + 热点 0.45×强度；正值内凹、负值外凸
            disp[0] = clampD(r[0] * 0.55f + sess[0] * 0.30f + hy * strength * 0.45f, -1, 1); // 上
            disp[1] = clampD(r[1] * 0.55f + sess[1] * 0.30f - hx * strength * 0.45f, -1, 1); // 右
            disp[2] = clampD(r[2] * 0.55f + sess[2] * 0.30f - hy * strength * 0.45f, -1, 1); // 下
            disp[3] = clampD(r[3] * 0.55f + sess[3] * 0.30f + hx * strength * 0.45f, -1, 1); // 左
        }

        private static float clampD(double v, double lo, double hi) {
            return (float) Math.max(lo, Math.min(hi, v));
        }

        @Override
        public void draw(Canvas c) {
            Rect b = getBounds();
            float w = b.width(), h = b.height();
            if (w < 8 || h < 8) return;
            try {
                float m0 = Math.min(w, h);
                float amp = m0 * 0.075f;      // 单边最大起伏
                float pad = amp + 1.2f;       // 整体内缩，给外凸留空间（不被相邻键裁掉）
                float l = b.left + pad, t = b.top + pad, rr = b.right - pad, bm = b.bottom - pad;
                float W = rr - l, H = bm - t, m = Math.min(W, H);
                if (m < 6) return;
                float rTL = m * (0.14f + Math.abs(r[4]) * 0.16f);
                float rTR = m * (0.14f + Math.abs(r[5]) * 0.16f);
                float rBR = m * (0.14f + Math.abs(r[6]) * 0.16f);
                float rBL = m * (0.14f + Math.abs(r[7]) * 0.16f);
                // 四边中点位移：正 → 控制点往内（凹）；负 → 往外（凸）
                float topDip = disp[0] * amp, rightDip = disp[1] * amp;
                float botDip = disp[2] * amp, leftDip = disp[3] * amp;

                Path p = new Path();
                p.moveTo(l + rTL, t);
                p.cubicTo(l + W * 0.34f, t + topDip, rr - W * 0.34f, t + topDip, rr - rTR, t);
                p.quadTo(rr, t, rr, t + rTR);
                p.cubicTo(rr - rightDip, t + H * 0.34f, rr - rightDip, bm - H * 0.34f, rr, bm - rBR);
                p.quadTo(rr, bm, rr - rBR, bm);
                p.cubicTo(rr - W * 0.34f, bm - botDip, l + W * 0.34f, bm - botDip, l + rBL, bm);
                p.quadTo(l, bm, l, bm - rBL);
                p.cubicTo(l + leftDip, bm - H * 0.34f, l + leftDip, t + H * 0.34f, l, t + rTL);
                p.quadTo(l, t, l + rTL, t);
                p.close();

                c.drawPath(p, fill);
                c.drawPath(p, line);
            } catch (Throwable ignored) {
                android.graphics.RectF rf = new android.graphics.RectF(
                        b.left + 1, b.top + 1, b.right - 1, b.bottom - 1);
                float rad = Math.min(rf.width(), rf.height()) * 0.18f;
                c.drawRoundRect(rf, rad, rad, fill);
                c.drawRoundRect(rf, rad, rad, line);
            }
        }

        @Override public void setAlpha(int a) { fill.setAlpha(a); line.setAlpha(a); }
        @Override public void setColorFilter(android.graphics.ColorFilter cf) {
            fill.setColorFilter(cf); line.setColorFilter(cf);
        }
        @Override public int getOpacity() { return android.graphics.PixelFormat.TRANSLUCENT; }
    }

    /** M6.14：按键背景统一入口；sessionSeed 决定本轮凹凸组合；异常降级为原圆角矩形 */
    private android.graphics.drawable.Drawable gaudiBg(int bg, String seed) {
        try { return new GaudiKeyDrawable(bg, seed, gaudiSessionSeed); }
        catch (Throwable t) { return roundBg(bg, dp(7)); }
    }

    private GradientDrawable roundBg(int color, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(radius);
        d.setStroke(1, C_STROKE);
        return d;
    }

    private int dp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
            getResources().getDisplayMetrics());
    }

    private void toast(String s) {
        try { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); } catch (Throwable ignored) {}
    }

    // =========================================================
    // 词库：加载失败自动重试
    // =========================================================
    private long lastDictRetryAt = 0;

    /**
     * 词库没就绪就再试一次（8 秒内不重复）。
     * 输入法进程可能被系统在低内存时回收重建，词库是进程内的静态表，需要重新装一次；
     * 之前只加载一次，一旦失败就永远是「只有字母」，用户看到的就是中文输入法坏了。
     */
    private void ensureDict() {
        if (PinyinEngine.loaded) return;
        long now = System.currentTimeMillis();
        if (now - lastDictRetryAt < 8000) return;
        lastDictRetryAt = now;
        klog("词库重试加载");
        new Thread(() -> {
            try { PinyinEngine.load(getApplicationContext()); } catch (Throwable ignored) {}
            main.post(this::updateComposing);
        }, "casamila-dict-retry").start();
    }

    // =========================================================
    // 生命周期
    // =========================================================
    @Override
    public void onStartInput(EditorInfo attribute, boolean restarting) {
        super.onStartInput(attribute, restarting);
        hideProjectPanel();
        if (attribute != null && attribute.packageName != null
                && !"com.tencent.mm".equals(attribute.packageName)) cancelProjectCapture();
        // M6.0：换输入框 / 换 App 时收起改写面板（不回填），原文锁定不跨场景残留
        try { if (rewriteActive) closeRewrite(false); } catch (Throwable ignored) {}
        if (phraseEditing) stopPhraseEdit();   // 2.8：录入态不跨输入框残留
        closeImeDialog();                      // 2.8：内联确认卡片不跨输入框残留
        composing.setLength(0);
        imeComposingActive = false;   // 组合态属于上一个输入框，不要继承
        nineLastKey = "";
        assocMode = false;
        passwordMode = false;
        noLearnMode = false;
        imeAction = EditorInfo.IME_ACTION_UNSPECIFIED;
        if (attribute != null) {
            int cls = attribute.inputType & EditorInfo.TYPE_MASK_CLASS;
            int variation = attribute.inputType & EditorInfo.TYPE_MASK_VARIATION;
            passwordMode = cls == EditorInfo.TYPE_CLASS_TEXT
                && (variation == EditorInfo.TYPE_TEXT_VARIATION_PASSWORD
                 || variation == EditorInfo.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                 || variation == EditorInfo.TYPE_TEXT_VARIATION_WEB_PASSWORD)
                || (cls == EditorInfo.TYPE_CLASS_NUMBER && variation == EditorInfo.TYPE_NUMBER_VARIATION_PASSWORD);
            // 无痕 / 明确要求「不个性化学习」的输入框：不学习、不做热区改键
            noLearnMode = (attribute.imeOptions
                    & EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0;
            if (passwordMode || noLearnMode) cancelProjectCapture();
            imeAction = attribute.imeOptions & EditorInfo.IME_MASK_ACTION;
        }
        lastDeletedKey = "";
        lastDeletedPos = null;
        renderKeyboardSafe();
        updateComposing();
        consumeVoiceResult();
    }

    @Override
    public void onStartInputView(EditorInfo info, boolean restarting) {
        super.onStartInputView(info, restarting);
        /* M6.14：每次键盘重新弹出 / 换输入框，换一批键帽凹凸组合（轻微换形）。
         * 切面板、切中英走 setPanel/setLayout，不经过这里，所以形状在同一会话内稳定。 */
        try {
            gaudiSessionSeed = System.nanoTime() ^ (System.currentTimeMillis() << 16);
            if (gaudiSessionSeed == 0) gaudiSessionSeed = 1L;
            renderKeyboardSafe();
        } catch (Throwable ignored) {}
        /* M6.3：主题在设置页切换后，键盘下次弹出即换色（输入框切换时重建是安全的） */
        try {
            MiraTheme.applyTheme(getApplicationContext());
            if (refreshTheme()) { setInputView(onCreateInputView()); }
        } catch (Throwable ignored) {}
        if (info != null && info.imeOptions != 0) {
            int a = info.imeOptions & EditorInfo.IME_MASK_ACTION;
            if (a != imeAction) { imeAction = a; renderKeyboardSafe(); }
        }
        prefixLock = "";    // 换输入框不继承上一个词的首字
        closeRiskPanel();   // 换输入框：AI检测提示不跨场景残留
        updateComposing();
        consumeVoiceResult();
        checkClipboard();   // 切到输入框时，看看剪贴板有没有刚复制的内容
        scheduleProjectCollection();
        prewarmVoice();     // 后台预热语音模型：首次按住空格说话不用干等 2~3 秒
    }

    /** 只预热一次；失败不打扰用户（真正用时还会再尝试并给提示） */
    private void prewarmVoice() {
        if (voicePrewarmed) return;
        voicePrewarmed = true;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return;
        new Thread(() -> {
            try { AsrEngine.init(getApplicationContext()); } catch (Throwable ignored) {}
        }, "casamila-prewarm").start();
    }

    @Override
    public boolean onEvaluateFullscreenMode() { return false; }

    @Override
    public boolean onEvaluateInputViewShown() { return true; }

    @Override
    public void onWindowShown() {
        super.onWindowShown();
        scheduleProjectCollection();
    }

    @Override
    public void onFinishInputView(boolean finishingInput) {
        hideProjectPanel();
        super.onFinishInputView(finishingInput);
    }

    @Override
    public void onWindowHidden() {
        hideProjectPanel();
        super.onWindowHidden();
    }

    @Override
    public void onFinishInput() {
        hideProjectPanel(); // 暂时隐藏键盘以复制消息时，保留有时限的采集会话。
        // M6.0：离开输入框时收起改写面板（不回填），避免下次唤起残留旧会话
        try { if (rewriteActive) closeRewrite(false); } catch (Throwable ignored) {}
        if (phraseEditing) stopPhraseEdit();   // 2.8：录入态不跨输入框残留
        closeImeDialog();                      // 2.8：内联确认卡片不跨输入框残留
        // 离开输入框前把拼音组合态收尾，否则系统可能把拼音「落地」成英文字母残留
        clearImeComposing();
        imeComposingActive = false;
        composing.setLength(0);
        prefixLock = "";
        assocMode = false;
        collapseExpand();
        closeRiskPanel();
        voiceRecording = false;      // 停掉可能仍在进行的录音
        voiceLiveStop = true;
        rwSeq++;                     // 作废尚未返回的 AI 改写请求
        try {
            PinyinEngine.breakContext();   // 换输入框 = 换场景，断开上下文
            PinyinEngine.flush();
            main.removeCallbacks(saveTouchRunnable);
            TouchModel.save();             // 离开输入框时把学到的手指画像落盘
        } catch (Throwable ignored) {}
        super.onFinishInput();
    }

    @Override
    public void onDestroy() {
        projectDestroyed = true;
        if (captureImePanel != null) captureImePanel.close();
        captureImePanel = null;
        cancelProjectCapture();
        sInstance = null;
        try {
            if (clipMgr != null && clipListener != null)
                clipMgr.removePrimaryClipChangedListener(clipListener);
        } catch (Throwable ignored) {}
        try {
            main.removeCallbacks(saveTouchRunnable);
            TouchModel.save();
        } catch (Throwable ignored) {}
        super.onDestroy();
    }

    /** 语音结果到达时主动上屏；若输入法已解绑，onStartInput 里还会再消费一次（只生效一次） */
    public static void onVoiceResult() {
        final CasamilaIME ime = sInstance;
        if (ime != null) ime.main.post(() -> ime.consumeVoiceResult());
    }

    /** Called before an explicitly requested screenshot so the keyboard is not part of the captured chat. */
    public static void hideForCapture() {
        final CasamilaIME ime = sInstance;
        if (ime != null) ime.main.post(() -> {
            ime.hideProjectPanel();
            ime.requestHideSelf(0);
        });
    }
}
