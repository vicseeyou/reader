package com.vicsee.fanqiereader;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Outline;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.Editable;
import android.text.Layout;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextWatcher;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.ViewTreeObserver;
import android.view.inputmethod.EditorInfo;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class MainActivity extends Activity {

    private static final int PAGE_HOME = 0;
    private static final int PAGE_LIST = 1;
    private static final int PAGE_READ = 2;
    private static final int PAGE_FIND = 3;
    private static final int PAGE_RECOMMEND = 4;
    private static final int PAGE_SETTINGS = 5;
    private static final int PAGE_PRIVACY = 6;
    private static final int PAGE_INFO = 7;
    private static final int PAGE_SOURCES = 8;

    private static final int PRIVACY_HASH_ROUNDS = 12000;

    // 阅读页浅色纸感背景；深色模式统一走 App 的 night 配色
    private static final String[] READER_BG_KEYS = {"paper", "eye", "sepia"};
    private static final String[] READER_BG_NAMES = {"纸白", "护眼绿", "米黄"};

    // 切换深浅色后重建 Activity，用静态字段把阅读页原地恢复
    private static volatile Api.Book reopenReaderBook;
    private static volatile int reopenReaderIndex = -1;
    private static volatile boolean reopenReaderPending;

    private final ExecutorService pool = Executors.newSingleThreadExecutor();
    private final ExecutorService findPool = Executors.newFixedThreadPool(2);
    private final ExecutorService coverPool = Executors.newFixedThreadPool(2);
    // 番茄整本下载：支持同时下多本
    private final ExecutorService downloadPool = Executors.newFixedThreadPool(MAX_PARALLEL_IMPORT);
    // 导入用固定线程池：最多同时导入 3 本，避免占住阅读页的取正文线程
    private static final int MAX_PARALLEL_IMPORT = 3;
    private final ExecutorService importPool = Executors.newFixedThreadPool(MAX_PARALLEL_IMPORT);
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Map<String, Api.Content> memCache = new HashMap<>();
    // 网页导入：每本书的章节源地址，按需解析一次就留在内存里
    private final Map<String, List<String>> webUrlCache =
            Collections.synchronizedMap(new HashMap<String, List<String>>());
    // 网页导入：这本书来自哪个书源（空 = 通用网页抓取）
    private final Map<String, String> webSourceIdCache =
            Collections.synchronizedMap(new HashMap<String, String>());

    // ---------------- 导入任务表（static：Activity 重建时线程和进度不丢）
    /** 一条导入任务。导入中的书立刻进书架，抓取只是把剩余章节补齐。 */
    static class ImportTask {
        String bookId = "";
        String title = "";
        /** web = 网页链接导入；file = 本机文件导入 */
        String kind = "web";
        /** running / paused / failed / done */
        String state = "running";
        int done;
        int total;
        /** 没能抓到的章节号（番茄锁定章解密失败等），可以单独补抓 */
        final Set<Integer> failedOrders = new LinkedHashSet<>();
        /** 导入来源（网页链接），用于重新开始 */
        String url = "";
        /** 任务是否被用户停止 */
        volatile boolean cancelled;
        /** 用户主动点过「停止」：不参与自动续传，只有手动点「继续导入」才接着抓 */
        boolean userStopped;

        boolean isRunning() {
            return "running".equals(state);
        }
    }

    /** 全部导入任务。静态保存，Activity 重建不丢。 */
    private static final List<ImportTask> importTasks =
            Collections.synchronizedList(new ArrayList<ImportTask>());
    private String importNotice = "";
    /** 导入时刷书架的节流：太频繁会把正在滑动的行打断 */
    private long lastShelfImportRefresh;

    // 导入任务持久化：App 被杀掉后，下次打开「信息」还能接着抓
    private static final String TASK_LIST = "import_task_list";
    private boolean resumeChecked;
    private boolean appVisible;
    private TextView shelfCountText;
    private TextView shelfEmptyText;
    private TextView infoEmptyText;
    private LinearLayout infoTaskList;
    private static final int REQ_NOTIFY = 612;

    private SharedPreferences prefs;
    private PuaDecoder decoder;

    private Api.Book book;
    private final List<Api.Chapter> filtered = new ArrayList<>();
    private final List<Integer> filteredIndex = new ArrayList<>();
    private ChapterAdapter adapter;

    private int page = PAGE_HOME;
    private int currentIndex = -1;
    private float fontSize = 18f;
    private boolean descChapters;
    private boolean readerCameFromList;
    private boolean returnToPrivacy;

    // 下载状态（脱离目录页后仍继续）。多本可以同时下载，按 bookId 分别跟踪。
    private static final Set<String> downloadingBooks =
            Collections.synchronizedSet(new HashSet<String>());
    /** 当前正在下载的书（页面上的按钮用）。 */
    private volatile String downloadBookId = "";
    /** 用户点了停止：只停当前这本（按 bookId 分别记录）。 */
    private static final Set<String> downloadCancelled =
            Collections.synchronizedSet(new HashSet<String>());
    private volatile String downloadProgressText = "";
    private TextView downloadBtn;
    private TextView dlText;
    private String chapterQuery = "";
    private String pendingDownloadBookId = "";

    // 书架页状态
    private final List<ShelfBook> shelfBooks = new ArrayList<>();
    private final Set<String> coverFetchTried = new HashSet<>();
    private ShelfAdapter shelfAdapter;
    private int shelfToken;

    // 书架多选：长按进入，点按勾选，底部「全选 / 删除 / 取消」
    private boolean shelfSelectMode;
    private final Set<String> shelfSelected = new HashSet<>();
    private TextView shelfTitleText;
    private LinearLayout shelfSelectBar;
    private TextView shelfSelectDelete;

    // 书架下拉更新（横向滑动直接吞掉，避免误当成点按打开书）
    private float shelfDownX;
    private float shelfDownY;
    private boolean shelfHorizontal;
    private boolean shelfSwiped;
    private boolean shelfPulling;
    private int shelfTouchSlop;
    private volatile boolean shelfUpdating;
    private volatile boolean shelfUpdateCancel;
    private boolean autoCheckedShelf;
    private volatile boolean autoCheckingShelf;
    private int autoCheckSeq;
    private final ExecutorService checkPool = Executors.newFixedThreadPool(3);
    private final ExecutorService shelfUpdatePool = Executors.newSingleThreadExecutor();

    // 隐私书架
    private final List<ShelfBook> privacyBooks = new ArrayList<>();
    private PrivacyAdapter privacyAdapter;
    private ListView privacyList;
    private TextView privacyEmpty;
    private TextView privacyStatus;
    private TextView privacyPasswordBtn;

    // 找书页状态
    private final List<Api.BookInfo> findResults = new ArrayList<>();
    private BookAdapter findAdapter;
    private TextView findStatus;
    private ProgressBar findProgress;
    private Button findSearchBtn;
    private int findToken = 0;
    private int findReturnPage = PAGE_HOME;
    private boolean returnToFind;
    private String findLastQuery = "";
    private String findStatusText = "输入书名搜索；输入纯数字书号可直接打开。";
    private String findKeyword = "";
    private int findOffset;
    private boolean findHasMore;
    private boolean findLoadingMore;
    private boolean findPaged;
    private String findSearchId = "";
    private String findPassback = "";
    private int findScrollPos;
    private int findScrollTop;
    private ListView findList;
    private LinearLayout findSourceBar;
    private Button findSimilarBtn;
    private String findSourceId = "fanqie";
    private int findSourcePage = 1;
    private String lockedHintBook = "";
    private boolean addShelfOnOpen = false;
    /** 每本书是不是番茄在线书（连载，可更新新章节），避免反复读目录文件。 */
    private final Map<String, Boolean> fanqieBookCache = new HashMap<>();

    // 推荐页状态
    private final List<Api.BookInfo> recommendResults = new ArrayList<>();
    private final List<Object> recommendRows = new ArrayList<>();
    private RecommendAdapter recommendAdapter;
    private LinearLayout recCategoryBar;
    private LinearLayout recChannelBar;
    private TextView recommendStatus;
    private ProgressBar recommendProgress;
    private Button recommendRefreshBtn;
    private int recommendToken = 0;
    private String recommendStatusText = "正在挑选推荐…";

    // 多书源：推荐 / 找书当前选中的来源
    private LinearLayout recSourceBar;
    private String recommendSourceId = "fanqie";
    private int recommendPage = 1;
    private String recommendGenre = "";
    private String recommendExternalChannel = "全部频道";
    private boolean recommendExternalHasMore = true;
    private String externalFirstBookId = "";
    private static final String EXT_ALL = "全部频道";
    private static final String EXT_MALE = "男频";
    private static final String EXT_FEMALE = "女频";

    // 番茄书库翻页：真实频道 / 分类 + 页码
    private LinearLayout recPagerBar;
    private Button recPrevBtn;
    private Button recNextBtn;
    private TextView recPageText;
    private boolean recommendBusy = false;
    private int recommendLibGender = -1;
    private int recommendLibCategory = -1;
    private int recommendLibTotal = 0;
    private boolean recommendLibHasMore = false;
    private static final int REC_LIB_PAGE_SIZE = 20;
    private static final String[] REC_LIB_CHANNEL_NAMES = {"全部频道", "男频", "女频", "出版"};
    private static final int[] REC_LIB_GENDERS = {-1, 1, 0, 2};
    /** 番茄书库主分类（category_id 与名称一一对应）。 */
    private static final int[] REC_LIB_CAT_IDS = {
            747, 1141, 1140, 1139, 8, 1016, 1015, 1017, 1014, 751, 539, 504,
            749, 275, 253, 273, 272, 267, 263, 262, 261, 257, 248, 246,
            748, 27, 718, 745, 746, 750, 704, 258, 124, 79, 23, 24};
    private static final String[] REC_LIB_CAT_NAMES = {
            "女频悬疑", "西方奇幻", "东方仙侠", "古风世情", "科幻末世", "男频衍生",
            "女频衍生", "民国言情", "都市高武", "悬疑灵异", "悬疑脑洞", "抗战谍战",
            "青春甜宠", "双男主", "古言脑洞", "历史古代", "历史脑洞", "现言脑洞",
            "都市种田", "都市脑洞", "都市日常", "玄幻脑洞", "玄幻言情", "宫斗宅斗",
            "豪门总裁", "战神赘婿", "动漫衍生", "星光璀璨", "游戏体育", "职场婚恋",
            "双女主", "传统玄幻", "都市修真", "年代", "种田", "快穿"};
    /** 官网按频道过滤后的主分类，顺序与官网一致。 */
    private static final int[] REC_LIB_CAT_MALE_IDS = {
            1141, 1140, 8, 1016, 1014, 751, 539, 504, 273, 272, 263, 262, 261,
            257, 27, 718, 746, 258, 124};
    private static final int[] REC_LIB_CAT_FEMALE_IDS = {
            747, 1139, 8, 1015, 1017, 539, 749, 275, 253, 267, 248, 246, 748,
            718, 745, 746, 750, 704, 79, 23, 24};
    private static final int[] REC_LIB_CAT_PUBLISH_IDS = {8, 539, 718, 746};

    @Override
    protected void attachBaseContext(Context newBase) {
        boolean dark = newBase.getSharedPreferences("reader", MODE_PRIVATE)
                .getBoolean("dark_mode", false);
        Configuration cfg = new Configuration(newBase.getResources().getConfiguration());
        cfg.uiMode = (cfg.uiMode & ~Configuration.UI_MODE_NIGHT_MASK)
                | (dark ? Configuration.UI_MODE_NIGHT_YES : Configuration.UI_MODE_NIGHT_NO);
        super.attachBaseContext(newBase.createConfigurationContext(cfg));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTheme(R.style.AppTheme);
        prefs = getSharedPreferences("reader", MODE_PRIVATE);
        MobileApi.init(this);
        SourceManager.init(this);
        restoreImportTasks();
        fontSize = prefs.getFloat("font_size", 18f);
        descChapters = prefs.getBoolean("chapter_desc", false);
        try {
            decoder = new PuaDecoder(getAssets().open("pua_map.json"));
        } catch (Exception e) {
            decoder = null;
        }
        showHome();

        // 在阅读页切换深浅色后重建：把书和章节原地接回来
        if (reopenReaderPending) {
            reopenReaderPending = false;
            Api.Book rb = reopenReaderBook;
            int ri = reopenReaderIndex;
            reopenReaderBook = null;
            reopenReaderIndex = -1;
            if (rb != null && ri >= 0 && ri < rb.chapters.size()) {
                book = rb;
                readerCameFromList = false;
                readerControlsShown = false;
                pendingRestoreOrder = prefs.getInt("pos_" + rb.bookId, -1);
                pendingRestoreOffset = savedReaderOffset(rb.bookId);
                showReader(savedChapterIndex(rb, ri));
                return;
            }
        }

        // 支持从外部直接带关键词进找书页（adb / 深链测试用）
        Intent intent = getIntent();
        String findQuery = intent == null ? null : intent.getStringExtra("find_query");
        String importText = importTextFrom(intent);
        String importUrl = firstUrl(importText);
        if (findQuery != null && !findQuery.trim().isEmpty()) {
            showFind(PAGE_HOME);
            startFindSearch(findQuery.trim());
        } else if (importUrl != null) {
            startLinkImport(importText == null ? importUrl : importText);
        } else if (prefs.getBoolean("open_settings_after_recreate", false)) {
            prefs.edit().remove("open_settings_after_recreate").apply();
            showSettings();
        }
    }

    /** 从外部 Intent 里取原始文字：支持 import_url 参数和系统「分享」文本。 */
    private String importTextFrom(Intent intent) {
        if (intent == null) return null;
        String text = intent.getStringExtra("import_url");
        if (text == null && Intent.ACTION_SEND.equals(intent.getAction())) {
            CharSequence extra = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
            if (extra != null) text = extra.toString();
        }
        return text;
    }

    /** 从一段文字里挑出第一个链接，顺便去掉句末标点（以及紧贴在链接后的中文说明）。 */
    private String firstUrl(String text) {
        if (text == null) return null;
        Matcher m = Pattern.compile("(?i)https?://\\S+").matcher(text);
        if (!m.find()) return null;
        String found = m.group();
        while (found.length() > 0) {
            char last = found.charAt(found.length() - 1);
            if (last == ')' || last == '）' || last == '，' || last == '。'
                    || last == '】' || last == ']' || last == '》' || last == '」'
                    || last == '』' || last == '；' || last == '、' || last == '.'
                    || last == ',' || last == ';') {
                found = found.substring(0, found.length() - 1);
            } else {
                break;
            }
        }
        return found.isEmpty() ? null : found;
    }

    /** 分享文字里常带《书名》，拿来当番茄书的展示名（网页书页上的旧书名经常没跟着改）。 */
    private String titleHintFrom(String text) {
        if (text == null || text.isEmpty()) return "";
        Matcher m = Pattern.compile("《([^《》\\r\\n]{1,80})》").matcher(text);
        while (m.find()) {
            String title = m.group(1).trim();
            if (!title.isEmpty()) return title;
        }
        return "";
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent == null) return;
        String findQuery = intent.getStringExtra("find_query");
        String importText = importTextFrom(intent);
        String importUrl = firstUrl(importText);
        if (findQuery != null && !findQuery.trim().isEmpty()) {
            showFind(PAGE_HOME);
            startFindSearch(findQuery.trim());
        } else if (importUrl != null) {
            startLinkImport(importText == null ? importUrl : importText);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        appVisible = true;
        if (page == PAGE_SETTINGS) {
            updateSettingsStatus();
        } else if (page == PAGE_INFO) {
            refreshInfoTasks();
        }
    }

    @Override
    protected void onPause() {
        saveReaderPosition();
        ui.removeCallbacks(saveReaderPosRunnable);
        appVisible = false;
        super.onPause();
    }

    // ---------------------------------------------------------------- 首页 = 书架

    private void showHome() {
        page = PAGE_HOME;
        returnToFind = false;
        returnToPrivacy = false;
        setContentView(R.layout.activity_shelf);
        applyStatusBar();

        shelfTitleText = findViewById(R.id.tv_shelf_title);
        shelfSelectBar = findViewById(R.id.shelf_select_bar);
        shelfSelectDelete = findViewById(R.id.btn_shelf_select_delete);
        shelfSelectMode = false;
        shelfSelected.clear();

        final ListView list = findViewById(R.id.list_shelf);
        final TextView empty = findViewById(R.id.tv_shelf_empty);
        final TextView count = findViewById(R.id.tv_shelf_count);
        final TextView status = findViewById(R.id.tv_status);
        final ProgressBar progress = findViewById(R.id.progress);

        // 供 openBook / importFile 显示进度
        this.homeStatus = status;
        this.homeProgress = progress;
        this.shelfCountText = count;
        this.shelfEmptyText = empty;
        status.setVisibility(View.GONE);
        progress.setVisibility(View.GONE);

        shelfBooks.clear();
        shelfBooks.addAll(loadVisibleShelf());
        count.setText(shelfBooks.isEmpty() ? "0 本" : "共 " + shelfBooks.size() + " 本");
        empty.setVisibility(shelfBooks.isEmpty() ? View.VISIBLE : View.GONE);

        // 导入进度只在「信息」页显示；这里只显示刚完成的提示
        if (!importNotice.isEmpty()) {
            status.setText(importNotice);
            status.setVisibility(View.VISIBLE);
            importNotice = "";
        }

        shelfAdapter = new ShelfAdapter();
        list.setAdapter(shelfAdapter);
        shelfTouchSlop = ViewConfiguration.get(this).getScaledTouchSlop();
        list.setOnItemClickListener(new android.widget.AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(android.widget.AdapterView<?> p, View v,
                                    int position, long id) {
                if (shelfSelectMode) {
                    if (position >= 0 && position < shelfBooks.size()) {
                        toggleShelfSelected(shelfBooks.get(position).bookId);
                    }
                    return;
                }
                if (shelfUpdating) {
                    toast("正在更新书架，请稍候");
                    return;
                }
                if (position < 0 || position >= shelfBooks.size()) return;
                openBook(shelfBooks.get(position).bookId);
            }
        });
        list.setOnItemLongClickListener(new android.widget.AdapterView.OnItemLongClickListener() {
            @Override
            public boolean onItemLongClick(android.widget.AdapterView<?> p, View v,
                                           int position, long id) {
                if (position < 0 || position >= shelfBooks.size()) return false;
                // 横向滑动会被 OnTouchListener 吞掉，但 ListView 的长按计时器仍可能补发一次，
                // 这里用标记把这种误触过滤掉，真正按住不动才会弹菜单。
                if (shelfSwiped) {
                    shelfSwiped = false;
                    return true;
                }
                if (shelfSelectMode) return true;
                showShelfItemMenu(shelfBooks.get(position));
                return true;
            }
        });
        findViewById(R.id.btn_shelf_select_all).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { selectAllShelf(); }
        });
        findViewById(R.id.btn_shelf_select_delete).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { confirmBatchDelete(); }
        });
        findViewById(R.id.btn_shelf_select_cancel).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { exitShelfSelect(); }
        });
        list.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent e) {
                return handleShelfTouch(list, e);
            }
        });
        list.setOnScrollListener(new AbsListView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(AbsListView view, int scrollState) {
            }

            @Override
            public void onScroll(AbsListView view, int firstVisibleItem,
                                 int visibleItemCount, int totalItemCount) {
            }
        });

        findViewById(R.id.btn_find).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showFind(PAGE_HOME); }
        });
        findViewById(R.id.btn_recommend).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showRecommend(); }
        });
        findViewById(R.id.btn_import).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showImportChooser(); }
        });
        findViewById(R.id.btn_settings).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showSettings(); }
        });

        loadShelfLocalCounts();
        showShelfUpdateHint();
        autoCheckShelfUpdates();
        // 上次没抓完的导入（进程被杀 / 站点限流）自动接着抓，避免书架永远停在「未导完」
        autoResumeImports();
        // 上次排队等位的链接接着排，有空位就自动开始
        restoreLinkQueue();
        pumpLinkImportQueue();
    }
    private void showShelf() {
        showHome();
    }

    // ------------------------------------------------------------ 信息页：导入任务

    private void showInfo() {
        page = PAGE_INFO;
        setContentView(R.layout.activity_info);
        applyStatusBar();
        infoEmptyText = findViewById(R.id.tv_info_empty);
        infoTaskList = findViewById(R.id.info_task_list);

        findViewById(R.id.btn_info_back).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showSettings(); }
        });
        refreshInfoTasks();
    }

    /** 信息页：把任务表逐条渲染成卡片。 */
    private void refreshInfoTasks() {
        if (page != PAGE_INFO || infoTaskList == null || prefs == null) return;
        // 同步一次内存里的任务状态到持久化，App 被杀后也能接着显示
        persistImportTasks();

        List<ImportTask> list;
        synchronized (importTasks) {
            list = new ArrayList<>(importTasks);
        }
        // 完成的排后面，其余按加入顺序
        Collections.sort(list, new Comparator<ImportTask>() {
            @Override public int compare(ImportTask a, ImportTask b) {
                boolean da = "done".equals(a.state);
                boolean db = "done".equals(b.state);
                if (da != db) return da ? 1 : -1;
                return 0;
            }
        });

        infoTaskList.removeAllViews();
        int queued;
        synchronized (linkImportQueue) {
            queued = linkImportQueue.size();
        }
        if (queued > 0) {
            // 排队中的链接还没建任务，单独提示一下，别让人以为没反应
            TextView tip = new TextView(this);
            tip.setText("还有 " + queued + " 个链接在排队，前面的导完会自动开始");
            tip.setTextSize(12);
            tip.setTextColor(getResources().getColor(R.color.muted));
            tip.setPadding(dp(4), 0, dp(4), dp(10));
            infoTaskList.addView(tip);
        }
        if (list.isEmpty()) {
            infoEmptyText.setVisibility(View.VISIBLE);
            return;
        }
        infoEmptyText.setVisibility(View.GONE);
        for (ImportTask t : list) {
            infoTaskList.addView(buildImportTaskView(t));
        }
    }

    /** 单条导入任务的卡片。 */
    private View buildImportTaskView(final ImportTask task) {
        View v = getLayoutInflater().inflate(R.layout.item_import_task, null, false);
        TextView title = v.findViewById(R.id.tv_task_title);
        TextView state = v.findViewById(R.id.tv_task_state);
        TextView progressText = v.findViewById(R.id.tv_task_progress);
        TextView hint = v.findViewById(R.id.tv_task_hint);
        ProgressBar bar = v.findViewById(R.id.task_progress);
        TextView btnMain = v.findViewById(R.id.btn_task_main);
        TextView btnFill = v.findViewById(R.id.btn_task_fill);
        TextView btnDelete = v.findViewById(R.id.btn_task_delete);

        title.setText("《" + task.title + "》");
        boolean running = task.isRunning();
        if (task.total > 0) {
            bar.setMax(task.total);
            bar.setProgress(Math.min(task.done, task.total));
        } else {
            bar.setMax(100);
            bar.setProgress(0);
        }
        int missing = task.failedOrders.size();
        String prog = task.total > 0
                ? "已抓 " + task.done + " / " + task.total + " 章"
                : "正在准备目录…";
        if (missing > 0) prog += " · 缺 " + missing + " 章";
        progressText.setText(prog);

        if (running) {
            state.setText("正在导入");
            state.setTextColor(getResources().getColor(R.color.accent));
            hint.setText("书已经在书架里，可以随时打开看已抓到的章节。");
            btnMain.setText("停止");
            btnMain.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View x) { stopImportTask(task); }
            });
        } else if ("done".equals(task.state)) {
            state.setText("已完成");
            state.setTextColor(getResources().getColor(R.color.muted));
            hint.setText("整本已存到手机，断网也能读。");
            btnMain.setText("重新导入");
            btnMain.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View x) { restartImportTask(task); }
            });
        } else if ("failed".equals(task.state)) {
            state.setText("导入失败");
            state.setTextColor(getResources().getColor(R.color.error));
            hint.setText("已抓到的章节仍在书架里，可以继续导入。");
            btnMain.setText("继续导入");
            btnMain.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View x) { continueImportTask(task); }
            });
        } else {
            state.setText("已暂停");
            state.setTextColor(getResources().getColor(R.color.muted));
            hint.setText("已抓到的章节仍在书架里，可以继续导入。");
            btnMain.setText("继续导入");
            btnMain.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View x) { continueImportTask(task); }
            });
        }

        // 补抓缺章：只重试之前没抓到的章节
        if (missing > 0) {
            btnFill.setVisibility(View.VISIBLE);
            btnFill.setText("补抓缺章");
            btnFill.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View x) { fillMissingChapters(task); }
            });
        } else {
            btnFill.setVisibility(View.GONE);
        }

        btnDelete.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View x) { deleteImportTaskFromInfo(task); }
        });
        return v;
    }

    /** 停止一条导入任务：只停这一本，其它任务继续。 */
    private void stopImportTask(ImportTask task) {
        task.cancelled = true;
        task.state = "paused";
        task.userStopped = true;
        persistImportTasks();
        toast("已停止《" + task.title + "》的导入");
        refreshInfoTasks();
        pumpLinkImportQueue();
    }

    /**
     * 删除一条导入记录。只删记录，已经抓到的章节和书架条目都保留，
     * 书仍然可以打开阅读，也可以随时重新导入。
     */
    private void deleteImportTaskFromInfo(ImportTask task) {
        task.cancelled = true;
        synchronized (importTasks) {
            importTasks.remove(task);
        }
        persistImportTasks();
        toast("已删除导入记录，书和已下载内容都保留");
        refreshInfoTasks();
        pumpLinkImportQueue();
    }

    /** 继续一条中断的导入任务。 */
    private void continueImportTask(ImportTask task) {
        if (task.isRunning()) {
            toast("正在导入中，请稍候");
            return;
        }
        if (runningImportCount() >= MAX_PARALLEL_IMPORT) {
            toast("同时最多导入 " + MAX_PARALLEL_IMPORT + " 本，等有任务结束再试");
            return;
        }
        if ("fanqie".equals(task.kind)) {
            // 番茄书：重新下载整本，把缺的补上
            Api.Book b = loadDirectory(task.bookId);
            if (b == null) {
                toast("找不到目录，请重新打开这本书");
                return;
            }
            startDownload(b);
            refreshInfoTasks();
            return;
        }
        if (!"web".equals(task.kind)) {
            toast("本机文件导入无法继续，请重新选择文件导入");
            return;
        }
        if (!isWebImported(task.bookId)) {
            toast("找不到导入记录，请重新导入链接");
            return;
        }
        resumeWebImport(task.bookId, task.title);
        refreshInfoTasks();
    }

    /** 重新导入一本已经完成的书。 */
    private void restartImportTask(ImportTask task) {
        if ("fanqie".equals(task.kind)) {
            Api.Book b = loadDirectory(task.bookId);
            if (b == null) {
                toast("找不到目录，请重新打开这本书");
                return;
            }
            startDownload(b);
            return;
        }
        if (!"web".equals(task.kind) || task.url.isEmpty()) {
            toast("这本书无法重新导入");
            return;
        }
        if (runningImportCount() >= MAX_PARALLEL_IMPORT) {
            toast("同时最多导入 " + MAX_PARALLEL_IMPORT + " 本，等有任务结束再试");
            return;
        }
        WebImport.Source meta = loadWebSource(task.bookId);
        if (meta != null && meta.sourceId != null && !meta.sourceId.isEmpty()) {
            BookSource src = SourceManager.get(meta.sourceId);
            if (src == null) {
                toast("原书源已删除，不能重新导入");
                return;
            }
            Api.BookInfo hit = new Api.BookInfo();
            hit.bookName = task.title;
            hit.author = meta.author;
            hit.sourceId = src.id;
            hit.bookUrl = meta.url;
            hit.bookId = "src:" + src.id + ":" + meta.url;
            startSourceImport(src, hit);
            return;
        }
        startLinkImport(task.url);
    }

    /** 补抓失败章节：只重试 failedOrders 里的章节。 */
    private void fillMissingChapters(final ImportTask task) {
        if (task.failedOrders.isEmpty()) {
            toast("没有需要补抓的章节");
            return;
        }
        if ("file".equals(task.kind)) {
            toast("本机文件导入没有缺章");
            return;
        }
        if (task.isRunning()) {
            toast("正在导入中，请等它跑完");
            return;
        }
        final List<Integer> orders = new ArrayList<>(task.failedOrders);
        prefs.edit().remove("autoresume_" + task.bookId).apply();
        task.state = "running";
        task.cancelled = false;
        task.userStopped = false;
        persistImportTasks();
        refreshInfoTasks();

        importPool.execute(new Runnable() {
            @Override public void run() {
                final Api.Book b = loadDirectory(task.bookId);
                if (b == null || b.chapters.isEmpty()) {
                    finishImportTask(task, "failed", "找不到目录");
                    return;
                }
                final Map<Integer, Api.Chapter> byOrder = new HashMap<>();
                for (Api.Chapter c : b.chapters) byOrder.put(c.order, c);
                task.total = b.chapters.size();

                if ("fanqie".equals(task.kind)) {
                    int ok = 0;
                    List<Api.Chapter> locked = new ArrayList<>();
                    List<Api.Chapter> free = new ArrayList<>();
                    for (int order : orders) {
                        if (task.cancelled) break;
                        Api.Chapter ch = byOrder.get(order);
                        if (ch == null) continue;
                        Api.Content cached = readChapterCache(task.bookId, order);
                        // 缓存里只有试读、而这台机器能签名时，说明该重取
                        if (cached != null && (!cached.trial || !MobileApi.isReady())) {
                            task.failedOrders.remove(order);
                            ok++;
                            continue;
                        }
                        if (ch.locked) locked.add(ch);
                        else free.add(ch);
                    }
                    for (Api.Chapter ch : free) {
                        if (task.cancelled) break;
                        try {
                            Api.Content c = Api.chapter(ch.itemId, decoder);
                            if (c != null && c.text != null && !c.text.isEmpty()) {
                                writeChapterCache(task.bookId, ch.order, c);
                                if (!c.trial) {
                                    memCache.put(task.bookId + ":" + ch.order, c);
                                    task.failedOrders.remove(ch.order);
                                    ok++;
                                }
                            }
                        } catch (Exception ignored) {
                        }
                        sleepQuietly(200);
                    }
                    boolean rateLimited = false;
                    if (!locked.isEmpty() && MobileApi.isReady()) {
                        LockedFetchResult lr = fetchLockedChapters(task.bookId, locked,
                                task.failedOrders,
                                new StopCheck() {
                                    @Override public boolean stopped() {
                                        return task.cancelled;
                                    }
                                },
                                new LockedProgress() {
                                    @Override public void onProgress(int lockedOk,
                                                                     int lockedFail) {
                                        task.done = Math.min(task.total,
                                                cachedChapterCount(task.bookId));
                                        persistImportTasks();
                                    }
                                });
                        ok += lr.ok;
                        rateLimited = lr.rateLimited;
                    }
                    int left = task.failedOrders.size();
                    if (rateLimited) {
                        finishImportTask(task, "paused",
                                "番茄临时限流：还缺 " + left + " 章，稍后自动继续");
                        scheduleFanqieAutoResume(task.bookId);
                    } else {
                        finishImportTask(task, left == 0 ? "done" : "failed",
                                left == 0 ? "缺章已补齐 " + ok + " 章"
                                        : "补抓了 " + ok + " 章，还缺 " + left + " 章");
                    }
                    return;
                }

                // 网页书要用网页抓取
                WebImport.Source webSrc = loadWebSource(task.bookId);
                // 网页书的章号就是目录里的顺序（从 1 开始）
                Map<Integer, String> webUrlByOrder = new HashMap<>();
                if (webSrc != null) {
                    for (int k = 0; k < webSrc.chapters.size(); k++) {
                        webUrlByOrder.put(k + 1, webSrc.chapters.get(k).url);
                    }
                }
                int ok = 0;
                for (int order : orders) {
                    if (task.cancelled) break;
                    Api.Chapter ch = byOrder.get(order);
                    if (ch == null) continue;
                    Api.Content cached = readChapterCache(task.bookId, order);
                    if (cached != null && (!cached.trial || !MobileApi.isReady())) {
                        task.failedOrders.remove(order);
                        ok++;
                        continue;
                    }
                    Api.Content c = null;
                    // 网页书：按章号找到源地址再抓（重试 3 次）
                    String url = webUrlByOrder.get(order);
                    for (int attempt = 0; attempt < 3 && c == null; attempt++) {
                        if (attempt > 0) sleepQuietly(600);
                        if (url == null || url.isEmpty()) break;
                        try {
                            String text = fetchImportText(task.bookId, url);
                            if (text != null && !text.isEmpty()) {
                                c = new Api.Content();
                                c.title = ch.title;
                                c.text = text;
                                c.wordNumber = text.length();
                                c.trial = false;
                            }
                        } catch (Exception ignored) {
                        }
                    }
                    if (c != null && c.text != null && !c.text.isEmpty()) {
                        writeChapterCache(task.bookId, order, c);
                        if (!c.trial) {
                            memCache.put(task.bookId + ":" + order, c);
                            task.failedOrders.remove(order);
                            ok++;
                        }
                    }
                    sleepQuietly(200);
                }
                int left = task.failedOrders.size();
                finishImportTask(task, left == 0 ? "done" : "failed",
                        left == 0 ? "缺章已补齐 " + ok + " 章"
                                : "补抓了 " + ok + " 章，还缺 " + left + " 章");
            }
        });
    }

    // ------------------------------------------------------------ 书架手势 / 整体更新

    /** 书架列表触摸：顶部下拉触发整体更新；横向滑动直接吞掉，不误触打开书。 */
    private boolean handleShelfTouch(ListView list, MotionEvent e) {
        // 多选模式下不响应下拉，点按交给 ListView 做勾选
        if (shelfSelectMode) return false;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                shelfDownX = e.getX();
                shelfDownY = e.getY();
                shelfHorizontal = false;
                shelfSwiped = false;
                shelfPulling = false;
                return false;
            case MotionEvent.ACTION_MOVE: {
                float dx = e.getX() - shelfDownX;
                float dy = e.getY() - shelfDownY;
                if (!shelfHorizontal && !shelfPulling
                        && (Math.abs(dx) > shelfTouchSlop
                        || Math.abs(dy) > shelfTouchSlop)) {
                    if (Math.abs(dx) > shelfTouchSlop
                            && Math.abs(dx) > Math.abs(dy) * 1.2f) {
                        // 书架已取消左滑操作，横向手势不再做事
                        shelfHorizontal = true;
                        shelfSwiped = true;
                        list.cancelLongPress();
                    } else if (dy > 0 && !shelfUpdating && isListAtTop(list)) {
                        shelfPulling = true;
                        list.cancelLongPress();
                    } else if (Math.abs(dy) > shelfTouchSlop) {
                        return false;
                    }
                }
                if (shelfPulling) {
                    showPullHint(dy);
                    return false;
                }
                return shelfHorizontal;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                if (shelfHorizontal) {
                    shelfHorizontal = false;
                    return true;
                }
                if (shelfPulling) {
                    float dy = e.getY() - shelfDownY;
                    shelfPulling = false;
                    clearPullHint();
                    if (e.getActionMasked() == MotionEvent.ACTION_UP && dy > dp(120)) {
                        startShelfUpdateAll();
                    }
                    return true;
                }
                return false;
            }
        }
        return false;
    }

    /** 单本更新：留在书架后台补齐新章节。 */
    private void startSingleShelfUpdate(final ShelfBook s) {
        if (shelfUpdating || !downloadingBooks.isEmpty()) {
            toast("正在更新，请稍候");
            return;
        }
        if (autoCheckingShelf) {
            autoCheckSeq++;
            autoCheckingShelf = false;
        }
        shelfUpdating = true;
        shelfUpdateCancel = false;
        if (homeProgress != null) homeProgress.setVisibility(View.VISIBLE);
        final String name = shelfDisplayName(s);
        if (homeStatus != null) {
            homeStatus.setVisibility(View.VISIBLE);
            homeStatus.setText("正在更新《" + name + "》…（点此停止）");
            homeStatus.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (shelfUpdating) {
                        shelfUpdateCancel = true;
                        toast("正在停止更新…");
                    }
                }
            });
        }
        shelfUpdatePool.execute(new Runnable() {
            @Override public void run() {
                UpdateResult r = updateBookNewChapters(s.bookId, s.name);
                if (r.refreshed && r.fail == 0 && (r.ok > 0 || r.pending == 0)) {
                    ui.post(new Runnable() {
                        @Override public void run() {
                            for (ShelfBook b : shelfBooks) {
                                if (b.bookId.equals(s.bookId)) b.newCount = 0;
                            }
                            saveShelfNewCounts();
                            if (shelfAdapter != null) shelfAdapter.notifyDataSetChanged();
                        }
                    });
                }
                final int netFail = r.refreshed ? 0 : 1;
                finishShelfUpdate(shelfUpdateCancel, r.ok, r.fail, 0, false, netFail, name);
                ui.post(new Runnable() {
                    @Override public void run() {
                        loadShelfLocalCounts();
                    }
                });
            }
        });
    }

    private boolean isListAtTop(ListView list) {
        if (list.getFirstVisiblePosition() != 0) return false;
        View child = list.getChildAt(0);
        return child == null || child.getTop() >= list.getPaddingTop() - 1;
    }

    private void showPullHint(float dy) {
        if (homeStatus == null || shelfUpdating) return;
        homeStatus.setVisibility(View.VISIBLE);
        homeStatus.setText(dy > dp(120) ? "松开更新全部" : "继续下拉更新全部");
    }

    private void clearPullHint() {
        if (homeStatus == null || shelfUpdating) return;
        showShelfUpdateHint();
    }

    private void showShelfUpdateHint() {
        if (homeStatus == null || shelfUpdating) return;
        if (page != PAGE_HOME) return;
        if (homeProgress != null && homeProgress.getVisibility() == View.VISIBLE) return;
        int books = 0;
        int chapters = 0;
        for (ShelfBook s : shelfBooks) {
            if (s.newCount > 0) {
                books++;
                chapters += s.newCount;
            }
        }
        if (books > 0) {
            homeStatus.setVisibility(View.VISIBLE);
            homeStatus.setText("有 " + books + " 本可更新（共 " + chapters + " 章），下拉更新");
        } else if (autoCheckingShelf) {
            homeStatus.setVisibility(View.VISIBLE);
            homeStatus.setText("正在检测书架更新…");
        } else {
            homeStatus.setVisibility(View.GONE);
        }
    }

    /** 进入 App 后静默检查书架目录，只标记有更新的书，不自动下载。 */
    private void autoCheckShelfUpdates() {
        if (autoCheckedShelf || shelfBooks.isEmpty()) return;
        if (!downloadingBooks.isEmpty() || shelfUpdating) return;
        autoCheckedShelf = true;
        autoCheckingShelf = true;
        final List<String> ids = new ArrayList<>();
        final List<String> names = new ArrayList<>();
        for (ShelfBook s : shelfBooks) {
            // 番茄书即使整本下载过也要检查新章节；txt/pdf、网页导入不查
            if (!isLocalBook(s.bookId) || isFanqieBook(s.bookId)) {
                ids.add(s.bookId);
                names.add(s.name);
            }
        }
        if (ids.isEmpty()) {
            autoCheckingShelf = false;
            showShelfUpdateHint();
            return;
        }
        showShelfUpdateHint();
        final int seq = ++autoCheckSeq;
        // 兜底：网络不通时 HttpURLConnection 可能久等，避免一直显示“正在检测”
        ui.postDelayed(new Runnable() {
            @Override public void run() {
                if (seq != autoCheckSeq || !autoCheckingShelf) return;
                autoCheckingShelf = false;
                showShelfUpdateHint();
                if (homeStatus != null && page == PAGE_HOME) {
                    int books = 0;
                    for (ShelfBook s : shelfBooks) if (s.newCount > 0) books++;
                    if (books == 0) {
                        homeStatus.setVisibility(View.VISIBLE);
                        homeStatus.setText("检测超时，下拉可重新检测并更新");
                    }
                }
            }
        }, 20000);
        final AtomicInteger left = new AtomicInteger(ids.size());
        for (int i = 0; i < ids.size(); i++) {
            final String bookId = ids.get(i);
            final String fallback = names.get(i);
            checkPool.execute(new Runnable() {
                @Override public void run() {
                    try {
                        Api.Book remote = Api.directory(bookId, 6000, 10000);
                        if (remote != null && !remote.chapters.isEmpty()) {
                            remote.bookName = prefs.getString("name_" + bookId, fallback);
                            int remoteLast = lastOrder(remote.chapters);
                            int baseline = knownLastOrder(bookId);
                            int stored = prefs.getInt("known_last_" + bookId, 0);
                            if (stored <= 0) {
                                if (baseline <= 0) baseline = remoteLast;
                                prefs.edit().putInt("known_last_" + bookId, baseline).apply();
                            }
                            final int newCount;
                            if (remoteLast > baseline) {
                                int n = 0;
                                for (Api.Chapter c : remote.chapters) {
                                    if (c.order > baseline) n++;
                                }
                                newCount = n;
                            } else {
                                newCount = 0;
                            }
                            saveDirectory(remote);
                            ui.post(new Runnable() {
                                @Override public void run() {
                                    for (ShelfBook b : shelfBooks) {
                                        if (b.bookId.equals(bookId)) b.newCount = newCount;
                                    }
                                    saveShelfNewCounts();
                                    if (shelfAdapter != null) shelfAdapter.notifyDataSetChanged();
                                    showShelfUpdateHint();
                                }
                            });
                        }
                    } catch (Exception ignored) {
                    } finally {
                        if (left.decrementAndGet() == 0) {
                            ui.post(new Runnable() {
                                @Override public void run() {
                                    autoCheckingShelf = false;
                                    showShelfUpdateHint();
                                }
                            });
                        }
                    }
                }
            });
        }
    }

    /** 下拉整体更新：逐本刷新目录，下载已读/已下载书籍的新章节。 */
    private void startShelfUpdateAll() {
        if (shelfUpdating) {
            toast("正在更新，请稍候");
            return;
        }
        if (!downloadingBooks.isEmpty()) {
            toast("正在下载，请稍候");
            return;
        }
        if (autoCheckingShelf) {
            // 用户主动下拉时以手动更新为准，不再等启动检测
            autoCheckSeq++;
            autoCheckingShelf = false;
        }
        if (shelfBooks.isEmpty()) {
            toast("书架还是空的");
            return;
        }
        final List<ShelfBook> candidates = new ArrayList<>();
        // 网页导入没抓完的：下拉就当「继续导入」
        final List<ShelfBook> unfinished = new ArrayList<>();
        for (ShelfBook s : shelfBooks) {
            if (isWebImported(s.bookId) && !isImported(s.bookId)) unfinished.add(s);
            // 番茄书可以更新新章节（含已经整本下载过的）
            else if (!isLocalBook(s.bookId) || isFanqieBook(s.bookId)) candidates.add(s);
        }
        for (ShelfBook s : unfinished) {
            if (runningImportCount() >= MAX_PARALLEL_IMPORT) break;
            resumeWebImport(s.bookId, shelfDisplayName(s), true);
        }
        if (candidates.isEmpty()) {
            toast(unfinished.isEmpty()
                    ? "所有书都已经是最新"
                    : "继续导入 " + unfinished.size() + " 本，进度见「信息」");
            return;
        }
        shelfUpdating = true;
        shelfUpdateCancel = false;
        if (homeProgress != null) homeProgress.setVisibility(View.VISIBLE);
        if (homeStatus != null) {
            homeStatus.setVisibility(View.VISIBLE);
            homeStatus.setText("正在检查书架…（点此停止）");
            homeStatus.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (shelfUpdating) {
                        shelfUpdateCancel = true;
                        toast("正在停止更新…");
                    }
                }
            });
        }
        shelfUpdatePool.execute(new Runnable() {
            @Override
            public void run() {
                // 只更新本机已有进度（下载过）的书，避免一次性把整本书全下载
                final List<ShelfBook> targets = new ArrayList<>();
                for (ShelfBook s : candidates) {
                    if (shelfUpdateCancel) break;
                    if (knownLastOrder(s.bookId) > 0) targets.add(s);
                }
                final int skipped = candidates.size() - targets.size();
                if (targets.isEmpty()) {
                    finishShelfUpdate(false, 0, 0, skipped, true, 0, null);
                    return;
                }
                final int total = targets.size();
                int okAll = 0;
                int failAll = 0;
                int netFail = 0;
                int done = 0;
                for (final ShelfBook s : targets) {
                    if (shelfUpdateCancel) break;
                    final int pos = done + 1;
                    final String name = shelfDisplayName(s);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (page == PAGE_HOME && homeStatus != null) {
                                homeStatus.setText("正在更新 " + pos + "/" + total
                                        + " · 《" + name + "》（点此停止）");
                            }
                        }
                    });
                    UpdateResult r = updateBookNewChapters(s.bookId, s.name);
                    okAll += r.ok;
                    failAll += r.fail;
                    if (!r.refreshed) netFail++;
                    final boolean clean = r.refreshed && r.fail == 0
                            && (r.ok > 0 || r.pending == 0);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (clean) {
                                for (ShelfBook b : shelfBooks) {
                                    if (b.bookId.equals(s.bookId)) b.newCount = 0;
                                }
                                saveShelfNewCounts();
                            }
                            if (shelfAdapter != null) shelfAdapter.notifyDataSetChanged();
                            loadShelfLocalCounts();
                        }
                    });
                    done++;
                }
                finishShelfUpdate(shelfUpdateCancel, okAll, failAll, skipped, false, netFail, null);
            }
        });
    }

    private void finishShelfUpdate(final boolean cancelled, final int ok, final int fail,
                                   final int skipped, final boolean nothing, final int netFail,
                                   final String singleName) {
        shelfUpdating = false;
        shelfUpdateCancel = false;
        ui.post(new Runnable() {
            @Override public void run() {
                if (homeProgress != null) homeProgress.setVisibility(View.GONE);
                if (homeStatus != null) {
                    homeStatus.setOnClickListener(null);
                    homeStatus.setVisibility(View.VISIBLE);
                    String text;
                    if (nothing) {
                        text = "没有需要更新的书（未下载的书请先打开下载）";
                    } else if (netFail > 0 && ok == 0) {
                        text = "网络不可用，请检查网络后重试";
                    } else if (ok == 0 && fail == 0) {
                        text = singleName == null ? "所有书都已经是最新"
                                : "《" + singleName + "》已经是最新";
                    } else {
                        text = (cancelled ? "已停止 · " : "更新完成 · ")
                                + "成功 " + ok + " 章，失败 " + fail + " 章";
                    }
                    if (skipped > 0 && !nothing) text += "（跳过 " + skipped + " 本未下载的书）";
                    homeStatus.setText(text);
                }
                toast(cancelled ? "已停止更新"
                        : (nothing ? "没有需要更新的书"
                        : (netFail > 0 && ok == 0 ? "网络不可用"
                        : (ok == 0 && fail == 0
                        ? (singleName == null ? "所有书都已经是最新"
                                : "《" + singleName + "》已经是最新")
                        : "更新完成"))));
                if (shelfAdapter != null) shelfAdapter.notifyDataSetChanged();
            }
        });
    }

    private static class UpdateResult {
        int ok;
        int fail;
        int pending;
        boolean haveDir;
        boolean refreshed;
    }

    private static int lastOrder(List<Api.Chapter> chapters) {
        int max = 0;
        for (Api.Chapter c : chapters) {
            if (c.order > max) max = c.order;
        }
        return max;
    }

    private int knownLastOrder(String bookId) {
        int known = prefs.getInt("known_last_" + bookId, 0);
        if (known > 0) return known;
        Api.Book local = loadDirectory(bookId);
        return local == null ? 0 : lastOrder(local.chapters);
    }

    /** 下载一本书在已知基线之后的新章节；不补历史缺章。 */
    private UpdateResult updateBookNewChapters(String bookId, String fallbackName) {
        UpdateResult r = new UpdateResult();
        Api.Book remote = null;
        try {
            remote = Api.directory(bookId, 6000, 9000);
            if (remote != null && !remote.chapters.isEmpty()) {
                r.refreshed = true;
                remote.bookName = prefs.getString("name_" + bookId, fallbackName);
                saveDirectory(remote);
            }
        } catch (Exception ignored) {
        }
        Api.Book src = remote != null && !remote.chapters.isEmpty()
                ? remote : loadDirectory(bookId);
        if (src == null || src.chapters.isEmpty()) return r;
        r.haveDir = true;

        int baseline = knownLastOrder(bookId);
        int remoteLast = lastOrder(src.chapters);
        if (baseline <= 0) return r;
        List<Api.Chapter> pending = new ArrayList<>();
        for (Api.Chapter c : src.chapters) {
            if (c.order > baseline && !c.itemId.startsWith("import-")) pending.add(c);
        }
        r.pending = pending.size();
        if (pending.isEmpty()) return r;

        List<Api.Chapter> free = new ArrayList<>();
        List<Api.Chapter> locked = new ArrayList<>();
        for (Api.Chapter c : pending) {
            if (c.locked) locked.add(c);
            else free.add(c);
        }

        // 这次更新的失败章节记进任务，方便在「信息」页补抓。
        // 只有真的缺章才建任务，避免书架整体更新在信息页堆一堆记录。
        final Set<Integer> updateFailed = new LinkedHashSet<>();
        ImportTask existing = findImportTask(bookId);

        for (Api.Chapter c : free) {
            if (shelfUpdateCancel) return r;
            try {
                Api.Content cc = Api.chapter(c.itemId, decoder);
                if (cc != null && cc.text != null && !cc.text.isEmpty() && !cc.trial) {
                    writeChapterCache(bookId, c.order, cc);
                    memCache.put(bookId + ":" + c.order, cc);
                    updateFailed.remove(c.order);
                    r.ok++;
                } else {
                    r.fail++;
                    updateFailed.add(c.order);
                }
            } catch (Exception e) {
                r.fail++;
                updateFailed.add(c.order);
            }
            sleepQuietly(200);
        }

        boolean rateLimited = false;
        if (!locked.isEmpty()) {
            if (MobileApi.isReady()) {
                LockedFetchResult lr = fetchLockedChapters(bookId, locked, updateFailed,
                        new StopCheck() {
                            @Override public boolean stopped() {
                                return shelfUpdateCancel;
                            }
                        }, null);
                r.ok += lr.ok;
                r.fail += lr.fail;
                rateLimited = lr.rateLimited;
            } else {
                for (Api.Chapter c : locked) updateFailed.add(c.order);
            }
            r.fail = Math.max(r.fail, updateFailed.size());
        }

        if (r.fail == 0 && !shelfUpdateCancel) {
            prefs.edit().putInt("known_last_" + bookId, remoteLast).apply();
        }
        // 有缺章才留一条任务记录，用户可以在「信息」页补抓
        if (!updateFailed.isEmpty()) {
            ImportTask t = existing != null ? existing : createImportTask(
                    bookId, fallbackName == null ? "" : fallbackName, "fanqie", "");
            t.kind = "fanqie";
            t.state = rateLimited ? "paused" : "failed";
            t.done = countFullCached(bookId);
            t.total = src.chapters.size();
            t.failedOrders.addAll(updateFailed);
            persistImportTasks();
            if (rateLimited) scheduleFanqieAutoResume(bookId);
        } else if (existing != null && existing.failedOrders.isEmpty()) {
            existing.state = "done";
            existing.done = countFullCached(bookId);
            persistImportTasks();
        }
        return r;
    }

    private TextView homeStatus;
    private ProgressBar homeProgress;

    private void loading(String msg) {
        if (page == PAGE_FIND) {
            if (findProgress != null) findProgress.setVisibility(View.VISIBLE);
            if (findStatus != null) findStatus.setText(msg);
            return;
        }
        if (homeProgress != null) homeProgress.setVisibility(View.VISIBLE);
        if (homeStatus != null) {
            homeStatus.setText(msg);
            homeStatus.setVisibility(View.VISIBLE);
        }
    }

    private void loadingDone() {
        if (page == PAGE_FIND) {
            if (findProgress != null) findProgress.setVisibility(View.GONE);
            return;
        }
        if (homeProgress != null) homeProgress.setVisibility(View.GONE);
    }

    // ---------------------------------------------------------------- 签名 / 书架状态

    private void updateSettingsStatus() {
        TextView tv = findViewById(R.id.tv_signer_status);
        if (tv != null) {
            tv.setText(MobileApi.isReady()
                    ? "已启用 · 点此查看详情"
                    : "不可用 · 锁定章为试读");
        }
        View privacy = findViewById(R.id.btn_privacy);
        if (privacy != null) {
            int n = loadPrivacyBooks().size();
            privacy.setContentDescription("隐私"
                    + (n > 0 ? "，已隐藏 " + n + " 本" : ""));
        }
        TextView imp = findViewById(R.id.tv_import_status);
        if (imp != null) {
            int running = runningImportCount();
            int total;
            synchronized (importTasks) {
                total = importTasks.size();
            }
            if (running > 0) {
                imp.setText("正在导入 " + running + " 本 · 点此查看进度");
            } else if (total > 0) {
                imp.setText(total + " 条导入记录 · 点此查看进度");
            } else {
                imp.setText("暂无导入任务");
            }
        }
        TextView src = findViewById(R.id.tv_sources_status);
        if (src != null) src.setText(SourceManager.statusText());
    }

    private void applyStatusBar() {
        getWindow().setStatusBarColor(getResources().getColor(R.color.paper));
        boolean dark = prefs != null && prefs.getBoolean("dark_mode", false);
        int flags = getWindow().getDecorView().getSystemUiVisibility();
        if (dark) {
            flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        } else {
            flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (dark) {
                flags &= ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            } else {
                flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            }
        }
        getWindow().getDecorView().setSystemUiVisibility(flags);
    }

    // ---------------------------------------------------------------- 设置

    private void showSettings() {
        page = PAGE_SETTINGS;
        returnToPrivacy = false;
        setContentView(R.layout.activity_settings);
        applyStatusBar();

        findViewById(R.id.btn_back).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showHome(); }
        });
        findViewById(R.id.btn_privacy).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                openPrivacyGate();
            }
        });
        findViewById(R.id.row_signer).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, SignerActivity.class));
            }
        });
        findViewById(R.id.row_import_tasks).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showInfo(); }
        });
        findViewById(R.id.row_sources).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showSources(); }
        });
        View rowExport = findViewById(R.id.row_export);
        if (rowExport != null) {
            rowExport.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { exportShelfTxt(); }
            });
        }
        TextView exportStatus = findViewById(R.id.tv_export_status);
        if (exportStatus != null) {
            int n = loadShelf().size();
            exportStatus.setText(n == 0
                    ? "书架还没有书"
                    : "书架 " + n + " 本，每本一个 txt，存到「下载/" + TxtExport.FOLDER + "」");
        }

        Switch dark = findViewById(R.id.sw_dark);
        dark.setChecked(prefs.getBoolean("dark_mode", false));
        dark.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                if (prefs.getBoolean("dark_mode", false) == isChecked) return;
                prefs.edit()
                        .putBoolean("dark_mode", isChecked)
                        .putBoolean("open_settings_after_recreate", true)
                        .apply();
                recreate();
            }
        });
        updateSettingsStatus();
    }

    // ---------------------------------------------------------------- 书源管理

    private void showSources() {
        page = PAGE_SOURCES;
        returnToPrivacy = false;
        setContentView(R.layout.activity_sources);
        applyStatusBar();
        findViewById(R.id.btn_back).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showSettings(); }
        });
        findViewById(R.id.btn_source_add).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showSourceAddDialog(); }
        });
        TextView summary = findViewById(R.id.tv_sources_summary);
        if (summary != null) summary.setText(SourceManager.statusText());
        renderSourceRows();
    }

    private void renderSourceRows() {
        LinearLayout box = findViewById(R.id.source_list);
        if (box == null) return;
        box.removeAllViews();
        TextView summary = findViewById(R.id.tv_sources_summary);
        if (summary != null) summary.setText(SourceManager.statusText());
        for (final BookSource s : SourceManager.all()) {
            View row = getLayoutInflater().inflate(R.layout.item_source, box, false);
            TextView name = row.findViewById(R.id.tv_source_name);
            TextView tag = row.findViewById(R.id.tv_source_tag);
            TextView desc = row.findViewById(R.id.tv_source_desc);
            Switch sw = row.findViewById(R.id.sw_source);
            TextView del = row.findViewById(R.id.btn_source_delete);

            name.setText(s.name);
            tag.setText(s.builtin ? "内置" : "自定义");
            String typeLabel;
            if ("fanqie".equals(s.type)) typeLabel = "官方书城";
            else if ("qimao".equals(s.type)) typeLabel = "原生接口";
            else typeLabel = "CSS 规则";
            String searchHint = "legado".equals(s.type) ? "支持搜索 / 分类 / 目录 / 正文"
                    : "qimao".equals(s.type) ? "支持搜索 / 分类 / 目录 / 正文"
                    : "搜索与推荐由 App 内置";
            desc.setText(typeLabel + " · " + searchHint + (s.enabled ? "" : " · 已关闭"));

            sw.setOnCheckedChangeListener(null);
            sw.setChecked(s.enabled);
            sw.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
                @Override public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                    SourceManager.setEnabled(s.id, isChecked);
                    if (!isChecked && recommendSourceId.equals(s.id)) {
                        recommendSourceId = "";
                    }
                    if (!isChecked && findSourceId.equals(s.id)) {
                        findSourceId = "fanqie";
                    }
                    renderSourceRows();
                }
            });
            del.setVisibility(s.builtin ? View.GONE : View.VISIBLE);
            del.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { confirmRemoveSource(s); }
            });
            box.addView(row);
        }
    }

    private void confirmRemoveSource(final BookSource s) {
        new AlertDialog.Builder(this)
                .setTitle("删除书源「" + s.name + "」")
                .setMessage("删除后不再出现在推荐和找书里。已经导入到书架的书和正文不受影响。")
                .setPositiveButton("删除", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) {
                        if (SourceManager.remove(s.id)) {
                            toast("已删除书源「" + s.name + "」");
                            renderSourceRows();
                        }
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showSourceAddDialog() {
        new AlertDialog.Builder(this)
                .setTitle("添加书源")
                .setItems(new String[]{"从文件导入 JSON", "粘贴 JSON 内容"},
                        new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface dialog, int which) {
                                if (which == 0) pickSourceFile();
                                else showPasteSourceDialog();
                            }
                        })
                .show();
    }

    private void pickSourceFile() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                "application/json", "text/plain", "application/octet-stream"});
        startActivityForResult(intent, REQ_SOURCE);
    }

    private void showPasteSourceDialog() {
        final EditText input = new EditText(this);
        input.setHint("粘贴 Legado 或七猫书源 JSON");
        input.setTextSize(13);
        input.setMinLines(6);
        input.setGravity(Gravity.TOP);
        input.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        int pad = dp(16);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad / 2, pad, 0);
        String clip = clipboardText();
        if (clip.contains("bookSourceUrl") || clip.contains("\"html\"")) {
            input.setText(clip);
        }
        box.addView(input);
        new AlertDialog.Builder(this)
                .setTitle("粘贴书源")
                .setView(box)
                .setPositiveButton("导入", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) {
                        importSourceText(input.getText().toString());
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void importSourceText(String text) {
        try {
            String names = SourceManager.addFromJson(text);
            toast("已添加书源：" + names);
            renderSourceRows();
        } catch (Exception e) {
            String msg = e.getMessage();
            toast("导入失败：" + (msg == null || msg.isEmpty() ? "格式不对" : msg));
        }
    }

    private String readUriText(Uri uri) throws Exception {
        InputStream in = getContentResolver().openInputStream(uri);
        if (in == null) throw new Exception("读不到文件");
        try {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] tmp = new byte[8192];
            int n;
            while ((n = in.read(tmp)) > 0) buf.write(tmp, 0, n);
            String text = new String(buf.toByteArray(), "UTF-8");
            if (text.startsWith("\ufeff")) text = text.substring(1);
            return text;
        } finally {
            try {
                in.close();
            } catch (Exception ignored) {
            }
        }
    }

    // ---------------------------------------------------------------- 隐私书架

    private void openPrivacyGate() {
        if (hasPrivacyPassword()) showPrivacyUnlockDialog();
        else showPrivacy();
    }

    private boolean hasPrivacyPassword() {
        String hash = prefs.getString("privacy_hash", "");
        return hash != null && !hash.isEmpty();
    }

    private void showPrivacyUnlockDialog() {
        final EditText input = new EditText(this);
        input.setHint("输入隐私密码");
        input.setSingleLine(true);
        input.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        final AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("隐私书架")
                .setMessage("输入密码后才能查看隐藏的书籍")
                .setView(input)
                .setPositiveButton("进入", null)
                .setNegativeButton("取消", null)
                .create();
        dialog.setOnShowListener(new DialogInterface.OnShowListener() {
            @Override public void onShow(DialogInterface d) {
                dialog.getButton(DialogInterface.BUTTON_POSITIVE)
                        .setOnClickListener(new View.OnClickListener() {
                            @Override public void onClick(View v) {
                                if (!checkPrivacyPassword(input.getText().toString())) {
                                    toast("密码不对");
                                    return;
                                }
                                dialog.dismiss();
                                showPrivacy();
                            }
                        });
            }
        });
        dialog.show();
    }

    private void showSetPrivacyPasswordDialog() {
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad / 2, pad, 0);
        final EditText first = new EditText(this);
        first.setHint("输入新密码（至少 4 位）");
        first.setSingleLine(true);
        first.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        final EditText second = new EditText(this);
        second.setHint("再输入一次");
        second.setSingleLine(true);
        second.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        box.addView(first);
        box.addView(second);

        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle(hasPrivacyPassword() ? "修改隐私密码" : "设置隐私密码")
                .setView(box)
                .setPositiveButton("保存", null)
                .setNegativeButton("取消", null);
        if (hasPrivacyPassword()) {
            builder.setNeutralButton("关闭密码", new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface d, int which) {
                    prefs.edit().remove("privacy_hash").remove("privacy_salt").apply();
                    reloadPrivacy();
                    toast("已关闭密码");
                }
            });
        }
        final AlertDialog dialog = builder.create();
        dialog.setOnShowListener(new DialogInterface.OnShowListener() {
            @Override public void onShow(DialogInterface d) {
                dialog.getButton(DialogInterface.BUTTON_POSITIVE)
                        .setOnClickListener(new View.OnClickListener() {
                            @Override public void onClick(View v) {
                                String a = first.getText().toString();
                                String b = second.getText().toString();
                                if (a.length() < 4) {
                                    toast("密码至少 4 位");
                                    return;
                                }
                                if (!a.equals(b)) {
                                    toast("两次输入的密码不一致");
                                    return;
                                }
                                savePrivacyPassword(a);
                                dialog.dismiss();
                                reloadPrivacy();
                                toast("密码已保存");
                            }
                        });
            }
        });
        dialog.show();
    }

    private void savePrivacyPassword(String password) {
        String salt = randomHex(16);
        prefs.edit()
                .putString("privacy_salt", salt)
                .putString("privacy_hash", privacyHash(password, salt))
                .apply();
    }

    private boolean checkPrivacyPassword(String input) {
        String salt = prefs.getString("privacy_salt", "");
        String hash = prefs.getString("privacy_hash", "");
        if (salt.isEmpty() || hash.isEmpty()) return false;
        String got = privacyHash(input, salt);
        return MessageDigest.isEqual(hash.getBytes(StandardCharsets.UTF_8),
                got.getBytes(StandardCharsets.UTF_8));
    }

    private static String privacyHash(String password, String saltHex) {
        try {
            byte[] salt = hexToBytes(saltHex);
            byte[] cur = password.getBytes(StandardCharsets.UTF_8);
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (int i = 0; i < PRIVACY_HASH_ROUNDS; i++) {
                md.reset();
                md.update(salt);
                cur = md.digest(cur);
            }
            return bytesToHex(cur);
        } catch (Exception e) {
            return "";
        }
    }

    private static String randomHex(int bytes) {
        byte[] data = new byte[bytes];
        new SecureRandom().nextBytes(data);
        return bytesToHex(data);
    }

    private static String bytesToHex(byte[] data) {
        StringBuilder sb = new StringBuilder(data.length * 2);
        for (byte b : data) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    private static byte[] hexToBytes(String hex) {
        int n = hex.length() / 2;
        byte[] out = new byte[n];
        for (int i = 0; i < n; i++) {
            out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    private void showPrivacy() {
        page = PAGE_PRIVACY;
        returnToFind = false;
        returnToPrivacy = false;
        setContentView(R.layout.activity_privacy);
        applyStatusBar();

        privacyList = findViewById(R.id.list_privacy);
        privacyEmpty = findViewById(R.id.tv_privacy_empty);
        privacyStatus = findViewById(R.id.tv_privacy_status);
        privacyPasswordBtn = findViewById(R.id.btn_private_pwd);

        findViewById(R.id.btn_back).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showSettings(); }
        });
        findViewById(R.id.btn_private_add).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showAddPrivacyDialog(); }
        });
        privacyPasswordBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showSetPrivacyPasswordDialog(); }
        });

        privacyAdapter = new PrivacyAdapter();
        privacyList.setAdapter(privacyAdapter);
        privacyList.setOnItemClickListener(new android.widget.AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(android.widget.AdapterView<?> p, View v,
                                    int position, long id) {
                if (position < 0 || position >= privacyBooks.size()) return;
                returnToPrivacy = true;
                openBook(privacyBooks.get(position).bookId);
            }
        });
        reloadPrivacy();
    }

    private void reloadPrivacy() {
        privacyBooks.clear();
        privacyBooks.addAll(loadPrivacyBooks());
        if (privacyAdapter != null) privacyAdapter.notifyDataSetChanged();
        if (privacyEmpty != null) {
            privacyEmpty.setVisibility(privacyBooks.isEmpty() ? View.VISIBLE : View.GONE);
        }
        if (privacyStatus != null) {
            privacyStatus.setText("已隐藏 " + privacyBooks.size() + " 本"
                    + (hasPrivacyPassword() ? " · 密码已开启" : " · 尚未设置密码"));
        }
        if (privacyPasswordBtn != null) {
            privacyPasswordBtn.setText(hasPrivacyPassword() ? "修改密码" : "设置密码");
        }
    }

    private void showAddPrivacyDialog() {
        final List<ShelfBook> visible = loadVisibleShelf();
        if (visible.isEmpty()) {
            toast("书架里没有可隐藏的书");
            return;
        }
        final String[] names = new String[visible.size()];
        final boolean[] checked = new boolean[visible.size()];
        for (int i = 0; i < visible.size(); i++) {
            names[i] = shelfDisplayName(visible.get(i));
        }
        new AlertDialog.Builder(this)
                .setTitle("加入隐私书架")
                .setMultiChoiceItems(names, checked, new DialogInterface.OnMultiChoiceClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which, boolean isChecked) {
                        checked[which] = isChecked;
                    }
                })
                .setPositiveButton("隐藏", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        Set<String> ids = privacyIds();
                        int added = 0;
                        for (int i = 0; i < visible.size(); i++) {
                            if (!checked[i]) continue;
                            ids.add(visible.get(i).bookId);
                            added++;
                        }
                        if (added == 0) {
                            toast("没有选择书籍");
                            return;
                        }
                        prefs.edit().putStringSet("privacy_ids", ids).apply();
                        reloadPrivacy();
                        toast("已隐藏 " + added + " 本，书架里不再显示");
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void unhideBook(ShelfBook s) {
        setPrivate(s.bookId, false);
        reloadPrivacy();
        toast("已移出隐私，回到书架");
    }

    private class PrivacyAdapter extends BaseAdapter {
        @Override public int getCount() { return privacyBooks.size(); }
        @Override public Object getItem(int i) { return privacyBooks.get(i); }
        @Override public long getItemId(int i) { return i; }

        @Override public View getView(final int i, View view, ViewGroup parent) {
            if (view == null) {
                view = getLayoutInflater().inflate(R.layout.item_privacy, parent, false);
            }
            final ShelfBook s = privacyBooks.get(i);
            TextView name = view.findViewById(R.id.tv_private_name);
            name.setText("《" + shelfDisplayName(s) + "》");
            TextView progress = view.findViewById(R.id.tv_private_progress);
            if (s.order > 0) {
                String t = s.title == null ? "" : s.title.trim();
                String prefix = "第" + s.order + "章";
                if (t.startsWith(prefix)) {
                    t = t.substring(prefix.length()).replaceFirst("^[\\s：:·\\-]+", "");
                }
                progress.setText("读到 第" + s.order + "章" + (t.isEmpty() ? "" : " · " + t));
            } else {
                progress.setText("还没开始读");
            }
            TextView local = view.findViewById(R.id.tv_private_local);
            if (isWebImported(s.bookId) && !isImported(s.bookId)) {
                ImportTask it = findImportTask(s.bookId);
                boolean running = it != null && it.isRunning();
                local.setText(running
                        ? (s.local > 0 ? "后台导入中 · 本机 " + s.local + " 章" : "后台导入中…")
                        : (s.local > 0 ? "本机已存 " + s.local + " 章 · 未导完" : "未导完，点开继续导入"));
            } else if (s.local == -2
                    || (isLocalBook(s.bookId) && !isFanqieBook(s.bookId))) {
                local.setText("已导入全本");
            } else if (s.local > 0) {
                local.setText("本机已存 " + s.local + " 章");
            } else {
                local.setText("点开可阅读");
            }
            view.findViewById(R.id.btn_private_unhide).setOnClickListener(
                    new View.OnClickListener() {
                        @Override public void onClick(View v) { unhideBook(s); }
                    });
            return view;
        }
    }

    // ---------------------------------------------------------------- 打开书

    private void openBook(final String bookId) {
        openBook(bookId, "");
    }

    private void openBook(final String bookId, final String nameHint) {
        if (!bookId.matches("\\d{6,}")) {
            toast("请输入正确的书号（纯数字）");
            return;
        }
        loading("正在获取目录…");

        pool.execute(new Runnable() {
            @Override public void run() {
                try {
                    final Api.Book b = directoryWithCache(bookId);
                    String name = prefs.getString("name_" + bookId, "");
                    if (name.equals(bookId)) name = "";
                    boolean webBook = !b.chapters.isEmpty()
                            && b.chapters.get(0).itemId != null
                            && b.chapters.get(0).itemId.startsWith("web-");
                    String hint = nameHint == null ? "" : nameHint.trim();
                    if (!hint.isEmpty()) {
                        // 分享文字 / 搜索结果是番茄当前的正式书名，优先用这个
                        name = hint;
                        prefs.edit().putBoolean("title_checked_" + bookId, true).apply();
                    }
                    if (name.isEmpty() && !b.bookName.isEmpty() && !b.bookName.equals(bookId)) {
                        name = b.bookName;
                    }
                    if (name.isEmpty() && !webBook && !b.chapters.isEmpty()) {
                        try {
                            name = Api.bookName(b.chapters.get(0).itemId);
                        } catch (Exception ignored) {
                        }
                    }
                    // 番茄改名后网页 SSR 仍可能返回旧书名；一次查官方搜索补正，结果记在 prefs
                    if (!webBook && !name.isEmpty()
                            && !prefs.getBoolean("title_checked_" + bookId, false)) {
                        prefs.edit().putBoolean("title_checked_" + bookId, true).apply();
                        String official = fanqieOfficialTitle(bookId, name);
                        if (!official.isEmpty()) name = official;
                    }
                    if (name.isEmpty() && !b.chapters.isEmpty()) name = b.chapters.get(0).title;
                    b.bookName = name.isEmpty() ? bookId : name;
                    prefs.edit().putString("name_" + bookId, b.bookName).apply();
                    final boolean addShelf = addShelfOnOpen;
                    addShelfOnOpen = false;
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (page == PAGE_FIND) {
                                setFindBusy(false, findSummary());
                            }
                            if (addShelf) addShelfEntry(bookId, b.bookName);
                            else updateShelfOfficialName(bookId, b.bookName);
                            // 点书直接进入阅读，目录在阅读页底部控制栏
                            MainActivity.this.book = b;
                            readerCameFromList = false;
                            readerControlsShown = false;
                            pendingRestoreOrder = prefs.getInt("pos_" + bookId, -1);
                            pendingRestoreOffset = savedReaderOffset(bookId);
                            showReader(savedChapterIndex(b, -1));
                        }
                    });
                } catch (final Exception e) {
                    ui.post(new Runnable() {
                        @Override public void run() {
                            loadingDone();
                            toast("打开失败：" + e.getMessage());
                            if (page == PAGE_FIND) {
                                setFindBusy(false, "打开失败：" + e.getMessage());
                            } else if (homeStatus != null) {
                                homeStatus.setText("打开失败：" + e.getMessage());
                                homeStatus.setVisibility(View.VISIBLE);
                            }
                        }
                    });
                }
            }
        });
    }

    /**
     * 换源找同名书：跳过番茄，优先用上次选过的其它书源，
     * 没有就挑第一个启用的速读谷 / 七猫 / 导入源。
     * 之前的实现直接调用 startFindSearch，而找书页默认还停在番茄，
     * 点「换源」其实又把番茄搜了一遍。
     */
    private void findAlternativeSource(String keyword) {
        BookSource pick = null;
        BookSource cur = SourceManager.get(findSourceId);
        if (cur != null && cur.enabled && !"fanqie".equals(cur.type)) pick = cur;
        if (pick == null) {
            for (BookSource s : SourceManager.enabled()) {
                if (!"fanqie".equals(s.type)) { pick = s; break; }
            }
        }
        if (pick == null) {
            toast("没有可换的书源，去「设置 → 书源」启用速读谷或七猫");
            return;
        }
        findSourceId = pick.id;
        findToken++;
        findResults.clear();
        findKeyword = "";
        findHasMore = false;
        findPaged = false;
        findLoadingMore = false;
        findSourcePage = 1;
        findScrollPos = 0;
        findScrollTop = 0;
        showFind(PAGE_LIST);
        startFindSearch(keyword);
    }

    /** 用官方搜索接口查番茄书改名后的当前书名（网页 SSR 经常还停在旧书名）。 */
    private String fanqieOfficialTitle(String bookId, String keyword) {
        if (!MobileApi.isReady() || bookId == null || !bookId.matches("\\d{6,}")) return "";
        String kw = keyword == null ? "" : keyword.trim();
        if (kw.isEmpty()) return "";
        try {
            MobileApi.SearchPage page = MobileApi.searchBooksPage(
                    kw, decoder, 0, 10, "", "");
            for (Api.BookInfo info : page.books) {
                if (bookId.equals(info.bookId) && info.bookName != null
                        && !info.bookName.trim().isEmpty()) {
                    return info.bookName.trim();
                }
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    private Api.Book directoryWithCache(String bookId) throws Exception {
        // 网页导入：目录第一项的 item_id 是 web-N，说明整本目录和正文都在本机
        Api.Book local = loadDirectory(bookId);
        boolean webBook = local != null && !local.chapters.isEmpty()
                && local.chapters.get(0).itemId != null
                && local.chapters.get(0).itemId.startsWith("web-");
        if (isWebImported(bookId) || webBook) {
            if (local != null) return local;
        }
        // 番茄书是连载的：整本下载过也要先问一次目录，否则新章节永远看不到。
        // txt/pdf 导入和网页导入的目录是固定的，直接读本机。
        if (new File(getCacheDir(), "imported_" + bookId).exists()
                && !isFanqieBook(bookId)) {
            Api.Book cached = loadDirectory(bookId);
            if (cached != null) return cached;
        }
        // 已整本下载过的番茄书：目录还是要刷新（拿新章节），但网络不通时别久等
        final boolean offlineFirst = new File(getCacheDir(),
                "imported_" + bookId).exists() && isFanqieBook(bookId);
        try {
            Api.Book b = offlineFirst
                    ? Api.directory(bookId, 5000, 8000)
                    : Api.directory(bookId);
            saveDirectory(b);
            return b;
        } catch (Exception e) {
            Api.Book cached = loadDirectory(bookId);
            if (cached != null) return cached;
            throw e;
        }
    }

    // ---------------------------------------------------------------- 导入全本

    private static final int REQ_IMPORT = 1001;
    private static final int REQ_SOURCE = 1002;

    private void pickFile() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                "text/plain", "text/markdown", "application/pdf",
                "application/octet-stream"});
        startActivityForResult(intent, REQ_IMPORT);
    }

    /** 「导入」先问一句：本机文件还是网页链接。 */
    private void showImportChooser() {
        new AlertDialog.Builder(this)
                .setTitle("导入")
                .setItems(new String[]{
                        "从本机文件导入（txt / md / pdf）",
                        "从链接导入（番茄分享 / 网页小说）"},
                        new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface dialog, int which) {
                                if (which == 0) pickFile();
                                else showLinkImport();
                            }
                        })
                .show();
    }

    private void showLinkImport() {
        final EditText input = new EditText(this);
        input.setHint("粘贴小说链接，例如 https://changdunovel.com/t/…");
        input.setTextSize(14);
        input.setMinLines(2);
        input.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_URI);
        String clip = clipboardText();
        if (firstUrl(clip) != null) {
            input.setText(clip);
            input.setSelection(clip.length());
        }

        TextView tip = new TextView(this);
        tip.setText("支持番茄分享链接、笔趣阁等书页或章节链接。\n"
                + "先把整本目录加入书架，正文在后台逐章抓取；导入期间可以随时打开阅读，\n"
                + "章节多的书需要等一会儿，抓完断网也能看。");
        tip.setTextSize(12);
        tip.setTextColor(getResources().getColor(R.color.muted));

        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad / 2, pad, 0);
        box.addView(tip);
        box.addView(input);

        new AlertDialog.Builder(this)
                .setTitle("从链接导入")
                .setView(box)
                .setPositiveButton("抓取导入", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        String url = input.getText().toString().trim();
                        if (url.isEmpty()) toast("先粘贴小说链接");
                        else startLinkImport(url);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private String clipboardText() {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null && cm.hasPrimaryClip() && cm.getPrimaryClip() != null
                    && cm.getPrimaryClip().getItemCount() > 0) {
                CharSequence t = cm.getPrimaryClip().getItemAt(0).coerceToText(this);
                return t == null ? "" : t.toString().trim();
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    /** 解析链接：番茄链接直接打开，其它站点抓目录和全文存成本机书。 */
    private void startLinkImport(final String raw) {
        String link = normalizeLink(raw);
        if (link == null) {
            toast("没找到链接，请粘贴以 http 开头的网址");
            return;
        }
        String titleHint = titleHintFrom(raw);
        if (runningImportCount() >= MAX_PARALLEL_IMPORT) {
            // 并发名额满了就排队，等前面的任务结束自动开始
            enqueueLinkImport(link, titleHint);
            return;
        }
        startLinkImportNow(link, titleHint);
    }

    /** 把用户给的文字整理成链接（允许粘贴不带 http:// 的网址）。 */
    private String normalizeLink(String raw) {
        String link = firstUrl(raw);
        if (link == null) {
            String t = raw == null ? "" : raw.trim();
            if (t.matches("(?i)^(www\\.)?[a-z0-9-]+(\\.[a-z0-9-]+)+(/\\S*)?$")) {
                link = t;
            }
        }
        return link;
    }

    /** 真正开始导一个链接；调用前已确认有并发名额。 */
    private void startLinkImportNow(final String url) {
        startLinkImportNow(url, "");
    }

    private void startLinkImportNow(final String url, final String titleHint) {
        importNotice = "";
        ensureNotifyPermission();
        toast("正在解析链接…");
        // 先占一个名额，避免解析期间被超额提交
        pendingImports.incrementAndGet();
        importPool.execute(new Runnable() {
            @Override public void run() {
                boolean reserved = true;
                ImportTask created = null;
                try {
                    final WebImport.Source src = WebImport.resolve(url);
                    if (src.isFanqie()) {
                        final String id = src.fanqieBookId;
                        pendingImports.decrementAndGet();
                        reserved = false;
                        ui.post(new Runnable() {
                            @Override public void run() {
                                loadingDone();
                                toast("已识别番茄书号 " + id);
                                addShelfOnOpen = true;
                                openBook(id, titleHint);
                            }
                        });
                        return;
                    }

                    final int total = src.chapters.size();
                    if (total == 0) throw new Exception("没找到章节");
                    final String bookName = src.title.isEmpty() ? "网页导入" : src.title;
                    final String bookId = TextBook.bookId(bookName + "|" + src.url, 0);
                    rememberCover(bookId, src.coverUrl);
                    final ImportTask task = createImportTask(
                            bookId, bookName, "web", url);
                    created = task;
                    // 任务已经建好，名额转交给任务本身
                    pendingImports.decrementAndGet();
                    reserved = false;

                    // 先把整本目录 + 每章源地址存好，正文由 runWebImport 在后台补。
                    final Api.Book webBook = buildWebBook(bookId, bookName, src);
                    saveWebImportMeta(bookId, bookName, src);
                    saveDirectory(webBook);

                    ui.post(new Runnable() {
                        @Override public void run() {
                            // 目录到手就先上架，抓正文只是把剩余章节补齐
                            addShelfEntry(bookId, bookName);
                            if (page == PAGE_INFO) refreshInfoTasks();
                            else if (page == PAGE_HOME) refreshHomeShelfAfterImport();
                            toast("已开始导入《" + bookName + "》，可在书架打开阅读");
                        }
                    });
                    reportImportProgress(task, 0, total);

                    runWebImport(task, src, webBook.chapters);
                } catch (final Exception e) {
                    final String msg = "导入失败：" + shortError(e);
                    // 任务已经建好却没能开始抓：标记失败把名额还回去，排队的不至于卡死
                    if (created != null) finishImportTask(created, "failed", msg);
                    else ui.post(new Runnable() {
                        @Override public void run() {
                            toast(msg);
                        }
                    });
                } finally {
                    if (reserved) pendingImports.decrementAndGet();
                }
            }
        });
    }

    // ------------------------------------------------------------ 书源导入：先上架，再后台逐章抓

    /** 从书源导入一本：取目录 → 立刻上架 → 后台按章抓正文。 */
    private void startSourceImport(final BookSource src, final Api.BookInfo info) {
        if (src == null || info == null) return;
        String bookUrl = info.bookUrl == null ? "" : info.bookUrl.trim();
        if (bookUrl.isEmpty()) {
            toast("这本书没有可用的地址");
            return;
        }
        if (runningImportCount() >= MAX_PARALLEL_IMPORT) {
            toast("同时最多导入 " + MAX_PARALLEL_IMPORT + " 本，等有任务结束再试");
            return;
        }
        importNotice = "";
        ensureNotifyPermission();
        toast("正在从「" + src.name + "」取目录…");
        pendingImports.incrementAndGet();
        importPool.execute(new Runnable() {
            @Override public void run() {
                boolean reserved = true;
                try {
                    List<BookSource.TocItem> toc = src.toc(bookUrl);
                    if (toc == null || toc.isEmpty()) throw new Exception("没找到章节");
                    final String bookName = info.bookName == null || info.bookName.trim().isEmpty()
                            ? "书源导入" : info.bookName.trim();
                    final String bookId = TextBook.bookId(
                            bookName + "|" + src.id + "|" + bookUrl, 0);
                    if (isImportingBook(bookId)) throw new Exception("这本书正在导入中");
                    rememberCover(bookId, info.coverUrl);

                    WebImport.Source ws = new WebImport.Source();
                    ws.url = bookUrl;
                    ws.title = bookName;
                    ws.sourceId = src.id;
                    ws.author = info.author == null ? "" : info.author;
                    ws.intro = info.abstractText == null ? "" : info.abstractText;
                    ws.category = info.category == null ? "" : info.category;
                    for (BookSource.TocItem t : toc) {
                        ws.chapters.add(new WebImport.Chapter(t.title, t.url));
                    }

                    final ImportTask task = createImportTask(
                            bookId, bookName, "web", bookUrl);
                    pendingImports.decrementAndGet();
                    reserved = false;

                    final Api.Book webBook = buildWebBook(bookId, bookName, ws);
                    saveWebImportMeta(bookId, bookName, ws);
                    saveDirectory(webBook);

                    ui.post(new Runnable() {
                        @Override public void run() {
                            addShelfEntry(bookId, bookName);
                            if (page == PAGE_INFO) refreshInfoTasks();
                            else if (page == PAGE_HOME) refreshHomeShelfAfterImport();
                            toast("已开始导入《" + bookName + "》，可在书架打开阅读");
                        }
                    });
                    reportImportProgress(task, 0, ws.chapters.size());
                    runWebImport(task, ws, webBook.chapters);
                } catch (final Exception e) {
                    final String msg = "导入失败：" + shortError(e);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            toast(msg);
                        }
                    });
                } finally {
                    if (reserved) pendingImports.decrementAndGet();
                }
            }
        });
    }

    // ------------------------------------------------------------ 网页导入：先上架，再后台逐章抓

    /** 网页导入的元数据：书页地址 + 每章正文地址，供后台补章和阅读页现抓。 */
    private File webMetaFile(String bookId) {
        return new File(getCacheDir(), "web_" + bookId + ".json");
    }

    private boolean isWebImported(String bookId) {
        return bookId != null && !bookId.isEmpty() && webMetaFile(bookId).exists();
    }

    private Api.Book buildWebBook(String bookId, String bookName, WebImport.Source src) {
        Api.Book b = new Api.Book();
        b.bookId = bookId;
        b.bookName = bookName;
        for (int i = 0; i < src.chapters.size(); i++) {
            WebImport.Chapter wc = src.chapters.get(i);
            Api.Chapter c = new Api.Chapter();
            c.itemId = "web-" + (i + 1);
            c.title = wc.title;
            c.order = i + 1;
            c.locked = false;
            b.chapters.add(c);
        }
        return b;
    }

    private void saveWebImportMeta(String bookId, String bookName, WebImport.Source src) {
        try {
            // 目录顺序变了（例如站点重复章节被去重）：旧缓存是按旧章号存的，
            // 继续用会串章。目录和上一次不一样时直接清掉这本书的正文缓存。
            boolean sameDirectory = false;
            boolean hadOld = false;
            try {
                JSONObject old = new JSONObject(readText(webMetaFile(bookId)));
                JSONArray oldArr = old.optJSONArray("chapters");
                hadOld = true;
                if (oldArr != null && oldArr.length() == src.chapters.size()) {
                    sameDirectory = true;
                    for (int i = 0; i < oldArr.length(); i++) {
                        JSONObject oc = oldArr.optJSONObject(i);
                        if (oc == null
                                || !src.chapters.get(i).url.equals(oc.optString("url", ""))) {
                            sameDirectory = false;
                            break;
                        }
                    }
                }
            } catch (Exception ignored) {
            }
            if (hadOld && !sameDirectory) {
                deleteRecursive(new File(getCacheDir(), "ch_" + bookId));
                List<String> keys = new ArrayList<>();
                for (String k : memCache.keySet()) {
                    if (k.startsWith(bookId + ":")) keys.add(k);
                }
                for (String k : keys) memCache.remove(k);
            }

            JSONObject o = new JSONObject();
            o.put("url", src.url);
            o.put("sourceId", src.sourceId == null ? "" : src.sourceId);
            o.put("title", bookName);
            o.put("author", src.author == null ? "" : src.author);
            o.put("intro", src.intro == null ? "" : src.intro);
            o.put("category", src.category == null ? "" : src.category);
            JSONArray arr = new JSONArray();
            for (WebImport.Chapter ch : src.chapters) {
                JSONObject c = new JSONObject();
                c.put("title", ch.title);
                c.put("url", ch.url);
                arr.put(c);
            }
            o.put("chapters", arr);
            FileOutputStream out = new FileOutputStream(webMetaFile(bookId));
            out.write(o.toString().getBytes("UTF-8"));
            out.close();
            // 目录可能变长了：先撤掉“已导入全本”标记，等后台补齐再打上
            new File(getCacheDir(), "imported_" + bookId).delete();
            webUrlCache.remove(bookId);
            webSourceIdCache.put(bookId, src.sourceId == null ? "" : src.sourceId);
            prefs.edit().putString("name_" + bookId, bookName).apply();
        } catch (Exception ignored) {
        }
    }

    private String webChapterUrl(String bookId, int order) {
        List<String> urls = webUrlCache.get(bookId);
        if (urls == null) {
            urls = new ArrayList<>();
            try {
                JSONObject o = new JSONObject(readText(webMetaFile(bookId)));
                JSONArray arr = o.optJSONArray("chapters");
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject c = arr.optJSONObject(i);
                        urls.add(c == null ? "" : c.optString("url", ""));
                    }
                }
            } catch (Exception ignored) {
            }
            webUrlCache.put(bookId, urls);
        }
        int idx = order - 1;
        return idx >= 0 && idx < urls.size() ? urls.get(idx) : "";
    }

    /** 这本书来自哪个书源；空串表示通用网页抓取。 */
    private String webSourceId(String bookId) {
        String cached = webSourceIdCache.get(bookId);
        if (cached != null) return cached;
        String found = "";
        try {
            JSONObject o = new JSONObject(readText(webMetaFile(bookId)));
            found = o.optString("sourceId", "");
        } catch (Exception ignored) {
        }
        webSourceIdCache.put(bookId, found);
        return found;
    }

    /** 按书源取一章正文；没有来源时退回通用网页抓取。 */
    private String fetchImportText(String bookId, String url) throws Exception {
        String sourceId = webSourceId(bookId);
        if (!sourceId.isEmpty()) {
            BookSource src = SourceManager.get(sourceId);
            if (src != null) return src.content(url);
            throw new Exception("原书源已删除，暂时取不到这一章");
        }
        return WebImport.fetchChapterText(url);
    }

    /** 抓一章网页正文：阅读页现读和后台补章共用。 */
    private Api.Content fetchWebChapter(String bookId, Api.Chapter ch) {
        String url = webChapterUrl(bookId, ch.order);
        if (url.isEmpty()) return null;
        try {
            String text = fetchImportText(bookId, url);
            if (text == null || text.isEmpty()) return null;
            Api.Content c = new Api.Content();
            c.title = ch.title;
            c.text = text;
            c.wordNumber = text.length();
            c.trial = false;
            return c;
        } catch (Exception ignored) {
            return null;
        }
    }

    /** 后台逐章补正文；随时可以从书架打开阅读，没轮到的章节会现抓。 */
    private void runWebImport(final ImportTask task,
                              WebImport.Source src, List<Api.Chapter> chapters) {
        final String bookId = task.bookId;
        final String bookName = task.title;
        final int total = chapters.size();
        int missStreak = 0;
        int stalls = 0;
        for (int i = 0; i < total; i++) {
            if (task.cancelled) {
                finishImportTask(task, "paused",
                        "已停止导入《" + bookName + "》，已抓到的章节还在书架里");
                return;
            }
            Api.Chapter ch = chapters.get(i);
            boolean fetched = false;
            if (readChapterCache(bookId, ch.order) != null) {
                missStreak = 0;
            } else {
                Api.Content c = null;
                // 单章重试：网络抖动或站点临时拦截不该造成永久缺章
                for (int attempt = 0; attempt < 3 && c == null; attempt++) {
                    if (attempt > 0) sleepQuietly(600);
                    try {
                        String text = fetchImportText(bookId, src.chapters.get(i).url);
                        if (text != null && !text.isEmpty()) {
                            c = new Api.Content();
                            c.title = ch.title;
                            c.text = text;
                            c.wordNumber = text.length();
                            c.trial = false;
                        }
                    } catch (Exception e) {
                        android.util.Log.w("FanqieImport", "第 " + ch.order + " 章抓取失败", e);
                    }
                }
                if (c != null) {
                    writeChapterCache(bookId, ch.order, c);
                    memCache.put(bookId + ":" + ch.order, c);
                    fetched = true;
                    missStreak = 0;
                    task.failedOrders.remove(ch.order);
                    // 第一章抓到就上架，书可以立刻打开阅读
                    if (i == 0) {
                        ui.post(new Runnable() {
                            @Override public void run() {
                                addShelfEntry(bookId, bookName);
                                if (page == PAGE_HOME) refreshHomeShelfAfterImport();
                            }
                        });
                    }
                } else {
                    missStreak++;
                    task.failedOrders.add(ch.order);
                }
            }
            if ((i + 1) % 5 == 0 || i == total - 1) {
                reportImportProgress(task, i + 1, total);
            }
            if (fetched) sleepQuietly(150);
            // 连续抓不到多半是被站点临时拦截：拉长间隔接着抓，绝不整本停在中途
            if (missStreak >= 8) {
                missStreak = 0;
                stalls++;
                if (stalls > 8) {
                    // 站点整体拒绝服务（连续几十章都拿不到）：先停，几分钟后自动继续，
                    // 已经抓到的章节都在，剩下的下次接着抓
                    pauseImportBySite(task, total);
                    return;
                }
                sleepQuietly(Math.min(30000L, 2000L * stalls));
            }
        }

        // 第二遍：把这一轮漏掉的章节再补一次，站点偶发拦截不该变成永久缺章
        if (!task.cancelled && !task.failedOrders.isEmpty()) {
            List<Integer> retry = new ArrayList<>(task.failedOrders);
            for (int order : retry) {
                if (task.cancelled) break;
                if (readChapterCache(bookId, order) != null) {
                    task.failedOrders.remove(order);
                    continue;
                }
                int idx = order - 1;
                if (idx < 0 || idx >= src.chapters.size()) continue;
                try {
                    String text = fetchImportText(bookId, src.chapters.get(idx).url);
                    if (text != null && !text.isEmpty()) {
                        Api.Content c = new Api.Content();
                        c.title = chapters.get(idx).title;
                        c.text = text;
                        c.wordNumber = text.length();
                        c.trial = false;
                        writeChapterCache(bookId, order, c);
                        memCache.put(bookId + ":" + order, c);
                        task.failedOrders.remove(order);
                    }
                } catch (Exception ignored) {
                }
                sleepQuietly(200);
            }
        }
        postImportFinished(task, total, task.failedOrders.isEmpty());
    }

    /** 导入收尾统一回主线程，避免在后台线程改界面。 */
    private void postImportFinished(final ImportTask task, final int total,
                                    final boolean completed) {
        final String bookId = task.bookId;
        final String bookName = task.title;
        if (completed && cachedChapterCount(bookId) >= total) {
            try {
                new File(getCacheDir(), "imported_" + bookId).createNewFile();
            } catch (Exception ignored) {
            }
        }
        final int saved = cachedChapterCount(bookId);
        final boolean done = completed && saved >= total;
        final String msg = done
                ? "已导入《" + bookName + "》共 " + total + " 章"
                : "导入未完成：《" + bookName + "》已存 " + saved + "/" + total
                        + " 章，缺 " + Math.max(0, total - saved) + " 章，可在「信息」里补抓";
        finishImportTask(task, done ? "done" : "paused", msg);
        if (done) {
            // 抓完了就把自动重试的计数清掉，下次有新章节还能再来
            prefs.edit().remove("autoresume_" + bookId).apply();
        } else if (!task.cancelled) {
            // 还缺章：过几分钟自动接着抓，不用用户自己去点
            scheduleAutoResume(bookId);
        }
    }

    /** 从本机保存的网页导入记录里恢复目录和章节地址。 */
    private WebImport.Source loadWebSource(String bookId) {
        try {
            JSONObject o = new JSONObject(readText(webMetaFile(bookId)));
            WebImport.Source src = new WebImport.Source();
            src.url = o.optString("url");
            src.sourceId = o.optString("sourceId", "");
            webSourceIdCache.put(bookId, src.sourceId);
            src.title = o.optString("title");
            src.author = o.optString("author");
            src.intro = o.optString("intro");
            src.category = o.optString("category");
            JSONArray arr = o.optJSONArray("chapters");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject c = arr.optJSONObject(i);
                    if (c == null) continue;
                    src.chapters.add(new WebImport.Chapter(
                            c.optString("title"), c.optString("url")));
                }
            }
            return src.chapters.isEmpty() ? null : src;
        } catch (Exception e) {
            return null;
        }
    }

    /** 网页导入没抓完（比如中途退了 App），接着抓剩下的。 */
    private void resumeWebImport(final String bookId, final String bookName) {
        resumeWebImport(bookId, bookName, false);
    }

    /**
     * @param quiet true = 自动续传，不弹提示，避免每次回书架都打扰
     */
    private void resumeWebImport(final String bookId, final String bookName,
                                 final boolean quiet) {
        ensureNotifyPermission();
        if (!quiet) toast("正在继续导入…");
        importPool.execute(new Runnable() {
            @Override public void run() {
                try {
                    WebImport.Source src = loadWebSource(bookId);
                    if (src == null) throw new Exception("找不到导入记录");
                    final ImportTask task = createImportTask(
                            bookId, bookName, "web", "");
                    final int total = src.chapters.size();
                    task.done = cachedChapterCount(bookId);
                    task.total = total;
                    Api.Book b = buildWebBook(bookId, bookName, src);
                    saveDirectory(b);
                    saveWebImportMeta(bookId, bookName, src);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (page == PAGE_INFO) refreshInfoTasks();
                            if (!quiet) toast("继续导入《" + bookName + "》，进度见「信息」");
                        }
                    });
                    reportImportProgress(task, task.done, total);
                    runWebImport(task, src, b.chapters);
                } catch (final Exception e) {
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (!quiet) toast("继续导入失败：" + shortError(e));
                        }
                    });
                }
            }
        });
    }

    /** 站点限流整本停一下：把进度写清楚，几分钟后自动接着抓。 */
    private void pauseImportBySite(final ImportTask task, final int total) {
        final int saved = cachedChapterCount(task.bookId);
        finishImportTask(task, "paused", "站点临时限流：《" + task.title + "》已存 "
                + saved + "/" + total + " 章，稍后自动继续");
        scheduleAutoResume(task.bookId);
    }

    private void scheduleAutoResume(final String bookId) {
        scheduleAutoResume(bookId, 5 * 60 * 1000L, 5, false);
    }

    /** 番茄下载被限流：2 / 4 / 8 / 16 / 32 分钟退避重试，最多 6 次，避免一直撞风控。 */
    private void scheduleFanqieAutoResume(final String bookId) {
        scheduleAutoResume(bookId, 2 * 60 * 1000L, 6, true);
    }

    /**
     * 自动续传：导入没跑完（限流、进程被杀、切后台）时，过一会儿自己接着抓，
     * 不需要用户再去点「继续导入」。同一本书最多自动重试 maxTries 次，避免站点恢复不了时反复撞。
     */
    private void scheduleAutoResume(final String bookId, final long delayMs,
                                    final int maxTries, final boolean backoff) {
        if (bookId == null || bookId.isEmpty()) return;
        int tried = prefs.getInt("autoresume_" + bookId, 0);
        if (tried >= maxTries) return;
        prefs.edit().putInt("autoresume_" + bookId, tried + 1).apply();
        long wait = delayMs;
        if (backoff) {
            wait = Math.min(30 * 60 * 1000L, delayMs << Math.min(tried, 4));
        }
        ui.postDelayed(new Runnable() {
            @Override public void run() {
                if (isFinishing()) return;
                ImportTask t = findImportTask(bookId);
                if (t == null || t.isRunning() || t.userStopped) return;
                if (isImported(bookId)) return;
                if (t.total > 0 && cachedChapterCount(bookId) >= t.total
                        && t.failedOrders.isEmpty()) return;
                if (runningImportCount() >= MAX_PARALLEL_IMPORT) {
                    // 名额满了，等一会儿再来
                    ui.postDelayed(this, 60 * 1000L);
                    return;
                }
                if (isWebImported(bookId)) {
                    if (!isImported(bookId)) resumeWebImport(bookId, t.title, true);
                    return;
                }
                if ("fanqie".equals(t.kind) && !downloadingBooks.contains(bookId)) {
                    Api.Book b = loadDirectory(bookId);
                    if (b != null && !b.chapters.isEmpty()) {
                        startDownload(b, true);
                    }
                }
            }
        }, Math.max(1000L, wait));
    }

    /** 打开 App / 回到书架时，把上次没抓完的导入自动接上（用户主动停的不算）。 */
    private void autoResumeImports() {
        if (resumeChecked) return;
        resumeChecked = true;
        List<String[]> webTodo = new ArrayList<>();
        List<String[]> fanqieTodo = new ArrayList<>();
        synchronized (importTasks) {
            for (ImportTask t : importTasks) {
                if (t.userStopped || t.isRunning()) continue;
                if (t.total > 0 && cachedChapterCount(t.bookId) >= t.total
                        && t.failedOrders.isEmpty()) continue;
                if ("web".equals(t.kind) && isWebImported(t.bookId)
                        && !isImported(t.bookId)) {
                    webTodo.add(new String[]{t.bookId, t.title});
                } else if ("fanqie".equals(t.kind) && !"failed".equals(t.state)
                        && (t.failedOrders.size() > 0 || t.done < t.total)) {
                    // 只接被限流暂停 / 进程中断的番茄下载；普通失败留给用户手动补抓
                    fanqieTodo.add(new String[]{t.bookId, t.title});
                }
            }
        }
        for (String[] item : webTodo) {
            if (runningImportCount() >= MAX_PARALLEL_IMPORT) break;
            resumeWebImport(item[0], item[1], true);
        }
        for (String[] item : fanqieTodo) {
            if (runningImportCount() >= MAX_PARALLEL_IMPORT) break;
            Api.Book b = loadDirectory(item[0]);
            if (b != null && !b.chapters.isEmpty()) startDownload(b, true);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_IMPORT && resultCode == RESULT_OK
                && data != null && data.getData() != null) {
            importFile(data.getData());
        } else if (requestCode == REQ_SOURCE && resultCode == RESULT_OK
                && data != null && data.getData() != null) {
            try {
                importSourceText(readUriText(data.getData()));
            } catch (Exception e) {
                toast("读取书源文件失败：" + shortError(e));
            }
        }
    }

    // ------------------------------------------------------------ 后台导入

    private void ensureNotifyPermission() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            try {
                requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"},
                        REQ_NOTIFY);
            } catch (Exception ignored) {
            }
        }
    }

    /** 正在解析链接、还没建任务的导入（也算占一个名额）。 */
    private static final java.util.concurrent.atomic.AtomicInteger pendingImports =
            new java.util.concurrent.atomic.AtomicInteger(0);

    /** 链接最多能排多少个：超额提交先排队，前面的导完自动开始，不再直接报错。 */
    private static final int MAX_QUEUED_IMPORTS = 20;

    /** 排队的链接（先进先出）。 */
    private final List<String> linkImportQueue = new ArrayList<>();

    /** 排队的分享标题提示（只在内存里；重启后靠官方搜索接口补书名）。 */
    private final Map<String, String> linkTitleHints = new HashMap<>();

    /** 链接先排队，等前面任务腾出名额自动开始。 */
    private void enqueueLinkImport(String url, String titleHint) {
        int position;
        synchronized (linkImportQueue) {
            int idx = linkImportQueue.indexOf(url);
            if (idx >= 0) {
                if (titleHint != null && !titleHint.isEmpty()) {
                    linkTitleHints.put(url, titleHint);
                }
                toast("这个链接已经在排队（第 " + (idx + 1) + " 位），导完会自动开始");
                return;
            }
            if (linkImportQueue.size() >= MAX_QUEUED_IMPORTS) {
                toast("排队的书太多了（最多 " + MAX_QUEUED_IMPORTS + " 个），等导完再添加");
                return;
            }
            linkImportQueue.add(url);
            if (titleHint != null && !titleHint.isEmpty()) linkTitleHints.put(url, titleHint);
            position = linkImportQueue.size();
        }
        persistLinkQueue();
        toast("已排队（第 " + position + " 位）：前面的导完会自动开始");
    }

    /** 有空位就把排队里的链接放出来接着导。 */
    private void pumpLinkImportQueue() {
        for (int guard = 0; guard < MAX_QUEUED_IMPORTS; guard++) {
            String next;
            String hint;
            synchronized (linkImportQueue) {
                if (linkImportQueue.isEmpty()) return;
                if (runningImportCount() >= MAX_PARALLEL_IMPORT) return;
                next = linkImportQueue.remove(0);
                hint = linkTitleHints.remove(next);
            }
            persistLinkQueue();
            startLinkImportNow(next, hint == null ? "" : hint);
        }
    }

    /** 排队表写盘：App 被杀掉后还能接着导。 */
    private void persistLinkQueue() {
        if (prefs == null) return;
        try {
            JSONArray arr = new JSONArray();
            synchronized (linkImportQueue) {
                for (String u : linkImportQueue) arr.put(u);
            }
            prefs.edit().putString("link_queue", arr.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    /** 启动时把上次没导完的排队链接读回来。 */
    private void restoreLinkQueue() {
        if (prefs == null) return;
        String raw = prefs.getString("link_queue", "");
        if (raw == null || raw.isEmpty()) return;
        try {
            JSONArray arr = new JSONArray(raw);
            synchronized (linkImportQueue) {
                linkImportQueue.clear();
                for (int i = 0; i < arr.length(); i++) {
                    String u = arr.optString(i, "");
                    if (!u.isEmpty()) linkImportQueue.add(u);
                }
            }
        } catch (Exception ignored) {
        }
    }

    /** 正在跑的导入任务数（含还在解析链接的）。 */
    private int runningImportCount() {
        return runningTaskCount() + pendingImports.get();
    }

    /** 已经建了任务的、正在跑的导入数。 */
    private int runningTaskCount() {
        int n = 0;
        synchronized (importTasks) {
            for (ImportTask t : importTasks) if (t.isRunning()) n++;
        }
        return n;
    }

    /** 这本书当前是否正在导入。 */
    private boolean isImportingBook(String bookId) {
        ImportTask t = findImportTask(bookId);
        return t != null && t.isRunning();
    }

    /** 按 bookId 找任务。 */
    private ImportTask findImportTask(String bookId) {
        if (bookId == null) return null;
        synchronized (importTasks) {
            for (ImportTask t : importTasks) {
                if (bookId.equals(t.bookId)) return t;
            }
        }
        return null;
    }

    /** 新建或复用一条导入任务，加入任务表。 */
    private ImportTask createImportTask(String bookId, String title,
                                        String kind, String url) {
        ImportTask t = findImportTask(bookId);
        if (t == null) {
            t = new ImportTask();
            t.bookId = bookId == null ? "" : bookId;
            t.title = title == null || title.isEmpty() ? "小说" : title;
            t.kind = kind == null ? "web" : kind;
            t.url = url == null ? "" : url;
            synchronized (importTasks) {
                importTasks.add(t);
            }
        }
        if (title != null && !title.isEmpty()) t.title = title;
        if (url != null && !url.isEmpty()) t.url = url;
        t.state = "running";
        t.cancelled = false;
        t.userStopped = false;
        persistImportTasks();
        ensureNotifyPermission();
        try {
            ImportService.start(this, t.title);
        } catch (Exception ignored) {
        }
        return t;
    }

    /** 把任务表写进偏好设置，App 被杀掉后还能恢复。 */
    private void persistImportTasks() {
        if (prefs == null) return;
        try {
            JSONArray arr = new JSONArray();
            synchronized (importTasks) {
                for (ImportTask t : importTasks) {
                    JSONObject o = new JSONObject();
                    o.put("id", t.bookId);
                    o.put("title", t.title);
                    o.put("kind", t.kind);
                    o.put("state", t.state);
                    o.put("done", t.done);
                    o.put("total", t.total);
                    o.put("url", t.url);
                    o.put("stopped", t.userStopped);
                    JSONArray fs = new JSONArray();
                    for (Integer order : t.failedOrders) fs.put(order);
                    o.put("failed", fs);
                    arr.put(o);
                }
            }
            prefs.edit().putString(TASK_LIST, arr.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    /** 从偏好设置恢复任务表（只在进程刚起来时调一次）。 */
    private void restoreImportTasks() {
        if (prefs == null) return;
        String raw = prefs.getString(TASK_LIST, "");
        if (raw == null || raw.isEmpty()) return;
        try {
            JSONArray arr = new JSONArray(raw);
            synchronized (importTasks) {
                importTasks.clear();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    ImportTask t = new ImportTask();
                    t.bookId = o.optString("id", "");
                    t.title = o.optString("title", "");
                    t.kind = o.optString("kind", "web");
                    t.state = o.optString("state", "paused");
                    t.done = o.optInt("done", 0);
                    t.total = o.optInt("total", 0);
                    t.url = o.optString("url", "");
                    JSONArray fs = o.optJSONArray("failed");
                    if (fs != null) {
                        for (int j = 0; j < fs.length(); j++) {
                            t.failedOrders.add(fs.optInt(j));
                        }
                    }
                    if (t.bookId.isEmpty()) continue;
                    t.userStopped = o.optBoolean("stopped", false);
                    // 进程重启后线程已经没了，running 一律降级为 paused
                    if ("running".equals(t.state)) t.state = "paused";
                    // 进度以磁盘上的实际缓存为准
                    int cached = cachedChapterCount(t.bookId);
                    if (cached > t.done) t.done = cached;
                    // 总章数丢失时从目录里补回来
                    if (t.total <= 0) {
                        Api.Book b = loadDirectory(t.bookId);
                        if (b != null && !b.chapters.isEmpty()) {
                            t.total = b.chapters.size();
                        }
                    }
                    importTasks.add(t);
                }
            }
        } catch (Exception ignored) {
        }
    }

    /** 结束一条导入任务：更新状态、写盘、刷新界面。 */
    private void finishImportTask(final ImportTask task, final String state,
                                  final String message) {
        task.state = state;
        task.cancelled = false;
        if (!task.bookId.isEmpty()) task.done = cachedChapterCount(task.bookId);
        persistImportTasks();
        ui.post(new Runnable() {
            @Override public void run() {
                if (page == PAGE_INFO) refreshInfoTasks();
                if (page == PAGE_HOME) {
                    importNotice = message;
                    refreshHomeShelfAfterImport();
                }
                if (appVisible && !isFinishing()) toast(message);
                else ImportService.notifyDone(MainActivity.this, message);
                updateImportNotification();
                // 名额空出来了：排队等着的链接接着导
                pumpLinkImportQueue();
            }
        });
    }

    /** 没有任务在跑时，把前台服务停掉。 */
    private void updateImportNotification() {
        if (runningImportCount() > 0) return;
        try {
            ImportService.stop(this);
        } catch (Exception ignored) {
        }
    }

    /** 后台线程调用：把导入进度同步到通知栏和书架顶部。 */
    private void reportImportProgress(final ImportTask task, final int done,
                                      final int total) {
        task.done = done;
        task.total = total;
        persistImportTasks();
        try {
            ImportService.update(this, task.title, done, total,
                    runningImportCount());
        } catch (Exception ignored) {
        }
        ui.post(new Runnable() {
            @Override public void run() {
                if (page == PAGE_INFO) refreshInfoTasks();
                // 书架上的「导入中 · 已存 x/y 章」也跟着走，别让人以为卡住了
                if (page == PAGE_HOME && shelfAdapter != null
                        && System.currentTimeMillis() - lastShelfImportRefresh > 2000) {
                    lastShelfImportRefresh = System.currentTimeMillis();
                    for (int i = 0; i < shelfBooks.size(); i++) {
                        if (shelfBooks.get(i).bookId.equals(task.bookId)) {
                            shelfBooks.get(i).local = done;
                        }
                    }
                    shelfAdapter.notifyDataSetChanged();
                }
            }
        });
    }

    /** 导入完成后刷新书架列表（不重建页面，避免打断当前操作）。 */
    private void refreshHomeShelfAfterImport() {
        if (page != PAGE_HOME || shelfAdapter == null) return;
        shelfBooks.clear();
        shelfBooks.addAll(loadVisibleShelf());
        shelfAdapter.notifyDataSetChanged();
        loadShelfLocalCounts();
        updateShelfSelectUi();
        if (shelfEmptyText != null) {
            shelfEmptyText.setVisibility(shelfBooks.isEmpty() ? View.VISIBLE : View.GONE);
        }
        if (homeStatus != null && !importNotice.isEmpty()) {
            homeStatus.setText(importNotice);
            homeStatus.setVisibility(View.VISIBLE);
            if (homeProgress != null) homeProgress.setVisibility(View.GONE);
            importNotice = "";
        }
    }

    private void importFile(final Uri uri) {
        if (runningImportCount() >= MAX_PARALLEL_IMPORT) {
            toast("同时最多导入 " + MAX_PARALLEL_IMPORT + " 本，等有任务结束再试");
            return;
        }
        ensureNotifyPermission();
        toast("正在导入…");
        // 先占一个名额
        pendingImports.incrementAndGet();
        importPool.execute(new Runnable() {
            @Override public void run() {
                boolean reserved = true;
                try {
                    String name = displayName(uri);
                    if (name.isEmpty()) name = "本地导入.txt";
                    String lower = name.toLowerCase(Locale.ROOT);
                    byte[] raw = readUriBytes(uri);

                    String text;
                    boolean markdown = false;
                    if (lower.endsWith(".pdf")) {
                        text = PdfText.extract(MainActivity.this, raw);
                    } else if (lower.endsWith(".md") || lower.endsWith(".markdown")) {
                        text = TextBook.decode(raw);
                        markdown = true;
                    } else if (lower.endsWith(".txt")) {
                        text = TextBook.decode(raw);
                    } else {
                        throw new Exception("只支持 txt / md / pdf 文件");
                    }

                    // 旧格式 <书号>.full.txt 继续沿用原书号，其余用文件名+大小生成
                    final String bookId;
                    final String bookName;
                    Matcher old = Pattern.compile("(\\d{6,})\\.full\\.txt").matcher(name);
                    if (old.find()) {
                        bookId = old.group(1);
                        String existing = prefs.getString("name_" + bookId, "");
                        bookName = existing.isEmpty()
                                ? TextBook.baseName(name) : existing;
                    } else {
                        bookId = TextBook.bookId(name, raw.length);
                        bookName = TextBook.baseName(name);
                    }

                    List<TextBook.Section> sections = TextBook.split(text, markdown);
                    if (sections.isEmpty()) throw new Exception("文件里没有可读的正文");

                    final int total = sections.size();
                    final ImportTask task = createImportTask(
                            bookId, bookName, "file", "");
                    pendingImports.decrementAndGet();
                    reserved = false;
                    reportImportProgress(task, 0, total);
                    JSONArray dir = new JSONArray();
                    for (int i = 0; i < total; i++) {
                        TextBook.Section s = sections.get(i);
                        Api.Content c = new Api.Content();
                        c.title = s.title;
                        c.text = s.body;
                        c.wordNumber = s.body.length();
                        c.trial = false;
                        writeChapterCache(bookId, i + 1, c);

                        JSONObject o = new JSONObject();
                        o.put("item_id", "import-" + (i + 1));
                        o.put("title", s.title);
                        o.put("order", i + 1);
                        o.put("locked", false);
                        dir.put(o);
                        if (i % 50 == 0) reportImportProgress(task, i, total);
                    }

                    FileOutputStream out = new FileOutputStream(dirCacheFile(bookId));
                    out.write(dir.toString().getBytes("UTF-8"));
                    out.close();
                    new File(getCacheDir(), "imported_" + bookId).createNewFile();

                    prefs.edit().putString("name_" + bookId, bookName).apply();

                    final String doneMsg = "已导入《" + bookName + "》 " + total + " 章，已加入书架";
                    ui.post(new Runnable() {
                        @Override public void run() {
                            addShelfEntry(bookId, bookName);
                            finishImportTask(task, "done", doneMsg);
                        }
                    });
                } catch (final Exception e) {
                    final String msg = "导入失败：" + e.getMessage();
                    ui.post(new Runnable() {
                        @Override public void run() {
                            toast(msg);
                        }
                    });
                } finally {
                    if (reserved) pendingImports.decrementAndGet();
                }
            }
        });
    }

    private String displayName(Uri uri) {
        String name = "";
        Cursor c = getContentResolver().query(uri, null, null, null, null);
        if (c != null) {
            int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
            if (c.moveToFirst() && idx >= 0) name = c.getString(idx);
            c.close();
        }
        return name == null ? "" : name;
    }

    private byte[] readUriBytes(Uri uri) throws Exception {
        InputStream in = getContentResolver().openInputStream(uri);
        if (in == null) throw new Exception("无法读取文件");
        try {
            return TextBook.readAll(in);
        } finally {
            in.close();
        }
    }

    // ---------------------------------------------------------------- 目录页

    private void showChapters(final Api.Book b, int jumpIndex) {
        saveReaderPosition();
        page = PAGE_LIST;
        this.book = b;
        setContentView(R.layout.activity_chapters);
        applyStatusBar();

        final TextView bookTitle = findViewById(R.id.tv_book);
        final TextView count = findViewById(R.id.tv_count);
        final EditText search = findViewById(R.id.input_search);
        final ListView list = findViewById(R.id.list_chapters);
        final TextView orderBtn = findViewById(R.id.btn_order);
        final TextView downloadBtn = findViewById(R.id.btn_download);

        bookTitle.setText("《" + (shelfAlias(b.bookId).isEmpty()
                ? b.bookName : shelfAlias(b.bookId)) + "》");
        updateChapterCount(count, b);

        findViewById(R.id.btn_back).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { leaveChapters(); }
        });
        findViewById(R.id.btn_similar).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                showFind(PAGE_LIST);
                startFindSimilar(null);
            }
        });

        adapter = new ChapterAdapter();
        list.setAdapter(adapter);
        refilter("");
        orderBtn.setText(descChapters ? "正序 ↑" : "倒序 ↓");
        orderBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                descChapters = !descChapters;
                prefs.edit().putBoolean("chapter_desc", descChapters).apply();
                orderBtn.setText(descChapters ? "正序 ↑" : "倒序 ↓");
                refilter(chapterQuery);
                list.setSelection(0);
            }
        });

        dlText = findViewById(R.id.tv_dl);
        this.downloadBtn = downloadBtn;
        // 目录页只提供「下载」（把整本缺的章节补齐），不再区分「更新」
        refreshDownloadButton();
        downloadBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { toggleDownload(); }
        });
        restoreDownloadUi();

        if (pendingDownloadBookId.equals(b.bookId)) {
            pendingDownloadBookId = "";
            if (!downloadingBooks.isEmpty()) {
                toast("还有一本书正在下载，完成后再点「下载」");
            } else {
                startDownload(b);
            }
        }

        list.setOnItemClickListener(new android.widget.AdapterView.OnItemClickListener() {
            @Override public void onItemClick(android.widget.AdapterView<?> p, View v,
                                              int position, long id) {
                if (position < 0 || position >= filteredIndex.size()) return;
                readerCameFromList = true;
                readerControlsShown = false;
                showReader(filteredIndex.get(position));
            }
        });

        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(Editable s) { refilter(s.toString()); }
        });

        int target = savedChapterIndex(b, jumpIndex);
        currentIndex = target;
        int pos = filteredIndex.indexOf(target);
        list.setSelection(pos >= 0 ? pos : 0);
    }

    /** 上次读到的章节下标；没有记录时从第一章开始。 */
    private int savedChapterIndex(Api.Book b, int jumpIndex) {
        int target = jumpIndex;
        if (target < 0) {
            int saved = prefs.getInt("pos_" + b.bookId, -1);
            if (saved > 0) {
                for (int i = 0; i < b.chapters.size(); i++) {
                    if (b.chapters.get(i).order == saved) { target = i; break; }
                }
            }
        }
        if (target < 0) target = 0;
        if (target >= b.chapters.size()) target = b.chapters.size() - 1;
        return target;
    }

    private static final String PAGE_MODE_VERTICAL = "vertical";
    private static final String PAGE_MODE_HORIZONTAL = "horizontal";

    private boolean isHorizontalModePref() {
        return prefs != null && PAGE_MODE_HORIZONTAL.equals(
                prefs.getString("reader_page_mode", PAGE_MODE_VERTICAL));
    }

    /** 阅读进度：上下翻页存像素偏移，左右翻页存章节内字符偏移。 */
    private int savedReaderOffset(String bookId) {
        String key = (isHorizontalModePref() ? "hoff_" : "off_") + bookId;
        return prefs == null ? 0 : prefs.getInt(key, 0);
    }

    /** 目录页右上角按钮：下载 / 停止 / 已导入 —— 不再出现「更新」。 */
    private void refreshDownloadButton() {
        if (downloadBtn == null || book == null) return;
        String bookId = book.bookId;
        if (downloadingBooks.contains(bookId)) {
            downloadBtn.setText("停止");
            return;
        }
        if (isWebImported(bookId)) {
            downloadBtn.setText(isImported(bookId) ? "已导入"
                    : (isImportingBook(bookId) ? "导入中" : "继续导入"));
            return;
        }
        // 番茄书是连载的：即使整本已下载过，也要留着「下载」用来补新章节
        if (isFanqieBook(bookId)) {
            downloadBtn.setText("下载");
            return;
        }
        downloadBtn.setText(isImported(bookId) ? "已导入" : "下载");
    }

    private void updateChapterCount(TextView count, Api.Book b) {
        if (count == null) return;
        String extra = "";
        if (isWebImported(b.bookId)) {
            if (isImported(b.bookId)) {
                extra = " · 已导入全本";
            } else if (isImportingBook(b.bookId)) {
                extra = " · 后台导入中，本机 " + cachedChapterCount(b.bookId) + " 章";
            } else {
                extra = " · 本机 " + cachedChapterCount(b.bookId) + " 章（未导完）";
            }
        } else if (isImported(b.bookId) && !isFanqieBook(b.bookId)) {
            extra = " · 已导入全本";
        } else {
            int local = cachedChapterCount(b.bookId);
            if (local > 0) extra = " · 本机 " + local + " 章";
        }
        // 番茄锁定章要购买才能看全文，标出来省得误以为缺章
        int locked = 0;
        for (Api.Chapter c : b.chapters) {
            if (c.locked) locked++;
        }
        if (!isWebImported(b.bookId) && locked > 0) {
            extra += " · 付费/锁定 " + locked;
        }
        count.setText("共 " + b.chapters.size() + " 章" + extra);
    }

    private void restoreDownloadUi() {
        if (downloadBtn == null) return;
        if (!downloadingBooks.isEmpty() && book != null
                && book.bookId.equals(downloadBookId)) {
            downloadBtn.setText("停止");
            if (dlText != null) {
                dlText.setVisibility(View.VISIBLE);
                dlText.setText(downloadProgressText);
            }
        }
    }

    private void refilter(String q) {
        String query = q.trim().toLowerCase();
        chapterQuery = q;
        filtered.clear();
        filteredIndex.clear();
        if (book == null) {
            if (adapter != null) adapter.notifyDataSetChanged();
            return;
        }
        int n = book.chapters.size();
        for (int k = 0; k < n; k++) {
            int i = descChapters ? n - 1 - k : k;
            Api.Chapter c = book.chapters.get(i);
            if (query.isEmpty()
                    || c.title.toLowerCase().contains(query)
                    || String.valueOf(c.order).equals(query)) {
                filtered.add(c);
                filteredIndex.add(i);
            }
        }
        if (adapter != null) adapter.notifyDataSetChanged();
    }

    private class ChapterAdapter extends BaseAdapter {
        @Override public int getCount() { return filtered.size(); }
        @Override public Object getItem(int i) { return filtered.get(i); }
        @Override public long getItemId(int i) { return i; }

        @Override public View getView(int i, View view, ViewGroup parent) {
            if (view == null) {
                view = getLayoutInflater().inflate(R.layout.item_chapter, parent, false);
            }
            Api.Chapter c = filtered.get(i);
            TextView title = view.findViewById(R.id.tv_title);
            TextView lock = view.findViewById(R.id.tv_lock);
            View bar = view.findViewById(R.id.chapter_bar);
            int idx = filteredIndex.get(i);
            boolean current = idx == currentIndex;
            view.setBackgroundColor(getResources().getColor(
                    current ? R.color.accent_soft : R.color.paper));
            title.setText(c.title);
            bar.setVisibility(current ? View.VISIBLE : View.INVISIBLE);
            if (current) {
                title.setTextColor(getResources().getColor(R.color.accent_deep));
                title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
            } else {
                title.setTypeface(Typeface.DEFAULT, Typeface.NORMAL);
                title.setTextColor(getResources().getColor(
                        c.locked ? R.color.muted : R.color.ink));
            }
            if (c.locked) {
                lock.setText("锁定");
            } else {
                lock.setText("");
            }
            return view;
        }
    }

    // ---------------------------------------------------------------- 找书 / 相似

    private void showFind(int returnPage) {
        page = PAGE_FIND;
        returnToPrivacy = false;
        findReturnPage = returnPage;
        findToken++;
        setContentView(R.layout.activity_find);
        applyStatusBar();

        final EditText input = findViewById(R.id.input_find);
        final ListView list = findViewById(R.id.list_find);
        findSearchBtn = findViewById(R.id.btn_search);
        findStatus = findViewById(R.id.tv_find_status);
        findProgress = findViewById(R.id.find_progress);
        findList = list;
        findSourceBar = findViewById(R.id.find_sources);
        findSimilarBtn = findViewById(R.id.btn_similar);
        findLoadingMore = false;
        normalizeFindSource();
        rebuildFindSources();
        updateFindSimilarVisibility();

        findAdapter = new BookAdapter(findResults);
        list.setAdapter(findAdapter);
        findStatus.setText(findStatusText);
        findProgress.setVisibility(View.GONE);
        findSearchBtn.setEnabled(true);
        if (!findLastQuery.isEmpty()) {
            input.setText(findLastQuery);
            input.setSelection(input.getText().length());
        }
        if (findScrollPos > 0 || findScrollTop != 0) {
            list.post(new Runnable() {
                @Override public void run() {
                    int pos = Math.min(findScrollPos, Math.max(0, findResults.size() - 1));
                    list.setSelectionFromTop(pos, findScrollTop);
                }
            });
        }

        findViewById(R.id.btn_back).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { goBackFromFind(); }
        });
        findSearchBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startFindSearch(input.getText().toString().trim());
            }
        });
        input.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override public boolean onEditorAction(TextView v, int actionId, KeyEvent event) {
                if (actionId == EditorInfo.IME_ACTION_SEARCH
                        || actionId == EditorInfo.IME_ACTION_GO) {
                    startFindSearch(input.getText().toString().trim());
                    return true;
                }
                return false;
            }
        });
        findViewById(R.id.btn_similar).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { startFindSimilar(null); }
        });
        list.setOnItemClickListener(new android.widget.AdapterView.OnItemClickListener() {
            @Override public void onItemClick(android.widget.AdapterView<?> p, View v,
                                              int position, long id) {
                if (position < 0 || position >= findResults.size()) return;
                findScrollPos = list.getFirstVisiblePosition();
                View first = list.getChildAt(0);
                findScrollTop = first == null ? 0 : first.getTop();
                Api.BookInfo hit = findResults.get(position);
                if (!BookSource.isFanqieId(hit.sourceId)) {
                    confirmSourceImport(hit);
                    return;
                }
                rememberCover(hit.bookId, hit.coverUrl);
                returnToFind = true;
                openBook(hit.bookId, hit.bookName);
            }
        });
        list.setOnScrollListener(new AbsListView.OnScrollListener() {
            @Override public void onScrollStateChanged(AbsListView view, int scrollState) { }

            @Override public void onScroll(AbsListView view, int firstVisibleItem,
                                           int visibleItemCount, int totalItemCount) {
                if (page != PAGE_FIND || findLoadingMore || !findHasMore) return;
                if (totalItemCount > 0
                        && firstVisibleItem + visibleItemCount >= totalItemCount - 2) {
                    loadMoreFind();
                }
            }
        });
    }

    private void normalizeFindSource() {
        BookSource cur = SourceManager.get(findSourceId);
        if (cur != null && cur.enabled) return;
        List<BookSource> list = SourceManager.enabled();
        findSourceId = list.isEmpty() ? "fanqie" : list.get(0).id;
    }

    /** 当前找书来源：番茄返回 null。 */
    private BookSource findSource() {
        BookSource s = SourceManager.get(findSourceId);
        if (s == null || !s.enabled || "fanqie".equals(s.type)) return null;
        return s;
    }

    private void rebuildFindSources() {
        if (findSourceBar == null) return;
        findSourceBar.removeAllViews();
        List<BookSource> enabled = SourceManager.enabled();
        if (enabled.isEmpty()) {
            TextView hint = new TextView(this);
            hint.setText("没有启用的书源，去「设置 → 书源」打开一个");
            hint.setTextColor(getResources().getColor(R.color.muted));
            hint.setTextSize(12);
            findSourceBar.addView(hint);
            return;
        }
        for (final BookSource s : enabled) {
            TextView chip = makeRecChip(s.name, s.id.equals(findSourceId), 32);
            chip.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (s.id.equals(findSourceId)) return;
                    findSourceId = s.id;
                    findToken++;
                    findResults.clear();
                    findKeyword = "";
                    findHasMore = false;
                    findPaged = false;
                    findLoadingMore = false;
                    findSourcePage = 1;
                    findScrollPos = 0;
                    findScrollTop = 0;
                    if (findAdapter != null) findAdapter.notifyDataSetChanged();
                    rebuildFindSources();
                    updateFindSimilarVisibility();
                    findStatusText = "从「" + s.name + "」找书，输入书名或作者";
                    setFindBusy(false, findStatusText);
                }
            });
            findSourceBar.addView(chip);
        }
    }

    private void updateFindSimilarVisibility() {
        if (findSimilarBtn == null) return;
        findSimilarBtn.setVisibility(findSource() == null ? View.VISIBLE : View.GONE);
    }

    /** 非番茄结果：先问一句，再把整本目录加入书架后台抓正文。 */
    private void confirmSourceImport(final Api.BookInfo hit) {
        final BookSource src = SourceManager.get(hit.sourceId);
        if (src == null) {
            toast("这个书源已被删除");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("导入《" + hit.bookName + "》")
                .setMessage("来自「" + src.name + "」，会先加入书架，再在后台逐章抓取全文。\n"
                        + "导入期间可以打开阅读，已经抓到的章节断网也能看。")
                .setPositiveButton("导入", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) {
                        startSourceImport(src, hit);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 一页搜索结果。paged=false 表示网页兜底，不支持下页。 */
    private static class FindPage {
        final List<Api.BookInfo> rows;
        final boolean hasMore;
        final int nextOffset;
        final boolean paged;
        final String searchId;
        final String passback;

        FindPage(List<Api.BookInfo> rows, boolean hasMore, int nextOffset, boolean paged,
                 String searchId, String passback) {
            this.rows = rows;
            this.hasMore = hasMore;
            this.nextOffset = nextOffset;
            this.paged = paged;
            this.searchId = searchId == null ? "" : searchId;
            this.passback = passback == null ? "" : passback;
        }
    }

    /** 官方签名搜索优先；签名不可用或被风控时退回网页搜索（仅第一页）。 */
    private FindPage searchBooksSmart(String keyword, int offset,
                                      String searchId, String passback) throws Exception {
        if (MobileApi.isReady()) {
            try {
                MobileApi.SearchPage page = MobileApi.searchBooksPage(
                        keyword, decoder, offset, 20, searchId, passback);
                if (!page.books.isEmpty()) {
                    return new FindPage(page.books, page.hasMore, page.nextOffset, true,
                            page.searchId, page.passback);
                }
                if (offset > 0) {
                    return new FindPage(new ArrayList<Api.BookInfo>(), false, offset, true,
                            page.searchId, page.passback);
                }
            } catch (Exception e) {
                if (offset > 0) throw e;
                // 第一页签名 / 风控失败时退回网页搜索
            }
        }
        if (offset > 0) {
            return new FindPage(new ArrayList<Api.BookInfo>(), false, offset, false, "", "");
        }
        List<Api.BookInfo> rows = Api.searchBooks(keyword, decoder);
        return new FindPage(rows, false, rows.size(), false, "", "");
    }

    private void startFindSearch(final String keyword) {
        if (keyword.isEmpty()) {
            toast("先输入书名或书号");
            return;
        }
        BookSource source = findSource();
        if (source != null) {
            startExternalFindSearch(source, keyword);
            return;
        }
        // 纯数字视为书号：直接在找书页打开，方便从首页搬过来的老习惯
        if (keyword.matches("\\d{6,}")) {
            findLastQuery = keyword;
            EditText box = findViewById(R.id.input_find);
            if (box != null && !keyword.equals(box.getText().toString())) {
                box.setText(keyword);
                box.setSelection(keyword.length());
            }
            returnToFind = true;
            setFindBusy(true, "正在打开书号 " + keyword + "…");
            openBook(keyword);
            return;
        }
        findLastQuery = keyword;
        EditText box = findViewById(R.id.input_find);
        if (box != null && !keyword.equals(box.getText().toString())) {
            box.setText(keyword);
            box.setSelection(keyword.length());
        }
        findKeyword = keyword;
        findOffset = 0;
        findHasMore = false;
        findPaged = false;
        findSourcePage = 1;
        findLoadingMore = false;
        findSearchId = "";
        findPassback = "";
        findScrollPos = 0;
        findScrollTop = 0;
        final int token = ++findToken;
        setFindBusy(true, "正在搜索「" + keyword + "」…");

        findPool.execute(new Runnable() {
            @Override public void run() {
                try {
                    final FindPage result = searchBooksSmart(keyword, 0, "", "");
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (token != findToken || page != PAGE_FIND) return;
                            findResults.clear();
                            findResults.addAll(result.rows);
                            if (findAdapter != null) findAdapter.notifyDataSetChanged();
                            findOffset = result.nextOffset;
                            findHasMore = result.hasMore && !result.rows.isEmpty();
                            findPaged = result.paged;
                            findSearchId = result.searchId;
                            findPassback = result.passback;
                            findLoadingMore = false;
                            setFindBusy(false, findSummary());
                            maybeLoadMoreForShortList();
                        }
                    });
                } catch (final Exception e) {
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (token != findToken || page != PAGE_FIND) return;
                            findLoadingMore = false;
                            setFindBusy(false, "搜索失败：" + e.getMessage());
                        }
                    });
                }
            }
        });
    }

    /** 非番茄来源搜索：先取第一页。 */
    private void startExternalFindSearch(final BookSource src, final String keyword) {
        findLastQuery = keyword;
        EditText box = findViewById(R.id.input_find);
        if (box != null && !keyword.equals(box.getText().toString())) {
            box.setText(keyword);
            box.setSelection(keyword.length());
        }
        findKeyword = keyword;
        findOffset = 0;
        findHasMore = false;
        findPaged = true;
        findSourcePage = 1;
        findLoadingMore = false;
        findSearchId = "";
        findPassback = "";
        findScrollPos = 0;
        findScrollTop = 0;
        final int token = ++findToken;
        setFindBusy(true, "正在从「" + src.name + "」搜索「" + keyword + "」…");
        findPool.execute(new Runnable() {
            @Override public void run() {
                List<Api.BookInfo> rows = null;
                String err = null;
                try {
                    rows = src.search(keyword, 1);
                } catch (Exception e) {
                    err = e.getMessage();
                }
                final List<Api.BookInfo> result =
                        rows == null ? new ArrayList<Api.BookInfo>() : rows;
                final String fail = err;
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (token != findToken || page != PAGE_FIND) return;
                        findResults.clear();
                        findResults.addAll(result);
                        if (findAdapter != null) findAdapter.notifyDataSetChanged();
                        findHasMore = !result.isEmpty();
                        findLoadingMore = false;
                        if (result.isEmpty()) {
                            String next = "";
                            for (BookSource other : SourceManager.enabled()) {
                                if (!"fanqie".equals(other.type)
                                        && !other.id.equals(src.id)) {
                                    next = "，点上面的「" + other.name + "」再试";
                                    break;
                                }
                            }
                            setFindBusy(false, "「" + src.name + "」没搜到"
                                    + (fail == null ? "" : "：" + fail) + next);
                        } else {
                            setFindBusy(false, findSummary());
                            maybeLoadMoreForShortList();
                        }
                    }
                });
            }
        });
    }

    /** 非番茄来源搜索：按页码继续加载（结果去重，没有新书就停）。 */
    private void loadMoreExternalFind(final BookSource src) {
        final int pageNo = findSourcePage + 1;
        if (pageNo > 30) {
            findHasMore = false;
            setFindBusy(false, findSummary());
            return;
        }
        final String keyword = findKeyword;
        final int token = findToken;
        findLoadingMore = true;
        setFindBusy(true, "正在从「" + src.name + "」加载更多…（已显示 "
                + findResults.size() + " 本）");
        findPool.execute(new Runnable() {
            @Override public void run() {
                List<Api.BookInfo> rows = null;
                String err = null;
                try {
                    rows = src.search(keyword, pageNo);
                } catch (Exception e) {
                    err = e.getMessage();
                }
                final List<Api.BookInfo> result =
                        rows == null ? new ArrayList<Api.BookInfo>() : rows;
                final String fail = err;
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (token != findToken || page != PAGE_FIND) {
                            findLoadingMore = false;
                            return;
                        }
                        int before = findResults.size();
                        appendFindRows(result);
                        boolean added = findResults.size() > before;
                        findSourcePage = pageNo;
                        findHasMore = added && !result.isEmpty();
                        findLoadingMore = false;
                        if (!added && fail != null) {
                            findHasMore = false;
                            setFindBusy(false, "加载更多中断：" + fail);
                            return;
                        }
                        setFindBusy(false, findSummary());
                        if (added) maybeLoadMoreForShortList();
                    }
                });
            }
        });
    }

    /** 搜索 / 加载更多的状态文案。 */
    private String findSummary() {
        int n = findResults.size();
        if (findKeyword.isEmpty()) return findStatusText;
        BookSource ext = findSource();
        if (ext != null) {
            if (findLoadingMore) {
                return "正在从「" + ext.name + "」加载更多…（已显示 " + n + " 本）";
            }
            return "从「" + ext.name + "」搜索「" + findKeyword + "」：" + n + " 本"
                    + (findHasMore ? "，滑到底自动继续" : "");
        }
        if (!findPaged) {
            return "搜索「" + findKeyword + "」：" + n + " 本（网页搜索，结果有限）";
        }
        if (findLoadingMore) {
            return "正在加载更多…（已显示 " + n + " 本）";
        }
        if (findHasMore) {
            return "搜索「" + findKeyword + "」：已显示 " + n + " 本，滑到底自动加载更多";
        }
        return "搜索「" + findKeyword + "」：已显示 " + n + " 本，已全部加载";
    }

    /** 滑到列表底部时自动加载下一页。 */
    private void loadMoreFind() {
        if (findLoadingMore || !findHasMore || findKeyword.isEmpty()) return;
        BookSource ext = findSource();
        if (ext != null) {
            loadMoreExternalFind(ext);
            return;
        }
        final String keyword = findKeyword;
        final int offset = findOffset;
        final String searchId = findSearchId;
        final String passback = findPassback;
        final int token = findToken;
        findLoadingMore = true;
        String loading = "正在加载更多…（已显示 " + findResults.size() + " 本）";
        findStatusText = loading;
        if (findStatus != null) findStatus.setText(loading);
        if (findProgress != null) findProgress.setVisibility(View.VISIBLE);
        findPool.execute(new Runnable() {
            @Override public void run() {
                try {
                    final FindPage result = searchBooksSmart(keyword, offset, searchId, passback);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (token != findToken || page != PAGE_FIND) {
                                findLoadingMore = false;
                                return;
                            }
                            int before = findResults.size();
                            appendFindRows(result.rows);
                            boolean added = findResults.size() > before;
                            findOffset = result.nextOffset;
                            findHasMore = result.hasMore && added;
                            findSearchId = result.searchId;
                            findPassback = result.passback;
                            findLoadingMore = false;
                            setFindBusy(false, findSummary());
                            maybeLoadMoreForShortList();
                        }
                    });
                } catch (final Exception e) {
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (token != findToken || page != PAGE_FIND) {
                                findLoadingMore = false;
                                return;
                            }
                            findLoadingMore = false;
                            findHasMore = false;
                            setFindBusy(false, "加载更多失败：" + e.getMessage());
                        }
                    });
                }
            }
        });
    }

    /** 结果不够一屏时自动补页，避免列表太短滑不动、无法触发下一页。 */
    private void maybeLoadMoreForShortList() {
        if (findList == null || findLoadingMore || !findHasMore || findResults.isEmpty()) return;
        findList.postDelayed(new Runnable() {
            @Override public void run() {
                if (page != PAGE_FIND || findLoadingMore || !findHasMore) return;
                if (findList.getLastVisiblePosition() >= findList.getCount() - 1) {
                    loadMoreFind();
                }
            }
        }, 300);
    }

    private void appendFindRows(List<Api.BookInfo> rows) {
        if (rows == null || rows.isEmpty()) return;
        Set<String> ids = new HashSet<>();
        for (Api.BookInfo b : findResults) ids.add(b.bookId);
        for (Api.BookInfo b : rows) {
            if (b == null || b.bookId == null || b.bookId.isEmpty()) continue;
            if (ids.add(b.bookId)) findResults.add(b);
        }
        if (findAdapter != null) findAdapter.notifyDataSetChanged();
    }

    private void startFindSimilar(Api.BookInfo target) {
        String bookId;
        String name;
        if (target != null) {
            bookId = target.bookId;
            name = target.bookName;
        } else if (book != null && book.bookId != null && !book.bookId.isEmpty()) {
            bookId = book.bookId;
            name = book.bookName;
        } else {
            toast("先在目录页打开一本书，或点结果右侧的「相似」");
            return;
        }

        final String label = name;
        final int token = ++findToken;
        setFindBusy(true, "正在找《" + label + "》的相似作品…");

        findPool.execute(new Runnable() {
            @Override public void run() {
                try {
                    final List<Api.BookInfo> rows = Api.similarBooks(bookId, decoder);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (token != findToken || page != PAGE_FIND) return;
                            showFindRows(rows);
                            setFindBusy(false, "与《" + label + "》相似：" + rows.size()
                                    + " 本（按分类标签匹配）");
                        }
                    });
                } catch (final Exception e) {
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (token != findToken || page != PAGE_FIND) return;
                            setFindBusy(false, "找相似失败：" + e.getMessage());
                        }
                    });
                }
            }
        });
    }

    private void showFindRows(List<Api.BookInfo> rows) {
        findResults.clear();
        findResults.addAll(rows);
        findKeyword = "";
        findOffset = 0;
        findHasMore = false;
        findPaged = false;
        findLoadingMore = false;
        findSearchId = "";
        findPassback = "";
        findScrollPos = 0;
        findScrollTop = 0;
        if (findAdapter != null) findAdapter.notifyDataSetChanged();
    }

    // ---------------------------------------------------------------- 推荐页

    private void showRecommend() {
        showRecommend(true);
    }

    /** reload=false 用于从书籍/找书页返回时保留原来的推荐结果和分类。 */
    private void showRecommend(boolean reload) {
        page = PAGE_RECOMMEND;
        returnToFind = false;
        returnToPrivacy = false;
        recommendToken++;
        setContentView(R.layout.activity_recommend);
        applyStatusBar();

        final ListView list = findViewById(R.id.list_recommend);
        recCategoryBar = findViewById(R.id.rec_categories);
        recChannelBar = findViewById(R.id.rec_channels);
        recSourceBar = findViewById(R.id.rec_sources);
        recommendStatus = findViewById(R.id.tv_rec_status);
        recommendProgress = findViewById(R.id.rec_progress);
        recommendRefreshBtn = findViewById(R.id.btn_rec_refresh);
        recPagerBar = findViewById(R.id.rec_pager);
        recPrevBtn = findViewById(R.id.btn_rec_prev);
        recNextBtn = findViewById(R.id.btn_rec_next);
        recPageText = findViewById(R.id.tv_rec_page);

        recommendAdapter = new RecommendAdapter();
        list.setAdapter(recommendAdapter);
        list.setOnItemClickListener(new android.widget.AdapterView.OnItemClickListener() {
            @Override public void onItemClick(android.widget.AdapterView<?> p, View v,
                                              int position, long id) {
                if (position < 0 || position >= recommendRows.size()) return;
                Object row = recommendRows.get(position);
                if (!(row instanceof Api.BookInfo)) return;
                Api.BookInfo hit = (Api.BookInfo) row;
                if (!BookSource.isFanqieId(hit.sourceId)) {
                    confirmSourceImport(hit);
                    return;
                }
                rememberCover(hit.bookId, hit.coverUrl);
                returnToFind = true;
                findReturnPage = PAGE_RECOMMEND;
                openBook(hit.bookId, hit.bookName);
            }
        });

        findViewById(R.id.btn_back).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showHome(); }
        });
        recommendRefreshBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { startRecommend(true); }
        });
        recPrevBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (recommendBusy || recommendPage <= 1) return;
                if (recommendSource() != null) loadExternalPage(recommendPage - 1);
                else loadLibraryPage(recommendPage - 1);
            }
        });
        recNextBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (recommendBusy) return;
                if (recommendSource() != null) {
                    if (recommendExternalHasMore) loadExternalPage(recommendPage + 1);
                } else if (recommendLibHasMore) {
                    loadLibraryPage(recommendPage + 1);
                }
            }
        });

        recommendStatus.setText(recommendStatusText);
        recommendProgress.setVisibility(View.GONE);
        recommendRefreshBtn.setEnabled(true);
        normalizeRecommendSource();
        if (SourceManager.enabled().isEmpty()) {
            rebuildRecommendSources();
            recommendResults.clear();
            recommendRows.clear();
            rebuildRecommendChannels();
            rebuildRecommendCategories();
            applyRecommendCategory();
            setRecommendBusy(false, "没有启用的书源，去「设置 → 书源」打开一个");
            return;
        }
        if (reload) {
            recommendStatusText = "正在挑选推荐…";
            recommendResults.clear();
            recommendRows.clear();
            resetExternalPaging();
            recommendLibGender = -1;
            recommendLibCategory = -1;
            recommendLibTotal = 0;
            recommendLibHasMore = false;
            rebuildRecommendSources();
            if (recommendSource() == null) {
                rebuildRecommendChannels();
                rebuildRecommendCategories();
                applyRecommendCategory();
                startRecommend();
            } else {
                recommendGenre = "";
                recommendExternalChannel = "全部频道";
                rebuildExternalGenres();
                applyExternalRecommendRows();
                updateRecommendPager();
                startRecommend();
            }
        } else {
            rebuildRecommendSources();
            if (recommendSource() == null) {
                rebuildRecommendChannels();
                rebuildRecommendCategories();
                applyRecommendCategory();
                updateRecommendStatus();
            } else {
                rebuildExternalGenres();
                applyExternalRecommendRows();
                updateRecommendStatus();
            }
        }
    }

    /** 当前选中的来源被删 / 被关掉时，自动换到第一个启用的来源。 */
    private void normalizeRecommendSource() {
        BookSource cur = SourceManager.get(recommendSourceId);
        if (cur != null && cur.enabled) return;
        List<BookSource> list = SourceManager.enabled();
        recommendSourceId = list.isEmpty() ? "fanqie" : list.get(0).id;
        recommendGenre = "";
        recommendExternalChannel = "全部频道";
    }

    /** 当前推荐来源：番茄返回 null（走原有逻辑），其它返回书源。 */
    private BookSource recommendSource() {
        BookSource s = SourceManager.get(recommendSourceId);
        if (s == null || !s.enabled || "fanqie".equals(s.type)) return null;
        return s;
    }

    private void rebuildRecommendSources() {
        if (recSourceBar == null) return;
        recSourceBar.removeAllViews();
        for (final BookSource s : SourceManager.enabled()) {
            TextView chip = makeRecChip(s.name, s.id.equals(recommendSourceId), 34);
            chip.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (s.id.equals(recommendSourceId)) return;
                    recommendSourceId = s.id;
                    recommendGenre = "";
                    recommendExternalChannel = "全部频道";
                    recommendPage = 1;
                    recommendExternalHasMore = true;
                    externalFirstBookId = "";
                    recommendLibGender = -1;
                    recommendLibCategory = -1;
                    recommendLibTotal = 0;
                    recommendLibHasMore = false;
                    recommendToken++;
                    recommendResults.clear();
                    recommendRows.clear();
                    if (recommendAdapter != null) recommendAdapter.notifyDataSetChanged();
                    rebuildRecommendSources();
                    if ("fanqie".equals(s.type)) {
                        rebuildRecommendChannels();
                        rebuildRecommendCategories();
                        applyRecommendCategory();
                        updateRecommendPager();
                        startRecommend();
                    } else {
                        rebuildExternalGenres();
                        applyExternalRecommendRows();
                        updateRecommendPager();
                        startRecommend();
                    }
                }
            });
            recSourceBar.addView(chip);
        }
    }

    /** 非番茄来源：频道 + 分类两行，分类名去掉「排行榜」等后缀。 */
    private void rebuildExternalGenres() {
        if (recChannelBar == null || recCategoryBar == null) return;
        BookSource src = recommendSource();
        recChannelBar.removeAllViews();
        recCategoryBar.removeAllViews();
        if (src == null) return;
        List<String> genres = src.genres();
        if (genres.isEmpty()) {
            recChannelBar.setVisibility(View.GONE);
            recCategoryBar.setVisibility(View.GONE);
            return;
        }
        recChannelBar.setVisibility(View.VISIBLE);
        recCategoryBar.setVisibility(View.VISIBLE);

        for (final String channel : new String[]{EXT_ALL, EXT_MALE, EXT_FEMALE}) {
            if (!EXT_ALL.equals(channel)
                    && !externalChannelHasGenre(src, genres, channel)) continue;
            TextView chip = makeRecChip(channel,
                    channel.equals(recommendExternalChannel), 32);
            chip.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (channel.equals(recommendExternalChannel)) return;
                    recommendExternalChannel = channel;
                    resetExternalPaging();
                    ensureExternalGenre(src, genres);
                    rebuildExternalGenres();
                    startRecommend();
                }
            });
            recChannelBar.addView(chip);
        }
        if (!externalChannelHasGenre(src, genres, recommendExternalChannel)) {
            recommendExternalChannel = EXT_ALL;
        }
        ensureExternalGenre(src, genres);
        for (final String raw : genres) {
            if (!externalGenreVisible(src, raw, recommendExternalChannel)) continue;
            TextView chip = makeRecChip(externalGenreName(src, raw),
                    raw.equals(recommendGenre), 34);
            chip.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (raw.equals(recommendGenre)) return;
                    recommendGenre = raw;
                    resetExternalPaging();
                    rebuildExternalGenres();
                    startRecommend();
                }
            });
            recCategoryBar.addView(chip);
        }
    }

    private void ensureExternalGenre(BookSource src, List<String> genres) {
        if (!recommendGenre.isEmpty()) {
            for (String g : genres) {
                if (g.equals(recommendGenre)
                        && externalGenreVisible(src, g, recommendExternalChannel)) {
                    return;
                }
            }
        }
        for (String g : genres) {
            if (externalGenreVisible(src, g, recommendExternalChannel)) {
                recommendGenre = g;
                return;
            }
        }
        recommendGenre = genres.get(0);
    }

    private static boolean externalChannelHasGenre(BookSource src, List<String> genres,
                                                   String channel) {
        for (String g : genres) {
            if (externalGenreVisible(src, g, channel)) return true;
        }
        return false;
    }

    private static boolean externalGenreVisible(BookSource src, String raw, String channel) {
        if (EXT_ALL.equals(channel)) return true;
        String ch = externalGenreChannel(src, raw);
        return ch.isEmpty() || ch.equals(channel);
    }

    private static String externalGenreChannel(BookSource src, String raw) {
        String name = externalGenreName(src, raw);
        if (externalGenreNeutral(src, name)) return "";
        if (externalGenreFemale(src, name)) return EXT_FEMALE;
        return EXT_MALE;
    }

    private static boolean externalGenreFemale(BookSource src, String name) {
        if ("qimao".equals(src.type)) {
            return containsAny(name, "言情", "总裁", "豪门", "宫闱", "宅斗",
                    "甜宠", "女强", "种田经商");
        }
        if ("legado".equals(src.type)) {
            return containsAny(name, "言情");
        }
        return containsAny(name, "言情", "女频", "甜宠", "宫斗", "宅斗",
                "总裁", "豪门", "王妃", "公主", "女强", "娇妻");
    }

    private static boolean externalGenreNeutral(BookSource src, String name) {
        if ("qimao".equals(src.type)) {
            return containsAny(name, "穿越", "重生", "悬疑");
        }
        if ("legado".equals(src.type)) {
            return containsAny(name, "悬疑", "现实");
        }
        return containsAny(name, "穿越", "重生", "悬疑", "现实");
    }

    private static String externalGenreName(BookSource src, String raw) {
        String name = raw == null ? "" : raw.trim();
        if (name.endsWith("排行榜")) name = name.substring(0, name.length() - 3).trim();
        if (name.startsWith("■")) name = name.substring(1).trim();
        return name.isEmpty() ? "推荐" : name;
    }

    private static boolean containsAny(String text, String... keys) {
        for (String k : keys) {
            if (text.contains(k)) return true;
        }
        return false;
    }

    private void applyExternalRecommendRows() {
        recommendRows.clear();
        if (recommendResults.isEmpty()) {
            if (recommendAdapter != null) recommendAdapter.notifyDataSetChanged();
            return;
        }
        BookSource src = SourceManager.get(recommendSourceId);
        String label = src == null ? "书源" : src.name;
        if (!recommendGenre.isEmpty()) {
            label += " · " + externalGenreName(src, recommendGenre);
        }
        label += " · 第 " + recommendPage + " 页";
        recommendRows.add(label + " · " + recommendResults.size() + " 本");
        recommendRows.addAll(recommendResults);
        if (recommendAdapter != null) recommendAdapter.notifyDataSetChanged();
    }

    private void resetExternalPaging() {
        recommendPage = 1;
        recommendExternalHasMore = true;
        externalFirstBookId = "";
    }

    /** 非番茄来源：按页码取一页，翻页时替换列表。 */
    private void loadExternalPage(final int pageNo) {
        final BookSource src = recommendSource();
        if (src == null) return;
        final int token = ++recommendToken;
        final int safePage = Math.max(1, pageNo);
        final String genre = recommendGenre;
        final String genreLabel = externalGenreName(src, genre);
        setRecommendBusy(true, "正在从「" + src.name + "」加载第 " + safePage + " 页…");
        updateRecommendPager();
        findPool.execute(new Runnable() {
            @Override public void run() {
                List<Api.BookInfo> rows = null;
                String err = null;
                try {
                    rows = src.recommend(genre, safePage);
                } catch (Exception e) {
                    err = e.getMessage();
                }
                final List<Api.BookInfo> result =
                        rows == null ? new ArrayList<Api.BookInfo>() : rows;
                final String fail = err;
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (token != recommendToken || page != PAGE_RECOMMEND) return;
                        if (result.isEmpty()) {
                            recommendExternalHasMore = false;
                            if (safePage > 1) {
                                setRecommendBusy(false, src.name
                                        + (genre.isEmpty() ? "" : " · " + genreLabel)
                                        + " · 第 " + recommendPage + " 页 · 已经是最后一页");
                            } else {
                                recommendResults.clear();
                                applyExternalRecommendRows();
                                setRecommendBusy(false, "「" + src.name + "」暂时没有内容"
                                        + (fail == null ? "" : "：" + fail));
                            }
                            updateRecommendPager();
                            return;
                        }
                        String firstId = result.get(0).bookId;
                        // 有些书源不支持页码，取到的还是同一批，按「已到最后一页」处理
                        if (safePage > 1 && firstId != null
                                && firstId.equals(externalFirstBookId)) {
                            recommendExternalHasMore = false;
                            setRecommendBusy(false, src.name
                                    + (genre.isEmpty() ? "" : " · " + genreLabel)
                                    + " · 第 " + recommendPage + " 页 · 已经是最后一页");
                            updateRecommendPager();
                            return;
                        }
                        externalFirstBookId = firstId == null ? "" : firstId;
                        recommendExternalHasMore = true;
                        recommendPage = safePage;
                        recommendResults.clear();
                        recommendResults.addAll(result);
                        applyExternalRecommendRows();
                        StringBuilder sb = new StringBuilder();
                        sb.append(src.name);
                        if (!genre.isEmpty()) {
                            sb.append(" · ").append(genreLabel);
                        }
                        sb.append(" · 第 ").append(safePage).append(" 页 · ")
                                .append(result.size()).append(" 本 · 可继续翻页");
                        setRecommendBusy(false, sb.toString());
                        updateRecommendPager();
                    }
                });
            }
        });
    }

    /** 番茄推荐：进入书库，按频道 / 分类连续翻页。 */
    private void startRecommend() {
        startRecommend(false);
    }

    private void startRecommend(final boolean grow) {
        if (recommendSource() != null) {
            loadExternalPage(grow ? recommendPage + 1 : 1);
            return;
        }
        loadLibraryPage(grow ? recommendPage + 1 : 1);
    }

    /** 拉取番茄书库某一页（pageNo 从 1 开始）。 */
    private void loadLibraryPage(final int pageNo) {
        final int token = ++recommendToken;
        final int gender = recommendLibGender;
        final int category = recommendLibCategory;
        setRecommendBusy(true, "正在翻书库第 " + pageNo + " 页…");
        findPool.execute(new Runnable() {
            @Override public void run() {
                Api.LibraryPage result = null;
                String err = null;
                try {
                    result = Api.libraryPage(gender, category, pageNo - 1,
                            REC_LIB_PAGE_SIZE, decoder);
                } catch (Exception e) {
                    err = e.getMessage();
                }
                final Api.LibraryPage pageResult = result;
                final String fail = err;
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (token != recommendToken || page != PAGE_RECOMMEND) return;
                        if (pageResult == null) {
                            if (pageNo == 1 && gender == -1 && category == -1) {
                                fallbackHomeRecommend(token, fail);
                                return;
                            }
                            setRecommendBusy(false, "第 " + pageNo + " 页加载失败"
                                    + (fail == null ? "" : "：" + fail));
                            return;
                        }
                        applyLibraryRows(token, pageResult, pageNo);
                    }
                });
            }
        });
    }

    private void applyLibraryRows(final int token, final Api.LibraryPage result,
                                  final int pageNo) {
        if (token != recommendToken || page != PAGE_RECOMMEND) return;
        Set<String> shelf = new HashSet<>();
        for (ShelfBook s : loadShelf()) shelf.add(s.bookId);
        recommendResults.clear();
        for (Api.BookInfo b : result.books) {
            if (!shelf.contains(b.bookId)) recommendResults.add(b);
        }
        recommendPage = pageNo;
        recommendLibTotal = result.total;
        recommendLibHasMore = result.hasMore
                || (result.total > 0 && pageNo * REC_LIB_PAGE_SIZE < result.total);
        applyRecommendCategory();
        if (recommendResults.isEmpty()) {
            setRecommendBusy(false, recommendLibHasMore
                    ? "这一页都是书架里的书，点「下一页」继续"
                    : "这页没有更多书了，换个分类试试");
        } else {
            updateRecommendStatus();
        }
    }

    /** 书库接口不可用时，退回原来的热门推荐，至少保证有书可看。 */
    private void fallbackHomeRecommend(final int token, final String reason) {
        findPool.execute(new Runnable() {
            @Override public void run() {
                List<Api.BookInfo> rows = null;
                try {
                    rows = Api.recommendBooks(prefs.getString("last_book", ""), 0, decoder);
                } catch (Exception ignored) {
                }
                final List<Api.BookInfo> result =
                        rows == null ? new ArrayList<Api.BookInfo>() : rows;
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (token != recommendToken || page != PAGE_RECOMMEND) return;
                        Set<String> shelf = new HashSet<>();
                        for (ShelfBook s : loadShelf()) shelf.add(s.bookId);
                        recommendResults.clear();
                        for (Api.BookInfo b : result) {
                            if (!shelf.contains(b.bookId)) recommendResults.add(b);
                        }
                        recommendPage = 1;
                        recommendLibTotal = recommendResults.size();
                        recommendLibHasMore = false;
                        applyRecommendCategory();
                        if (recommendResults.isEmpty()) {
                            setRecommendBusy(false, "书库加载失败"
                                    + (reason == null ? "" : "：" + reason));
                        } else {
                            updateRecommendStatus();
                        }
                    }
                });
            }
        });
    }

    private void setRecommendBusy(boolean busy, String msg) {
        recommendBusy = busy;
        recommendStatusText = msg;
        if (recommendStatus != null) recommendStatus.setText(msg);
        if (recommendProgress != null) {
            recommendProgress.setVisibility(busy ? View.VISIBLE : View.GONE);
        }
        if (recommendRefreshBtn != null) recommendRefreshBtn.setEnabled(!busy);
        updateRecommendPager();
    }

    private void updateRecommendPager() {
        boolean fanqie = recommendSource() == null;
        if (recPagerBar != null) {
            recPagerBar.setVisibility(View.VISIBLE);
        }
        if (recommendRefreshBtn != null) {
            recommendRefreshBtn.setVisibility(View.GONE);
        }
        if (recPageText != null) {
            recPageText.setText("第 " + Math.max(1, recommendPage) + " 页");
        }
        boolean hasMore = fanqie ? recommendLibHasMore : recommendExternalHasMore;
        if (recPrevBtn != null) recPrevBtn.setEnabled(!recommendBusy && recommendPage > 1);
        if (recNextBtn != null) recNextBtn.setEnabled(!recommendBusy && hasMore);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private TextView makeRecChip(String text, boolean on, int height) {
        TextView chip = new TextView(this);
        chip.setText(text);
        chip.setTextSize(13);
        chip.setGravity(Gravity.CENTER);
        chip.setPadding(dp(14), 0, dp(14), 0);
        chip.setBackgroundResource(on ? R.drawable.bg_pill_on : R.drawable.bg_pill);
        chip.setTextColor(getResources().getColor(
                on ? R.color.accent_deep : R.color.ink));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(height));
        lp.rightMargin = dp(8);
        chip.setLayoutParams(lp);
        return chip;
    }

    /** 番茄书库频道 chips（真实 gender 过滤）。 */
    private void rebuildRecommendChannels() {
        if (recChannelBar == null) return;
        recChannelBar.setVisibility(View.VISIBLE);
        recChannelBar.removeAllViews();
        for (int i = 0; i < REC_LIB_CHANNEL_NAMES.length; i++) {
            final int gender = REC_LIB_GENDERS[i];
            TextView chip = makeRecChip(REC_LIB_CHANNEL_NAMES[i],
                    gender == recommendLibGender, 32);
            chip.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (gender == recommendLibGender) return;
                    recommendLibGender = gender;
                    recommendLibCategory = -1;
                    recommendPage = 1;
                    rebuildRecommendChannels();
                    rebuildRecommendCategories();
                    loadLibraryPage(1);
                }
            });
            recChannelBar.addView(chip);
        }
    }

    /** 当前频道对应的官网分类集合（与番茄网页一致，男频不出现女频分类）。 */
    private int[] recommendCategoryIds() {
        if (recommendLibGender == 1) return REC_LIB_CAT_MALE_IDS;
        if (recommendLibGender == 0) return REC_LIB_CAT_FEMALE_IDS;
        if (recommendLibGender == 2) return REC_LIB_CAT_PUBLISH_IDS;
        return REC_LIB_CAT_IDS;
    }

    private static String recommendCategoryName(int id) {
        for (int i = 0; i < REC_LIB_CAT_IDS.length; i++) {
            if (REC_LIB_CAT_IDS[i] == id) return REC_LIB_CAT_NAMES[i];
        }
        return "全部分类";
    }

    /** 番茄书库真实主分类 chips（服务端过滤，可连续翻页）。 */
    private void rebuildRecommendCategories() {
        if (recCategoryBar == null) return;
        recCategoryBar.setVisibility(View.VISIBLE);
        recCategoryBar.removeAllViews();
        TextView all = makeRecChip("全部分类", recommendLibCategory == -1, 34);
        all.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (recommendLibCategory == -1) return;
                recommendLibCategory = -1;
                recommendPage = 1;
                rebuildRecommendCategories();
                loadLibraryPage(1);
            }
        });
        recCategoryBar.addView(all);
        int[] ids = recommendCategoryIds();
        for (int i = 0; i < ids.length; i++) {
            final int id = ids[i];
            TextView chip = makeRecChip(recommendCategoryName(id),
                    id == recommendLibCategory, 34);
            chip.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (id == recommendLibCategory) return;
                    recommendLibCategory = id;
                    recommendPage = 1;
                    rebuildRecommendCategories();
                    loadLibraryPage(1);
                }
            });
            recCategoryBar.addView(chip);
        }
    }

    private String recommendLibraryLabel() {
        String ch = "全部频道";
        for (int i = 0; i < REC_LIB_GENDERS.length; i++) {
            if (REC_LIB_GENDERS[i] == recommendLibGender) ch = REC_LIB_CHANNEL_NAMES[i];
        }
        String cat = recommendLibCategory == -1
                ? "全部分类" : recommendCategoryName(recommendLibCategory);
        return ch + " / " + cat;
    }

    /** 番茄书库当前页直接按顺序展示，标题里带页码。 */
    private void applyRecommendCategory() {
        recommendRows.clear();
        if (!recommendResults.isEmpty()) {
            recommendRows.add(recommendLibraryLabel() + " · 第 " + recommendPage
                    + " 页 · " + recommendResults.size() + " 本");
            recommendRows.addAll(recommendResults);
        }
        if (recommendAdapter != null) recommendAdapter.notifyDataSetChanged();
    }

    private void updateRecommendStatus() {
        BookSource src = recommendSource();
        if (src != null) {
            if (recommendResults.isEmpty()) return;
            StringBuilder sb = new StringBuilder(src.name);
            if (!recommendGenre.isEmpty()) {
                sb.append(" · ").append(externalGenreName(src, recommendGenre));
            }
            sb.append(" · 第 ").append(recommendPage).append(" 页 · ")
                    .append(recommendResults.size()).append(" 本");
            sb.append(recommendExternalHasMore ? " · 可继续翻页" : " · 已到最后一页");
            setRecommendBusy(false, sb.toString());
            return;
        }
        if (recommendResults.isEmpty()) {
            setRecommendBusy(false, recommendStatusText);
            return;
        }
        StringBuilder sb = new StringBuilder(recommendLibraryLabel());
        sb.append(" · 第 ").append(recommendPage).append(" 页 · 本页 ")
                .append(recommendResults.size()).append(" 本");
        if (recommendLibTotal > 0) {
            sb.append(" · 书库约 ").append(formatCount(recommendLibTotal, "本"));
        }
        sb.append(recommendLibHasMore ? " · 可继续翻页" : " · 已到最后一页");
        setRecommendBusy(false, sb.toString());
    }

    private void setFindBusy(boolean busy, String msg) {
        findStatusText = msg;
        if (findStatus != null) findStatus.setText(msg);
        if (findProgress != null) {
            findProgress.setVisibility(busy ? View.VISIBLE : View.GONE);
        }
        if (findSearchBtn != null) findSearchBtn.setEnabled(!busy);
    }

    private void goBackFromFind() {
        if (findReturnPage == PAGE_RECOMMEND) {
            showRecommend(false);
        } else if (findReturnPage == PAGE_LIST && book != null) {
            showChapters(book, currentIndex);
        } else {
            showHome();
        }
    }

    private void leaveChapters() {
        if (returnToPrivacy) {
            returnToPrivacy = false;
            showPrivacy();
        } else if (returnToFind) {
            returnToFind = false;
            if (findReturnPage == PAGE_RECOMMEND) {
                showRecommend(false);
            } else {
                showFind(findReturnPage);
            }
        } else {
            showHome();
        }
    }

    private class BookAdapter extends BaseAdapter {
        private final List<Api.BookInfo> data;

        BookAdapter(List<Api.BookInfo> data) {
            this.data = data;
        }

        @Override public int getCount() { return data.size(); }
        @Override public Object getItem(int i) { return data.get(i); }
        @Override public long getItemId(int i) { return i; }

        @Override public View getView(int i, View view, ViewGroup parent) {
            if (view == null) {
                view = getLayoutInflater().inflate(R.layout.item_book, parent, false);
            }
            final Api.BookInfo b = data.get(i);
            TextView name = view.findViewById(R.id.tv_book_name);
            TextView meta = view.findViewById(R.id.tv_book_meta);
            TextView stats = view.findViewById(R.id.tv_book_stats);
            TextView abs = view.findViewById(R.id.tv_book_abstract);
            TextView similar = view.findViewById(R.id.btn_book_similar);

            name.setText("《" + b.bookName + "》");
            boolean done = new File(getCacheDir(), "imported_" + b.bookId).exists();
            String status = "0".equals(b.creationStatus) ? "已完结" : "连载中";
            String tags = joinText(b.tags, 4);
            String reason = b.reason == null || b.reason.trim().isEmpty()
                    ? "" : b.reason.trim() + " · ";
            meta.setText(reason + (done ? "已导入全本 · " : "") + status
                    + (tags.isEmpty() ? "" : " · " + tags));

            List<String> nums = new ArrayList<>();
            if (b.wordNumber > 0) nums.add(formatCount(b.wordNumber, "字"));
            if (b.readCount > 0) nums.add(formatCount(b.readCount, "阅读"));
            String statText = joinText(nums, 2);
            stats.setText(statText);
            stats.setVisibility(statText.isEmpty() ? View.GONE : View.VISIBLE);

            String abstractText = b.abstractText.replaceAll("\\s+", " ").trim();
            abs.setText(abstractText);
            abs.setVisibility(abstractText.isEmpty() ? View.GONE : View.VISIBLE);

            similar.setVisibility(BookSource.isFanqieId(b.sourceId) ? View.VISIBLE : View.GONE);
            similar.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (!BookSource.isFanqieId(b.sourceId)) return;
                    if (page != PAGE_FIND) showFind(page);
                    startFindSimilar(b);
                }
            });
            return view;
        }
    }

    private class RecommendAdapter extends BaseAdapter {
        @Override public int getCount() { return recommendRows.size(); }
        @Override public Object getItem(int i) { return recommendRows.get(i); }
        @Override public long getItemId(int i) { return i; }
        @Override public int getViewTypeCount() { return 2; }
        @Override public int getItemViewType(int i) {
            return recommendRows.get(i) instanceof Api.BookInfo ? 1 : 0;
        }
        @Override public boolean isEnabled(int i) {
            return recommendRows.get(i) instanceof Api.BookInfo;
        }

        @Override public View getView(int i, View view, ViewGroup parent) {
            Object row = recommendRows.get(i);
            if (!(row instanceof Api.BookInfo)) {
                if (view == null) {
                    view = getLayoutInflater().inflate(R.layout.item_rec_header, parent, false);
                }
                ((TextView) view.findViewById(R.id.tv_rec_header)).setText(String.valueOf(row));
                return view;
            }
            if (view == null || view.findViewById(R.id.tv_book_abstract) == null) {
                view = getLayoutInflater().inflate(R.layout.item_book, parent, false);
            }
            final Api.BookInfo b = (Api.BookInfo) row;
            TextView name = view.findViewById(R.id.tv_book_name);
            TextView meta = view.findViewById(R.id.tv_book_meta);
            TextView stats = view.findViewById(R.id.tv_book_stats);
            TextView abs = view.findViewById(R.id.tv_book_abstract);
            TextView similar = view.findViewById(R.id.btn_book_similar);

            name.setText("《" + b.bookName + "》");
            boolean done = new File(getCacheDir(), "imported_" + b.bookId).exists();
            String status = "0".equals(b.creationStatus) ? "已完结" : "连载中";
            String tags = joinText(b.tags, 3);
            String reason = b.reason == null || b.reason.trim().isEmpty()
                    ? "" : b.reason.trim() + " · ";
            meta.setText(reason + (done ? "已导入全本 · " : "") + status
                    + (tags.isEmpty() ? "" : " · " + tags));

            List<String> nums = new ArrayList<>();
            if (b.wordNumber > 0) nums.add(formatCount(b.wordNumber, "字"));
            if (b.readCount > 0) nums.add(formatCount(b.readCount, "阅读"));
            String statText = joinText(nums, 2);
            stats.setText(statText);
            stats.setVisibility(statText.isEmpty() ? View.GONE : View.VISIBLE);

            String abstractText = b.abstractText.replaceAll("\\s+", " ").trim();
            abs.setText(abstractText);
            abs.setVisibility(abstractText.isEmpty() ? View.GONE : View.VISIBLE);

            similar.setVisibility(BookSource.isFanqieId(b.sourceId) ? View.VISIBLE : View.GONE);
            similar.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (!BookSource.isFanqieId(b.sourceId)) return;
                    if (page != PAGE_FIND) showFind(page);
                    startFindSimilar(b);
                }
            });
            return view;
        }
    }

    private static String joinText(List<String> items, int max) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < items.size() && i < max; i++) {
            if (sb.length() > 0) sb.append(" / ");
            sb.append(items.get(i));
        }
        return sb.toString();
    }

    private static String formatCount(long n, String unit) {
        if (n <= 0) return "";
        if (n >= 10000) {
            return String.format(Locale.US, "%.1f 万%s", n / 10000.0, unit);
        }
        return n + " " + unit;
    }

    // ---------------------------------------------------------------- 阅读页

    private void showReader(int index) {
        if (book == null || index < 0 || index >= book.chapters.size()) return;
        page = PAGE_READ;
        currentIndex = index;
        final int token = ++readerToken;
        final Api.Chapter ch = book.chapters.get(index);
        readerHorizontalMode = isHorizontalModePref();
        final boolean restore = pendingRestoreOrder == ch.order;
        final int restoreOffset = restore ? pendingRestoreOffset : 0;
        final int restoreChar = restore ? pendingRestoreChar : -1;
        pendingRestoreOrder = -1;
        pendingRestoreOffset = 0;
        pendingRestoreChar = -1;
        SharedPreferences.Editor posEdit = prefs.edit()
                .putInt("pos_" + book.bookId, ch.order)
                .putString("last_book", book.bookId);
        if (readerHorizontalMode) {
            posEdit.putInt("hoff_" + book.bookId,
                    restoreChar >= 0 ? restoreChar : Math.max(0, restoreOffset));
        } else {
            posEdit.putInt("off_" + book.bookId, restoreOffset);
        }
        posEdit.apply();

        setContentView(R.layout.activity_reader);
        final View root = findViewById(R.id.reader_root);
        final TextView title = findViewById(R.id.tv_chapter);
        final TextView meta = findViewById(R.id.tv_meta);
        final ScrollView scroll = findViewById(R.id.scroll);
        final LinearLayout box = findViewById(R.id.reader_box);
        final TextView progress = findViewById(R.id.tv_progress);
        final TextView nightBtn = findViewById(R.id.btn_night);
        final TextView bgBtn = findViewById(R.id.btn_bg);
        readerControls = findViewById(R.id.reader_controls);
        readerPageHost = findViewById(R.id.reader_page_host);
        readerPageA = findViewById(R.id.reader_page_a);
        readerPageB = findViewById(R.id.reader_page_b);
        readerPageCurrent = readerPageA;
        readerPageIncoming = readerPageB;
        readerPageIncoming.setVisibility(View.GONE);
        readerPageIncoming.setTranslationX(0);
        readerPageCurrent.setTranslationX(0);
        readerPages.clear();
        readerPageChapter = index;
        readerPageIndex = 0;
        readerPageContent = null;
        readerPageTrial = false;
        pendingPagedRestore = -1;
        if (readerHorizontalMode) {
            scroll.setVisibility(View.GONE);
            readerPageHost.setVisibility(View.VISIBLE);
        } else {
            readerPageHost.setVisibility(View.GONE);
            scroll.setVisibility(View.VISIBLE);
        }

        readerScroll = scroll;
        readerBox = box;
        readerHeader = title;
        readerMeta = meta;
        readerProgress = progress;
        readerBlocks.clear();
        readerNextLoading = false;
        readerPrevLoading = false;
        readerControls.setAlpha(1f);
        readerControls.setVisibility(readerControlsShown ? View.VISIBLE : View.GONE);

        findViewById(R.id.btn_source).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (page == PAGE_READ && book != null) {
                    saveReaderPosition();
                    findAlternativeSource(book.bookName);
                }
            }
        });
        updateSourceButton();

        title.setText(ch.title);
        progress.setText((index + 1) + " / " + book.chapters.size());
        applyReaderTheme(root, box, title, meta, nightBtn, scroll);
        touchShelf(book.bookId, book.bookName, ch.order, ch.title);

        if (ch.locked
                && !MobileApi.isReady()
                && !new File(getCacheDir(), "imported_" + book.bookId).exists()
                && !book.bookId.equals(lockedHintBook)) {
            lockedHintBook = book.bookId;
            toast("锁定章在本机签名不可用时不完整；可导入全本阅读");
        }

        findViewById(R.id.btn_back).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                readerControlsShown = false;
                showChapters(book, currentIndex);
            }
        });
        findViewById(R.id.btn_small).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                fontSize = Math.max(13f, fontSize - 1.5f);
                prefs.edit().putFloat("font_size", fontSize).apply();
                resizeReaderBlocks();
            }
        });
        findViewById(R.id.btn_big).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                fontSize = Math.min(30f, fontSize + 1.5f);
                prefs.edit().putFloat("font_size", fontSize).apply();
                resizeReaderBlocks();
            }
        });
        nightBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                toggleGlobalDarkFromReader();
            }
        });
        bgBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                showReaderBgPicker(root, box, title, meta, nightBtn, scroll);
            }
        });
        findViewById(R.id.btn_page_mode).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                showPageModePicker();
            }
        });
        final TextView prevChBtn = findViewById(R.id.btn_prev_chapter);
        final TextView nextChBtn = findViewById(R.id.btn_next_chapter);
        updateChapterNav();
        prevChBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (currentIndex > 0) showReader(currentIndex - 1);
            }
        });
        nextChBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (book != null && currentIndex + 1 < book.chapters.size()) {
                    showReader(currentIndex + 1);
                }
            }
        });
        findViewById(R.id.btn_reader_home).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                saveReaderPosition();
                readerControlsShown = false;
                readerCameFromList = false;
                showHome();
            }
        });

        if (readerHorizontalMode) {
            attachPagedReader(index, restoreChar >= 0 ? restoreChar : restoreOffset);
            return;
        }

        // 上下翻页：先放当前章，之后向下滑自动接下一章，向上滑自动接上一章
        final ReaderBlock first = newReaderBlock(index, "正在获取正文…");
        first.view.setTextColor(readerMutedColor);
        readerBox.addView(first.view);
        readerBlocks.add(first);
        scroll.setOnScrollChangeListener(new View.OnScrollChangeListener() {
            @Override
            public void onScrollChange(View v, int sx, int sy, int oldSx, int oldSy) {
                if (token != readerToken || page != PAGE_READ) return;
                updateReaderHeaderFromScroll(sy);
                int contentH = readerBox.getHeight();
                int viewH = scroll.getHeight();
                if (contentH > viewH && sy + viewH >= contentH - dp(160)) {
                    readerAppendNext(token);
                }
                if (sy <= dp(2)) {
                    readerPrependPrev(token);
                }
                trimReaderBlocks();
                // 断点续读：滚动停下约 0.8 秒后记录本章内位置
                ui.removeCallbacks(saveReaderPosRunnable);
                ui.postDelayed(saveReaderPosRunnable, 800);
            }
        });
        scroll.setOnTouchListener(new View.OnTouchListener() {
            private float downY;
            private float downX;
            private boolean moved;
            private long downTime;
            private final int slop = ViewConfiguration.get(MainActivity.this)
                    .getScaledTouchSlop();

            @Override public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = e.getX();
                        downY = e.getY();
                        downTime = System.currentTimeMillis();
                        moved = false;
                        break;
                    case MotionEvent.ACTION_MOVE: {
                        float dy = e.getY() - downY;
                        if (Math.abs(e.getX() - downX) > slop || Math.abs(dy) > slop) {
                            moved = true;
                        }
                        if (!scroll.canScrollVertically(-1) && dy > dp(60)) {
                            readerPrependPrev(token);
                            downY = e.getY();
                        } else if (!scroll.canScrollVertically(1) && dy < -dp(60)) {
                            readerAppendNext(token);
                            downY = e.getY();
                        }
                        break;
                    }
                    case MotionEvent.ACTION_UP:
                        // 单击正文空白处：显示 / 收起底部控制栏
                        if (!moved && System.currentTimeMillis() - downTime < 500) {
                            toggleReaderControls();
                            return true;
                        }
                        break;
                }
                return false;
            }
        });

        fetchChapter(index, new ContentCallback() {
            @Override public void onContent(Api.Content c) {
                if (token != readerToken) return;
                fillReaderBlock(first, c);
                if (restoreChar >= 0) {
                    restoreReaderCharOffset(restoreChar);
                } else if (restoreOffset > 0) {
                    restoreReaderOffset(restoreOffset);
                } else {
                    updateReaderHeaderFromScroll(readerScroll == null ? 0 : readerScroll.getScrollY());
                }
            }
        });
    }

    // 阅读页连续滚动状态
    private ScrollView readerScroll;
    private LinearLayout readerBox;
    private TextView readerHeader;
    private TextView readerMeta;
    private TextView readerProgress;
    private final List<ReaderBlock> readerBlocks = new ArrayList<>();
    private boolean readerNextLoading;
    private boolean readerPrevLoading;
    private int readerToken;
    private int readerFgColor;
    private int readerMutedColor;
    private View readerControls;
    private boolean readerControlsShown;
    /** 从书架 / 找书 / 隐私页打开时，待恢复的章节内滚动位置。 */
    private int pendingRestoreOrder = -1;
    private int pendingRestoreOffset = 0;
    /** 左右翻页模式下的章节内字符位置（与 pendingRestoreOffset 二选一）。 */
    private int pendingRestoreChar = -1;
    private final Runnable saveReaderPosRunnable = new Runnable() {
        @Override public void run() { saveReaderPosition(); }
    };

    // 阅读页「左右翻页」状态
    private boolean readerHorizontalMode;
    private View readerPageHost;
    private TextView readerPageA;
    private TextView readerPageB;
    private TextView readerPageCurrent;
    private TextView readerPageIncoming;
    private final List<ReaderPage> readerPages = new ArrayList<>();
    private int readerPageIndex;
    private int readerPageChapter = -1;
    private Api.Content readerPageContent;
    private boolean readerPageTrial;
    private int pendingPagedRestore = -1;
    /** 上次分页使用的正文宽高；窗口尺寸变化时用它判断是否需要重新分页。 */
    private int readerPageWidth = -1;
    private int readerPageHeight = -1;

    private static class ReaderPage {
        int chapterIndex;
        CharSequence text;
        int start;
        int end;
    }

    private static class ReaderBlock {
        int index;
        TextView view;
        Api.Content content;
    }

    private interface ContentCallback {
        void onContent(Api.Content c);
    }

    /** 是否处于全局深色模式（唯一真值源）。 */
    private boolean isDarkMode() {
        return prefs != null && prefs.getBoolean("dark_mode", false);
    }

    /** 阅读页的「夜间 / 日间」按钮：切换全局深色，重建后回到当前阅读位置。 */
    private void toggleGlobalDarkFromReader() {
        boolean dark = !isDarkMode();
        saveReaderPosition();
        prefs.edit().putBoolean("dark_mode", dark).apply();
        reopenReaderBook = book;
        reopenReaderIndex = currentIndex;
        reopenReaderPending = true;
        recreate();
    }

    /** 阅读背景：深色模式强制 dark；浅色模式在 paper / eye / sepia 中选。 */
    private String readerBgKey() {
        if (isDarkMode()) return "dark";
        String k = prefs == null ? "" : prefs.getString("reader_bg", "");
        for (String key : READER_BG_KEYS) {
            if (key.equals(k)) return key;
        }
        return "paper";
    }

    private void showReaderBgPicker(final View root, final LinearLayout box,
                                    final TextView title, final TextView meta,
                                    final TextView nightBtn, final ScrollView scroll) {
        if (isDarkMode()) {
            toast("深色模式下阅读背景统一为深色，切回日间后可选择纸白 / 护眼绿 / 米黄");
            return;
        }
        int checked = 0;
        String cur = readerBgKey();
        for (int i = 0; i < READER_BG_KEYS.length; i++) {
            if (READER_BG_KEYS[i].equals(cur)) checked = i;
        }
        new AlertDialog.Builder(this)
                .setTitle("阅读背景")
                .setSingleChoiceItems(READER_BG_NAMES, checked,
                        new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface dialog, int which) {
                                prefs.edit()
                                        .putString("reader_bg", READER_BG_KEYS[which])
                                        .apply();
                                applyReaderTheme(root, box, title, meta, nightBtn, scroll);
                                dialog.dismiss();
                            }
                        })
                .setNegativeButton("取消", null)
                .show();
    }

    private void applyReaderTheme(View root, LinearLayout box, TextView title,
                                  TextView meta, TextView nightBtn, ScrollView scroll) {
        String key = readerBgKey();
        boolean dark = "dark".equals(key);
        int bg;
        int fg;
        int muted;
        if (dark) {
            // 深色模式：直接复用 App 的 night 配色，保证和书架 / 设置页一致
            bg = getResources().getColor(R.color.paper);
            fg = getResources().getColor(R.color.ink);
            muted = getResources().getColor(R.color.muted);
        } else if ("eye".equals(key)) {
            bg = getResources().getColor(R.color.reader_eye);
            fg = getResources().getColor(R.color.reader_eye_ink);
            muted = getResources().getColor(R.color.reader_eye_muted);
        } else if ("sepia".equals(key)) {
            bg = getResources().getColor(R.color.reader_sepia);
            fg = getResources().getColor(R.color.reader_sepia_ink);
            muted = getResources().getColor(R.color.reader_sepia_muted);
        } else {
            bg = getResources().getColor(R.color.paper);
            fg = getResources().getColor(R.color.ink);
            muted = getResources().getColor(R.color.muted);
        }
        readerFgColor = fg;
        readerMutedColor = muted;

        root.setBackgroundColor(bg);
        scroll.setBackgroundColor(bg);
        box.setBackgroundColor(bg);
        if (readerPageHost != null) readerPageHost.setBackgroundColor(bg);
        if (readerPageA != null) readerPageA.setTextColor(fg);
        if (readerPageB != null) readerPageB.setTextColor(fg);
        for (int i = 0; i < box.getChildCount(); i++) {
            View child = box.getChildAt(i);
            if (child instanceof TextView) ((TextView) child).setTextColor(fg);
        }
        title.setTextColor(fg);
        meta.setTextColor(muted);
        nightBtn.setVisibility(View.VISIBLE);
        nightBtn.setText(dark ? "日间" : "夜间");
        nightBtn.setTextColor(fg);
        TextView bgBtn = root.findViewById(R.id.btn_bg);
        if (bgBtn != null) bgBtn.setTextColor(fg);
        TextView back = root.findViewById(R.id.btn_back);
        if (back != null) back.setTextColor(fg);
        TextView prog = root.findViewById(R.id.tv_progress);
        if (prog != null) prog.setTextColor(muted);
        for (int id : new int[]{R.id.btn_source, R.id.btn_small, R.id.btn_big,
                R.id.btn_page_mode, R.id.btn_prev_chapter, R.id.btn_next_chapter,
                R.id.btn_reader_home}) {
            TextView v = root.findViewById(id);
            v.setTextColor(fg);
        }
        View controls = root.findViewById(R.id.reader_controls);
        if (controls != null) {
            GradientDrawable sheet = new GradientDrawable();
            sheet.setColor(bg);
            sheet.setCornerRadii(new float[]{
                    dp(22), dp(22), dp(22), dp(22), 0, 0, 0, 0});
            controls.setBackground(sheet);
        }

        getWindow().setStatusBarColor(bg);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            getWindow().setNavigationBarColor(bg);
        }
        int flags = getWindow().getDecorView().getSystemUiVisibility();
        if (dark) {
            flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        } else {
            flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (dark) {
                flags &= ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            } else {
                flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            }
        }
        getWindow().getDecorView().setSystemUiVisibility(flags);
    }

    private void resizeReaderBlocks() {
        if (readerHorizontalMode) {
            int off = readerCurrentCharOffset();
            if (readerPageContent != null && !readerPages.isEmpty()) {
                pendingPagedRestore = off;
                paginateCurrentPagedChapter();
            } else if (readerPageCurrent != null) {
                applyPagedText(readerPageCurrent, readerPageCurrent.getText());
            }
            return;
        }
        for (ReaderBlock b : readerBlocks) {
            b.view.setTextSize(fontSize);
        }
    }

    // ------------------------------------------------------------ 左右翻页

    private void attachPagedReader(final int chapterIndex, final int restoreChar) {
        readerPageWidth = -1;
        readerPageHeight = -1;
        readerPageHost.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override public void onLayoutChange(View v, int left, int top, int right,
                                                 int bottom, int oldLeft, int oldTop,
                                                 int oldRight, int oldBottom) {
                if (!readerHorizontalMode || page != PAGE_READ) return;
                int w = readerPageA.getWidth()
                        - readerPageA.getPaddingLeft() - readerPageA.getPaddingRight();
                int h = readerPageA.getHeight()
                        - readerPageA.getPaddingTop() - readerPageA.getPaddingBottom();
                if (w <= 0 || h <= 0) return;
                if (w == readerPageWidth && h == readerPageHeight) return;
                if (readerPageContent == null || readerPages.isEmpty()) {
                    readerPageWidth = w;
                    readerPageHeight = h;
                    return;
                }
                // 窗口 / 系统栏尺寸变化后重新按新高度分页，停在当前读到的那一页
                pendingPagedRestore = readerCurrentCharOffset();
                paginateCurrentPagedChapter();
            }
        });
        readerPageHost.setOnTouchListener(new View.OnTouchListener() {
            private float downX;
            private float downY;
            private long downTime;
            private boolean moved;
            private final int slop = ViewConfiguration.get(MainActivity.this)
                    .getScaledTouchSlop();

            @Override public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = e.getX();
                        downY = e.getY();
                        downTime = System.currentTimeMillis();
                        moved = false;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        if (Math.abs(e.getX() - downX) > slop
                                || Math.abs(e.getY() - downY) > slop) {
                            moved = true;
                        }
                        return true;
                    case MotionEvent.ACTION_UP: {
                        float dx = e.getX() - downX;
                        float dy = e.getY() - downY;
                        if (!moved && System.currentTimeMillis() - downTime < 500) {
                            toggleReaderControls();
                        } else if (Math.abs(dx) > dp(48)
                                && Math.abs(dx) > Math.abs(dy)) {
                            turnPagedPage(dx < 0 ? 1 : -1);
                        }
                        return true;
                    }
                }
                return true;
            }
        });
        openPagedChapter(chapterIndex, restoreChar);
    }

    /** 打开某一章的左右翻页视图；restore 为章节内字符位置。 */
    private void openPagedChapter(final int chapterIndex, final int restore) {
        if (book == null || chapterIndex < 0 || chapterIndex >= book.chapters.size()) return;
        currentIndex = chapterIndex;
        readerPageChapter = chapterIndex;
        readerPages.clear();
        readerPageIndex = 0;
        readerPageContent = null;
        readerPageTrial = false;
        updateChapterNav();
        showPagedLoading(chapterIndex);
        updateSourceButton();
        Api.Chapter ch = book.chapters.get(chapterIndex);
        touchShelf(book.bookId, book.bookName, ch.order, ch.title);
        final int token = readerToken;
        fetchChapter(chapterIndex, new ContentCallback() {
            @Override public void onContent(Api.Content c) {
                if (token != readerToken || page != PAGE_READ || !readerHorizontalMode
                        || readerPageChapter != chapterIndex) return;
                readerPageContent = c;
                readerPageTrial = c != null && c.trial;
                pendingPagedRestore = restore;
                paginateCurrentPagedChapter();
            }
        });
    }

    private void showPagedLoading(int chapterIndex) {
        if (readerPageCurrent == null || book == null) return;
        SpannableStringBuilder sb = new SpannableStringBuilder();
        String title = book.chapters.get(chapterIndex).title;
        sb.append(title);
        sb.setSpan(new StyleSpan(Typeface.BOLD), 0, sb.length(),
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.append("\n\n正在加载…");
        applyPagedText(readerPageCurrent, sb);
        readerPageCurrent.setVisibility(View.VISIBLE);
        readerPageCurrent.setTranslationX(0);
        if (readerPageIncoming != null) {
            readerPageIncoming.setVisibility(View.GONE);
            readerPageIncoming.setTranslationX(0);
        }
        updatePagedHeader(chapterIndex);
    }

    /** 按当前屏宽屏高把本章切成页；尺寸没准备好时等一帧再切。 */
    private void paginateCurrentPagedChapter() {
        if (!readerHorizontalMode || book == null || readerPageA == null) return;
        final int chapterIndex = readerPageChapter;
        final CharSequence full = buildPagedText(chapterIndex, readerPageContent);
        final int width = readerPageA.getWidth()
                - readerPageA.getPaddingLeft() - readerPageA.getPaddingRight();
        final int height = readerPageA.getHeight()
                - readerPageA.getPaddingTop() - readerPageA.getPaddingBottom();
        if (width <= 0 || height <= 0) {
            readerPageHost.post(new Runnable() {
                @Override public void run() {
                    if (page == PAGE_READ && readerHorizontalMode
                            && readerPageChapter == chapterIndex) {
                        paginateCurrentPagedChapter();
                    }
                }
            });
            return;
        }
        readerPageWidth = width;
        readerPageHeight = height;
        readerPages.clear();
        readerPages.addAll(buildReaderPages(chapterIndex, full, width, height));
        int target = pendingPagedRestore;
        pendingPagedRestore = -1;
        readerPageIndex = pageIndexForChar(target);
        updatePagedHeader(chapterIndex);
        displayPagedPage(false, 0);
        saveReaderPosition();
    }

    /** 正文开头偶尔会重复一遍章节标题（部分书源原样返回），显示时去掉这行，避免重复。 */
    private String bodyText(int chapterIndex, String text) {
        if (text == null || text.isEmpty() || book == null
                || chapterIndex < 0 || chapterIndex >= book.chapters.size()) {
            return text;
        }
        int start = 0;
        while (start < text.length() && isTitlePad(text.charAt(start))) start++;
        int nl = text.indexOf('\n', start);
        String first = (nl < 0 ? text.substring(start) : text.substring(start, nl)).trim();
        String title = book.chapters.get(chapterIndex).title;
        if (nl < 0 || !normTitle(first).equals(normTitle(title))) return text;
        int body = nl + 1;
        while (body < text.length() && isTitlePad(text.charAt(body))) body++;
        return body < text.length() ? text.substring(body) : text;
    }

    private boolean isTitlePad(char c) {
        return c == '\n' || c == '\r' || c == ' ' || c == '\u3000' || c == '\ufeff';
    }

    private String normTitle(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isLetterOrDigit(c)) sb.append(Character.toLowerCase(c));
        }
        return sb.toString();
    }

    private CharSequence buildPagedText(int chapterIndex, Api.Content c) {
        SpannableStringBuilder sb = new SpannableStringBuilder();
        String title = book.chapters.get(chapterIndex).title;
        sb.append(title);
        sb.setSpan(new StyleSpan(Typeface.BOLD), 0, sb.length(),
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.append("\n\n");
        if (c != null && c.text != null && !c.text.isEmpty()) {
            sb.append(bodyText(chapterIndex, c.text));
        } else {
            sb.append("这一章加载失败。\n\n锁定章节在线只能试读；"
                    + "可在签名页确认本机签名，或导入全本后阅读。");
        }
        return sb;
    }

    /**
     * 用和阅读页 TextView 完全一致的排版参数测量整章，再按行切成页。
     * 不能用裸的 StaticLayout：字体缩放、换行策略等只有 TextView 才和
     * 真正显示时保持一致，否则切出来的页会比屏幕高、底部被裁掉。
     */
    private List<ReaderPage> buildReaderPages(int chapterIndex, CharSequence full,
                                              int width, int height) {
        List<ReaderPage> pages = new ArrayList<>();
        TextView measure = new TextView(this);
        measure.setTextSize(fontSize);
        measure.setLineSpacing(dp(8), 1f);
        measure.setIncludeFontPadding(false);
        measure.setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE);
        measure.setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE);
        measure.setText(full, TextView.BufferType.SPANNABLE);
        int w = Math.max(1, width);
        measure.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        measure.layout(0, 0, w, measure.getMeasuredHeight());
        Layout layout = measure.getLayout();
        if (layout == null) {
            ReaderPage p = new ReaderPage();
            p.chapterIndex = chapterIndex;
            p.start = 0;
            p.end = full.length();
            p.text = full;
            pages.add(p);
            return pages;
        }
        int lines = layout.getLineCount();
        int startLine = 0;
        while (startLine < lines) {
            int top = layout.getLineTop(startLine);
            int endLine = startLine;
            while (endLine + 1 < lines
                    && layout.getLineBottom(endLine + 1) - top <= height) {
                endLine++;
            }
            int start = layout.getLineStart(startLine);
            int end = layout.getLineEnd(endLine);
            if (end > start) {
                ReaderPage p = new ReaderPage();
                p.chapterIndex = chapterIndex;
                p.start = start;
                p.end = end;
                p.text = full.subSequence(start, end);
                pages.add(p);
            }
            startLine = endLine + 1;
        }
        if (pages.isEmpty()) {
            ReaderPage p = new ReaderPage();
            p.chapterIndex = chapterIndex;
            p.start = 0;
            p.end = full.length();
            p.text = full;
            pages.add(p);
        }
        return pages;
    }

    private void applyPagedText(TextView tv, CharSequence text) {
        tv.setTextSize(fontSize);
        tv.setLineSpacing(dp(8), 1f);
        tv.setIncludeFontPadding(false);
        tv.setTextColor(readerFgColor);
        tv.setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE);
        tv.setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE);
        tv.setText(text);
    }

    private void displayPagedPage(boolean animate, int direction) {
        if (readerPages.isEmpty() || readerPageCurrent == null) return;
        ReaderPage p = readerPages.get(Math.min(readerPageIndex,
                readerPages.size() - 1));
        updatePagedHeader(p.chapterIndex);
        if (!animate) {
            readerPageCurrent.setVisibility(View.VISIBLE);
            readerPageCurrent.setTranslationX(0);
            applyPagedText(readerPageCurrent, p.text);
            if (readerPageIncoming != null) {
                readerPageIncoming.setVisibility(View.GONE);
                readerPageIncoming.setTranslationX(0);
            }
            return;
        }
        final TextView outgoing = readerPageCurrent;
        final TextView incoming = readerPageIncoming;
        applyPagedText(incoming, p.text);
        incoming.setVisibility(View.VISIBLE);
        float w = Math.max(1, incoming.getWidth());
        incoming.setTranslationX(direction > 0 ? w : -w);
        float outX = direction > 0 ? -outgoing.getWidth() : outgoing.getWidth();
        incoming.animate().translationX(0).setDuration(180).start();
        outgoing.animate().translationX(outX).setDuration(180)
                .withEndAction(new Runnable() {
                    @Override public void run() {
                        outgoing.setVisibility(View.GONE);
                        outgoing.setTranslationX(0);
                    }
                }).start();
        readerPageCurrent = incoming;
        readerPageIncoming = outgoing;
    }

    private void turnPagedPage(int direction) {
        if (!readerHorizontalMode || book == null || readerPages.isEmpty()) return;
        int next = readerPageIndex + direction;
        if (next >= 0 && next < readerPages.size()) {
            readerPageIndex = next;
            displayPagedPage(true, direction);
            saveReaderPosition();
            return;
        }
        if (direction > 0) {
            if (readerPageChapter + 1 < book.chapters.size()) {
                openPagedChapter(readerPageChapter + 1, 0);
            } else {
                toast("已经是最后一章");
            }
        } else {
            if (readerPageChapter > 0) {
                openPagedChapter(readerPageChapter - 1, Integer.MAX_VALUE);
            } else {
                toast("已经是第一章");
            }
        }
    }

    private int pageIndexForChar(int charOffset) {
        if (readerPages.isEmpty()) return 0;
        if (charOffset <= 0) return 0;
        for (int i = 0; i < readerPages.size(); i++) {
            if (charOffset < readerPages.get(i).end) return i;
        }
        return readerPages.size() - 1;
    }

    private void updatePagedHeader(int chapterIndex) {
        if (book == null || chapterIndex < 0 || chapterIndex >= book.chapters.size()) return;
        if (readerHeader != null) {
            readerHeader.setText(book.chapters.get(chapterIndex).title);
        }
        if (readerProgress != null) {
            String text = (chapterIndex + 1) + " / " + book.chapters.size();
            if (!readerPages.isEmpty()) {
                int page = Math.min(readerPageIndex, readerPages.size() - 1) + 1;
                text += " · 第 " + page + " / " + readerPages.size() + " 页";
            }
            readerProgress.setText(text);
        }
        updateReaderMeta();
    }

    private void showPageModePicker() {
        boolean horizontal = isHorizontalModePref();
        new AlertDialog.Builder(this)
                .setTitle("翻页方式")
                .setSingleChoiceItems(
                        new String[]{"上下翻页（连续滚动）", "左右翻页"},
                        horizontal ? 1 : 0,
                        new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface d, int which) {
                                d.dismiss();
                                setReaderPageMode(which == 1);
                            }
                        })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 原地切换翻页方式，保留当前章节和章节内位置。 */
    private void setReaderPageMode(boolean horizontal) {
        if (book == null || page != PAGE_READ) return;
        if (horizontal == isHorizontalModePref()) return;
        int charOffset = readerCurrentCharOffset();
        saveReaderPosition();
        prefs.edit().putString("reader_page_mode",
                horizontal ? PAGE_MODE_HORIZONTAL : PAGE_MODE_VERTICAL).apply();
        pendingRestoreOrder = book.chapters.get(currentIndex).order;
        pendingRestoreOffset = 0;
        pendingRestoreChar = charOffset;
        showReader(currentIndex);
    }

    /** 当前阅读位置对应的章节内字符偏移（两种翻页方式通用）。 */
    private int readerCurrentCharOffset() {
        if (readerHorizontalMode) {
            if (readerPages.isEmpty()) return 0;
            return readerPages.get(Math.min(readerPageIndex,
                    readerPages.size() - 1)).start;
        }
        if (readerScroll == null || readerBlocks.isEmpty()) return 0;
        ReaderBlock top = topReaderBlock(readerScroll.getScrollY());
        if (top == null || top.view.getLayout() == null) return 0;
        int y = Math.max(0, readerScroll.getScrollY() - top.view.getTop()
                - top.view.getPaddingTop());
        Layout layout = top.view.getLayout();
        int line = layout.getLineForVertical(y);
        return layout.getLineStart(line);
    }

    /** 上下翻页模式下按字符位置恢复滚动。 */
    private void restoreReaderCharOffset(final int charOffset) {
        if (readerScroll == null || readerBlocks.isEmpty()) return;
        final ScrollView scroll = readerScroll;
        scroll.post(new Runnable() {
            @Override public void run() {
                if (page != PAGE_READ || readerBlocks.isEmpty()) return;
                ReaderBlock top = topReaderBlock(0);
                if (top == null) return;
                Layout layout = top.view.getLayout();
                if (layout == null) {
                    scroll.postDelayed(this, 40);
                    return;
                }
                int off = Math.max(0, Math.min(charOffset, top.view.length()));
                int line = layout.getLineForOffset(off);
                int y = top.view.getTop() + top.view.getPaddingTop()
                        + layout.getLineTop(line);
                scroll.scrollTo(0, Math.max(0, y));
                updateReaderHeaderFromScroll(scroll.getScrollY());
            }
        });
    }

    /** 单击正文：显示 / 收起底部控制栏。 */
    private void toggleReaderControls() {
        setReaderControls(!readerControlsShown);
    }

    private void setReaderControls(final boolean show) {
        if (readerControls == null) return;
        readerControlsShown = show;
        final View c = readerControls;
        c.animate().cancel();
        if (show) {
            c.setVisibility(View.VISIBLE);
            c.setAlpha(0f);
            c.animate().alpha(1f).setDuration(150).start();
        } else {
            c.animate().alpha(0f).setDuration(150).withEndAction(new Runnable() {
                @Override public void run() {
                    if (!readerControlsShown) c.setVisibility(View.GONE);
                }
            }).start();
        }
    }

    private ReaderBlock newReaderBlock(int index, String initialText) {
        ReaderBlock b = new ReaderBlock();
        b.index = index;
        TextView v = new TextView(this);
        v.setTextSize(fontSize);
        v.setLineSpacing(dp(8), 1f);
        v.setPadding(0, dp(16), 0, dp(22));
        v.setTextColor(readerFgColor);
        v.setText(initialText);
        b.view = v;
        return b;
    }

    private void fillReaderBlock(ReaderBlock b, Api.Content c) {
        b.content = c;
        if (c != null && c.text != null && !c.text.isEmpty()) {
            String title = book.chapters.get(b.index).title;
            SpannableStringBuilder sb = new SpannableStringBuilder();
            sb.append(title);
            sb.setSpan(new StyleSpan(Typeface.BOLD), 0, sb.length(),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(new RelativeSizeSpan(1.15f), 0, sb.length(),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.append("\n\n");
            sb.append(bodyText(b.index, c.text));
            b.view.setText(sb);
            b.view.setTextColor(readerFgColor);
        } else {
            b.view.setText("这一章加载失败。\n\n锁定章节在线只能试读；"
                    + "可在签名页确认本机签名，或导入全本后阅读。");
            b.view.setTextColor(readerMutedColor);
        }
        if (b.index == currentIndex) updateReaderMeta();
    }

    private void updateReaderMeta() {
        if (readerMeta == null) return;
        if (readerHorizontalMode) {
            if (readerPageContent == null) {
                readerMeta.setText("");
            } else if (readerPageTrial) {
                readerMeta.setText("试读片段 · 约 " + readerPageContent.wordNumber + " 字");
            } else if (readerPageContent.text != null) {
                readerMeta.setText(readerPageContent.text.length() + " 字");
            } else {
                readerMeta.setText("");
            }
            updateSourceButton();
            return;
        }
        if (readerBlocks.isEmpty()) return;
        ReaderBlock top = topReaderBlock(readerScroll == null ? 0 : readerScroll.getScrollY());
        if (top == null || top.content == null) {
            readerMeta.setText("");
            updateSourceButton();
            return;
        }
        if (top.content.trial) {
            readerMeta.setText("试读片段 · 约 " + top.content.wordNumber + " 字");
        } else if (top.content.text != null) {
            readerMeta.setText(top.content.text.length() + " 字");
        } else {
            readerMeta.setText("");
        }
        updateSourceButton();
    }

    /** 阅读页「上一章 / 下一章」按钮的可用状态，跟随当前章节刷新。 */
    private void updateChapterNav() {
        if (page != PAGE_READ || book == null) return;
        TextView prev = findViewById(R.id.btn_prev_chapter);
        TextView next = findViewById(R.id.btn_next_chapter);
        if (prev == null || next == null) return;
        boolean hasPrev = currentIndex > 0;
        boolean hasNext = currentIndex + 1 < book.chapters.size();
        prev.setEnabled(hasPrev);
        prev.setAlpha(hasPrev ? 1f : 0.3f);
        next.setEnabled(hasNext);
        next.setAlpha(hasNext ? 1f : 0.3f);
    }

    /** 只有本书确实有锁定章、或当前章只拿到试读时，控制栏才显示「换源」。 */
    private void updateSourceButton() {
        if (page != PAGE_READ) return;
        View btn = findViewById(R.id.btn_source);
        if (btn == null) return;
        boolean need = false;
        if (book != null) {
            for (Api.Chapter c : book.chapters) {
                if (c.locked) { need = true; break; }
            }
        }
        if (!need && readerHorizontalMode) {
            need = readerPageTrial;
        }
        if (!need && !readerHorizontalMode && readerScroll != null && !readerBlocks.isEmpty()) {
            ReaderBlock top = topReaderBlock(readerScroll.getScrollY());
            need = top != null && top.content != null && top.content.trial;
        }
        btn.setVisibility(need ? View.VISIBLE : View.GONE);
    }

    private ReaderBlock topReaderBlock(int scrollY) {
        if (readerBlocks.isEmpty()) return null;
        ReaderBlock top = readerBlocks.get(0);
        for (ReaderBlock b : readerBlocks) {
            if (b.view.getParent() != readerBox) continue;
            if (b.view.getTop() <= scrollY + dp(4)) top = b;
            else break;
        }
        return top;
    }

    private void updateReaderHeaderFromScroll(int scrollY) {
        if (readerBlocks.isEmpty()) return;
        ReaderBlock top = topReaderBlock(scrollY);
        if (top == null) return;
        if (top.index != currentIndex) {
            currentIndex = top.index;
            Api.Chapter ch = book.chapters.get(currentIndex);
            if (readerHeader != null) readerHeader.setText(ch.title);
            prefs.edit().putInt("pos_" + book.bookId, ch.order)
                    .putInt("off_" + book.bookId,
                            Math.max(0, scrollY - top.view.getTop()))
                    .putString("last_book", book.bookId).apply();
            touchShelf(book.bookId, book.bookName, ch.order, ch.title);
            updateChapterNav();
        }
        if (readerProgress != null) {
            readerProgress.setText((currentIndex + 1) + " / " + book.chapters.size());
        }
        updateReaderMeta();
    }

    /** 记录当前读到的章节和章节内位置，供下次打开时断点续读。 */
    private void saveReaderPosition() {
        if (page != PAGE_READ || book == null) return;
        if (readerHorizontalMode) {
            if (readerPages.isEmpty()) return;
            ReaderPage p = readerPages.get(Math.min(readerPageIndex,
                    readerPages.size() - 1));
            prefs.edit()
                    .putInt("pos_" + book.bookId,
                            book.chapters.get(p.chapterIndex).order)
                    .putInt("hoff_" + book.bookId, p.start)
                    .putString("last_book", book.bookId)
                    .apply();
            return;
        }
        if (readerScroll == null || readerBlocks.isEmpty()) return;
        ReaderBlock top = topReaderBlock(readerScroll.getScrollY());
        if (top == null || top.index < 0 || top.index >= book.chapters.size()) return;
        int off = Math.max(0, readerScroll.getScrollY() - top.view.getTop());
        int charOff = 0;
        Layout layout = top.view.getLayout();
        if (layout != null) {
            int y = Math.max(0, readerScroll.getScrollY() - top.view.getTop()
                    - top.view.getPaddingTop());
            charOff = layout.getLineStart(layout.getLineForVertical(y));
        }
        prefs.edit()
                .putInt("pos_" + book.bookId, book.chapters.get(top.index).order)
                .putInt("off_" + book.bookId, off)
                .putInt("hoff_" + book.bookId, charOff)
                .putString("last_book", book.bookId)
                .apply();
    }

    /** 正文填充并完成布局后，把滚动位置恢复到上次读到的地方。 */
    private void restoreReaderOffset(final int offset) {
        if (offset <= 0 || readerScroll == null) return;
        final ScrollView scroll = readerScroll;
        scroll.post(new Runnable() {
            @Override public void run() {
                if (page == PAGE_READ) scroll.scrollTo(0, offset);
            }
        });
        scroll.getViewTreeObserver().addOnGlobalLayoutListener(
                new ViewTreeObserver.OnGlobalLayoutListener() {
                    @Override public void onGlobalLayout() {
                        ViewTreeObserver obs = scroll.getViewTreeObserver();
                        if (obs.isAlive()) obs.removeOnGlobalLayoutListener(this);
                        if (page == PAGE_READ) {
                            scroll.scrollTo(0, offset);
                            updateReaderHeaderFromScroll(offset);
                        }
                    }
                });
    }

    private void readerAppendNext(final int token) {
        if (readerBlocks.isEmpty() || readerNextLoading) return;
        int last = readerBlocks.get(readerBlocks.size() - 1).index;
        if (last >= book.chapters.size() - 1) return;
        readerNextLoading = true;
        final int idx = last + 1;
        final ReaderBlock b = newReaderBlock(idx, "正在加载下一章…");
        b.view.setTextColor(readerMutedColor);
        readerBox.addView(b.view);
        readerBlocks.add(b);
        fetchChapter(idx, new ContentCallback() {
            @Override public void onContent(Api.Content c) {
                readerNextLoading = false;
                if (token != readerToken || page != PAGE_READ
                        || b.view.getParent() != readerBox) return;
                fillReaderBlock(b, c);
            }
        });
    }

    private void readerPrependPrev(final int token) {
        if (readerBlocks.isEmpty() || readerPrevLoading) return;
        int first = readerBlocks.get(0).index;
        if (first <= 0) return;
        readerPrevLoading = true;
        final int idx = first - 1;
        final boolean cached = memCache.containsKey(book.bookId + ":" + book.chapters.get(idx).order)
                || readChapterCache(book.bookId, book.chapters.get(idx).order) != null;
        if (!cached) toast("正在加载上一章…");
        fetchChapter(idx, new ContentCallback() {
            @Override public void onContent(Api.Content c) {
                if (token != readerToken || page != PAGE_READ || readerBox == null) {
                    readerPrevLoading = false;
                    return;
                }
                final int oldH = readerBox.getHeight();
                final int oldY = readerScroll.getScrollY();
                final ReaderBlock b = newReaderBlock(idx, "");
                fillReaderBlock(b, c);
                readerBox.addView(b.view, 0);
                readerBlocks.add(0, b);
                b.view.getViewTreeObserver().addOnGlobalLayoutListener(
                        new ViewTreeObserver.OnGlobalLayoutListener() {
                            @Override public void onGlobalLayout() {
                                b.view.getViewTreeObserver().removeOnGlobalLayoutListener(this);
                                int delta = readerBox.getHeight() - oldH;
                                if (delta > 0) readerScroll.scrollTo(0, oldY + delta);
                                // 调整完滚动位置才允许继续加载上一章，避免连跳
                                readerPrevLoading = false;
                            }
                        });
            }
        });
    }

    private void trimReaderBlocks() {
        if (readerBox == null || readerBlocks.size() <= 30) return;
        ReaderBlock first = readerBlocks.get(0);
        // 只裁掉远在视口上方、且不是当前章的旧章节，保持阅读位置
        if (first.index >= currentIndex) return;
        int y = readerScroll.getScrollY();
        if (first.view.getBottom() > y - readerScroll.getHeight()) return;
        int h = first.view.getHeight();
        readerBox.removeView(first.view);
        readerBlocks.remove(0);
        readerScroll.scrollTo(0, Math.max(0, y - h));
    }

    /** 取一章正文：先内存/文件缓存，再本机签名或网页。 */
    private void fetchChapter(final int index, final ContentCallback cb) {
        final Api.Chapter ch = book.chapters.get(index);
        final String key = book.bookId + ":" + ch.order;
        final boolean local = MobileApi.isReady();
        Api.Content cached = memCache.get(key);
        if (cached == null) cached = readChapterCache(book.bookId, ch.order);

        if (cached != null && !(cached.trial && local)) {
            memCache.put(key, cached);
            cb.onContent(cached);
            return;
        }

        final Api.Content fallback = cached;
        pool.execute(new Runnable() {
            @Override public void run() {
                Api.Content c = null;
                final boolean web = isWebImported(book.bookId);
                if (web) {
                    c = fetchWebChapter(book.bookId, ch);
                }
                if (!web && local && ch.locked) {
                    try {
                        c = MobileApi.chapter(
                                book.bookId, ch.itemId, ch.title, decoder);
                    } catch (Exception ignored) {
                    }
                }
                if (!web && c == null) {
                    try {
                        c = Api.chapter(ch.itemId, decoder);
                        if (c.text == null || c.text.isEmpty()) c = null;
                    } catch (Exception ignored) {
                    }
                }
                // 网页只给试读片段时，改走本机签名
                if (!web && local && (c == null || c.trial) && !(ch.locked && c != null)) {
                    try {
                        Api.Content full = MobileApi.chapter(
                                book.bookId, ch.itemId, ch.title, decoder);
                        if (full != null && full.text != null && !full.text.isEmpty()) {
                            c = full;
                        }
                    } catch (Exception ignored) {
                    }
                }
                if (c == null && fallback != null) c = fallback;

                if (c != null) {
                    writeChapterCache(book.bookId, ch.order, c);
                    memCache.put(key, c);
                }
                final Api.Content result = c;
                ui.post(new Runnable() {
                    @Override public void run() { cb.onContent(result); }
                });
            }
        });
    }

    // ---------------------------------------------------------------- 书架

    private static class ShelfBook {
        String bookId = "";
        String name = "";
        String alias = "";   // 书架自定义书名
        String coverUrl = ""; // 封面地址（存在 prefs cover_<id>）
        int order;
        String title = "";
        long updated;
        int local = -1;   // -2 = 已导入全本，-1 = 统计中
        int newCount;     // 自动检测到的新章节数
    }

    private List<ShelfBook> loadShelf() {
        List<ShelfBook> out = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(prefs.getString("shelf", "[]"));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                ShelfBook s = new ShelfBook();
                s.bookId = o.optString("id");
                s.name = o.optString("name");
                s.alias = o.optString("alias");
                s.newCount = o.optInt("new");
                s.order = o.optInt("order");
                s.title = o.optString("title");
                s.updated = o.optLong("updated");
                s.coverUrl = prefs.getString("cover_" + s.bookId, "");
                if (!s.bookId.isEmpty()) out.add(s);
            }
        } catch (Exception ignored) {
        }
        Collections.sort(out, new Comparator<ShelfBook>() {
            @Override public int compare(ShelfBook a, ShelfBook b) {
                return Long.compare(b.updated, a.updated);
            }
        });
        return out;
    }

    /** 书架展示用：排除已加入隐私书架的书。 */
    private List<ShelfBook> loadVisibleShelf() {
        List<ShelfBook> all = loadShelf();
        Set<String> hidden = privacyIds();
        if (hidden.isEmpty()) return all;
        List<ShelfBook> out = new ArrayList<>();
        for (ShelfBook s : all) {
            if (!hidden.contains(s.bookId)) out.add(s);
        }
        return out;
    }

    private List<ShelfBook> loadPrivacyBooks() {
        Set<String> hidden = privacyIds();
        List<ShelfBook> out = new ArrayList<>();
        if (hidden.isEmpty()) return out;
        for (ShelfBook s : loadShelf()) {
            if (!hidden.contains(s.bookId)) continue;
            s.local = (isLocalBook(s.bookId) && !isFanqieBook(s.bookId))
                    ? -2 : cachedChapterCount(s.bookId);
            out.add(s);
        }
        return out;
    }

    private Set<String> privacyIds() {
        Set<String> ids = prefs.getStringSet("privacy_ids", null);
        return ids == null ? new HashSet<String>() : new HashSet<>(ids);
    }

    private boolean isPrivate(String bookId) {
        return bookId != null && privacyIds().contains(bookId);
    }

    private void setPrivate(String bookId, boolean hidden) {
        if (bookId == null || bookId.isEmpty()) return;
        Set<String> ids = privacyIds();
        if (hidden) ids.add(bookId);
        else ids.remove(bookId);
        prefs.edit().putStringSet("privacy_ids", ids).apply();
    }

    private void saveShelf(List<ShelfBook> list) {
        try {
            JSONArray arr = new JSONArray();
            for (ShelfBook s : list) {
                JSONObject o = new JSONObject();
                o.put("id", s.bookId);
                o.put("name", s.name);
                o.put("alias", s.alias == null ? "" : s.alias);
                o.put("new", s.newCount);
                o.put("order", s.order);
                o.put("title", s.title);
                o.put("updated", s.updated);
                arr.put(o);
            }
            prefs.edit().putString("shelf", arr.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    /**
     * 只把「新章节数」同步回完整书架。
     * 列表里可能只包含未隐藏的书，直接保存会把隐私书架的书丢掉。
     */
    private void saveShelfNewCounts() {
        List<ShelfBook> all = loadShelf();
        for (ShelfBook visible : shelfBooks) {
            for (ShelfBook s : all) {
                if (s.bookId.equals(visible.bookId)) {
                    s.newCount = visible.newCount;
                    break;
                }
            }
        }
        saveShelf(all);
    }

    /** 书架展示名：自定义书名优先，否则用官方书名。 */
    private String shelfDisplayName(ShelfBook s) {
        if (s == null) return "";
        return (s.alias != null && !s.alias.trim().isEmpty()) ? s.alias.trim() : s.name;
    }

    /** 书架上显示的书名（按 bookId 找）。 */
    private String shelfDisplayName(String bookId) {
        if (bookId == null) return "";
        for (ShelfBook s : loadShelf()) {
            if (bookId.equals(s.bookId)) return shelfDisplayName(s);
        }
        return "";
    }

    private String shelfAlias(String bookId) {
        if (bookId == null) return "";
        for (ShelfBook s : loadShelf()) {
            if (bookId.equals(s.bookId)) {
                return s.alias == null ? "" : s.alias.trim();
            }
        }
        return "";
    }

    private void updateShelfAlias(String bookId, String alias) {
        List<ShelfBook> list = loadShelf();
        for (ShelfBook s : list) {
            if (bookId.equals(s.bookId)) {
                s.alias = alias == null ? "" : alias.trim();
                break;
            }
        }
        saveShelf(list);
        toast(alias == null || alias.trim().isEmpty() ? "已恢复原名" : "书名已修改");
        showHome();
    }

    private void showRenameDialog(final ShelfBook s) {
        final EditText input = new EditText(this);
        input.setText(shelfDisplayName(s));
        input.setSelection(input.getText().length());
        input.setHint("输入新的书名");
        input.setSingleLine(true);
        new AlertDialog.Builder(this)
                .setTitle("修改书名")
                .setView(input)
                .setPositiveButton("保存", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        updateShelfAlias(s.bookId, input.getText().toString());
                    }
                })
                .setNeutralButton("恢复原名", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        updateShelfAlias(s.bookId, "");
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 打开章节时把书加入书架（或更新阅读进度）。 */
    private void touchShelf(String bookId, String name, int order, String title) {
        if (bookId == null || bookId.isEmpty()) return;
        List<ShelfBook> list = loadShelf();
        boolean found = false;
        for (ShelfBook s : list) {
            if (bookId.equals(s.bookId)) {
                s.name = name == null ? "" : name;
                s.order = order;
                s.title = title == null ? "" : title;
                s.updated = System.currentTimeMillis();
                found = true;
                break;
            }
        }
        if (!found) {
            ShelfBook s = new ShelfBook();
            s.bookId = bookId;
            s.name = name == null ? "" : name;
            s.order = order;
            s.title = title == null ? "" : title;
            s.updated = System.currentTimeMillis();
            list.add(0, s);
        }
        if (list.size() > 100) list = new ArrayList<>(list.subList(0, 100));
        saveShelf(list);
    }

    // ------------------------------------------------------- 书架长按 / 多选删除

    /** 长按一本书：改名 / 导出 / 进入多选删除。 */
    private void showShelfItemMenu(final ShelfBook s) {
        new AlertDialog.Builder(this)
                .setTitle("《" + shelfDisplayName(s) + "》")
                .setItems(new String[]{"改名", "导出", "多选删除"},
                        new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface d, int which) {
                                if (which == 0) {
                                    showRenameDialog(s);
                                } else if (which == 1) {
                                    exportBookTxt(s);
                                } else {
                                    enterShelfSelect(s.bookId);
                                }
                            }
                        })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 进入多选，并把按到的那本直接选上。 */
    private void enterShelfSelect(String bookId) {
        shelfSelectMode = true;
        shelfSelected.clear();
        if (bookId != null && !bookId.isEmpty()) shelfSelected.add(bookId);
        updateShelfSelectUi();
    }

    private void exitShelfSelect() {
        shelfSelectMode = false;
        shelfSelected.clear();
        updateShelfSelectUi();
    }

    private void toggleShelfSelected(String bookId) {
        if (bookId == null) return;
        if (!shelfSelected.remove(bookId)) shelfSelected.add(bookId);
        updateShelfSelectUi();
    }

    private void selectAllShelf() {
        for (ShelfBook s : shelfBooks) shelfSelected.add(s.bookId);
        updateShelfSelectUi();
    }

    private void updateShelfSelectUi() {
        if (shelfTitleText != null) {
            shelfTitleText.setText(shelfSelectMode
                    ? "已选 " + shelfSelected.size() + " 本" : "书架");
        }
        if (shelfCountText != null) {
            String base = shelfBooks.isEmpty() ? "0 本" : "共 " + shelfBooks.size() + " 本";
            shelfCountText.setText(shelfSelectMode ? base + " · 点按选择" : base);
        }
        if (shelfSelectBar != null) {
            shelfSelectBar.setVisibility(shelfSelectMode ? View.VISIBLE : View.GONE);
        }
        if (shelfSelectDelete != null) {
            shelfSelectDelete.setText(shelfSelected.isEmpty()
                    ? "删除" : "删除 (" + shelfSelected.size() + ")");
            shelfSelectDelete.setEnabled(!shelfSelected.isEmpty());
            shelfSelectDelete.setAlpha(shelfSelected.isEmpty() ? 0.35f : 1f);
        }
        if (shelfAdapter != null) shelfAdapter.notifyDataSetChanged();
    }

    /** 批量删除：移出书架，同时删掉本机缓存、阅读进度和导入任务。 */
    private void confirmBatchDelete() {
        final List<String> ids = new ArrayList<>(shelfSelected);
        if (ids.isEmpty()) return;
        new AlertDialog.Builder(this)
                .setTitle("删除选中的 " + ids.size() + " 本")
                .setMessage("会同时移出书架，并删除这些书的本机缓存和阅读进度。")
                .setPositiveButton("删除", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        for (String id : ids) {
                            downloadCancelled.add(id);
                            deleteBookLocal(id);
                        }
                        removeShelfBatch(ids);
                        toast("已删除 " + ids.size() + " 本");
                        showShelf();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 一次读写完成批量移出，避免逐本 load / save。 */
    private void removeShelfBatch(List<String> ids) {
        if (ids == null || ids.isEmpty()) return;
        Set<String> drop = new HashSet<>(ids);
        List<ShelfBook> list = loadShelf();
        for (int i = list.size() - 1; i >= 0; i--) {
            if (drop.contains(list.get(i).bookId)) list.remove(i);
        }
        saveShelf(list);
        Set<String> hidden = privacyIds();
        if (hidden.removeAll(drop)) {
            prefs.edit().putStringSet("privacy_ids", hidden).apply();
        }
    }

    /** 导入链接后直接把书放进书架，不用先点开一章。 */
    private void addShelfEntry(String bookId, String name) {
        List<ShelfBook> list = loadShelf();
        for (ShelfBook s : list) {
            if (!bookId.equals(s.bookId)) continue;
            if (name != null && !name.isEmpty() && !name.equals(s.name)) {
                s.name = name;
                saveShelf(list);
            }
            return;
        }
        ShelfBook s = new ShelfBook();
        s.bookId = bookId;
        s.name = name;
        s.order = 0;
        s.updated = System.currentTimeMillis();
        list.add(0, s);
        saveShelf(list);
    }

    /** 书已在书架时，同步官方书名（自定义书名 alias 不受影响）。 */
    private void updateShelfOfficialName(String bookId, String name) {
        if (bookId == null || bookId.isEmpty() || name == null || name.isEmpty()) return;
        List<ShelfBook> list = loadShelf();
        for (ShelfBook s : list) {
            if (!bookId.equals(s.bookId)) continue;
            if (!name.equals(s.name)) {
                s.name = name;
                saveShelf(list);
            }
            return;
        }
    }

    /** 记住封面地址，后面书架直接用；空地址不会覆盖已有封面。 */
    private void rememberCover(String bookId, String coverUrl) {
        if (bookId == null || bookId.isEmpty()) return;
        if (coverUrl == null || coverUrl.trim().isEmpty()) return;
        prefs.edit().putString("cover_" + bookId, coverUrl.trim()).apply();
    }

    /** 番茄书没存过封面时，后台查一次书籍详情补上。 */
    private void fetchFanqieCover(final String bookId) {
        if (bookId == null || !bookId.matches("\\d{6,}")) return;
        if (!coverFetchTried.add(bookId)) return;
        coverPool.execute(new Runnable() {
            @Override public void run() {
                String cover = "";
                try {
                    Api.BookInfo info = Api.bookInfo(bookId);
                    cover = info.coverUrl == null ? "" : info.coverUrl.trim();
                } catch (Exception ignored) {
                }
                final String url = cover;
                if (url.isEmpty()) return;
                ui.post(new Runnable() {
                    @Override public void run() {
                        prefs.edit().putString("cover_" + bookId, url).apply();
                        for (ShelfBook s : shelfBooks) {
                            if (bookId.equals(s.bookId)) s.coverUrl = url;
                        }
                        if (page == PAGE_HOME && shelfAdapter != null) {
                            shelfAdapter.notifyDataSetChanged();
                        }
                    }
                });
            }
        });
    }

    private static String coverLetter(String name) {
        if (name == null) return "书";
        String t = name.trim();
        if (t.isEmpty()) return "书";
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c >= 0x4E00 && c <= 0x9FFF) return String.valueOf(c);
        }
        char c = t.charAt(0);
        return Character.isLetterOrDigit(c) ? String.valueOf(c).toUpperCase(Locale.ROOT) : "书";
    }

    private static final int[] COVER_BG = {
            R.color.cover_bg_1, R.color.cover_bg_2, R.color.cover_bg_3,
            R.color.cover_bg_4, R.color.cover_bg_5, R.color.cover_bg_6,
    };

    private int coverColor(String key) {
        if (key == null) return getResources().getColor(COVER_BG[0]);
        return getResources().getColor(
                COVER_BG[Math.abs(key.hashCode()) % COVER_BG.length]);
    }

    /** 后台统计每本书的完整正文缓存，统计好一本刷新一次列表。 */
    private void loadShelfLocalCounts() {
        final int token = ++shelfToken;
        final List<String> ids = new ArrayList<>();
        for (ShelfBook s : shelfBooks) ids.add(s.bookId);
        if (ids.isEmpty()) return;
        findPool.execute(new Runnable() {
            @Override public void run() {
                for (final String id : ids) {
                    final int n = countFullCached(id);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (token != shelfToken || page != PAGE_HOME) return;
                            for (ShelfBook s : shelfBooks) {
                                if (id.equals(s.bookId)) s.local = n;
                            }
                            if (shelfAdapter != null) shelfAdapter.notifyDataSetChanged();
                        }
                    });
                }
            }
        });
    }

    private boolean isImported(String bookId) {
        return new File(getCacheDir(), "imported_" + bookId).exists();
    }

    /**
     * 是不是番茄在线书（目录项是纯数字 itemId，而不是 web- / import- 前缀）。
     * 只读目录缓存开头一小段，结果按书缓存，列表里逐本判断也不卡。
     */
    private boolean isFanqieBook(String bookId) {
        if (bookId == null || bookId.isEmpty()) return false;
        synchronized (fanqieBookCache) {
            Boolean hit = fanqieBookCache.get(bookId);
            if (hit != null) return hit;
        }
        boolean result = false;
        File f = dirCacheFile(bookId);
        if (f != null && f.exists()) {
            FileInputStream in = null;
            try {
                in = new FileInputStream(f);
                byte[] buf = new byte[256];
                int n = in.read(buf);
                if (n > 0) {
                    String head = new String(buf, 0, n, "UTF-8");
                    String mark = "\"item_id\":\"";
                    int i = head.indexOf(mark);
                    if (i >= 0) {
                        String rest = head.substring(i + mark.length());
                        result = !rest.startsWith("web-") && !rest.startsWith("import-");
                    }
                }
            } catch (Exception ignored) {
            } finally {
                try { if (in != null) in.close(); } catch (Exception ignored) { }
            }
        }
        synchronized (fanqieBookCache) {
            fanqieBookCache.put(bookId, result);
        }
        return result;
    }

    /** 本机书：txt/pdf 导入、网页导入（含后台还在补章节的）。 */
    private boolean isLocalBook(String bookId) {
        return isImported(bookId) || isWebImported(bookId);
    }

    private int cachedChapterCount(String bookId) {
        String[] names = new File(getCacheDir(), "ch_" + bookId).list();
        return names == null ? 0 : names.length;
    }

    /** 完整（非试读）正文的章节数；-2 表示整本导入（番茄书不算，它还会更新）。 */
    private int countFullCached(String bookId) {
        if (isImported(bookId) && !isFanqieBook(bookId)) return -2;
        File dir = new File(getCacheDir(), "ch_" + bookId);
        String[] names = dir.list();
        if (names == null) return 0;
        int done = 0;
        for (String name : names) {
            if (!name.endsWith(".json")) continue;
            try {
                String s = readText(new File(dir, name));
                if (!s.contains("\"trial\":true")) done++;
            } catch (Exception ignored) {
            }
        }
        return done;
    }

    private void deleteBookLocal(String bookId) {
        ImportTask delTask = findImportTask(bookId);
        if (delTask != null) {
            delTask.cancelled = true;
            synchronized (importTasks) {
                importTasks.remove(delTask);
            }
            persistImportTasks();
        }
        deleteRecursive(new File(getCacheDir(), "ch_" + bookId));
        dirCacheFile(bookId).delete();
        synchronized (fanqieBookCache) {
            fanqieBookCache.remove(bookId);
        }
        new File(getCacheDir(), "imported_" + bookId).delete();
        webMetaFile(bookId).delete();
        webUrlCache.remove(bookId);
        prefs.edit().remove("pos_" + bookId).remove("name_" + bookId)
                .remove("cover_" + bookId).apply();
        String prefix = bookId + ":";
        List<String> keys = new ArrayList<>(memCache.keySet());
        for (String k : keys) {
            if (k.startsWith(prefix)) memCache.remove(k);
        }
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) {
                for (File k : kids) deleteRecursive(k);
            }
        }
        f.delete();
    }

    private static boolean bookIdEquals(String a, String b) {
        return a != null && a.equals(b);
    }

    private class ShelfAdapter extends BaseAdapter {
        @Override public int getCount() { return shelfBooks.size(); }
        @Override public Object getItem(int i) { return shelfBooks.get(i); }
        @Override public long getItemId(int i) { return i; }

        @Override public View getView(int i, View view, ViewGroup parent) {
            if (view == null) {
                view = getLayoutInflater().inflate(R.layout.item_shelf, parent, false);
                final View box = view.findViewById(R.id.shelf_cover_box);
                box.setClipToOutline(true);
                box.setOutlineProvider(new ViewOutlineProvider() {
                    @Override public void getOutline(View v, Outline outline) {
                        outline.setRoundRect(0, 0, v.getWidth(), v.getHeight(), dp(6));
                    }
                });
            }
            final ShelfBook s = shelfBooks.get(i);
            TextView name = view.findViewById(R.id.tv_shelf_name);
            TextView progress = view.findViewById(R.id.tv_shelf_progress);
            TextView local = view.findViewById(R.id.tv_shelf_local);
            TextView newHint = view.findViewById(R.id.tv_shelf_new);
            TextView check = view.findViewById(R.id.tv_shelf_check);
            View content = view.findViewById(R.id.shelf_content);
            View coverBox = view.findViewById(R.id.shelf_cover_box);
            ImageView cover = view.findViewById(R.id.iv_shelf_cover);
            TextView coverLetter = view.findViewById(R.id.tv_cover_letter);

            content.setTranslationX(0);
            String display = shelfDisplayName(s);
            name.setText("《" + display + "》");
            coverLetter.setText(coverLetter(display));
            GradientDrawable coverBg = new GradientDrawable();
            coverBg.setColor(coverColor(s.bookId));
            coverBg.setCornerRadius(dp(5));
            coverBox.setBackground(coverBg);
            cover.setImageDrawable(null);
            cover.setVisibility(View.GONE);
            CoverLoader.bind(MainActivity.this, s.bookId, s.coverUrl, cover);
            if ((s.coverUrl == null || s.coverUrl.isEmpty())
                    && !isLocalBook(s.bookId) && s.bookId.matches("\\d{6,}")) {
                fetchFanqieCover(s.bookId);
            }
            if (s.order > 0) {
                String t = s.title == null ? "" : s.title.trim();
                String prefix = "第" + s.order + "章";
                if (t.startsWith(prefix)) {
                    t = t.substring(prefix.length()).replaceFirst("^[\\s：:·\\-]+", "");
                }
                progress.setText("读到 第" + s.order + "章"
                        + (t.isEmpty() ? "" : " · " + t));
            } else {
                progress.setText("还没开始读");
            }
            if (isWebImported(s.bookId) && !isImported(s.bookId)) {
                ImportTask it = findImportTask(s.bookId);
                boolean running = it != null && it.isRunning();
                int total = it == null ? 0 : it.total;
                String left = total > 0
                        ? "已存 " + s.local + "/" + total + " 章"
                        : (s.local > 0 ? "本机已存 " + s.local + " 章" : "还没抓到章节");
                local.setText(running
                        ? "导入中 · " + left
                        : left + " · 未导完，下拉刷新继续");
            } else if (s.local == -2
                    || (isLocalBook(s.bookId) && !isFanqieBook(s.bookId))) {
                local.setText("已导入全本");
            } else if (s.local > 0) {
                local.setText("在线读 · 本机缓存 " + s.local + " 章");
            } else if (s.local == 0) {
                local.setText("未下载，点开在线读（下拉可更新）");
            } else {
                local.setText("正在统计本机缓存…");
            }
            if (s.newCount > 0) {
                newHint.setVisibility(View.VISIBLE);
                newHint.setText("可更新 " + s.newCount + " 章");
            } else {
                newHint.setVisibility(View.GONE);
            }
            if (shelfSelectMode) {
                boolean on = shelfSelected.contains(s.bookId);
                check.setVisibility(View.VISIBLE);
                check.setBackgroundResource(
                        on ? R.drawable.bg_check_on : R.drawable.bg_check_off);
                check.setText(on ? "✓" : "");
                check.setTextColor(getResources().getColor(R.color.on_primary));
                content.setBackgroundResource(
                        on ? R.drawable.bg_soft_selected : R.drawable.bg_soft);
            } else {
                check.setVisibility(View.GONE);
                check.setText("");
                content.setBackgroundResource(R.drawable.bg_soft);
            }
            return view;
        }
    }

    // ---------------------------------------------------------------- 下载 / 更新

    private void toggleDownload() {
        if (book == null) return;
        if (book != null && downloadingBooks.contains(book.bookId)) {
            downloadCancelled.add(book.bookId);
            toast("正在停止下载…");
            return;
        }
        if (isWebImported(book.bookId) && !isImported(book.bookId)
                && !isImportingBook(book.bookId)) {
            resumeWebImport(book.bookId, book.bookName);
            return;
        }
        if (isLocalBook(book.bookId) && !isFanqieBook(book.bookId)) {
            toast("这本是导入的书，正文已经保存在手机里");
            return;
        }
        startDownload(book);
    }

    private interface StopCheck {
        boolean stopped();
    }

    private interface LockedProgress {
        void onProgress(int lockedOk, int lockedFail);
    }

    private static class LockedFetchResult {
        int ok;
        int fail;
        boolean rateLimited;
        boolean stopped;
        String firstError = "";
    }

    /**
     * 番茄锁定章按 30 章一批抓取并写入缓存。
     * failedOrders 先加入全部待抓章号，抓成功的及时移除，剩下的留给「补抓缺章」。
     * 遇到服务端限流立刻收手（不逐章猛撞几百次），由调用方暂停并稍后自动续传。
     */
    private LockedFetchResult fetchLockedChapters(final String bookId,
                                                  final List<Api.Chapter> pending,
                                                  final Set<Integer> failedOrders,
                                                  final StopCheck stop,
                                                  final LockedProgress progress) {
        final LockedFetchResult out = new LockedFetchResult();
        if (pending == null || pending.isEmpty()) return out;
        for (Api.Chapter ch : pending) {
            if (failedOrders != null) failedOrders.add(ch.order);
        }
        final List<Api.Chapter> retryLater = new ArrayList<>();
        boolean abort = false;
        for (int start = 0; start < pending.size() && !abort; start += 30) {
            if (stop != null && stop.stopped()) { out.stopped = true; break; }
            int end = Math.min(start + 30, pending.size());
            List<Api.Chapter> chunk = pending.subList(start, end);
            MobileApi.BatchResult batch = null;
            String why = "";
            for (int attempt = 0; attempt < 2 && batch == null; attempt++) {
                if (attempt > 0) sleepQuietly(1500);
                try {
                    batch = MobileApi.chapterBatchWithFailures(bookId, chunk, decoder);
                    why = "";
                } catch (Exception e) {
                    why = shortError(e);
                    if (out.firstError.isEmpty()) out.firstError = why;
                    if (MobileApi.isRateLimited(e)) {
                        out.rateLimited = true;
                        break;
                    }
                }
            }
            if (batch == null) {
                // 限流直接收手；其它批量错误也不继续撞后面的批次
                if (!out.rateLimited) {
                    out.fail += chunk.size();
                    if (progress != null) progress.onProgress(out.ok, out.fail);
                }
                abort = true;
                break;
            }
            int chunkOk = 0;
            for (Api.Chapter ch : chunk) {
                Api.Content c = batch.contents.get(ch.itemId);
                if (c != null && c.text != null && !c.text.isEmpty() && !c.trial) {
                    writeChapterCache(bookId, ch.order, c);
                    memCache.put(bookId + ":" + ch.order, c);
                    if (failedOrders != null) failedOrders.remove(ch.order);
                    out.ok++;
                    chunkOk++;
                } else if (c != null && c.trial) {
                    // 试读先缓存兜底，但不算成功，留在缺章里重试
                    writeChapterCache(bookId, ch.order, c);
                    memCache.put(bookId + ":" + ch.order, c);
                    retryLater.add(ch);
                    if (out.firstError.isEmpty()) out.firstError = "第" + ch.order + " 章 只拿到试读";
                } else {
                    retryLater.add(ch);
                    if (out.firstError.isEmpty()) out.firstError = "第" + ch.order + " 章 取不到正文";
                }
            }
            if (progress != null) progress.onProgress(out.ok, out.fail);
            if (chunkOk == 0) {
                // 整批一条完整正文都没返回（常见于被降级成试读 / 空 data），
                // 不要再逐章猛撞 30 次，按限流暂停并保留进度稍后继续
                out.rateLimited = true;
                if (out.firstError.isEmpty()) out.firstError = "批量接口没有返回完整正文";
                abort = true;
                break;
            }
        }

        // 只有批量成功返回、但单独缺了几章时才逐章补；批量本身被拒/限流不再单章猛撞
        if (!abort && !out.stopped) {
            for (Api.Chapter ch : retryLater) {
                if (stop != null && stop.stopped()) { out.stopped = true; break; }
                Api.Content c = null;
                for (int attempt = 0; attempt < 2 && c == null; attempt++) {
                    if (attempt > 0) sleepQuietly(1500);
                    try {
                        c = MobileApi.chapter(bookId, ch.itemId, ch.title, decoder);
                    } catch (Exception e) {
                        if (out.firstError.isEmpty()) out.firstError = shortError(e);
                        if (MobileApi.isRateLimited(e)) {
                            out.rateLimited = true;
                            break;
                        }
                    }
                }
                if (out.rateLimited) { abort = true; break; }
                if (c != null && c.trial) {
                    writeChapterCache(bookId, ch.order, c);
                    memCache.put(bookId + ":" + ch.order, c);
                }
                if (c != null && c.text != null && !c.text.isEmpty() && !c.trial) {
                    writeChapterCache(bookId, ch.order, c);
                    memCache.put(bookId + ":" + ch.order, c);
                    if (failedOrders != null) failedOrders.remove(ch.order);
                    out.ok++;
                } else {
                    out.fail++;
                }
                if (progress != null) progress.onProgress(out.ok, out.fail);
            }
        }
        return out;
    }

    private void startDownload(final Api.Book target) {
        startDownload(target, false);
    }

    private void startDownload(final Api.Book target, final boolean autoResume) {
        final String bookId = target.bookId;
        if (!autoResume) {
            // 用户手动点下载 / 继续时，把自动重试计数清零
            prefs.edit().remove("autoresume_" + bookId).apply();
        }
        downloadingBooks.add(bookId);
        downloadCancelled.remove(bookId);
        downloadBookId = bookId;
        downloadProgressText = "准备下载…";
        // 下载也登记成一条任务，缺章才能被记录和补抓
        final ImportTask dlTask = createImportTask(
                bookId, shelfDisplayName(bookId), "fanqie", "");
        dlTask.kind = "fanqie";
        if (downloadBtn != null) downloadBtn.setText("停止");
        if (dlText != null) {
            dlText.setVisibility(View.VISIBLE);
            dlText.setText(downloadProgressText);
        }

        downloadPool.execute(new Runnable() {
            @Override public void run() {
                // 先刷新目录，顺带发现新章节
                Api.Book fresh = null;
                try {
                    fresh = Api.directory(bookId);
                    if (fresh != null && !fresh.chapters.isEmpty()) {
                        fresh.bookName = prefs.getString("name_" + bookId, target.bookName);
                        saveDirectory(fresh);
                        final Api.Book nf = fresh;
                        final int before = target.chapters.size();
                        dlTask.total = fresh.chapters.size();
                        ui.post(new Runnable() {
                            @Override public void run() {
                                if (book == null || !book.bookId.equals(nf.bookId)) return;
                                book = nf;
                                if (page == PAGE_LIST) {
                                    TextView count = findViewById(R.id.tv_count);
                                    if (count != null) updateChapterCount(count, nf);
                                    refilter(chapterQuery);
                                }
                                if (nf.chapters.size() > before) {
                                    toast("发现 " + (nf.chapters.size() - before) + " 个新章节");
                                }
                            }
                        });
                    }
                } catch (Exception ignored) {
                    // 离线：直接用本地目录
                }

                final List<Api.Chapter> chapters =
                        fresh != null && !fresh.chapters.isEmpty()
                                ? fresh.chapters : target.chapters;
                final int total = chapters.size();
                int ok = 0;
                int fail = 0;
                String firstFail = "";

                dlTask.failedOrders.clear();
                // 已完整缓存的算成功，剩下的分成免费章 / 锁定章
                List<Api.Chapter> freePending = new ArrayList<>();
                List<Api.Chapter> lockedPending = new ArrayList<>();
                for (Api.Chapter ch : chapters) {
                    if (ch.itemId.startsWith("import-")) continue;
                    Api.Content existing = readChapterCache(bookId, ch.order);
                    if (existing != null && !existing.trial
                            && existing.text != null && !existing.text.isEmpty()) {
                        ok++;
                    } else {
                        dlTask.failedOrders.add(ch.order);
                        if (ch.locked) lockedPending.add(ch);
                        else freePending.add(ch);
                    }
                }
                dlTask.done = ok;
                dlTask.total = total;

                // 全是已存的完整正文：不用再跑网络，直接收尾
                final boolean allCached = freePending.isEmpty() && lockedPending.isEmpty();

                // 免费章走网页接口，逐章取
                for (Api.Chapter ch : freePending) {
                    if (downloadCancelled.contains(bookId)) break;
                    try {
                        Api.Content c = Api.chapter(ch.itemId, decoder);
                        if (c != null && c.text != null && !c.text.isEmpty()) {
                            writeChapterCache(bookId, ch.order, c);
                            memCache.put(bookId + ":" + ch.order, c);
                            if (c.trial) {
                                fail++;
                                if (firstFail.isEmpty()) {
                                    firstFail = "第" + ch.order + " 章 只有试读";
                                }
                            } else {
                                dlTask.failedOrders.remove(ch.order);
                                ok++;
                            }
                        } else {
                            fail++;
                            if (firstFail.isEmpty()) firstFail = "第" + ch.order + " 章 正文为空";
                        }
                    } catch (Exception e) {
                        fail++;
                        if (firstFail.isEmpty()) {
                            firstFail = "第" + ch.order + " 章 " + shortError(e);
                        }
                    }
                    postDownloadProgress(bookId, total, ok, fail);
                    sleepQuietly(200);
                }

                // 锁定章走本机签名，按 30 章一批（服务端每批只返回前 30 章内容）
                // 签名没加载成功（x86 模拟器、.so 缺失）时锁定章必然失败，
                // 先记成缺章，别对几百章白跑几百次注定失败的请求
                boolean rateLimited = false;
                final int baseOk = ok;
                final int baseFail = fail;
                if (!MobileApi.isReady() && !lockedPending.isEmpty()) {
                    for (Api.Chapter ch : lockedPending) {
                        fail++;
                    }
                    if (firstFail.isEmpty()) firstFail = "本机签名不可用，锁定章取不到";
                    postDownloadProgress(bookId, total, ok, fail);
                } else if (!lockedPending.isEmpty()) {
                    final LockedProgress progress = new LockedProgress() {
                        @Override public void onProgress(int lockedOk, int lockedFail) {
                            postDownloadProgress(bookId, total,
                                    baseOk + lockedOk, baseFail + lockedFail);
                        }
                    };
                    LockedFetchResult lr = fetchLockedChapters(bookId, lockedPending,
                            dlTask.failedOrders,
                            new StopCheck() {
                                @Override public boolean stopped() {
                                    return downloadCancelled.contains(bookId);
                                }
                            }, progress);
                    ok += lr.ok;
                    fail += lr.fail;
                    rateLimited = lr.rateLimited;
                    if (firstFail.isEmpty()) firstFail = lr.firstError;
                }
                postDownloadProgress(bookId, total, ok, fail);

                final boolean cancelled = downloadCancelled.contains(bookId);
                final int failF = dlTask.failedOrders.size();
                final int okF = ok;
                final String failHint = firstFail;
                final boolean limited = rateLimited && !cancelled;
                dlTask.userStopped = cancelled;
                if (!cancelled && failF == 0) {
                    prefs.edit().putInt("known_last_" + bookId,
                            lastOrder(chapters))
                            .remove("autoresume_" + bookId).apply();
                }
                downloadingBooks.remove(bookId);
                downloadCancelled.remove(bookId);
                if (bookId.equals(downloadBookId)) downloadBookId = "";
                // 收尾：把这次下载的结果写回任务，缺章留在列表里等补抓
                dlTask.done = okF;
                dlTask.total = total;
                dlTask.state = cancelled ? "paused"
                        : (failF == 0 ? "done" : (limited ? "paused" : "failed"));
                persistImportTasks();
                if (limited && failF > 0) scheduleFanqieAutoResume(bookId);
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (!cancelled && failF == 0) {
                            for (ShelfBook s : shelfBooks) {
                                if (s.bookId.equals(bookId)) s.newCount = 0;
                            }
                            saveShelfNewCounts();
                            if (shelfAdapter != null) shelfAdapter.notifyDataSetChanged();
                            showShelfUpdateHint();
                        }
                        if (book != null && book.bookId.equals(bookId)) {
                            if (page == PAGE_LIST) {
                                TextView count = findViewById(R.id.tv_count);
                                if (count != null) updateChapterCount(count, book);
                                refreshDownloadButton();
                            }
                        }
                        if (page == PAGE_INFO) refreshInfoTasks();
                        // 下载 / 自动续传结束后刷新书架上的「本机缓存 N 章」
                        if (page == PAGE_HOME) refreshHomeShelfAfterImport();
                        if (dlText != null) {
                            dlText.setText(cancelled ? ("已停止 · 本机已有 " + okF + " 章")
                                    : (allCached
                                    ? "全本已下载 · 共 " + total + " 章"
                                    : (limited && failF > 0
                                    ? "已暂停 · 番茄服务端限流，本机已有 " + okF + "/" + total
                                    + " 章，稍后自动继续"
                                    : "下载完成 · 成功 " + okF + " 章，失败 " + failF + " 章"
                                    + (failHint.isEmpty() ? "" : " · " + failHint))));
                        }
                        toast(cancelled ? "已停止下载"
                                : (allCached ? "全本已下载，无需重复下"
                                : (failF == 0 ? "下载完成：共 " + okF + " 章"
                                : (limited
                                ? "番茄临时限流：已存 " + okF + "/" + total + " 章，稍后自动继续"
                                : "下载完成：成功 " + okF + " 章，失败 " + failF + " 章"))));
                    }
                });
            }
        });
    }

    private void postDownloadProgress(final String bookId, final int total,
                                      final int ok, final int fail) {
        downloadProgressText = "下载中 " + (ok + fail) + "/" + total
                + " · 成功 " + ok + " 失败 " + fail;
        // 同步到任务表，「信息」页能看到进度，App 被杀也能恢复
        ImportTask t = findImportTask(bookId);
        if (t != null) {
            t.done = ok + fail;
            t.total = total;
            persistImportTasks();
        }
        ui.post(new Runnable() {
            @Override public void run() {
                if (dlText != null && book != null && book.bookId.equals(bookId)) {
                    dlText.setVisibility(View.VISIBLE);
                    dlText.setText(downloadProgressText);
                }
                if (page == PAGE_INFO) refreshInfoTasks();
            }
        });
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    private static String shortError(Exception e) {
        String m = e == null ? null : e.getMessage();
        if (m == null || m.isEmpty()) return "网络错误";
        m = m.replace('\n', ' ').trim();
        // 给普通用户的提示：不暴露域名 / IP / 端口，只说人话 + 可能原因
        String low = m.toLowerCase(Locale.ROOT);
        if (low.contains("failed to connect") || low.contains("timed out")
                || low.contains("timeout") || low.contains("unknownhost")
                || low.contains("unable to resolve")) {
            return "网络连接失败，请检查网络后重试";
        }
        m = m.replaceAll("(?i)\\s*\\(port\\s*\\d+\\)", "");
        m = m.replaceAll("[a-z0-9-]+\\.[a-z0-9.-]+/\\d+(\\.\\d+){1,3}", "服务器");
        return m.length() > 60 ? m.substring(0, 60) : m;
    }

    // ---------------------------------------------------------------- 导出 TXT

    private static final int REQ_EXPORT_STORAGE = 1003;
    private volatile boolean exporting;
    private AlertDialog exportDialog;
    private List<ShelfBook> pendingExportBooks;

    /** 某本已缓存章节的顺序号（目录缺失时兜底）。 */
    private List<Integer> cachedOrders(String bookId) {
        List<Integer> out = new ArrayList<>();
        String[] names = new File(getCacheDir(), "ch_" + bookId).list();
        if (names == null) return out;
        for (String n : names) {
            if (!n.endsWith(".json")) continue;
            try {
                out.add(Integer.parseInt(n.substring(0, n.length() - 5)));
            } catch (Exception ignored) {
            }
        }
        Collections.sort(out);
        return out;
    }

    /** 书架左滑「导出」：确认后把这本书拼成一个 txt。 */
    private void exportBookTxt(final ShelfBook s) {
        if (exporting) {
            toast("正在导出，请稍候");
            return;
        }
        final String name = shelfDisplayName(s);
        Api.Book dir = loadDirectory(s.bookId);
        int total = dir != null ? dir.chapters.size() : cachedOrders(s.bookId).size();
        int have = cachedChapterCount(s.bookId);
        if (have <= 0) {
            toast("《" + name + "》本机还没有正文，先「下载」或等导入完成再导出");
            return;
        }
        StringBuilder msg = new StringBuilder();
        msg.append("共 ").append(total).append(" 章，本机已存 ").append(have).append(" 章");
        if (have < total) {
            msg.append("，缺的 ").append(total - have).append(" 章不会写进文件");
        }
        msg.append("。\n\n导出到「下载/" ).append(TxtExport.FOLDER).append("」文件夹。");
        new AlertDialog.Builder(this)
                .setTitle("导出《" + name + "》为 TXT")
                .setMessage(msg.toString())
                .setNegativeButton("取消", null)
                .setPositiveButton("导出", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        List<ShelfBook> one = new ArrayList<>();
                        one.add(s);
                        startExport(one);
                    }
                })
                .show();
    }

    /** 设置页「导出书架」：每本书各一个 txt。 */
    private void exportShelfTxt() {
        if (exporting) {
            toast("正在导出，请稍候");
            return;
        }
        List<ShelfBook> list = loadShelf();
        if (list.isEmpty()) {
            toast("书架是空的");
            return;
        }
        List<ShelfBook> ready = new ArrayList<>();
        int empty = 0;
        for (ShelfBook s : list) {
            if (cachedChapterCount(s.bookId) > 0) ready.add(s);
            else empty++;
        }
        if (ready.isEmpty()) {
            toast("书架上的书还没有下载正文，先下载或导入再导出");
            return;
        }
        StringBuilder msg = new StringBuilder();
        msg.append("把 ").append(ready.size()).append(" 本书各导出一个 txt，放到「下载/")
                .append(TxtExport.FOLDER).append("」文件夹。");
        if (empty > 0) {
            msg.append("\n另有 ").append(empty).append(" 本本机没有正文，会自动跳过。");
        }
        final List<ShelfBook> target = ready;
        new AlertDialog.Builder(this)
                .setTitle("导出书架为 TXT")
                .setMessage(msg.toString())
                .setNegativeButton("取消", null)
                .setPositiveButton("开始导出", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        startExport(target);
                    }
                })
                .show();
    }

    private void startExport(final List<ShelfBook> books) {
        if (exporting || books == null || books.isEmpty()) return;
        // Android 10 以前写公共下载目录要存储权限
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
                && checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            pendingExportBooks = books;
            requestPermissions(
                    new String[]{android.Manifest.permission.WRITE_EXTERNAL_STORAGE},
                    REQ_EXPORT_STORAGE);
            return;
        }
        exporting = true;
        final AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle(books.size() == 1 ? "正在导出" : "正在导出书架")
                .setMessage("准备中…")
                .setCancelable(false)
                .create();
        exportDialog = dlg;
        dlg.show();
        new Thread(new Runnable() {
            @Override public void run() {
                List<String> used = new ArrayList<>();
                int okBooks = 0, failed = 0, chapters = 0, missing = 0, trial = 0;
                StringBuilder failList = new StringBuilder();
                for (int i = 0; i < books.size(); i++) {
                    ShelfBook s = books.get(i);
                    String name = shelfDisplayName(s);
                    if (name == null || name.trim().isEmpty()) name = s.bookId;
                    String fileName = TxtExport.uniqueName(TxtExport.fileName(name), used);
                    setExportMessage("正在导出《" + name + "》…（" + (i + 1) + "/" + books.size() + "）");
                    try {
                        ExportStat st = exportOneBook(s.bookId, name, fileName);
                        used.add(st.fileName);
                        if (st.chapters > 0) {
                            okBooks++;
                            chapters += st.chapters;
                            missing += st.missing;
                            trial += st.trial;
                        } else {
                            failed++;
                            if (failList.length() < 200) {
                                failList.append(name).append("：没有可导出的正文\n");
                            }
                        }
                    } catch (Exception e) {
                        failed++;
                        if (failList.length() < 200) {
                            failList.append(name).append("：")
                                    .append(e.getMessage() == null ? "导出失败" : e.getMessage())
                                    .append("\n");
                        }
                    }
                }
                final int fOk = okBooks, fFail = failed, fCh = chapters, fMiss = missing;
                final int fTrial = trial;
                final String fFails = failList.toString();
                ui.post(new Runnable() {
                    @Override public void run() {
                        exporting = false;
                        if (exportDialog != null) {
                            exportDialog.dismiss();
                            exportDialog = null;
                        }
                        if (isFinishing()) return;
                        StringBuilder sb = new StringBuilder();
                        if (fOk > 0) {
                            sb.append(fOk == 1 ? "已导出 1 本" : "已导出 " + fOk + " 本")
                                    .append("，共 ").append(fCh).append(" 章");
                            if (fMiss > 0) sb.append("，缺 ").append(fMiss).append(" 章");
                            if (fTrial > 0) sb.append("，其中 ").append(fTrial).append(" 章只有试读");
                            sb.append("。\n\n文件在「下载/").append(TxtExport.FOLDER)
                                    .append("」文件夹，可用文件管理器或数据线拷出来。");
                        }
                        if (fFail > 0) {
                            if (sb.length() > 0) sb.append("\n\n");
                            sb.append(fFail).append(" 本没有导出：\n").append(fFails.trim());
                        }
                        if (sb.length() == 0) sb.append("没有可导出的内容。");
                        new AlertDialog.Builder(MainActivity.this)
                                .setTitle(fOk > 0 ? "导出完成" : "导出失败")
                                .setMessage(sb.toString())
                                .setPositiveButton("好", null)
                                .show();
                    }
                });
            }
        }, "export-txt").start();
    }

    private void setExportMessage(final String msg) {
        ui.post(new Runnable() {
            @Override public void run() {
                if (exportDialog != null && exportDialog.isShowing()) {
                    exportDialog.setMessage(msg);
                }
            }
        });
    }

    private static class ExportStat {
        int chapters;
        int missing;
        int trial;
        String fileName = "";
    }

    /** 把一本书按目录顺序拼成 txt。只写本机已缓存的章节，缺的计数返回。 */
    private ExportStat exportOneBook(String bookId, String bookName, String fileName)
            throws Exception {
        Api.Book dir = loadDirectory(bookId);
        List<Integer> orders = new ArrayList<>();
        List<String> titles = new ArrayList<>();
        if (dir != null && !dir.chapters.isEmpty()) {
            for (Api.Chapter ch : dir.chapters) {
                orders.add(ch.order);
                titles.add(ch.title == null ? "" : ch.title);
            }
        } else {
            for (Integer order : cachedOrders(bookId)) {
                orders.add(order);
                titles.add("");
            }
        }
        if (orders.isEmpty()) throw new Exception("没有章节");

        ExportStat st = new ExportStat();
        st.fileName = fileName;
        TxtExport.Target out = TxtExport.open(this, fileName);
        Writer w = out.writer;
        try {
            w.write(bookName + "\r\n");
            w.write("共 " + orders.size() + " 章\r\n");
            w.write("导出于 " + new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA)
                    .format(new Date()) + "\r\n");
            w.write("==============================\r\n\r\n");
            for (int i = 0; i < orders.size(); i++) {
                int order = orders.get(i);
                Api.Content c = readChapterCache(bookId, order);
                if (c == null || c.text == null || c.text.trim().isEmpty()) {
                    st.missing++;
                    continue;
                }
                String title = c.title == null ? "" : c.title.trim();
                if (title.isEmpty()) title = titles.get(i) == null ? "" : titles.get(i).trim();
                if (title.isEmpty()) title = "第" + order + "章";
                String body = c.text.replace("\r\n", "\n").replace('\r', '\n');
                // 有的源把标题也塞在正文开头，重复的话去掉
                if (body.startsWith(title)) {
                    body = body.substring(title.length()).replaceFirst("^[\\s：:·\\-]+", "");
                }
                w.write(title + "\r\n\r\n");
                w.write(body.trim().replace("\n", "\r\n") + "\r\n\r\n");
                if (c.trial) {
                    w.write("（本章只有试读片段，非全文）\r\n\r\n");
                    st.trial++;
                }
                st.chapters++;
                if ((i & 15) == 0) {
                    setExportMessage("《" + bookName + "》" + (i + 1) + "/" + orders.size() + " 章");
                }
            }
            if (st.missing > 0) {
                w.write("\r\n（全书共 " + orders.size() + " 章，本文件只含已下载的 "
                        + st.chapters + " 章，另有 " + st.missing + " 章未下载）\r\n");
            }
        } catch (Exception e) {
            out.abort();
            throw e;
        }
        out.finish();
        return st;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        if (requestCode == REQ_EXPORT_STORAGE) {
            boolean granted = results.length > 0
                    && results[0] == PackageManager.PERMISSION_GRANTED;
            List<ShelfBook> pending = pendingExportBooks;
            pendingExportBooks = null;
            if (granted && pending != null) {
                startExport(pending);
            } else if (!granted) {
                toast("没有存储权限，无法写入下载目录");
            }
            return;
        }
        super.onRequestPermissionsResult(requestCode, permissions, results);
    }

    // ---------------------------------------------------------------- 缓存

    private File dirCacheFile(String bookId) {
        return new File(getCacheDir(), "dir_" + bookId + ".json");
    }

    private void saveDirectory(Api.Book b) {
        try {
            JSONArray arr = new JSONArray();
            for (Api.Chapter c : b.chapters) {
                JSONObject o = new JSONObject();
                o.put("item_id", c.itemId);
                o.put("title", c.title);
                o.put("order", c.order);
                o.put("locked", c.locked);
                arr.put(o);
            }
            File f = dirCacheFile(b.bookId);
            FileOutputStream out = new FileOutputStream(f);
            out.write(arr.toString().getBytes("UTF-8"));
            out.close();
            // 目录换了，重新判定这本书的类型（番茄 / 网页 / 本机）
            synchronized (fanqieBookCache) {
                fanqieBookCache.remove(b.bookId);
            }
        } catch (Exception ignored) {
        }
    }

    private Api.Book loadDirectory(String bookId) {
        try {
            File f = dirCacheFile(bookId);
            if (!f.exists()) return null;
            JSONArray arr = new JSONArray(readText(f));
            if (arr.length() == 0) return null;
            Api.Book b = new Api.Book();
            b.bookId = bookId;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                Api.Chapter c = new Api.Chapter();
                c.itemId = o.optString("item_id");
                c.title = o.optString("title");
                c.order = o.optInt("order", i + 1);
                c.locked = o.optBoolean("locked", false);
                b.chapters.add(c);
            }
            b.bookName = prefs.getString("name_" + bookId, bookId);
            return b;
        } catch (Exception e) {
            return null;
        }
    }

    private File chapterCacheFile(String bookId, int order) {
        return new File(new File(getCacheDir(), "ch_" + bookId), order + ".json");
    }

    private void writeChapterCache(String bookId, int order, Api.Content c) {
        try {
            JSONObject o = new JSONObject();
            o.put("title", c.title);
            o.put("text", c.text);
            o.put("word", c.wordNumber);
            o.put("trial", c.trial);
            File f = chapterCacheFile(bookId, order);
            File parent = f.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            FileOutputStream out = new FileOutputStream(f);
            out.write(o.toString().getBytes("UTF-8"));
            out.close();
        } catch (Exception ignored) {
        }
    }

    private Api.Content readChapterCache(String bookId, int order) {
        try {
            File f = chapterCacheFile(bookId, order);
            if (!f.exists()) return null;
            JSONObject o = new JSONObject(readText(f));
            Api.Content c = new Api.Content();
            c.title = o.optString("title");
            c.text = o.optString("text");
            c.wordNumber = o.optInt("word");
            c.trial = o.optBoolean("trial");
            return c.text.isEmpty() ? null : c;
        } catch (Exception e) {
            return null;
        }
    }

    private static String readText(File f) throws Exception {
        FileInputStream in = new FileInputStream(f);
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] tmp = new byte[8192];
        int n;
        while ((n = in.read(tmp)) > 0) buf.write(tmp, 0, n);
        in.close();
        return new String(buf.toByteArray(), "UTF-8");
    }

    // ---------------------------------------------------------------- 其它

    @Override
    public void onBackPressed() {
        if (page == PAGE_HOME && shelfSelectMode) {
            exitShelfSelect();
            return;
        }
        if (page == PAGE_READ) {
            if (readerControlsShown) {
                setReaderControls(false);
                return;
            }
            saveReaderPosition();
            boolean cameFromList = readerCameFromList;
            readerCameFromList = false;
            readerControlsShown = false;
            if (cameFromList) {
                showChapters(book, currentIndex);
            } else if (returnToPrivacy) {
                returnToPrivacy = false;
                showPrivacy();
            } else if (returnToFind) {
                returnToFind = false;
                if (findReturnPage == PAGE_RECOMMEND) {
                    showRecommend(false);
                } else {
                    showFind(findReturnPage);
                }
            } else {
                showHome();
            }
        } else if (page == PAGE_FIND) {
            goBackFromFind();
        } else if (page == PAGE_LIST) {
            leaveChapters();
        } else if (page == PAGE_RECOMMEND) {
            showHome();
        } else if (page == PAGE_SETTINGS) {
            showHome();
        } else if (page == PAGE_INFO) {
            showSettings();
        } else if (page == PAGE_SOURCES) {
            showSettings();
        } else if (page == PAGE_PRIVACY) {
            showSettings();
        } else {
            super.onBackPressed();
        }
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }
}
