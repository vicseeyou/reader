package com.vicsee.fanqiereader;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.Editable;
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
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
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
    private final ExecutorService legadoPool = Executors.newFixedThreadPool(3);
    private final ExecutorService downloadPool = Executors.newSingleThreadExecutor();
    // 导入单独一个线程，避免占住阅读页的取正文线程
    private final ExecutorService importPool = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Map<String, Api.Content> memCache = new HashMap<>();
    // 网页导入：每本书的章节源地址，按需解析一次就留在内存里
    private final Map<String, List<String>> webUrlCache =
            Collections.synchronizedMap(new HashMap<String, List<String>>());

    // 后台导入状态（static：Activity 重建时导入线程和进度不丢）
    private static volatile boolean importing;
    private static volatile String importingTitle = "";
    private static volatile String importingBookId = "";
    private static volatile String importKind = "web";
    private static volatile int importDone;
    private static volatile int importTotal;
    private String importNotice = "";

    // 导入任务持久化：App 被杀掉后，下次打开「信息」还能接着抓
    private static final String TASK_STATE = "import_task_state";
    private static final String TASK_TITLE = "import_task_title";
    private static final String TASK_BOOK_ID = "import_task_book_id";
    private static final String TASK_KIND = "import_task_kind";
    private static final String TASK_DONE = "import_task_done";
    private static final String TASK_TOTAL = "import_task_total";
    private static final String TASK_TIME = "import_task_time";
    private boolean resumeChecked;
    private boolean appVisible;
    private TextView shelfCountText;
    private TextView shelfEmptyText;
    private TextView infoStateText;
    private TextView infoTitleText;
    private TextView infoProgressText;
    private TextView infoHintText;
    private ProgressBar infoProgress;
    private View infoTaskCard;
    private View infoEmptyText;
    private TextView infoDeleteBtn;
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

    // 下载状态（脱离目录页后仍继续）
    private volatile boolean downloading;
    private volatile boolean downloadCancel;
    private String downloadBookId = "";
    private volatile String downloadProgressText = "";
    private TextView downloadBtn;
    private TextView dlText;
    private String chapterQuery = "";
    private String pendingDownloadBookId = "";

    // 书架页状态
    private final List<ShelfBook> shelfBooks = new ArrayList<>();
    private ShelfAdapter shelfAdapter;
    private int shelfToken;

    // 书架下拉更新 / 左滑操作
    private static final int SHELF_ACTION_WIDTH_DP = 216;
    private int openShelfPos = -1;
    private float shelfDownX;
    private float shelfDownY;
    private boolean shelfHorizontal;
    private boolean shelfPulling;
    private int shelfSwipePos = -1;
    private int shelfTapPos = -1;
    private boolean shelfMoved;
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
    // 书源（legado）/ 发现页状态
    private boolean exploreMode;
    private String exploreSourceName = "";
    private String exploreCatTitle = "";
    private String exploreCatUrl = "";
    private int exploreNextPage;
    private boolean exploreHasMore;
    private final Set<String> pendingCoverFetch = new HashSet<>();
    private static final int REQ_IMPORT_SOURCE = 1002;
    private String lockedHintBook = "";
    private boolean addShelfOnOpen = false;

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
    private String recommendCategory = "全部";
    private String recommendChannel = "全部";
    private static final String[] REC_CHANNELS = {"全部", "男频", "女频"};
    private static final String[] REC_GROUPS = {
            "全部", "都市", "玄幻", "言情", "悬疑", "年代", "科幻游戏", "历史", "其他"};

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
        restoreImportTaskState();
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
                pendingRestoreOffset = prefs.getInt("off_" + rb.bookId, 0);
                showReader(savedChapterIndex(rb, ri));
                return;
            }
        }

        // 支持从外部直接带关键词进找书页（adb / 深链测试用）
        Intent intent = getIntent();
        String findQuery = intent == null ? null : intent.getStringExtra("find_query");
        String importUrl = importUrlFrom(intent);
        if (findQuery != null && !findQuery.trim().isEmpty()) {
            showFind(PAGE_HOME);
            startFindSearch(findQuery.trim());
        } else if (importUrl != null) {
            startLinkImport(importUrl);
        } else if (prefs.getBoolean("open_settings_after_recreate", false)) {
            prefs.edit().remove("open_settings_after_recreate").apply();
            showSettings();
        }
    }

    /** 从外部 Intent 里取链接：支持 import_url 参数和系统「分享」文本。 */
    private String importUrlFrom(Intent intent) {
        if (intent == null) return null;
        String url = intent.getStringExtra("import_url");
        if (url == null && Intent.ACTION_SEND.equals(intent.getAction())) {
            CharSequence text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
            if (text != null) url = text.toString();
        }
        return firstUrl(url);
    }

    /** 从一段文字里挑出第一个链接，顺便去掉句末标点。 */
    private String firstUrl(String text) {
        if (text == null) return null;
        Matcher m = Pattern.compile("https?://\\S+").matcher(text);
        if (!m.find()) return null;
        String found = m.group();
        while (found.endsWith(")") || found.endsWith("）") || found.endsWith("，")
                || found.endsWith("。") || found.endsWith("】") || found.endsWith("]")) {
            found = found.substring(0, found.length() - 1);
        }
        return found;
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent == null) return;
        String findQuery = intent.getStringExtra("find_query");
        String importUrl = importUrlFrom(intent);
        if (findQuery != null && !findQuery.trim().isEmpty()) {
            showFind(PAGE_HOME);
            startFindSearch(findQuery.trim());
        } else if (importUrl != null) {
            startLinkImport(importUrl);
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
        openShelfPos = -1;
        shelfTouchSlop = ViewConfiguration.get(this).getScaledTouchSlop();
        list.setOnItemClickListener(new android.widget.AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(android.widget.AdapterView<?> p, View v,
                                    int position, long id) {
                if (openShelfPos >= 0) {
                    closeOpenShelfRow();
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
        list.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent e) {
                return handleShelfTouch(list, e);
            }
        });
        list.setOnScrollListener(new AbsListView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(AbsListView view, int scrollState) {
                if (scrollState != AbsListView.OnScrollListener.SCROLL_STATE_IDLE) {
                    closeOpenShelfRow();
                }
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
        findViewById(R.id.btn_info).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showInfo(); }
        });
        findViewById(R.id.btn_settings).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showSettings(); }
        });

        loadShelfLocalCounts();
        showShelfUpdateHint();
        autoCheckShelfUpdates();
    }
    private void showShelf() {
        showHome();
    }

    // ------------------------------------------------------------ 信息页：导入任务

    private void showInfo() {
        page = PAGE_INFO;
        setContentView(R.layout.activity_info);
        applyStatusBar();
        infoStateText = findViewById(R.id.tv_info_state);
        infoTitleText = findViewById(R.id.tv_info_title);
        infoProgressText = findViewById(R.id.tv_info_progress);
        infoHintText = findViewById(R.id.tv_info_hint);
        infoProgress = findViewById(R.id.info_progress);
        infoTaskCard = findViewById(R.id.info_task_card);
        infoEmptyText = findViewById(R.id.tv_info_empty);
        infoDeleteBtn = findViewById(R.id.btn_info_delete);

        findViewById(R.id.btn_info_back).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showHome(); }
        });
        infoDeleteBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { deleteImportTaskFromInfo(); }
        });
        infoTaskCard.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { continueImportFromInfo(); }
        });
        refreshInfoTasks();
    }

    /** 信息页按持久化的任务状态显示进度，导入线程只负责更新 prefs。 */
    private void refreshInfoTasks() {
        if (page != PAGE_INFO || infoStateText == null || prefs == null) return;
        String state = persistedTaskState();
        // 完成 / 已取消的任务不在信息页保留进度条
        if ("completed".equals(state) || "cancelled".equals(state)) {
            clearPersistedTask();
            state = "";
        }
        String title = prefs.getString(TASK_TITLE, "");
        String bookId = prefs.getString(TASK_BOOK_ID, "");
        String kind = prefs.getString(TASK_KIND, "web");
        int done = prefs.getInt(TASK_DONE, 0);
        int total = prefs.getInt(TASK_TOTAL, 0);

        boolean hasTask = !state.isEmpty() && !title.isEmpty();
        infoTaskCard.setVisibility(hasTask ? View.VISIBLE : View.GONE);
        infoEmptyText.setVisibility(hasTask ? View.GONE : View.VISIBLE);
        if (!hasTask) return;

        infoTitleText.setText("《" + title + "》");
        if (total > 0) {
            infoProgress.setMax(total);
            infoProgress.setProgress(Math.min(done, total));
        } else {
            infoProgress.setMax(100);
            infoProgress.setProgress(0);
        }

        boolean running = "running".equals(state) && importing;
        boolean paused = !running && ("running".equals(state)
                || "interrupted".equals(state) || "failed".equals(state));
        boolean resumable = paused && "web".equals(kind)
                && !bookId.isEmpty() && isWebImported(bookId);

        if (running) {
            infoStateText.setText("正在导入");
            infoProgressText.setText(total > 0
                    ? "已抓取 " + done + " / " + total + " 章"
                    : "正在准备目录…");
            infoHintText.setText("导入在后台进行，点右上角 × 可取消。");
        } else if ("failed".equals(state)) {
            infoStateText.setText(resumable ? "导入失败 · 点一下重试" : "导入失败");
            infoProgressText.setText("已存 " + done + (total > 0 ? " / " + total : "") + " 章");
            infoHintText.setText(resumable
                    ? "点进度条会从已抓到的位置接着抓，不会重复下载。"
                    : "本机文件导入无法继续，需要重新选择文件导入。");
        } else {
            infoStateText.setText(resumable ? "已暂停 · 点一下继续" : "已暂停");
            infoProgressText.setText("已存 " + done + (total > 0 ? " / " + total : "") + " 章");
            infoHintText.setText(resumable
                    ? "点进度条会从已抓到的位置接着抓，不会重复下载。"
                    : "本机文件导入无法继续，需要重新选择文件导入。");
        }

        infoDeleteBtn.setVisibility(View.VISIBLE);
        infoTaskCard.setClickable(resumable);
        infoTaskCard.setFocusable(resumable);
    }

    /** 删除进度条：正在导入就取消，暂停的任务直接移除。 */
    private void deleteImportTaskFromInfo() {
        boolean wasImporting = importing;
        if (importing) {
            importing = false;
            importingBookId = "";
            try {
                ImportService.stop(this);
            } catch (Exception ignored) {
            }
        }
        clearPersistedTask();
        toast(wasImporting ? "已取消导入" : "已删除导入任务");
        refreshInfoTasks();
    }

    /** 点信息页的进度条：继续中断的网页导入。 */
    private void continueImportFromInfo() {
        if (importing) {
            toast("正在导入中，请稍候");
            return;
        }
        String state = persistedTaskState();
        String id = prefs.getString(TASK_BOOK_ID, "");
        String title = prefs.getString(TASK_TITLE, "");
        String kind = prefs.getString(TASK_KIND, "web");
        if (id.isEmpty() || title.isEmpty()
                || "completed".equals(state) || "cancelled".equals(state)) {
            toast("没有可继续的导入任务");
            return;
        }
        if (!"web".equals(kind)) {
            toast("本机文件导入无法继续，请重新选择文件导入");
            return;
        }
        if (!isWebImported(id)) {
            toast("找不到导入记录，请重新导入链接");
            return;
        }
        resumeWebImport(id, title);
        refreshInfoTasks();
    }

    // ------------------------------------------------------------ 书架手势 / 整体更新

    /** 书架列表触摸：左滑露出操作，右侧点按执行，顶部下拉触发整体更新。 */
    private boolean handleShelfTouch(ListView list, MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                shelfDownX = e.getX();
                shelfDownY = e.getY();
                shelfHorizontal = false;
                shelfPulling = false;
                shelfSwipePos = -1;
                shelfTapPos = list.pointToPosition((int) shelfDownX, (int) shelfDownY);
                shelfMoved = false;
                return false;
            case MotionEvent.ACTION_MOVE: {
                float dx = e.getX() - shelfDownX;
                float dy = e.getY() - shelfDownY;
                if (!shelfMoved && (Math.abs(dx) > shelfTouchSlop
                        || Math.abs(dy) > shelfTouchSlop)) {
                    shelfMoved = true;
                }
                if (!shelfHorizontal && !shelfPulling) {
                    if (Math.abs(dx) > shelfTouchSlop
                            && Math.abs(dx) > Math.abs(dy) * 1.2f) {
                        shelfHorizontal = true;
                        shelfSwipePos = shelfTapPos;
                        if (shelfSwipePos < 0) {
                            shelfHorizontal = false;
                        } else if (openShelfPos >= 0 && openShelfPos != shelfSwipePos) {
                            closeOpenShelfRow();
                        }
                    } else if (Math.abs(dy) > shelfTouchSlop) {
                        if (dy > 0 && !shelfUpdating && isListAtTop(list)) {
                            shelfPulling = true;
                        } else {
                            return false;
                        }
                    }
                }
                if (shelfHorizontal) {
                    moveShelfRow(list, dx);
                    return true;
                }
                if (shelfPulling) {
                    showPullHint(dy);
                    return false;
                }
                return false;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                if (shelfHorizontal) {
                    finishShelfSwipe(list);
                    shelfHorizontal = false;
                    shelfSwipePos = -1;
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
                // 点按：操作区点击 / 点别处收起
                if (openShelfPos >= 0) {
                    if (!shelfMoved && e.getActionMasked() == MotionEvent.ACTION_UP
                            && shelfTapPos == openShelfPos) {
                        int max = dp(SHELF_ACTION_WIDTH_DP);
                        float right = list.getWidth() - max;
                        if (e.getX() >= right && openShelfPos < shelfBooks.size()) {
                            int idx = (int) ((e.getX() - right) / (max / 3f));
                            if (idx < 0) idx = 0;
                            if (idx > 2) idx = 2;
                            onShelfAction(shelfBooks.get(openShelfPos), idx);
                            return true;
                        }
                    }
                    closeOpenShelfRow();
                    return true;
                }
                return false;
            }
        }
        return false;
    }

    /** 左滑后露出的三个操作：0 改名 / 1 更新 / 2 移除。 */
    private void onShelfAction(final ShelfBook s, int index) {
        closeOpenShelfRow();
        if (index == 0) {
            showRenameDialog(s);
        } else if (index == 1) {
            if (isWebImported(s.bookId) && !isImported(s.bookId)) {
                resumeWebImport(s.bookId, shelfDisplayName(s));
                return;
            }
            if (isLocalBook(s.bookId)) {
                toast("导入的书不需要更新");
                return;
            }
            startSingleShelfUpdate(s);
        } else {
            confirmRemoveShelf(s);
        }
    }

    /** 单本更新：留在书架后台补齐新章节。 */
    private void startSingleShelfUpdate(final ShelfBook s) {
        if (shelfUpdating || downloading) {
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

    private void moveShelfRow(ListView list, float dx) {
        if (shelfSwipePos < 0) return;
        View child = list.getChildAt(shelfSwipePos - list.getFirstVisiblePosition());
        if (child == null) return;
        View content = child.findViewById(R.id.shelf_content);
        if (content == null) return;
        int max = dp(SHELF_ACTION_WIDTH_DP);
        float base = shelfSwipePos == openShelfPos ? -max : 0;
        float tx = base + dx;
        if (tx > 0) tx = 0;
        if (tx < -max) tx = -max;
        content.setTranslationX(tx);
    }

    private void finishShelfSwipe(ListView list) {
        if (shelfSwipePos < 0) return;
        View child = list.getChildAt(shelfSwipePos - list.getFirstVisiblePosition());
        if (child == null) return;
        View content = child.findViewById(R.id.shelf_content);
        if (content == null) return;
        int max = dp(SHELF_ACTION_WIDTH_DP);
        boolean wasOpen = shelfSwipePos == openShelfPos;
        boolean open = content.getTranslationX() < -max / 2f;
        content.animate().translationX(open ? -max : 0).setDuration(140).start();
        if (open) {
            openShelfPos = shelfSwipePos;
        } else if (wasOpen) {
            openShelfPos = -1;
        }
    }

    private void closeOpenShelfRow() {
        if (openShelfPos < 0 || shelfAdapter == null) {
            openShelfPos = -1;
            return;
        }
        ListView list = findViewById(R.id.list_shelf);
        if (list != null) {
            View child = list.getChildAt(openShelfPos - list.getFirstVisiblePosition());
            if (child != null) {
                View content = child.findViewById(R.id.shelf_content);
                if (content != null) {
                    content.animate().translationX(0).setDuration(120).start();
                }
            }
        }
        openShelfPos = -1;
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
        if (downloading || shelfUpdating) return;
        autoCheckedShelf = true;
        autoCheckingShelf = true;
        final List<String> ids = new ArrayList<>();
        final List<String> names = new ArrayList<>();
        for (ShelfBook s : shelfBooks) {
            if (!isLocalBook(s.bookId)) {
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
        if (downloading) {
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
        for (ShelfBook s : shelfBooks) {
            if (!isLocalBook(s.bookId)) candidates.add(s);
        }
        if (candidates.isEmpty()) {
            toast("导入的书不需要更新");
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
        if (LegadoSource.isLegadoId(bookId)) {
            return updateLegadoNewChapters(bookId);
        }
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

        for (Api.Chapter c : free) {
            if (shelfUpdateCancel) return r;
            try {
                Api.Content cc = Api.chapter(c.itemId, decoder);
                if (cc != null && cc.text != null && !cc.text.isEmpty() && !cc.trial) {
                    writeChapterCache(bookId, c.order, cc);
                    memCache.put(bookId + ":" + c.order, cc);
                    r.ok++;
                } else {
                    r.fail++;
                }
            } catch (Exception e) {
                r.fail++;
            }
            sleepQuietly(200);
        }

        for (int start = 0; start < locked.size() && !shelfUpdateCancel; start += 30) {
            int end = Math.min(start + 30, locked.size());
            List<Api.Chapter> chunk = locked.subList(start, end);
            Map<String, Api.Content> got = null;
            for (int attempt = 0; attempt < 2 && got == null; attempt++) {
                if (attempt > 0) sleepQuietly(800);
                try {
                    got = MobileApi.chapterBatch(bookId, chunk, decoder);
                } catch (Exception ignored) {
                }
            }
            for (Api.Chapter c : chunk) {
                Api.Content cc = got == null ? null : got.get(c.itemId);
                if (cc == null || cc.text == null || cc.text.isEmpty()) {
                    r.fail++;
                } else {
                    writeChapterCache(bookId, c.order, cc);
                    memCache.put(bookId + ":" + c.order, cc);
                    r.ok++;
                }
            }
            sleepQuietly(300);
        }

        if (r.fail == 0 && !shelfUpdateCancel) {
            prefs.edit().putInt("known_last_" + bookId, remoteLast).apply();
        }
        return r;
    }

    /** 书源书更新：重抓目录，把基线之后的新章节逐章抓下来。 */
    private UpdateResult updateLegadoNewChapters(String bookId) {
        UpdateResult r = new UpdateResult();
        JSONObject rec = new LegadoSource.BookStore(this).get(bookId);
        if (rec == null) return r;
        try {
            LegadoSource src = findSource(rec.optString("source"));
            if (src == null) return r;
            LegadoEngine engine = new LegadoEngine(getApplicationContext(), src);
            String tocUrl = rec.optString("tocUrl", "");
            if (tocUrl.isEmpty()) return r;
            List<JSONObject> toc = engine.toc(tocUrl);
            if (toc.isEmpty()) return r;
            Api.Book remote = new Api.Book();
            remote.bookId = bookId;
            for (JSONObject c : toc) {
                Api.Chapter ch = new Api.Chapter();
                ch.itemId = c.optString("item_id");
                ch.title = c.optString("title", "未命名章节");
                ch.order = c.optInt("order", remote.chapters.size() + 1);
                ch.locked = false;
                if (ch.itemId.isEmpty()) continue;
                remote.chapters.add(ch);
            }
            r.refreshed = true;
            remote.bookName = prefs.getString("name_" + bookId,
                    rec.optString("name", bookId));
            saveDirectory(remote);
            r.haveDir = true;
            int baseline = knownLastOrder(bookId);
            int remoteLast = lastOrder(remote.chapters);
            if (baseline <= 0) return r;
            List<Api.Chapter> pending = new ArrayList<>();
            for (Api.Chapter c : remote.chapters) {
                if (c.order > baseline) pending.add(c);
            }
            r.pending = pending.size();
            for (Api.Chapter c : pending) {
                if (shelfUpdateCancel) return r;
                Api.Content cc = fetchLegadoChapter(bookId, c);
                if (cc != null && cc.text != null && !cc.text.isEmpty()) {
                    writeChapterCache(bookId, c.order, cc);
                    memCache.put(bookId + ":" + c.order, cc);
                    r.ok++;
                } else {
                    r.fail++;
                }
                sleepQuietly(150);
            }
            if (r.fail == 0 && !shelfUpdateCancel) {
                prefs.edit().putInt("known_last_" + bookId, remoteLast).apply();
            }
        } catch (Exception ignored) {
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
                boolean running = importing && bookIdEquals(importingBookId, s.bookId);
                local.setText(running
                        ? (s.local > 0 ? "后台导入中 · 本机 " + s.local + " 章" : "后台导入中…")
                        : (s.local > 0 ? "本机已存 " + s.local + " 章 · 未导完" : "未导完，点更新继续"));
            } else if (isLocalBook(s.bookId) || s.local == -2) {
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
        if (LegadoSource.isLegadoId(bookId)) {
            openLegadoBook(bookId);
            return;
        }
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
                    if (name.isEmpty() && !b.bookName.isEmpty() && !b.bookName.equals(bookId)) {
                        name = b.bookName;
                    }
                    boolean webBook = !b.chapters.isEmpty()
                            && b.chapters.get(0).itemId != null
                            && b.chapters.get(0).itemId.startsWith("web-");
                    if (name.isEmpty() && !webBook && !b.chapters.isEmpty()) {
                        try {
                            name = Api.bookName(b.chapters.get(0).itemId);
                        } catch (Exception ignored) {
                        }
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
                            // 点书直接进入阅读，目录在阅读页底部控制栏
                            MainActivity.this.book = b;
                            readerCameFromList = false;
                            readerControlsShown = false;
                            pendingRestoreOrder = prefs.getInt("pos_" + bookId, -1);
                            pendingRestoreOffset = prefs.getInt("off_" + bookId, 0);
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

    /** 打开书源书：书库映射 → 详情（补目录地址）→ 目录 → 进入阅读。 */
    private void openLegadoBook(final String bookId) {
        final JSONObject rec = new LegadoSource.BookStore(this).get(bookId);
        if (rec == null) {
            toast("书源映射丢失，请重新搜索这本书");
            return;
        }
        loading("正在获取目录…");
        pool.execute(new Runnable() {
            @Override public void run() {
                try {
                    final LegadoSource src = findSource(rec.optString("source"));
                    if (src == null) throw new Exception("书源已被删除或停用");
                    LegadoEngine engine = new LegadoEngine(
                            getApplicationContext(), src);
                    String tocUrl = rec.optString("tocUrl", "");
                    if (tocUrl.isEmpty()) {
                        JSONObject info = engine.bookInfo(
                                rec.optString("bookUrl"), rec);
                        tocUrl = info.optString("tocUrl",
                                rec.optString("bookUrl"));
                        rec.put("tocUrl", tocUrl);
                        new LegadoSource.BookStore(getApplicationContext())
                                .put(bookId, rec);
                    }
                    if (tocUrl.isEmpty()) {
                        throw new Exception("书源没有给出目录地址");
                    }
                    List<JSONObject> toc = engine.toc(tocUrl);
                    if (toc.isEmpty()) throw new Exception("目录为空");

                    Api.Book b = new Api.Book();
                    b.bookId = bookId;
                    b.bookName = rec.optString("name", bookId);
                    for (JSONObject c : toc) {
                        Api.Chapter ch = new Api.Chapter();
                        ch.itemId = c.optString("item_id");
                        ch.title = c.optString("title", "未命名章节");
                        ch.order = c.optInt("order", b.chapters.size() + 1);
                        ch.locked = false;
                        if (ch.itemId.isEmpty()) continue;
                        b.chapters.add(ch);
                    }
                    saveDirectory(b);
                    prefs.edit().putString("name_" + bookId, b.bookName).apply();
                    String cover = rec.optString("cover", "");
                    if (!cover.isEmpty()) {
                        prefs.edit().putString("cover_" + bookId, cover).apply();
                    }
                    final Api.Book fb = b;
                    ui.post(new Runnable() {
                        @Override public void run() {
                            loadingDone();
                            MainActivity.this.book = fb;
                            readerCameFromList = false;
                            readerControlsShown = false;
                            pendingRestoreOrder = prefs.getInt("pos_" + bookId, -1);
                            pendingRestoreOffset = prefs.getInt("off_" + bookId, 0);
                            showReader(savedChapterIndex(fb, -1));
                        }
                    });
                } catch (final Exception e) {
                    ui.post(new Runnable() {
                        @Override public void run() {
                            loadingDone();
                            String why = shortError(e);
                            toast("打开失败：" + why);
                            if (page == PAGE_FIND) {
                                setFindBusy(false, "打开失败：" + why);
                            }
                        }
                    });
                }
            }
        });
    }

    /** 书源书正文：itemId 就是章节地址。 */
    private Api.Content fetchLegadoChapter(String bookId, Api.Chapter ch) {
        JSONObject rec = new LegadoSource.BookStore(this).get(bookId);
        if (rec == null) return null;
        LegadoSource src = findSource(rec.optString("source"));
        if (src == null) return null;
        try {
            String text = new LegadoEngine(getApplicationContext(), src)
                    .chapterText(ch.itemId);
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

    private Api.Book directoryWithCache(String bookId) throws Exception {
        // 网页导入：目录第一项的 item_id 是 web-N，说明整本目录和正文都在本机
        Api.Book local = loadDirectory(bookId);
        boolean webBook = local != null && !local.chapters.isEmpty()
                && local.chapters.get(0).itemId != null
                && local.chapters.get(0).itemId.startsWith("web-");
        if (isWebImported(bookId) || webBook) {
            if (local != null) return local;
        }
        // 导入过的全本优先（里面有锁定章的完整正文）
        if (new File(getCacheDir(), "imported_" + bookId).exists()) {
            Api.Book cached = loadDirectory(bookId);
            if (cached != null) return cached;
        }
        try {
            Api.Book b = Api.directory(bookId);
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
        if (clip.startsWith("http")) {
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
        String link = firstUrl(raw);
        if (link == null) {
            // 允许粘贴不带 http:// 的网址
            String t = raw == null ? "" : raw.trim();
            if (t.matches("(?i)^(www\\.)?[a-z0-9-]+(\\.[a-z0-9-]+)+(/\\S*)?$")) {
                link = t;
            }
        }
        if (link == null) {
            toast("没找到链接，请粘贴以 http 开头的网址");
            return;
        }
        if (!importing && hasPausedImportTask()) {
            toast("有未完成的导入，请先在「信息」里继续或删除");
            return;
        }
        if (!beginImport("网页小说")) return;
        final String url = link;
        toast("正在解析链接…");
        importPool.execute(new Runnable() {
            @Override public void run() {
                try {
                    final WebImport.Source src = WebImport.resolve(url);
                    if (!importing) return;
                    if (src.isFanqie()) {
                        final String id = src.fanqieBookId;
                        ui.post(new Runnable() {
                            @Override public void run() {
                                abortImport();
                                loadingDone();
                                toast("已识别番茄书号 " + id);
                                addShelfOnOpen = true;
                                openBook(id);
                            }
                        });
                        return;
                    }

                    final int total = src.chapters.size();
                    if (total == 0) throw new Exception("没找到章节");
                    final String bookName = src.title.isEmpty() ? "网页导入" : src.title;
                    final String bookId = TextBook.bookId(bookName + "|" + src.url, 0);
                    importingBookId = bookId;
                    importingTitle = bookName;
                    importKind = "web";
                    importDone = 0;
                    importTotal = total;
                    persistTask("running", bookId, bookName, 0, total, "web");

                    // 先把整本目录 + 每章源地址存好，正文由 runWebImport 在后台补；
                    // 导入完成前不加入书架，进度只在「信息」里显示。
                    final Api.Book webBook = buildWebBook(bookId, bookName, src);
                    saveWebImportMeta(bookId, bookName, src);
                    saveDirectory(webBook);
                    if (!importing) return;

                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (page == PAGE_INFO) refreshInfoTasks();
                            toast("已开始导入，进度见「信息」");
                        }
                    });
                    reportImportProgress(bookName, 0, total);

                    runWebImport(bookId, bookName, src, webBook.chapters);
                } catch (final Exception e) {
                    final String msg = "导入失败：" + shortError(e);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            finishImport(false, msg);
                        }
                    });
                }
            }
        });
    }

    /** 把抓好的章节写成本机全本，之后打开 / 阅读都走本地缓存。 */
    private void saveImported(String bookId, String bookName,
                              List<TextBook.Section> sections) throws Exception {
        File chDir = new File(getCacheDir(), "ch_" + bookId);
        File[] old = chDir.listFiles();
        if (old != null) {
            for (File f : old) f.delete();
        }

        JSONArray dir = new JSONArray();
        for (int i = 0; i < sections.size(); i++) {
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
            if (i % 100 == 0) reportImportProgress(bookName, i, sections.size());
        }

        FileOutputStream out = new FileOutputStream(dirCacheFile(bookId));
        out.write(dir.toString().getBytes("UTF-8"));
        out.close();
        new File(getCacheDir(), "imported_" + bookId).createNewFile();
        prefs.edit().putString("name_" + bookId, bookName).apply();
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
            JSONObject o = new JSONObject();
            o.put("url", src.url);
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

    /** 抓一章网页正文：阅读页现读和后台补章共用。 */
    private Api.Content fetchWebChapter(String bookId, Api.Chapter ch) {
        String url = webChapterUrl(bookId, ch.order);
        if (url.isEmpty()) return null;
        try {
            String text = WebImport.fetchChapterText(url);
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
    private void runWebImport(final String bookId, final String bookName,
                              WebImport.Source src, List<Api.Chapter> chapters) {
        final int total = chapters.size();
        int missStreak = 0;
        for (int i = 0; i < total; i++) {
            if (!importing || !bookId.equals(importingBookId)) return;
            Api.Chapter ch = chapters.get(i);
            boolean fetched = false;
            if (readChapterCache(bookId, ch.order) != null) {
                missStreak = 0;
            } else {
                Api.Content c = null;
                try {
                    String text = WebImport.fetchChapterText(src.chapters.get(i).url);
                    if (text != null && !text.isEmpty()) {
                        c = new Api.Content();
                        c.title = ch.title;
                        c.text = text;
                        c.wordNumber = text.length();
                        c.trial = false;
                    }
                } catch (Exception ignored) {
                }
                if (c != null) {
                    if (!importing || !bookId.equals(importingBookId)) return;
                    writeChapterCache(bookId, ch.order, c);
                    memCache.put(bookId + ":" + ch.order, c);
                    fetched = true;
                    missStreak = 0;
                } else {
                    missStreak++;
                }
            }
            if ((i + 1) % 5 == 0 || i == total - 1) {
                reportImportProgress(bookName, i + 1, total);
            }
            if (fetched) sleepQuietly(150);
            // 连续抓不到多半是被站点临时拦截，先停下，过段时间重新导入会接着抓
            if (missStreak >= 8) {
                postImportFinished(bookId, bookName, total, false);
                return;
            }
        }
        if (!importing || !bookId.equals(importingBookId)) return;
        postImportFinished(bookId, bookName, total, true);
    }

    /** 导入收尾统一回主线程，避免在后台线程改界面。 */
    private void postImportFinished(final String bookId, final String bookName,
                                    final int total, final boolean completed) {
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
                : "导入中断：《" + bookName + "》已存 " + saved + "/" + total
                        + " 章，可在「信息」里继续";
        persistTask(done ? "completed" : "interrupted", bookId, bookName,
                saved, total, "web");
        ui.post(new Runnable() {
            @Override public void run() {
                if (!importing || !bookId.equals(importingBookId)) return;
                finishImport(done, msg);
            }
        });
    }

    /** 从本机保存的网页导入记录里恢复目录和章节地址。 */
    private WebImport.Source loadWebSource(String bookId) {
        try {
            JSONObject o = new JSONObject(readText(webMetaFile(bookId)));
            WebImport.Source src = new WebImport.Source();
            src.url = o.optString("url");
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

    /** 网页导入没抓完（比如中途退了 App），从书架点「更新」继续接着抓。 */
    private void resumeWebImport(final String bookId, final String bookName) {
        if (!beginImport(bookName)) return;
        toast("正在继续导入…");
        importPool.execute(new Runnable() {
            @Override public void run() {
                try {
                    importingBookId = bookId;
                    importingTitle = bookName;
                    importKind = "web";
                    WebImport.Source src = loadWebSource(bookId);
                    if (src == null) throw new Exception("找不到导入记录");
                    if (!importing) return;
                    final int total = src.chapters.size();
                    importTotal = total;
                    importDone = cachedChapterCount(bookId);
                    persistTask("running", bookId, bookName, importDone, total, "web");
                    Api.Book b = buildWebBook(bookId, bookName, src);
                    saveDirectory(b);
                    saveWebImportMeta(bookId, bookName, src);
                    if (!importing) return;
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (page == PAGE_INFO) refreshInfoTasks();
                            toast("继续导入《" + bookName + "》，进度见「信息」");
                        }
                    });
                    reportImportProgress(bookName, importDone, total);
                    runWebImport(bookId, bookName, src, b.chapters);
                } catch (final Exception e) {
                    ui.post(new Runnable() {
                        @Override public void run() {
                            finishImport(false, "继续导入失败：" + shortError(e));
                        }
                    });
                }
            }
        });
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_IMPORT && resultCode == RESULT_OK
                && data != null && data.getData() != null) {
            importFile(data.getData());
        } else if (requestCode == REQ_IMPORT_SOURCE && resultCode == RESULT_OK
                && data != null && data.getData() != null) {
            handleSourceFile(data.getData());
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

    private boolean beginImport(String title) {
        return beginImport(title, "web");
    }

    private boolean beginImport(String title, String kind) {
        if (importing) {
            toast("已有导入任务在进行，完成后再试");
            return false;
        }
        importing = true;
        importingTitle = title == null || title.isEmpty() ? "小说" : title;
        importingBookId = "";
        importKind = kind == null ? "web" : kind;
        importDone = 0;
        importTotal = 0;
        importNotice = "";
        persistTask("running", "", importingTitle, 0, 0, importKind);
        ensureNotifyPermission();
        try {
            ImportService.start(this, importingTitle);
        } catch (Exception ignored) {
        }
        return true;
    }

    private void abortImport() {
        importing = false;
        importingBookId = "";
        try {
            ImportService.stop(this);
        } catch (Exception ignored) {
        }
        clearPersistedTask();
    }

    /** 记录当前导入任务；App 被杀掉后，下次打开「信息」还能接着抓。 */
    private void persistTask(String state, String bookId, String title,
                             int done, int total, String kind) {
        if (prefs == null) return;
        prefs.edit()
                .putString(TASK_STATE, state)
                .putString(TASK_BOOK_ID, bookId == null ? "" : bookId)
                .putString(TASK_TITLE, title == null ? "" : title)
                .putString(TASK_KIND, kind == null ? "web" : kind)
                .putInt(TASK_DONE, Math.max(0, done))
                .putInt(TASK_TOTAL, Math.max(0, total))
                .putLong(TASK_TIME, System.currentTimeMillis())
                .apply();
    }

    private void clearPersistedTask() {
        if (prefs == null) return;
        prefs.edit()
                .remove(TASK_STATE)
                .remove(TASK_BOOK_ID)
                .remove(TASK_TITLE)
                .remove(TASK_KIND)
                .remove(TASK_DONE)
                .remove(TASK_TOTAL)
                .remove(TASK_TIME)
                .apply();
    }

    private String persistedTaskState() {
        return prefs == null ? "" : prefs.getString(TASK_STATE, "");
    }

    /** 上次还在跑、但进程已经重启：标记成「已中断」，等用户去信息页继续。 */
    private void restoreImportTaskState() {
        String state = persistedTaskState();
        String id = prefs.getString(TASK_BOOK_ID, "");
        String title = prefs.getString(TASK_TITLE, "");
        if ("completed".equals(state)) {
            // 成功但还没来得及走 finishImport：补上架，并清掉进度条
            if (!id.isEmpty() && !title.isEmpty()) addShelfEntry(id, title);
            clearPersistedTask();
            return;
        }
        if ("cancelled".equals(state)) {
            clearPersistedTask();
            return;
        }
        if ("running".equals(state) && !importing) {
            int done = prefs.getInt(TASK_DONE, 0);
            int total = prefs.getInt(TASK_TOTAL, 0);
            String kind = prefs.getString(TASK_KIND, "web");
            // 进度只在每 5 章写一次盘，进程被杀时缓存里可能比记录的多
            if (!id.isEmpty()) {
                int cached = cachedChapterCount(id);
                if (cached > done) done = cached;
            }
            persistTask("interrupted", id, title, done, total, kind);
        }
    }

    private boolean hasPausedImportTask() {
        String state = persistedTaskState();
        return "interrupted".equals(state) || "cancelled".equals(state)
                || "failed".equals(state);
    }

    /** 后台线程调用：把导入进度同步到通知栏和书架顶部。 */
    private void reportImportProgress(final String title, final int done, final int total) {
        importingTitle = title;
        importDone = done;
        importTotal = total;
        persistTask("running", importingBookId, title, done, total, importKind);
        try {
            ImportService.update(this, title, done, total);
        } catch (Exception ignored) {
        }
        ui.post(new Runnable() {
            @Override public void run() {
                if (page == PAGE_INFO) refreshInfoTasks();
            }
        });
    }

    private void finishImport(boolean ok, String message) {
        // 已经在信息页手动取消过，就不要再被后台线程的收尾覆盖
        if (!importing) return;
        final String finishedId = importingBookId;
        final String finishedTitle = importingTitle;
        final String finishedKind = importKind;
        final int saved = finishedId.isEmpty() ? importDone : cachedChapterCount(finishedId);
        final int total = importTotal;
        importing = false;
        importingBookId = "";
        loadingDone();
        try {
            ImportService.stop(this);
        } catch (Exception ignored) {
        }
        if (ok) {
            // 成功后才加入书架；信息页的进度条同时消失
            if (!finishedId.isEmpty()) addShelfEntry(finishedId, finishedTitle);
            clearPersistedTask();
        } else {
            String state = "web".equals(finishedKind) && !finishedId.isEmpty() && saved > 0
                    ? "interrupted" : "failed";
            persistTask(state, finishedId, finishedTitle, saved, total, finishedKind);
        }
        if (appVisible && !isFinishing()) {
            toast(message);
            if (page == PAGE_HOME) {
                importNotice = message;
                refreshHomeShelfAfterImport();
            } else if (page == PAGE_INFO) {
                refreshInfoTasks();
            }
        } else {
            ImportService.notifyDone(this, message);
            importNotice = message;
            if (page == PAGE_HOME) refreshHomeShelfAfterImport();
            else if (page == PAGE_INFO) refreshInfoTasks();
        }
    }

    /** 导入完成后刷新书架列表（不重建页面，避免打断当前操作）。 */
    private void refreshHomeShelfAfterImport() {
        if (page != PAGE_HOME || shelfAdapter == null) return;
        shelfBooks.clear();
        shelfBooks.addAll(loadVisibleShelf());
        shelfAdapter.notifyDataSetChanged();
        loadShelfLocalCounts();
        if (shelfCountText != null) {
            shelfCountText.setText(shelfBooks.isEmpty()
                    ? "0 本" : "共 " + shelfBooks.size() + " 本");
        }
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
        if (!importing && hasPausedImportTask()) {
            toast("有未完成的导入，请先在「信息」里继续或删除");
            return;
        }
        if (!beginImport("本机文件", "file")) return;
        toast("正在导入…");
        importPool.execute(new Runnable() {
            @Override public void run() {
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
                    importingBookId = bookId;
                    importingTitle = bookName;
                    importKind = "file";
                    importDone = 0;
                    importTotal = total;
                    persistTask("running", bookId, bookName, 0, total, "file");
                    reportImportProgress(bookName, 0, total);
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
                        if (i % 50 == 0) reportImportProgress(bookName, i, total);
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
                            finishImport(true, doneMsg);
                        }
                    });
                } catch (final Exception e) {
                    final String msg = "导入失败：" + e.getMessage();
                    ui.post(new Runnable() {
                        @Override public void run() {
                            finishImport(false, msg);
                        }
                    });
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

        if (isWebImported(b.bookId)) {
            if (isImported(b.bookId)) {
                downloadBtn.setText("已导入");
            } else if (importing && bookIdEquals(importingBookId, b.bookId)) {
                downloadBtn.setText("导入中");
            } else {
                downloadBtn.setText("继续导入");
            }
        } else if (isImported(b.bookId)) {
            downloadBtn.setText("已导入");
        } else {
            downloadBtn.setText(cachedChapterCount(b.bookId) > 0 ? "更新" : "下载");
        }
        downloadBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { toggleDownload(); }
        });

        dlText = findViewById(R.id.tv_dl);
        this.downloadBtn = downloadBtn;
        restoreDownloadUi();

        if (pendingDownloadBookId.equals(b.bookId)) {
            pendingDownloadBookId = "";
            if (downloading) {
                toast("还有一本书正在下载，完成后再点「更新」");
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

    private void updateChapterCount(TextView count, Api.Book b) {
        if (count == null) return;
        String extra = "";
        if (isWebImported(b.bookId)) {
            if (isImported(b.bookId)) {
                extra = " · 已导入全本";
            } else if (importing && bookIdEquals(importingBookId, b.bookId)) {
                extra = " · 后台导入中，本机 " + cachedChapterCount(b.bookId) + " 章";
            } else {
                extra = " · 本机 " + cachedChapterCount(b.bookId) + " 章（未导完）";
            }
        } else if (isImported(b.bookId)) {
            extra = " · 已导入全本";
        } else {
            int local = cachedChapterCount(b.bookId);
            if (local > 0) extra = " · 本机 " + local + " 章";
        }
        count.setText("共 " + b.chapters.size() + " 章" + extra);
    }

    private void restoreDownloadUi() {
        if (downloadBtn == null) return;
        if (downloading && book != null && book.bookId.equals(downloadBookId)) {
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
            title.setText(c.title);
            if (c.locked) {
                title.setTextColor(getResources().getColor(R.color.muted));
                lock.setText("锁定");
            } else {
                title.setTextColor(getResources().getColor(R.color.ink));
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
        findLoadingMore = false;

        findAdapter = new BookAdapter(findResults);
        list.setAdapter(findAdapter);
        findStatus.setText(findStatusText);
        findProgress.setVisibility(View.GONE);
        findSearchBtn.setEnabled(true);
        TextView srcBtn = findViewById(R.id.btn_sources);
        TextView expBtn = findViewById(R.id.btn_explore);
        if (srcBtn != null) {
            srcBtn.setText("书源 (" + LegadoSource.load(this).size() + ")");
            srcBtn.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { showSourcesDialog(); }
            });
        }
        if (expBtn != null) {
            expBtn.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { showExploreMenu(); }
            });
        }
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
                returnToFind = true;
                openBook(findResults.get(position).bookId);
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
        exploreMode = false;
        EditText box = findViewById(R.id.input_find);
        if (box != null && !keyword.equals(box.getText().toString())) {
            box.setText(keyword);
            box.setSelection(keyword.length());
        }
        findKeyword = keyword;
        findOffset = 0;
        findHasMore = false;
        findPaged = false;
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
        // 同时搜已启用的书源，结果带来源名追加到列表
        searchLegadoSources(keyword, token);
    }

    /** 搜索 / 加载更多的状态文案。 */
    private String findSummary() {
        int n = findResults.size();
        if (exploreMode) {
            return "发现「" + exploreCatTitle + "」（" + exploreSourceName
                    + "）：已显示 " + n + " 本"
                    + (exploreHasMore ? "，滑到底加载更多" : "");
        }
        if (findKeyword.isEmpty()) return findStatusText;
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
        if (exploreMode) {
            if (findLoadingMore || !exploreHasMore) return;
            loadExplorePage(findToken, exploreNextPage);
            return;
        }
        if (findLoadingMore || !findHasMore || findKeyword.isEmpty()) return;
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
        if (LegadoSource.isLegadoId(bookId)) {
            toast("书源书暂不支持找相似");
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
        exploreMode = false;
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

    // ---------------------------------------------------------------- 书源（legado）

    private LegadoSource findSource(String name) {
        if (name == null || name.isEmpty()) return null;
        for (LegadoSource s : LegadoSource.load(this)) {
            if (s.name.equals(name) && s.enabled) return s;
        }
        return null;
    }

    private boolean isLegadoBook(String bookId) {
        if (!LegadoSource.isLegadoId(bookId)) return false;
        return new LegadoSource.BookStore(this).get(bookId) != null;
    }

    /** 书源搜索结果转 Api.BookInfo，并写书库映射（bookId → 书源 / 书地址）。 */
    private Api.BookInfo legadoToBookInfo(LegadoSource src, JSONObject info,
                                          LegadoSource.BookStore store) {
        try {
            String bookUrl = info.optString("bookUrl", "").trim();
            String name = info.optString("name", "").trim();
            if (bookUrl.isEmpty() || name.isEmpty()) return null;
            String bid = LegadoSource.bookId(src.name, bookUrl);
            JSONObject rec = new JSONObject();
            rec.put("source", src.name);
            rec.put("sourceUrl", src.url);
            rec.put("bookUrl", bookUrl);
            rec.put("tocUrl", info.optString("tocUrl", bookUrl));
            rec.put("cover", info.optString("coverUrl", ""));
            rec.put("name", name);
            rec.put("author", info.optString("author", ""));
            store.put(bid, rec);

            Api.BookInfo b = new Api.BookInfo();
            b.bookId = bid;
            b.bookName = name;
            b.author = LegadoHttp.cleanAuthor(info.optString("author", ""));
            b.abstractText = info.optString("intro", "").trim();
            String kind = info.optString("kind", "").trim();
            if (!kind.isEmpty()) {
                for (String t : kind.split("[,，\\s]+")) {
                    if (!t.isEmpty() && b.tags.size() < 4) b.tags.add(t);
                }
            }
            b.lastChapter = info.optString("lastChapter", "");
            b.wordNumber = parseWordCount(info.optString("wordCount", ""));
            b.coverUrl = info.optString("coverUrl", "");
            b.source = src.name;
            b.sourceUrl = src.url;
            return b;
        } catch (Exception e) {
            return null;
        }
    }

    private static long parseWordCount(String text) {
        if (text == null) return 0;
        try {
            String t = text.trim().replace(",", "");
            double v = 0;
            Matcher m = Pattern
                    .compile("([\\d.]+)\\s*([万wW千bB]?)").matcher(t);
            if (m.find()) {
                v = Double.parseDouble(m.group(1));
                String unit = m.group(2);
                if ("万".equals(unit) || "w".equalsIgnoreCase(unit)) v *= 10000;
                else if ("千".equals(unit) || "b".equalsIgnoreCase(unit)) v *= 1000;
            }
            return (long) v;
        } catch (Exception e) {
            return 0;
        }
    }

    /** 并行搜所有已启用的书源，结果逐源追加到找书列表。 */
    private void searchLegadoSources(final String keyword, final int token) {
        final List<LegadoSource> sources = LegadoSource.enabled(this);
        if (sources.isEmpty()) return;
        final LegadoSource.BookStore store = new LegadoSource.BookStore(this);
        for (final LegadoSource src : sources) {
            legadoPool.execute(new Runnable() {
                @Override public void run() {
                    List<Api.BookInfo> rows = new ArrayList<>();
                    String err = "";
                    try {
                        LegadoEngine engine = new LegadoEngine(
                                getApplicationContext(), src);
                        List<JSONObject> found = engine.search(keyword, 1, 12);
                        for (JSONObject info : found) {
                            Api.BookInfo b = legadoToBookInfo(src, info, store);
                            if (b != null) rows.add(b);
                        }
                    } catch (Exception e) {
                        err = e.getMessage() == null ? "失败" : e.getMessage();
                    }
                    final List<Api.BookInfo> fr = rows;
                    final String fe = err;
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (token != findToken || page != PAGE_FIND
                                    || exploreMode) return;
                            if (!fr.isEmpty()) {
                                appendFindRows(fr);
                                setFindBusy(false, "「" + src.name + "」搜到 "
                                        + fr.size() + " 本 · " + findSummary());
                            } else if (!fe.isEmpty()) {
                                setFindBusy(false,
                                        "「" + src.name + "」" + shortError(
                                                new Exception(fe)));
                            }
                        }
                    });
                }
            });
        }
    }

    /** 书源管理：列表点按切换启停，可从剪贴板或文件导入。 */
    private void showSourcesDialog() {
        final List<LegadoSource> sources = LegadoSource.load(this);
        if (sources.isEmpty()) {
            new AlertDialog.Builder(this)
                    .setTitle("书源")
                    .setMessage("还没有导入书源。\n\n在阅读 App 里复制 legado 书源 JSON，"
                            + "再点「从剪贴板导入」；或把书源文件存到手机后点「从文件导入」。")
                    .setPositiveButton("从剪贴板导入", new DialogInterface.OnClickListener() {
                        @Override public void onClick(DialogInterface d, int w) {
                            importSourcesFromClipboard();
                        }
                    })
                    .setNeutralButton("从文件导入", new DialogInterface.OnClickListener() {
                        @Override public void onClick(DialogInterface d, int w) {
                            pickSourceFile();
                        }
                    })
                    .setNegativeButton("关闭", null)
                    .show();
            return;
        }
        final List<String> labels = new ArrayList<>();
        for (LegadoSource s : sources) {
            labels.add((s.enabled ? "✓ " : "✗ ") + s.name);
        }
        new AlertDialog.Builder(this)
                .setTitle("书源（点书源启停）")
                .setItems(labels.toArray(new String[0]),
                        new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface d, int w) {
                                showSourceActions(sources.get(w));
                            }
                        })
                .setPositiveButton("从剪贴板导入", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        importSourcesFromClipboard();
                    }
                })
                .setNeutralButton("从文件导入", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        pickSourceFile();
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private void showSourceActions(final LegadoSource s) {
        new AlertDialog.Builder(this)
                .setTitle(s.name)
                .setItems(new String[]{
                        s.enabled ? "停用" : "启用", "删除"},
                        new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface d, int w) {
                                List<LegadoSource> list = LegadoSource.load(
                                        getApplicationContext());
                                for (java.util.Iterator<LegadoSource> it
                                        = list.iterator(); it.hasNext(); ) {
                                    LegadoSource x = it.next();
                                    if (!x.url.equals(s.url)) continue;
                                    if (w == 0) {
                                        x.enabled = !x.enabled;
                                        toast("已" + (x.enabled ? "启用" : "停用")
                                                + "「" + x.name + "」");
                                    } else {
                                        it.remove();
                                        toast("已删除「" + x.name + "」");
                                    }
                                    break;
                                }
                                LegadoSource.save(getApplicationContext(), list);
                            }
                        })
                .setNegativeButton("取消", null)
                .show();
    }

    private void importSourcesFromClipboard() {
        String text = clipboardText();
        if (text.isEmpty()) {
            toast("剪贴板是空的，先复制书源 JSON");
            return;
        }
        JSONObject res = LegadoSource.importText(this, text);
        int added = res.optInt("added");
        int updated = res.optInt("updated");
        String errors = res.optString("errors", "");
        String msg = "导入书源：新增 " + added + "，更新 " + updated;
        if (!errors.isEmpty()) msg += "\n" + errors.split("\n")[0];
        toast(msg);
    }

    private void pickSourceFile() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        startActivityForResult(intent, REQ_IMPORT_SOURCE);
    }

    private void handleSourceFile(android.net.Uri uri) {
        try {
            java.io.InputStream in = getContentResolver().openInputStream(uri);
            java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
            byte[] tmp = new byte[8192];
            int n;
            while ((n = in.read(tmp)) > 0) buf.write(tmp, 0, n);
            in.close();
            String text = new String(buf.toByteArray(), "UTF-8");
            JSONObject res = LegadoSource.importText(this, text);
            int added = res.optInt("added");
            int updated = res.optInt("updated");
            String errors = res.optString("errors", "");
            String msg = "导入书源：新增 " + added + "，更新 " + updated;
            if (!errors.isEmpty()) msg += "\n" + errors.split("\n")[0];
            toast(msg);
        } catch (Exception e) {
            toast("导入失败：" + e.getMessage());
        }
    }

    /** 发现页：列出所有书源的分类，选一个开始浏览。 */
    private void showExploreMenu() {
        final List<LegadoSource> sources = LegadoSource.enabled(this);
        if (sources.isEmpty()) {
            toast("还没有书源，先点「书源」导入");
            return;
        }
        setFindBusy(true, "正在读取发现页分类…");
        legadoPool.execute(new Runnable() {
            @Override public void run() {
                final List<String> labels = new ArrayList<>();
                final List<String[]> picks = new ArrayList<>();
                for (LegadoSource src : sources) {
                    try {
                        LegadoEngine engine = new LegadoEngine(
                                getApplicationContext(), src);
                        List<JSONObject> cats = engine.exploreCategories();
                        for (JSONObject c : cats) {
                            String t = c.optString("title", "").trim();
                            String u = c.optString("url", "").trim();
                            if (t.isEmpty() || u.isEmpty()) continue;
                            picks.add(new String[]{src.name, t, u});
                            labels.add(src.name + " · " + t);
                        }
                    } catch (Exception ignored) {
                    }
                }
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (page != PAGE_FIND) return;
                        setFindBusy(false, "发现页共 " + picks.size() + " 个分类");
                        if (picks.isEmpty()) {
                            toast("这些书源没有可用的发现页");
                            return;
                        }
                        new AlertDialog.Builder(MainActivity.this)
                                .setTitle("发现 · 选择分类")
                                .setItems(labels.toArray(new String[0]),
                                        new DialogInterface.OnClickListener() {
                                            @Override public void onClick(
                                                    DialogInterface d, int w) {
                                                String[] p = picks.get(w);
                                                startExplore(p[0], p[1], p[2]);
                                            }
                                        })
                                .setNegativeButton("取消", null)
                                .show();
                    }
                });
            }
        });
    }

    private void startExplore(String srcName, String catTitle, String catUrl) {
        final int token = ++findToken;
        exploreMode = true;
        exploreSourceName = srcName;
        exploreCatTitle = catTitle;
        exploreCatUrl = catUrl;
        exploreNextPage = 2;
        exploreHasMore = false;
        findKeyword = "";
        findLastQuery = "发现：" + catTitle;
        findResults.clear();
        findScrollPos = 0;
        findScrollTop = 0;
        if (findAdapter != null) findAdapter.notifyDataSetChanged();
        loadExplorePage(token, 1);
    }

    private void loadExplorePage(final int token, final int pageNo) {
        if (findLoadingMore) return;
        findLoadingMore = true;
        final String srcName = exploreSourceName;
        final String catUrl = exploreCatUrl;
        setFindBusy(true, "正在加载「" + exploreCatTitle + "」第 " + pageNo + " 页…");
        legadoPool.execute(new Runnable() {
            @Override public void run() {
                List<Api.BookInfo> rows = new ArrayList<>();
                String err = "";
                try {
                    LegadoSource src = findSource(srcName);
                    if (src == null) throw new Exception("书源不存在或已停用");
                    LegadoEngine engine = new LegadoEngine(
                            getApplicationContext(), src);
                    List<JSONObject> found = engine.explore(catUrl, pageNo, 40);
                    LegadoSource.BookStore store = new LegadoSource.BookStore(
                            getApplicationContext());
                    for (JSONObject info : found) {
                        Api.BookInfo b = legadoToBookInfo(src, info, store);
                        if (b != null) rows.add(b);
                    }
                } catch (Exception e) {
                    err = e.getMessage() == null ? "失败" : e.getMessage();
                }
                final List<Api.BookInfo> fr = rows;
                final String fe = err;
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (token != findToken || page != PAGE_FIND
                                || !exploreMode) return;
                        int before = findResults.size();
                        appendFindRows(fr);
                        boolean added = findResults.size() > before;
                        exploreNextPage = pageNo + 1;
                        exploreHasMore = added && fr.size() >= 40;
                        findHasMore = exploreHasMore;   // 滚动监听用这个触发加载
                        findLoadingMore = false;
                        setFindBusy(false, fe.isEmpty() ? findSummary()
                                : findSummary() + " · " + shortError(
                                new Exception(fe)));
                        maybeLoadMoreForShortList();
                    }
                });
            }
        });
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
        recommendStatus = findViewById(R.id.tv_rec_status);
        recommendProgress = findViewById(R.id.rec_progress);
        recommendRefreshBtn = findViewById(R.id.btn_rec_refresh);

        recommendAdapter = new RecommendAdapter();
        list.setAdapter(recommendAdapter);
        list.setOnItemClickListener(new android.widget.AdapterView.OnItemClickListener() {
            @Override public void onItemClick(android.widget.AdapterView<?> p, View v,
                                              int position, long id) {
                if (position < 0 || position >= recommendRows.size()) return;
                Object row = recommendRows.get(position);
                if (!(row instanceof Api.BookInfo)) return;
                returnToFind = true;
                findReturnPage = PAGE_RECOMMEND;
                openBook(((Api.BookInfo) row).bookId);
            }
        });

        findViewById(R.id.btn_back).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showHome(); }
        });
        recommendRefreshBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { startRecommend(true); }
        });

        recommendStatus.setText(recommendStatusText);
        recommendProgress.setVisibility(View.GONE);
        recommendRefreshBtn.setEnabled(true);
        if (reload) {
            recommendStatusText = "正在挑选推荐…";
            recommendResults.clear();
            recommendRows.clear();
            recommendCategory = "全部";
            recommendChannel = "全部";
            rebuildRecommendChannels();
            rebuildRecommendCategories();
            applyRecommendCategory();
            startRecommend();
        } else {
            rebuildRecommendChannels();
            rebuildRecommendCategories();
            applyRecommendCategory();
            updateRecommendStatus();
        }
    }

    /** 官方书城推荐优先；签名不可用时用书库热门兜底。 */
    private void startRecommend() {
        startRecommend(false);
    }

    /** grow=false 时优先用已缓存的推荐池，不联网；grow=true 时补充新内容。 */
    private void startRecommend(final boolean grow) {
        final int token = ++recommendToken;

        if (!grow && MobileApi.hasRecommendPool()) {
            applyRecommendRows(token, MobileApi.recommendFromPool(), null);
            return;
        }

        setRecommendBusy(true, "正在挑选推荐…");
        findPool.execute(new Runnable() {
            @Override public void run() {
                List<Api.BookInfo> rows = null;
                String err = null;
                if (MobileApi.isReady()) {
                    try {
                        rows = MobileApi.recommendBooks(decoder);
                    } catch (Exception e) {
                        err = e.getMessage();
                    }
                }
                if (rows == null || rows.isEmpty()) {
                    try {
                        rows = Api.recommendBooks(prefs.getString("last_book", ""),
                                Math.abs(token % 3), decoder);
                    } catch (Exception e) {
                        err = e.getMessage();
                        rows = null;
                    }
                }
                applyRecommendRows(token, rows, err);
            }
        });
    }

    private void applyRecommendRows(final int token, final List<Api.BookInfo> rows,
                                    final String failReason) {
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
                rebuildRecommendChannels();
                rebuildRecommendCategories();
                applyRecommendCategory();
                if (recommendResults.isEmpty()) {
                    setRecommendBusy(false, failReason == null
                            ? "暂时没有推荐，点「换一批」再试"
                            : "推荐加载失败：" + failReason);
                } else {
                    updateRecommendStatus();
                }
            }
        });
    }

    private void setRecommendBusy(boolean busy, String msg) {
        recommendStatusText = msg;
        if (recommendStatus != null) recommendStatus.setText(msg);
        if (recommendProgress != null) {
            recommendProgress.setVisibility(busy ? View.VISIBLE : View.GONE);
        }
        if (recommendRefreshBtn != null) recommendRefreshBtn.setEnabled(!busy);
    }

    /** 男频 / 女频：分类关键词优先，其次看官方 gender 字段（1=男 0=女）。 */
    private static String recommendChannelOf(Api.BookInfo b) {
        String c = (b.category == null ? "" : b.category.trim()) + " " + joinText(b.tags, 8);
        if (containsAny(c, "都市日常", "都市高武", "都市修真", "都市脑洞", "都市种田",
                "战神赘婿", "传统玄幻", "玄幻脑洞", "东方仙侠", "武侠", "仙侠",
                "军事", "体育", "游戏", "科幻", "末世", "无限", "诸天")) {
            return "男频";
        }
        if (containsAny(c, "言情", "宫斗", "宅斗", "婚恋", "现言", "古言", "青春",
                "豪门", "星光", "王妃", "公主", "宠妃", "甜宠", "娇妻", "女强",
                "情感", "爱情", "婚姻", "婆媳", "萌宝", "团宠", "马甲", "千金",
                "太太", "夫人", "前妻", "女配", "种田", "年代")) {
            return "女频";
        }
        String g = b.gender == null ? "" : b.gender.trim();
        if ("1".equals(g)) return "男频";
        if ("0".equals(g)) return "女频";
        return "男频";
    }

    /** 把书籍归到粗分类，避免页面上出现几十个小分类。优先用更具体的标签。 */
    private static String recommendGroup(Api.BookInfo b) {
        String c = joinText(b.tags, 8).trim();
        if (c.isEmpty()) c = b.category == null ? "" : b.category.trim();
        if (containsAny(c, "都市", "职场", "赘婿", "战神", "神豪", "官场")) return "都市";
        if (containsAny(c, "玄幻", "仙侠", "修真", "奇幻", "洪荒", "神话")) return "玄幻";
        if (containsAny(c, "言情", "宫斗", "宅斗", "婚恋", "星光", "青春", "现言", "古言",
                "情感", "豪门", "王妃", "公主", "宠妃")) return "言情";
        if (containsAny(c, "悬疑", "灵异", "恐怖", "惊悚", "怪谈")) return "悬疑";
        if (containsAny(c, "年代", "种田", "民国", "知青", "八零", "七零", "六零")) return "年代";
        if (containsAny(c, "科幻", "末世", "游戏", "体育", "星际", "无限")) return "科幻游戏";
        if (containsAny(c, "历史", "古代", "军事", "三国", "朝堂")) return "历史";
        return "其他";
    }

    private static boolean containsAny(String text, String... keys) {
        for (String k : keys) {
            if (text.contains(k)) return true;
        }
        return false;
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
        chip.setBackgroundResource(on ? R.drawable.bg_accent : R.drawable.bg_soft);
        chip.setTextColor(on ? 0xFFFFFFFF : getResources().getColor(R.color.ink));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(height));
        lp.rightMargin = dp(8);
        chip.setLayoutParams(lp);
        return chip;
    }

    /** 男频 / 女频一级分类 chips。 */
    private void rebuildRecommendChannels() {
        if (recChannelBar == null) return;
        recChannelBar.removeAllViews();

        final Map<String, Integer> counts = new HashMap<>();
        for (String ch : REC_CHANNELS) counts.put(ch, 0);
        for (Api.BookInfo b : recommendResults) {
            String ch = recommendChannelOf(b);
            Integer n = counts.get(ch);
            counts.put(ch, n == null ? 1 : n + 1);
        }
        counts.put("全部", recommendResults.size());

        for (final String ch : REC_CHANNELS) {
            int n = counts.get(ch) == null ? 0 : counts.get(ch);
            if (!"全部".equals(ch) && n == 0) continue;
            String text = "全部".equals(ch) ? "全部频道 " + n : ch + " " + n;
            TextView chip = makeRecChip(text, ch.equals(recommendChannel), 32);
            chip.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    recommendChannel = ch;
                    recommendCategory = "全部";
                    rebuildRecommendChannels();
                    rebuildRecommendCategories();
                    applyRecommendCategory();
                    updateRecommendStatus();
                }
            });
            recChannelBar.addView(chip);
        }
    }

    /** 在当前频道内重建分类 chips（带每类数量）。 */
    private void rebuildRecommendCategories() {
        if (recCategoryBar == null) return;
        recCategoryBar.removeAllViews();

        final Map<String, Integer> counts = new HashMap<>();
        for (String g : REC_GROUPS) counts.put(g, 0);
        int channelTotal = 0;
        for (Api.BookInfo b : recommendResults) {
            if (!"全部".equals(recommendChannel)
                    && !recommendChannel.equals(recommendChannelOf(b))) continue;
            String g = recommendGroup(b);
            Integer n = counts.get(g);
            counts.put(g, n == null ? 1 : n + 1);
            channelTotal++;
        }
        if (!"全部".equals(recommendCategory)
                && (counts.get(recommendCategory) == null || counts.get(recommendCategory) == 0)) {
            recommendCategory = "全部";
        }

        for (final String g : REC_GROUPS) {
            int n = counts.get(g) == null ? 0 : counts.get(g);
            if (!"全部".equals(g) && n == 0) continue;

            String text = "全部".equals(g) ? "全部 " + channelTotal : g + " " + n;
            TextView chip = makeRecChip(text, g.equals(recommendCategory), 34);
            chip.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    recommendCategory = g;
                    rebuildRecommendCategories();
                    applyRecommendCategory();
                    updateRecommendStatus();
                }
            });
            recCategoryBar.addView(chip);
        }
    }

    /**
     * 生成带标题的推荐列表。
     * 频道选「全部」时先按男频/女频分段，选定频道后再按其它分类分段。
     */
    private void applyRecommendCategory() {
        recommendRows.clear();
        if ("全部".equals(recommendChannel)) {
            for (String ch : new String[]{"男频", "女频"}) {
                List<Api.BookInfo> books = new ArrayList<>();
                for (Api.BookInfo b : recommendResults) {
                    if (!ch.equals(recommendChannelOf(b))) continue;
                    if (!"全部".equals(recommendCategory)
                            && !recommendCategory.equals(recommendGroup(b))) continue;
                    books.add(b);
                }
                if (books.isEmpty()) continue;
                recommendRows.add(ch + " · " + books.size() + " 本");
                recommendRows.addAll(books);
            }
        } else {
            for (String g : REC_GROUPS) {
                if ("全部".equals(g)) continue;
                if (!"全部".equals(recommendCategory) && !g.equals(recommendCategory)) continue;
                List<Api.BookInfo> books = new ArrayList<>();
                for (Api.BookInfo b : recommendResults) {
                    if (!recommendChannel.equals(recommendChannelOf(b))) continue;
                    if (g.equals(recommendGroup(b))) books.add(b);
                }
                if (books.isEmpty()) continue;
                recommendRows.add(g + " · " + books.size() + " 本");
                recommendRows.addAll(books);
            }
        }
        if (recommendAdapter != null) recommendAdapter.notifyDataSetChanged();
    }

    private int recommendVisibleCount() {
        int n = 0;
        for (Api.BookInfo b : recommendResults) {
            if (!"全部".equals(recommendChannel)
                    && !recommendChannel.equals(recommendChannelOf(b))) continue;
            if (!"全部".equals(recommendCategory)
                    && !recommendCategory.equals(recommendGroup(b))) continue;
            n++;
        }
        return n;
    }

    private void updateRecommendStatus() {
        if (recommendResults.isEmpty()) return;
        int n = recommendVisibleCount();
        int pool = MobileApi.recommendPoolSize();
        StringBuilder sb = new StringBuilder();
        if (!"全部".equals(recommendChannel)) sb.append(recommendChannel).append(" · ");
        if (!"全部".equals(recommendCategory)) sb.append(recommendCategory).append(" · ");
        sb.append("本次 ").append(n).append(" 本");
        if (pool > recommendResults.size()) {
            sb.append(" · 备选 ").append(pool).append(" 本");
        }
        sb.append(" · 换一批看更多");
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
            ImageView cover = view.findViewById(R.id.img_book_cover);

            name.setText("《" + b.bookName + "》");
            boolean done = new File(getCacheDir(), "imported_" + b.bookId).exists();
            String status = "0".equals(b.creationStatus) ? "已完结" : "连载中";
            String tags = joinText(b.tags, 4);
            String reason = b.reason == null || b.reason.trim().isEmpty()
                    ? "" : b.reason.trim() + " · ";
            String metaText;
            if (b.source != null && !b.source.isEmpty()) {
                // 书源书：来源优先展示，附带分类与本机缓存
                metaText = "来源：" + b.source
                        + (tags.isEmpty() ? "" : " · " + tags);
                int cached = cachedChapterCount(b.bookId);
                if (cached > 0) metaText += " · 本机 " + cached + " 章";
            } else {
                metaText = reason + (done ? "已导入全本 · " : "") + status
                        + (tags.isEmpty() ? "" : " · " + tags);
            }
            meta.setText(metaText);

            List<String> nums = new ArrayList<>();
            if (b.wordNumber > 0) nums.add(formatCount(b.wordNumber, "字"));
            if (b.readCount > 0) nums.add(formatCount(b.readCount, "阅读"));
            String statText = joinText(nums, 2);
            stats.setText(statText);
            stats.setVisibility(statText.isEmpty() ? View.GONE : View.VISIBLE);

            String abstractText = b.abstractText.replaceAll("\\s+", " ").trim();
            abs.setText(abstractText);
            abs.setVisibility(abstractText.isEmpty() ? View.GONE : View.VISIBLE);

            Covers.loadInto(MainActivity.this, cover, b.bookId, b.coverUrl,
                    b.sourceUrl == null ? "" : b.sourceUrl, b.bookName);

            similar.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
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
            ImageView cover = view.findViewById(R.id.img_book_cover);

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

            Covers.loadInto(MainActivity.this, cover, b.bookId, b.coverUrl,
                    b.sourceUrl == null ? "" : b.sourceUrl, b.bookName);

            similar.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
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
        final boolean restore = pendingRestoreOrder == ch.order && pendingRestoreOffset > 0;
        final int restoreOffset = restore ? pendingRestoreOffset : 0;
        pendingRestoreOrder = -1;
        pendingRestoreOffset = 0;
        prefs.edit().putInt("pos_" + book.bookId, ch.order)
                .putInt("off_" + book.bookId, restoreOffset)
                .putString("last_book", book.bookId).apply();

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

        // 先放当前章，之后向下滑自动接下一章，向上滑自动接上一章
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
                if (restoreOffset > 0) {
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
    private final Runnable saveReaderPosRunnable = new Runnable() {
        @Override public void run() { saveReaderPosition(); }
    };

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
        for (int id : new int[]{R.id.btn_small, R.id.btn_big}) {
            TextView v = root.findViewById(id);
            v.setTextColor(fg);
        }
        View controls = root.findViewById(R.id.reader_controls);
        if (controls != null) controls.setBackgroundColor(bg);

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
        for (ReaderBlock b : readerBlocks) {
            b.view.setTextSize(fontSize);
        }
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
            sb.append(c.text);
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
        if (readerMeta == null || readerBlocks.isEmpty()) return;
        ReaderBlock top = topReaderBlock(readerScroll == null ? 0 : readerScroll.getScrollY());
        if (top == null || top.content == null) {
            readerMeta.setText("");
            return;
        }
        if (top.content.trial) {
            readerMeta.setText("试读片段 · 约 " + top.content.wordNumber + " 字");
        } else if (top.content.text != null) {
            readerMeta.setText(top.content.text.length() + " 字");
        } else {
            readerMeta.setText("");
        }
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
        }
        if (readerProgress != null) {
            readerProgress.setText((currentIndex + 1) + " / " + book.chapters.size());
        }
        updateReaderMeta();
    }

    /** 记录当前读到的章节和章节内滚动位置，供下次打开时断点续读。 */
    private void saveReaderPosition() {
        if (page != PAGE_READ || book == null || readerScroll == null
                || readerBlocks.isEmpty()) return;
        ReaderBlock top = topReaderBlock(readerScroll.getScrollY());
        if (top == null || top.index < 0 || top.index >= book.chapters.size()) return;
        int off = Math.max(0, readerScroll.getScrollY() - top.view.getTop());
        prefs.edit()
                .putInt("pos_" + book.bookId, book.chapters.get(top.index).order)
                .putInt("off_" + book.bookId, off)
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
                final boolean legado = !web && isLegadoBook(book.bookId);
                if (legado) {
                    c = fetchLegadoChapter(book.bookId, ch);
                }
                if (web) {
                    c = fetchWebChapter(book.bookId, ch);
                }
                if (!web && !legado && local && ch.locked) {
                    try {
                        c = MobileApi.chapter(
                                book.bookId, ch.itemId, ch.title, decoder);
                    } catch (Exception ignored) {
                    }
                }
                if (!web && !legado && c == null) {
                    try {
                        c = Api.chapter(ch.itemId, decoder);
                        if (c.text == null || c.text.isEmpty()) c = null;
                    } catch (Exception ignored) {
                    }
                }
                // 网页只给试读片段时，改走本机签名
                if (!web && !legado && local && (c == null || c.trial) && !(ch.locked && c != null)) {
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
            s.local = isLocalBook(s.bookId) ? -2 : cachedChapterCount(s.bookId);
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

    private void removeShelf(String bookId) {
        List<ShelfBook> list = loadShelf();
        for (int i = list.size() - 1; i >= 0; i--) {
            if (bookId.equals(list.get(i).bookId)) list.remove(i);
        }
        saveShelf(list);
        setPrivate(bookId, false);
    }

    /** 导入链接后直接把书放进书架，不用先点开一章。 */
    private void addShelfEntry(String bookId, String name) {
        List<ShelfBook> list = loadShelf();
        for (ShelfBook s : list) {
            if (!bookId.equals(s.bookId)) continue;
            if (s.name == null || s.name.isEmpty() || s.name.equals(bookId)) {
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
        fetchCoverIfMissing(bookId);
    }

    /** 书架上没有封面时后台补一份（番茄书查详情页，书源书用搜索结果的封面）。 */
    private void fetchCoverIfMissing(final String bookId) {
        if (pendingCoverFetch.contains(bookId)) return;
        if (!prefs.getString("cover_" + bookId, "").isEmpty()) return;
        if (isLegadoBook(bookId)) {
            JSONObject rec = new LegadoSource.BookStore(this).get(bookId);
            String cover = rec == null ? "" : rec.optString("cover", "");
            if (!cover.isEmpty()) {
                prefs.edit().putString("cover_" + bookId, cover).apply();
            }
            return;
        }
        if (!bookId.matches("\\d{6,}")) return;
        pendingCoverFetch.add(bookId);
        pool.execute(new Runnable() {
            @Override public void run() {
                String found = "";
                try {
                    found = Api.bookInfo(bookId).coverUrl;
                } catch (Exception ignored) {
                }
                if (!found.isEmpty()) {
                    prefs.edit().putString("cover_" + bookId, found).apply();
                }
                pendingCoverFetch.remove(bookId);
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (page == PAGE_HOME && shelfAdapter != null) {
                            shelfAdapter.notifyDataSetChanged();
                        }
                    }
                });
            }
        });
    }

    private void bindShelfCover(ImageView iv, ShelfBook s) {
        String url = prefs.getString("cover_" + s.bookId, "");
        if (url.isEmpty()) {
            // 没有封面：懒补一份，不阻塞列表渲染
            fetchCoverIfMissing(s.bookId);
        }
        Covers.loadInto(this, iv, s.bookId, url,
                "https://fanqienovel.com/", s.name);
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

    /** 本机书：txt/pdf 导入、网页导入（含后台还在补章节的）。 */
    private boolean isLocalBook(String bookId) {
        return isImported(bookId) || isWebImported(bookId);
    }

    private int cachedChapterCount(String bookId) {
        String[] names = new File(getCacheDir(), "ch_" + bookId).list();
        return names == null ? 0 : names.length;
    }

    /** 完整（非试读）正文的章节数；-2 表示整本导入。 */
    private int countFullCached(String bookId) {
        if (isImported(bookId)) return -2;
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

    private void confirmRemoveShelf(final ShelfBook s) {
        new AlertDialog.Builder(this)
                .setTitle("移除《" + shelfDisplayName(s) + "》")
                .setItems(new String[]{"仅移出书架", "移出并删除本机缓存"},
                        new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface d, int which) {
                                if (which == 1) {
                                    if (bookIdEquals(downloadBookId, s.bookId)) {
                                        downloadCancel = true;
                                    }
                                    deleteBookLocal(s.bookId);
                                }
                                removeShelf(s.bookId);
                                toast(which == 1 ? "已移出书架并删除缓存" : "已移出书架");
                                showShelf();
                            }
                        })
                .setNegativeButton("取消", null)
                .show();
    }

    private void deleteBookLocal(String bookId) {
        if (bookIdEquals(importingBookId, bookId)) abortImport();
        deleteRecursive(new File(getCacheDir(), "ch_" + bookId));
        dirCacheFile(bookId).delete();
        new File(getCacheDir(), "imported_" + bookId).delete();
        webMetaFile(bookId).delete();
        webUrlCache.remove(bookId);
        prefs.edit().remove("pos_" + bookId).remove("name_" + bookId).apply();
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
            }
            final ShelfBook s = shelfBooks.get(i);
            TextView name = view.findViewById(R.id.tv_shelf_name);
            TextView progress = view.findViewById(R.id.tv_shelf_progress);
            TextView local = view.findViewById(R.id.tv_shelf_local);
            TextView del = view.findViewById(R.id.btn_shelf_delete);
            TextView update = view.findViewById(R.id.btn_shelf_update);
            TextView rename = view.findViewById(R.id.btn_shelf_rename);
            TextView newHint = view.findViewById(R.id.tv_shelf_new);
            View content = view.findViewById(R.id.shelf_content);
            ImageView shelfCover = view.findViewById(R.id.img_shelf_cover);

            bindShelfCover(shelfCover, s);
            content.setTranslationX(i == openShelfPos ? -dp(SHELF_ACTION_WIDTH_DP) : 0);
            name.setText("《" + shelfDisplayName(s) + "》");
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
                boolean running = importing && bookIdEquals(importingBookId, s.bookId);
                local.setText(running
                        ? (s.local > 0 ? "后台导入中 · 本机 " + s.local + " 章" : "后台导入中…")
                        : (s.local > 0 ? "本机已存 " + s.local + " 章 · 未导完" : "未导完，点更新继续"));
            } else if (isLocalBook(s.bookId) || s.local == -2) {
                local.setText("已导入全本");
            } else if (s.local > 0) {
                local.setText("本机已存 " + s.local + " 章全文");
            } else if (s.local == 0) {
                local.setText("本机未缓存正文，点开可在线读");
            } else {
                local.setText("正在统计本机缓存…");
            }
            if (s.newCount > 0) {
                newHint.setVisibility(View.VISIBLE);
                newHint.setText("可更新 " + s.newCount + " 章");
            } else {
                newHint.setVisibility(View.GONE);
            }
            // 操作区不挂点击事件：触摸统一交给书架手势处理，
            // 否则隐藏的操作按钮会抢走滑动事件。
            del.setClickable(false);
            rename.setClickable(false);
            update.setClickable(false);
            if (isImported(s.bookId)
                    || (isLocalBook(s.bookId) && !isWebImported(s.bookId))) {
                update.setVisibility(View.GONE);
            } else {
                update.setVisibility(View.VISIBLE);
            }
            return view;
        }
    }

    // ---------------------------------------------------------------- 下载 / 更新

    private void toggleDownload() {
        if (book == null) return;
        if (downloading) {
            downloadCancel = true;
            toast("正在停止下载…");
            return;
        }
        if (isLegadoBook(book.bookId)) {
            startLegadoDownload(book);
            return;
        }
        if (isWebImported(book.bookId) && !isImported(book.bookId)
                && !(importing && bookIdEquals(importingBookId, book.bookId))) {
            resumeWebImport(book.bookId, book.bookName);
            return;
        }
        if (isLocalBook(book.bookId)) {
            toast("这本是导入的书，正文已经保存在手机里");
            return;
        }
        startDownload(book);
    }

    /** 书源书整本下载：逐章走 ruleContent（含正文翻页），缓存到本机。 */
    private void startLegadoDownload(final Api.Book target) {
        final String bookId = target.bookId;
        downloading = true;
        downloadCancel = false;
        downloadBookId = bookId;
        downloadProgressText = "准备下载…";
        if (downloadBtn != null) downloadBtn.setText("停止");
        if (dlText != null) {
            dlText.setVisibility(View.VISIBLE);
            dlText.setText(downloadProgressText);
        }

        downloadPool.execute(new Runnable() {
            @Override public void run() {
                final int total = target.chapters.size();
                int ok = 0;
                int fail = 0;
                String firstFail = "";
                for (Api.Chapter ch : target.chapters) {
                    if (downloadCancel) break;
                    Api.Content existing = readChapterCache(bookId, ch.order);
                    if (existing != null && !existing.trial
                            && existing.text != null && !existing.text.isEmpty()) {
                        ok++;
                        continue;
                    }
                    Api.Content c = fetchLegadoChapter(bookId, ch);
                    if (c != null && c.text != null && !c.text.isEmpty()) {
                        writeChapterCache(bookId, ch.order, c);
                        memCache.put(bookId + ":" + ch.order, c);
                        ok++;
                    } else {
                        fail++;
                        if (firstFail.isEmpty()) {
                            firstFail = "第" + ch.order + "章 取不到正文";
                        }
                    }
                    postDownloadProgress(bookId, total, ok, fail);
                    sleepQuietly(150);
                }
                if (!downloadCancel && fail == 0) {
                    prefs.edit().putInt("known_last_" + bookId,
                            lastOrder(target.chapters)).apply();
                }
                final boolean cancelled = downloadCancel;
                final int okF = ok;
                final int failF = fail;
                final String failHint = firstFail;
                downloading = false;
                downloadCancel = false;
                downloadBookId = "";
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (book != null && book.bookId.equals(bookId)) {
                            if (page == PAGE_LIST) {
                                TextView count = findViewById(R.id.tv_count);
                                if (count != null) updateChapterCount(count, book);
                            }
                            if (downloadBtn != null) downloadBtn.setText("更新");
                        }
                        if (dlText != null) {
                            dlText.setText((cancelled ? "已停止 · " : "下载完成 · ")
                                    + "成功 " + okF + " 章，失败 " + failF + " 章"
                                    + (failHint.isEmpty() ? "" : " · " + failHint));
                        }
                        toast((cancelled ? "已停止下载" : "下载完成")
                                + "：成功 " + okF + " 章，失败 " + failF + " 章");
                    }
                });
            }
        });
    }

    private void startDownload(final Api.Book target) {
        final String bookId = target.bookId;
        downloading = true;
        downloadCancel = false;
        downloadBookId = bookId;
        downloadProgressText = "准备下载…";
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

                // 已完整缓存的算成功，剩下的分成免费章 / 锁定章
                List<Api.Chapter> freePending = new ArrayList<>();
                List<Api.Chapter> lockedPending = new ArrayList<>();
                for (Api.Chapter ch : chapters) {
                    if (ch.itemId.startsWith("import-")) continue;
                    Api.Content existing = readChapterCache(bookId, ch.order);
                    if (existing != null && !existing.trial
                            && existing.text != null && !existing.text.isEmpty()) {
                        ok++;
                    } else if (ch.locked) {
                        lockedPending.add(ch);
                    } else {
                        freePending.add(ch);
                    }
                }

                // 免费章走网页接口，逐章取
                for (Api.Chapter ch : freePending) {
                    if (downloadCancel) break;
                    try {
                        Api.Content c = Api.chapter(ch.itemId, decoder);
                        if (c != null && c.text != null && !c.text.isEmpty()) {
                            writeChapterCache(bookId, ch.order, c);
                            memCache.put(bookId + ":" + ch.order, c);
                            if (c.trial) {
                                fail++;
                                if (firstFail.isEmpty()) {
                                    firstFail = "第" + ch.order + "章 只有试读";
                                }
                            } else {
                                ok++;
                            }
                        } else {
                            fail++;
                            if (firstFail.isEmpty()) firstFail = "第" + ch.order + "章 正文为空";
                        }
                    } catch (Exception e) {
                        fail++;
                        if (firstFail.isEmpty()) {
                            firstFail = "第" + ch.order + "章 " + shortError(e);
                        }
                    }
                    postDownloadProgress(bookId, total, ok, fail);
                    sleepQuietly(200);
                }

                // 锁定章走本机签名，按 30 章一批（服务端每批只返回前 30 章内容）
                for (int start = 0; start < lockedPending.size() && !downloadCancel;
                     start += 30) {
                    int end = Math.min(start + 30, lockedPending.size());
                    List<Api.Chapter> chunk = lockedPending.subList(start, end);
                    Map<String, Api.Content> got = null;
                    String why = "";
                    for (int attempt = 0; attempt < 2; attempt++) {
                        if (attempt > 0) sleepQuietly(800);
                        try {
                            got = MobileApi.chapterBatch(bookId, chunk, decoder);
                            why = "";
                            break;
                        } catch (Exception e) {
                            why = shortError(e);
                            got = null;
                        }
                    }
                    for (Api.Chapter ch : chunk) {
                        Api.Content c = got == null ? null : got.get(ch.itemId);
                        if (c == null || c.text == null || c.text.isEmpty()) {
                            fail++;
                            if (firstFail.isEmpty()) {
                                firstFail = "第" + ch.order + "章 "
                                        + (why.isEmpty() ? "取不到正文" : why);
                            }
                        } else {
                            writeChapterCache(bookId, ch.order, c);
                            memCache.put(bookId + ":" + ch.order, c);
                            ok++;
                        }
                    }
                    postDownloadProgress(bookId, total, ok, fail);
                    sleepQuietly(300);
                }

                if (!downloadCancel && fail == 0) {
                    prefs.edit().putInt("known_last_" + bookId,
                            lastOrder(chapters)).apply();
                }
                final boolean cancelled = downloadCancel;
                final int okF = ok;
                final int failF = fail;
                final String failHint = firstFail;
                downloading = false;
                downloadCancel = false;
                downloadBookId = "";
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
                            }
                            if (downloadBtn != null) downloadBtn.setText("更新");
                        }
                        if (dlText != null) {
                            dlText.setText((cancelled ? "已停止 · " : "下载完成 · ")
                                    + "成功 " + okF + " 章，失败 " + failF + " 章"
                                    + (failHint.isEmpty() ? "" : " · " + failHint));
                        }
                        toast((cancelled ? "已停止下载" : "下载完成")
                                + "：成功 " + okF + " 章，失败 " + failF + " 章");
                    }
                });
            }
        });
    }

    private void postDownloadProgress(final String bookId, final int total,
                                      final int ok, final int fail) {
        downloadProgressText = "下载中 " + (ok + fail) + "/" + total
                + " · 成功 " + ok + " 失败 " + fail;
        ui.post(new Runnable() {
            @Override public void run() {
                if (dlText != null && book != null && book.bookId.equals(bookId)) {
                    dlText.setVisibility(View.VISIBLE);
                    dlText.setText(downloadProgressText);
                }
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
        if (page == PAGE_HOME && openShelfPos >= 0) {
            closeOpenShelfRow();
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
            showHome();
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
