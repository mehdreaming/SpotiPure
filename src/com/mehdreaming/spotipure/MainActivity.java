package com.mehdreaming.spotipure;

import android.animation.ArgbEvaluator;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.database.ContentObserver;
import android.database.Cursor;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * SpotiPure console activity by mehdreaming (https://github.com/mehdreaming).
 * Tabbed workspace (Home / Filters / Logs / About) with live Day/Night/System theme
 * switching, throttled ContentObserver updates, and zero layout bloat.
 */
public class MainActivity extends Activity {
    private static final String CREATOR_NAME = "mehdreaming";
    private static final String GITHUB_REPO_URL = "https://github.com/mehdreaming/SpotiPure";
    private static final String APP_VERSION = "1.0.0";

    private static final int TAB_HOME = 0;
    private static final int TAB_FILTERS = 1;
    private static final int TAB_LOGS = 2;
    private static final int TAB_ABOUT = 3;

    private int currentTab = TAB_HOME;
    private int themeMode = ConfigState.THEME_SYSTEM;
    private boolean isDarkTheme = false;

    // Cohesive Spotify-paired palette
    private int cBg;
    private int cNavBg;
    private int cCard;
    private int cCardBorder;
    private int cInsetTile;
    private int cTextPrimary;
    private int cTextSecondary;
    private int cTextMuted;
    private int cAccent;
    private int cOnAccent;
    private int cAccentSoft;
    private int cAccentSoftText;
    private int cTrackOff;
    private int cTrackOffBorder;
    private int cThumbOff;

    private ConfigState cfg;
    private boolean updatingUi = false;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private ContentObserver bridgeObserver;
    private final Runnable throttledRefresh = this::refreshAllFromBridge;

    // Cached state to avoid redundant redraws
    private boolean hookLoaded = false;
    private String liveTargetVersion = "";
    private int liveTargetPid = 0;
    private int liveHookCount = 0;
    private long liveBlockedAv = 0L;
    private long liveBlockedSponsored = 0L;
    private long liveUpdatedAt = 0L;
    private String lastRenderedLogs = null;
    private String logTagFilter = "";

    // Top bar & tab views
    private TextView tvHeaderSub;
    private ThemeIconButton btnThemeToggle;
    private FrameLayout tabContainer;
    private final View[] tabPages = new View[4];
    private final NavTabItem[] navItems = new NavTabItem[4];

    // Home tab widgets
    private TextView tvTargetName;
    private TextView tvTargetMeta;
    private TextView tvStatusPill;
    private TextView tvStatAudioVal;
    private TextView tvStatBannerVal;
    private TextView tvSummaryNote;
    private ToggleSwitch swMasterEnabled;

    // Filters tab widgets
    private ToggleSwitch swFilterAudioVideo;
    private ToggleSwitch swAutoSkip;
    private ToggleSwitch swFilterSponsored;
    private ToggleSwitch swVerboseLog;
    private final TextView[] themeChips = new TextView[3];

    // Logs tab widgets
    private TextView tvActivityCount;
    private TextView tvLogOutput;
    private ScrollView logScrollView;
    private final TextView[] logFilterChips = new TextView[4];

    // About tab widgets
    private TextView tvAboutTarget;
    private TextView tvAboutHooks;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState != null) {
            currentTab = savedInstanceState.getInt("tab", TAB_HOME);
            logTagFilter = savedInstanceState.getString("logFilter", "");
        }

        themeMode = ConfigState.loadThemeMode(this);
        initPalette();
        configureSystemBars();
        cfg = ConfigState.load(this);

        LinearLayout shell = new LinearLayout(this);
        shell.setOrientation(LinearLayout.VERTICAL);
        shell.setBackgroundColor(cBg);
        shell.setFocusableInTouchMode(true);
        shell.requestFocus();

        shell.setOnApplyWindowInsetsListener((v, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                shell.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            }
            return insets;
        });

        // Fixed clean Top App Bar
        LinearLayout headerWrap = new LinearLayout(this);
        headerWrap.setOrientation(LinearLayout.VERTICAL);
        headerWrap.setPadding(dp(20), dp(12), dp(20), dp(10));
        buildTopBar(headerWrap);
        shell.addView(headerWrap);

        // Tab content viewport
        tabContainer = new FrameLayout(this);
        tabContainer.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        tabPages[TAB_HOME] = buildHomePage();
        tabPages[TAB_FILTERS] = buildFiltersPage();
        tabPages[TAB_LOGS] = buildLogsPage();
        tabPages[TAB_ABOUT] = buildAboutPage();
        for (View page : tabPages) {
            tabContainer.addView(page, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        shell.addView(tabContainer);

        // Bottom Navigation Bar
        shell.addView(buildBottomNavBar());

        setContentView(shell);
        shell.requestApplyInsets();

        selectTab(currentTab);
        registerBridgeObserver();
        if (BridgeProvider.readLogArray(this).length() == 0) {
            BridgeProvider.appendLog(this, System.currentTimeMillis(), "I", "Sync",
                    "SpotiPure console ready · targeting " + ConfigState.TARGET_PKG);
        }
        requestTargetSync();
        refreshAllFromBridge();
        cfg.saveAndBroadcast(this);
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putInt("tab", currentTab);
        outState.putString("logFilter", logTagFilter);
    }

    @Override
    protected void onResume() {
        super.onResume();
        cfg = ConfigState.load(this);
        requestTargetSync();
        refreshAllFromBridge();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        mainHandler.removeCallbacks(throttledRefresh);
        if (bridgeObserver != null) {
            try {
                getContentResolver().unregisterContentObserver(bridgeObserver);
            } catch (Throwable ignored) {
            }
        }
    }

    private void initPalette() {
        int nightFlags = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        if (themeMode == ConfigState.THEME_DARK) {
            isDarkTheme = true;
        } else if (themeMode == ConfigState.THEME_LIGHT) {
            isDarkTheme = false;
        } else {
            isDarkTheme = (nightFlags == Configuration.UI_MODE_NIGHT_YES);
        }

        if (isDarkTheme) {
            cBg = Color.parseColor("#101211");
            cNavBg = Color.parseColor("#151816");
            cCard = Color.parseColor("#181C1A");
            cCardBorder = Color.parseColor("#252B27");
            cInsetTile = Color.parseColor("#202522");
            cTextPrimary = Color.parseColor("#F3F6F4");
            cTextSecondary = Color.parseColor("#9DA8A1");
            cTextMuted = Color.parseColor("#6D7771");
            cAccent = Color.parseColor("#1ED760");
            cOnAccent = Color.parseColor("#072211");
            cAccentSoft = Color.parseColor("#142E1E");
            cAccentSoftText = Color.parseColor("#5CEB8E");
            cTrackOff = Color.parseColor("#232925");
            cTrackOffBorder = Color.parseColor("#3B443E");
            cThumbOff = Color.parseColor("#8A968E");
        } else {
            cBg = Color.parseColor("#F5F6F5");
            cNavBg = Color.parseColor("#FFFFFF");
            cCard = Color.parseColor("#FFFFFF");
            cCardBorder = Color.parseColor("#E3E6E3");
            cInsetTile = Color.parseColor("#F3F5F3");
            cTextPrimary = Color.parseColor("#111613");
            cTextSecondary = Color.parseColor("#5C655F");
            cTextMuted = Color.parseColor("#848D87");
            cAccent = Color.parseColor("#16A34A");
            cOnAccent = Color.parseColor("#FFFFFF");
            cAccentSoft = Color.parseColor("#DCFCE7");
            cAccentSoftText = Color.parseColor("#166534");
            cTrackOff = Color.parseColor("#E6EAE6");
            cTrackOffBorder = Color.parseColor("#B8C1BB");
            cThumbOff = Color.parseColor("#6B756F");
        }
    }

    private void configureSystemBars() {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                getWindow().setDecorFitsSystemWindows(true);
                WindowInsetsController wic = getWindow().getInsetsController();
                if (wic != null) {
                    int flags = isDarkTheme ? 0
                            : (WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
                    wic.setSystemBarsAppearance(flags,
                            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
                }
            }
            getWindow().setStatusBarColor(cBg);
            getWindow().setNavigationBarColor(cNavBg);
        } catch (Throwable ignored) {
        }
    }

    private void registerBridgeObserver() {
        bridgeObserver = new ContentObserver(mainHandler) {
            @Override
            public void onChange(boolean selfChange, Uri uri) {
                scheduleRefresh();
            }

            @Override
            public void onChange(boolean selfChange) {
                scheduleRefresh();
            }
        };
        try {
            ContentResolver cr = getContentResolver();
            cr.registerContentObserver(BridgeProvider.URI_STATUS, true, bridgeObserver);
            cr.registerContentObserver(BridgeProvider.URI_LOGS, true, bridgeObserver);
        } catch (Throwable ignored) {
        }
    }

    private void scheduleRefresh() {
        mainHandler.removeCallbacks(throttledRefresh);
        mainHandler.postDelayed(throttledRefresh, 120L);
    }

    // ==================== TOP BAR ====================

    private void buildTopBar(LinearLayout parent) {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);

        ImageView icon = new ImageView(this);
        icon.setImageResource(R.mipmap.ic_launcher);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(36), dp(36));
        ilp.rightMargin = dp(11);
        icon.setLayoutParams(ilp);
        bar.addView(icon);

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView title = new TextView(this);
        title.setText("SpotiPure");
        title.setTextColor(cTextPrimary);
        title.setTextSize(20f);
        title.setLetterSpacing(-0.02f);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        titles.addView(title);

        tvHeaderSub = new TextView(this);
        tvHeaderSub.setTextColor(cTextSecondary);
        tvHeaderSub.setTextSize(12f);
        tvHeaderSub.setSingleLine(true);
        tvHeaderSub.setEllipsize(TextUtils.TruncateAt.END);
        titles.addView(tvHeaderSub);
        bar.addView(titles);

        btnThemeToggle = new ThemeIconButton(this);
        LinearLayout.LayoutParams tblp = new LinearLayout.LayoutParams(dp(38), dp(38));
        tblp.rightMargin = dp(8);
        btnThemeToggle.setLayoutParams(tblp);
        applyPressFeedback(btnThemeToggle, true);
        btnThemeToggle.setOnClickListener(v -> {
            v.animate().rotationBy(180f).setDuration(200)
                    .withEndAction(this::cycleThemeMode)
                    .start();
        });
        bar.addView(btnThemeToggle);

        TextView openBtn = makePillButton("Open Spotify", cCard, cTextPrimary, cCardBorder,
                v -> launchTargetApp());
        openBtn.setPadding(dp(13), dp(8), dp(13), dp(8));
        bar.addView(openBtn);

        parent.addView(bar);
    }

    private void cycleThemeMode() {
        int next = isDarkTheme ? ConfigState.THEME_LIGHT : ConfigState.THEME_DARK;
        setThemeMode(next);
    }

    private void setThemeMode(int next) {
        if (next == themeMode) return;
        themeMode = next;
        ConfigState.saveThemeMode(this, themeMode);
        recreate();
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out);
    }

    // ==================== TAB 1: HOME ====================

    private View buildHomePage() {
        ScrollView sv = makeScrollPage();
        LinearLayout col = makeScrollColumn(sv);

        LinearLayout heroCard = makeCard(col, 20);

        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.bottomMargin = dp(14);
        topRow.setLayoutParams(tlp);

        LinearLayout targetInfo = new LinearLayout(this);
        targetInfo.setOrientation(LinearLayout.VERTICAL);
        targetInfo.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        tvTargetName = new TextView(this);
        tvTargetName.setTextColor(cTextPrimary);
        tvTargetName.setTextSize(16.5f);
        tvTargetName.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        targetInfo.addView(tvTargetName);

        tvTargetMeta = new TextView(this);
        tvTargetMeta.setTextColor(cTextSecondary);
        tvTargetMeta.setTextSize(12f);
        tvTargetMeta.setPadding(0, dp(2), 0, 0);
        targetInfo.addView(tvTargetMeta);
        topRow.addView(targetInfo);

        tvStatusPill = new TextView(this);
        tvStatusPill.setTextSize(11.5f);
        tvStatusPill.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        tvStatusPill.setPadding(dp(11), dp(5), dp(11), dp(5));
        topRow.addView(tvStatusPill);
        heroCard.addView(topRow);

        LinearLayout statsRow = new LinearLayout(this);
        statsRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams srlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        srlp.bottomMargin = dp(14);
        statsRow.setLayoutParams(srlp);

        tvStatAudioVal = addStatTile(statsRow, "Ads blocked", true);
        tvStatBannerVal = addStatTile(statsRow, "Banners hidden", false);
        heroCard.addView(statsRow);

        addDivider(heroCard);

        swMasterEnabled = addSwitchRow(
                heroCard,
                "Enable SpotiPure",
                "Run active ad blocking and clean-feed hooks in Spotify",
                cfg.masterEnabled,
                checked -> {
                    cfg.masterEnabled = checked;
                    persistAndLog("SpotiPure " + (checked ? "enabled" : "paused"));
                },
                false);

        addSectionLabel(col, "QUICK ACTIONS");
        LinearLayout actionCard = makeCard(col, 18);
        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);

        TextView btnLaunch = makePillButton("Launch Spotify", cAccent, cOnAccent, 0,
                v -> launchTargetApp());
        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp1.rightMargin = dp(8);
        btnLaunch.setLayoutParams(lp1);
        btnLaunch.setPadding(dp(10), dp(11), dp(10), dp(11));

        TextView btnAppInfo = makePillButton("Spotify App Info", cInsetTile, cTextPrimary, cCardBorder,
                v -> openTargetAppInfo());
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        btnAppInfo.setLayoutParams(lp2);
        btnAppInfo.setPadding(dp(10), dp(11), dp(10), dp(11));

        btnRow.addView(btnLaunch);
        btnRow.addView(btnAppInfo);
        actionCard.addView(btnRow);

        addSectionLabel(col, "MODULE SUMMARY");
        LinearLayout summaryCard = makeCard(col, 18);
        tvSummaryNote = new TextView(this);
        tvSummaryNote.setTextColor(cTextSecondary);
        tvSummaryNote.setTextSize(13f);
        tvSummaryNote.setLineSpacing(dp(3), 1.15f);
        summaryCard.addView(tvSummaryNote);

        LinearLayout creditRow = new LinearLayout(this);
        creditRow.setOrientation(LinearLayout.HORIZONTAL);
        creditRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams crlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        crlp.topMargin = dp(10);
        creditRow.setLayoutParams(crlp);

        TextView tvCreator = new TextView(this);
        tvCreator.setText("SpotiPure v" + APP_VERSION + " · created by " + CREATOR_NAME);
        tvCreator.setTextColor(cTextMuted);
        tvCreator.setTextSize(12f);
        tvCreator.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        creditRow.addView(tvCreator);

        TextView btnAboutLink = makeInlineAction("About", cAccent, v -> selectTab(TAB_ABOUT));
        creditRow.addView(btnAboutLink);
        summaryCard.addView(creditRow);

        return sv;
    }

    // ==================== TAB 2: FILTERS ====================

    private View buildFiltersPage() {
        ScrollView sv = makeScrollPage();
        LinearLayout col = makeScrollColumn(sv);

        addSectionLabel(col, "PLAYBACK & AUDIO");
        LinearLayout avCard = makeCard(col, 20);
        swFilterAudioVideo = addSwitchRow(
                avCard,
                "Audio & video ad blocker",
                "Block ad slots, InStream triggers, and ProductState ad flags",
                cfg.filterAudioVideoAds,
                checked -> {
                    cfg.filterAudioVideoAds = checked;
                    persistAndLog("Audio & video ad blocker -> " + (checked ? "ON" : "OFF"));
                },
                true);

        swAutoSkip = addSwitchRow(
                avCard,
                "Mute & auto-skip failsafe",
                "Silence AudioTrack and skip past residual ad tracks automatically",
                cfg.autoSkipFailsafe,
                checked -> {
                    cfg.autoSkipFailsafe = checked;
                    persistAndLog("Mute & auto-skip failsafe -> " + (checked ? "ON" : "OFF"));
                },
                false);

        addSectionLabel(col, "HOME & FEED");
        LinearLayout feedCard = makeCard(col, 20);
        swFilterSponsored = addSwitchRow(
                feedCard,
                "Hide sponsored cards",
                "Collapse home promo banners and sponsored feed slots cleanly",
                cfg.filterSponsoredCards,
                checked -> {
                    cfg.filterSponsoredCards = checked;
                    persistAndLog("Hide sponsored cards -> " + (checked ? "ON" : "OFF"));
                },
                false);

        addSectionLabel(col, "APPEARANCE");
        LinearLayout themeCard = makeCard(col, 20);
        TextView themeTitle = new TextView(this);
        themeTitle.setText("Theme");
        themeTitle.setTextColor(cTextPrimary);
        themeTitle.setTextSize(14.5f);
        themeTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        themeCard.addView(themeTitle);

        TextView themeSub = new TextView(this);
        themeSub.setText("Switch between system default, crisp light, or studio dark");
        themeSub.setTextColor(cTextSecondary);
        themeSub.setTextSize(12f);
        themeSub.setPadding(0, dp(2), 0, dp(12));
        themeCard.addView(themeSub);

        LinearLayout segRow = new LinearLayout(this);
        segRow.setOrientation(LinearLayout.HORIZONTAL);
        segRow.setBackground(roundedBg(cInsetTile, 14, 0));
        segRow.setPadding(dp(4), dp(4), dp(4), dp(4));

        String[] labels = new String[]{"System", "Light", "Dark"};
        for (int i = 0; i < 3; i++) {
            final int mode = i;
            TextView chip = new TextView(this);
            chip.setText(labels[i]);
            chip.setTextSize(12.5f);
            chip.setGravity(Gravity.CENTER);
            chip.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            chip.setPadding(dp(8), dp(9), dp(8), dp(9));
            chip.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            applyPressFeedback(chip, false);
            chip.setOnClickListener(v -> setThemeMode(mode));
            themeChips[i] = chip;
            segRow.addView(chip);
        }
        themeCard.addView(segRow);
        refreshThemeChips();

        addSectionLabel(col, "DIAGNOSTICS");
        LinearLayout diagCard = makeCard(col, 20);
        swVerboseLog = addSwitchRow(
                diagCard,
                "Detailed hook logging",
                "Capture Esperanto, Cosmos router, and PlayerState traces",
                cfg.verboseHookLog,
                checked -> {
                    cfg.verboseHookLog = checked;
                    persistAndLog("Detailed hook logging -> " + (checked ? "ON" : "OFF"));
                },
                false);

        return sv;
    }

    // ==================== TAB 3: LOGS ====================

    private View buildLogsPage() {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(20), dp(4), dp(20), dp(14));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.bottomMargin = dp(10);
        header.setLayoutParams(hlp);

        tvActivityCount = new TextView(this);
        tvActivityCount.setTextColor(cTextSecondary);
        tvActivityCount.setTextSize(12.5f);
        tvActivityCount.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        tvActivityCount.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        header.addView(tvActivityCount);

        header.addView(makeInlineAction("Refresh", cTextSecondary, v -> {
            requestTargetSync();
            refreshAllFromBridge();
            lastRenderedLogs = null;
            refreshLogsOnly(true);
            tvLogOutput.setAlpha(0.45f);
            tvLogOutput.animate().alpha(1f).setDuration(220).start();
            Toast.makeText(this, "Synced logs", Toast.LENGTH_SHORT).show();
        }));
        header.addView(makeInlineAction("Copy", cTextSecondary, v -> copyLogsToClipboard()));
        header.addView(makeInlineAction("Clear", cAccent, v -> clearLogs()));
        page.addView(header);

        // Filter pills row
        LinearLayout chipRow = new LinearLayout(this);
        chipRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams crlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        crlp.bottomMargin = dp(12);
        chipRow.setLayoutParams(crlp);

        final String[] filterLabels = new String[]{"All", "Audio/Video", "Cards", "Sync"};
        final String[] filterTags = new String[]{"", "AVFilter", "CardFilter", "Sync"};
        for (int i = 0; i < 4; i++) {
            final String tag = filterTags[i];
            TextView chip = new TextView(this);
            chip.setText(filterLabels[i]);
            chip.setTextSize(12f);
            chip.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            chip.setPadding(dp(12), dp(6), dp(12), dp(6));
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (i < 3) clp.rightMargin = dp(8);
            chip.setLayoutParams(clp);
            applyPressFeedback(chip, false);
            chip.setOnClickListener(v -> {
                logTagFilter = tag;
                refreshLogFilterChips();
                refreshLogsOnly(true);
            });
            logFilterChips[i] = chip;
            chipRow.addView(chip);
        }
        page.addView(chipRow);
        refreshLogFilterChips();

        LinearLayout logCard = makeCard(page, 18);
        logCard.setPadding(dp(12), dp(12), dp(12), dp(12));
        logCard.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        logScrollView = new ScrollView(this);
        logScrollView.setBackground(roundedBg(cInsetTile, 12, 0));
        logScrollView.setPadding(dp(12), dp(10), dp(12), dp(10));
        logScrollView.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        tvLogOutput = new TextView(this);
        tvLogOutput.setTypeface(Typeface.MONOSPACE);
        tvLogOutput.setTextSize(11f);
        tvLogOutput.setLineSpacing(dp(2), 1.18f);
        tvLogOutput.setTextColor(cTextSecondary);
        tvLogOutput.setFocusable(false);
        logScrollView.addView(tvLogOutput);
        logCard.addView(logScrollView);

        return page;
    }

    // ==================== TAB 4: ABOUT ====================

    private View buildAboutPage() {
        ScrollView sv = makeScrollPage();
        LinearLayout col = makeScrollColumn(sv);

        LinearLayout hero = makeCard(col, 22);
        hero.setGravity(Gravity.CENTER_HORIZONTAL);
        hero.setPadding(dp(20), dp(24), dp(20), dp(22));

        ImageView logo = new ImageView(this);
        logo.setImageResource(R.mipmap.ic_launcher);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(64), dp(64));
        ilp.bottomMargin = dp(12);
        logo.setLayoutParams(ilp);
        hero.addView(logo);

        TextView name = new TextView(this);
        name.setText("SpotiPure");
        name.setTextColor(cTextPrimary);
        name.setTextSize(22f);
        name.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        hero.addView(name);

        TextView ver = new TextView(this);
        ver.setText("Version " + APP_VERSION);
        ver.setTextColor(cAccent);
        ver.setTextSize(12.5f);
        ver.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        ver.setPadding(0, dp(2), 0, dp(8));
        hero.addView(ver);

        TextView desc = new TextView(this);
        desc.setText("Clean playback and ad-free feed filter for Spotify Android, powered by LSPosed / Vector hooks.");
        desc.setTextColor(cTextSecondary);
        desc.setTextSize(13f);
        desc.setGravity(Gravity.CENTER);
        hero.addView(desc);

        addSectionLabel(col, "CREATOR & SOURCE");
        LinearLayout creatorCard = makeCard(col, 20);
        addInfoRow(creatorCard, "Creator", CREATOR_NAME, true, v -> openUrl(GITHUB_REPO_URL));
        addInfoRow(creatorCard, "Repository", "github.com/mehdreaming/SpotiPure", false, v -> openUrl(GITHUB_REPO_URL));

        addSectionLabel(col, "MODULE DETAILS");
        LinearLayout modCard = makeCard(col, 20);
        addInfoRow(modCard, "Package", ConfigState.MODULE_PKG, true, null);
        tvAboutTarget = addInfoRow(modCard, "Target App", ConfigState.TARGET_PKG, true, null);
        tvAboutHooks = addInfoRow(modCard, "Active Hooks", "Pending attach", true, null);
        addInfoRow(modCard, "Hook Engine", "Xposed API 93 (Vector / LSPosed)", false, null);

        return sv;
    }

    // ==================== BOTTOM NAVIGATION ====================

    private LinearLayout buildBottomNavBar() {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setBackgroundColor(cNavBg);

        View topBorder = new View(this);
        topBorder.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1));
        topBorder.setBackgroundColor(cCardBorder);
        wrap.addView(topBorder);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setPadding(dp(8), dp(6), dp(8), dp(6));

        String[] titles = new String[]{"Home", "Filters", "Logs", "About"};
        for (int i = 0; i < 4; i++) {
            final int idx = i;
            NavTabItem item = new NavTabItem(this, i, titles[i]);
            item.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            applyPressFeedback(item, false);
            item.setOnClickListener(v -> selectTab(idx));
            navItems[i] = item;
            bar.addView(item);
        }
        wrap.addView(bar);
        return wrap;
    }

    private void selectTab(int index) {
        boolean switched = (currentTab != index);
        currentTab = index;
        for (int i = 0; i < 4; i++) {
            View page = tabPages[i];
            if (i == index) {
                page.setVisibility(View.VISIBLE);
                if (switched) {
                    page.setAlpha(0.25f);
                    page.setTranslationY(dp(8));
                    page.animate().alpha(1f).translationY(0f).setDuration(170)
                            .setInterpolator(new DecelerateInterpolator()).start();
                }
            } else {
                page.setVisibility(View.GONE);
            }
            navItems[i].setSelectedTab(i == index);
        }
        if (index == TAB_LOGS) {
            refreshLogsOnly(false);
        } else if (index == TAB_ABOUT) {
            requestTargetSync();
            refreshAllFromBridge();
        }
    }

    // ==================== DATA SYNC ====================

    private void requestTargetSync() {
        Intent i = new Intent(ConfigState.ACTION_REQUEST_SYNC);
        i.setPackage(ConfigState.TARGET_PKG);
        i.addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
        try {
            sendBroadcast(i);
        } catch (Throwable ignored) {
        }
    }

    private void persistAndLog(String logMsg) {
        cfg.saveAndBroadcast(this);
        BridgeProvider.appendLog(this, System.currentTimeMillis(), "I", "Sync", logMsg);
        refreshAllFromBridge();
    }

    private void refreshAllFromBridge() {
        queryBridgeStatus();
        refreshStatusUi();
        refreshSwitchesUi();
        if (currentTab == TAB_LOGS || lastRenderedLogs == null) {
            refreshLogsOnly(false);
        }
    }

    private void queryBridgeStatus() {
        Cursor c = null;
        try {
            c = getContentResolver().query(BridgeProvider.URI_STATUS, null, null, null, null);
            if (c != null && c.moveToFirst()) {
                hookLoaded = c.getInt(0) != 0;
                liveTargetVersion = c.getString(1);
                liveTargetPid = c.getInt(2);
                liveHookCount = c.getInt(3);
                liveBlockedAv = c.getLong(4);
                liveBlockedSponsored = c.getLong(5);
                liveUpdatedAt = c.getLong(7);
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) c.close();
        }
    }

    private void refreshStatusUi() {
        String installedVer = resolveTargetVersion();
        String displayVer = (liveTargetVersion != null && !liveTargetVersion.isEmpty())
                ? liveTargetVersion
                : installedVer;

        tvTargetName.setText("Spotify");
        tvStatAudioVal.setText(String.format(Locale.US, "%d", liveBlockedAv));
        tvStatBannerVal.setText(String.format(Locale.US, "%d", liveBlockedSponsored));

        if (hookLoaded) {
            String hb = liveUpdatedAt > 0L
                    ? new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date(liveUpdatedAt))
                    : "--";
            tvHeaderSub.setText(cfg.masterEnabled
                    ? ("Active · by " + CREATOR_NAME)
                    : ("Paused · by " + CREATOR_NAME));
            tvTargetMeta.setText(String.format(Locale.US,
                    "%s · PID %d · %d hooks · %s", displayVer, liveTargetPid, liveHookCount, hb));
            if (cfg.masterEnabled) {
                tvStatusPill.setText("Active");
                tvStatusPill.setBackground(roundedBg(cAccentSoft, 999, 0));
                tvStatusPill.setTextColor(cAccentSoftText);
            } else {
                tvStatusPill.setText("Paused");
                tvStatusPill.setBackground(roundedBg(cInsetTile, 999, cCardBorder));
                tvStatusPill.setTextColor(cTextSecondary);
            }
            tvAboutHooks.setText(liveHookCount + " groups · PID " + liveTargetPid);
        } else {
            tvHeaderSub.setText("Standby · by " + CREATOR_NAME);
            tvTargetMeta.setText(String.format(Locale.US, "%s · Enable scope in Vector/LSPosed", displayVer));
            tvStatusPill.setText("Standby");
            tvStatusPill.setBackground(roundedBg(cInsetTile, 999, cCardBorder));
            tvStatusPill.setTextColor(cTextSecondary);
            tvAboutHooks.setText("Waiting for Spotify launch");
        }

        tvAboutTarget.setText(ConfigState.TARGET_PKG + " · " + displayVer.replaceAll("\\s*\\(\\d+\\)$", ""));

        int enabledCount = 0;
        if (cfg.filterAudioVideoAds) enabledCount++;
        if (cfg.autoSkipFailsafe) enabledCount++;
        if (cfg.filterSponsoredCards) enabledCount++;
        tvSummaryNote.setText(String.format(Locale.US,
                "%d of 3 core filters active. Native Esperanto, Cosmos router, PlayerState rules, and RecyclerView banner collapsing sync live on change.",
                enabledCount));
    }

    private void refreshSwitchesUi() {
        updatingUi = true;
        try {
            swMasterEnabled.setChecked(cfg.masterEnabled);
            swFilterAudioVideo.setChecked(cfg.filterAudioVideoAds);
            swAutoSkip.setChecked(cfg.autoSkipFailsafe);
            swFilterSponsored.setChecked(cfg.filterSponsoredCards);
            swVerboseLog.setChecked(cfg.verboseHookLog);
        } finally {
            updatingUi = false;
        }
    }

    private void refreshThemeChips() {
        for (int i = 0; i < 3; i++) {
            boolean active = (themeMode == i);
            themeChips[i].setBackground(active ? roundedBg(cCard, 10, cCardBorder) : null);
            themeChips[i].setTextColor(active ? cTextPrimary : cTextSecondary);
        }
    }

    private void refreshLogFilterChips() {
        final String[] tags = new String[]{"", "AVFilter", "CardFilter", "Sync"};
        for (int i = 0; i < 4; i++) {
            boolean active = tags[i].equals(logTagFilter);
            logFilterChips[i].setBackground(roundedBg(active ? cAccentSoft : cCard, 999, active ? 0 : cCardBorder));
            logFilterChips[i].setTextColor(active ? cAccentSoftText : cTextSecondary);
        }
    }

    private void refreshLogsOnly(boolean forceScroll) {
        Cursor c = null;
        try {
            c = getContentResolver().query(BridgeProvider.URI_LOGS, null, null, null, null);
            int totalCount = c != null ? c.getCount() : 0;
            tvActivityCount.setText(totalCount + " stored events");
            String formatted = BridgeProvider.formatLogsForDisplay(c, logTagFilter);
            String targetText = formatted.isEmpty()
                    ? "No matching events yet.\nLaunch Spotify or toggle verbose logging in Filters."
                    : formatted;
            if (!targetText.equals(lastRenderedLogs)) {
                lastRenderedLogs = targetText;
                tvLogOutput.setText(targetText);
                if (!formatted.isEmpty() || forceScroll) {
                    logScrollView.post(() -> logScrollView.fullScroll(View.FOCUS_DOWN));
                }
            }
        } catch (Throwable t) {
            tvLogOutput.setText("Unable to load activity: " + t.getMessage());
        } finally {
            if (c != null) c.close();
        }
    }

    private void copyLogsToClipboard() {
        CharSequence text = tvLogOutput.getText();
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null && text != null) {
            cm.setPrimaryClip(ClipData.newPlainText("SpotiPureLogs", text));
            Toast.makeText(this, "Logs copied", Toast.LENGTH_SHORT).show();
        }
    }

    private void clearLogs() {
        try {
            getContentResolver().delete(BridgeProvider.URI_LOGS, null, null);
        } catch (Throwable ignored) {
            BridgeProvider.clearLogs(this);
        }
        lastRenderedLogs = null;
        refreshLogsOnly(false);
        Toast.makeText(this, "Logs cleared", Toast.LENGTH_SHORT).show();
    }

    private void launchTargetApp() {
        try {
            Intent launch = getPackageManager().getLaunchIntentForPackage(ConfigState.TARGET_PKG);
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(launch);
            } else {
                Toast.makeText(this, "Spotify is not installed", Toast.LENGTH_SHORT).show();
            }
        } catch (Throwable t) {
            Toast.makeText(this, "Unable to open Spotify", Toast.LENGTH_SHORT).show();
        }
    }

    private void openTargetAppInfo() {
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            i.setData(Uri.fromParts("package", ConfigState.TARGET_PKG, null));
            startActivity(i);
        } catch (Throwable t) {
            Toast.makeText(this, "Unable to open App Info", Toast.LENGTH_SHORT).show();
        }
    }

    private void openUrl(String url) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            startActivity(i);
        } catch (Throwable t) {
            Toast.makeText(this, url, Toast.LENGTH_SHORT).show();
        }
    }

    private String resolveTargetVersion() {
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(ConfigState.TARGET_PKG, 0);
            return pi.versionName;
        } catch (PackageManager.NameNotFoundException e) {
            return "not installed";
        } catch (Throwable t) {
            return "unknown";
        }
    }

    // ==================== UI PRIMITIVES ====================

    private ScrollView makeScrollPage() {
        ScrollView sv = new ScrollView(this);
        sv.setVerticalScrollBarEnabled(false);
        sv.setClipToPadding(false);
        return sv;
    }

    private LinearLayout makeScrollColumn(ScrollView sv) {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(20), dp(4), dp(20), dp(18));
        sv.addView(col);
        return col;
    }

    private LinearLayout makeCard(LinearLayout parent, int radiusDp) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(roundedBg(cCard, radiusDp, cCardBorder));
        card.setPadding(dp(18), dp(16), dp(18), dp(16));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(14);
        card.setLayoutParams(lp);
        parent.addView(card);
        return card;
    }

    private TextView addStatTile(LinearLayout row, String label, boolean rightMargin) {
        LinearLayout tile = new LinearLayout(this);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setBackground(roundedBg(cInsetTile, 14, 0));
        tile.setPadding(dp(14), dp(12), dp(14), dp(12));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        if (rightMargin) lp.rightMargin = dp(10);
        tile.setLayoutParams(lp);

        TextView val = new TextView(this);
        val.setText("0");
        val.setTextColor(cTextPrimary);
        val.setTextSize(24f);
        val.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        tile.addView(val);

        TextView cap = new TextView(this);
        cap.setText(label);
        cap.setTextColor(cTextSecondary);
        cap.setTextSize(12f);
        cap.setPadding(0, dp(2), 0, 0);
        tile.addView(cap);

        row.addView(tile);
        return val;
    }

    private TextView addInfoRow(LinearLayout parent, String label, String value, boolean divider, View.OnClickListener click) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(10), 0, dp(10));

        TextView tvLabel = new TextView(this);
        tvLabel.setText(label);
        tvLabel.setTextColor(cTextSecondary);
        tvLabel.setTextSize(13f);
        tvLabel.setSingleLine(true);
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        llp.rightMargin = dp(12);
        tvLabel.setLayoutParams(llp);
        row.addView(tvLabel);

        TextView tvVal = new TextView(this);
        tvVal.setText(value);
        tvVal.setTextColor(click != null ? cAccent : cTextPrimary);
        tvVal.setTextSize(13f);
        tvVal.setSingleLine(true);
        tvVal.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        tvVal.setGravity(Gravity.END);
        tvVal.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        tvVal.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(tvVal);

        if (click != null) {
            applyPressFeedback(row, true);
            row.setOnClickListener(click);
        }
        parent.addView(row);
        if (divider) {
            addDivider(parent);
        }
        return tvVal;
    }

    private void addSectionLabel(LinearLayout parent, String text) {
        TextView lbl = new TextView(this);
        lbl.setText(text);
        lbl.setTextColor(cTextMuted);
        lbl.setTextSize(11.5f);
        lbl.setLetterSpacing(0.08f);
        lbl.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        lbl.setPadding(dp(4), dp(2), 0, dp(8));
        parent.addView(lbl);
    }

    private TextView makePillButton(String label, int bgColor, int fgColor, int borderColor, View.OnClickListener listener) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(fgColor);
        tv.setTextSize(12.5f);
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        tv.setSingleLine(true);
        tv.setGravity(Gravity.CENTER);
        tv.setBackground(rippleBg(roundedBg(bgColor, 999, borderColor)));
        applyPressFeedback(tv, false);
        tv.setOnClickListener(listener);
        return tv;
    }

    private TextView makeInlineAction(String label, int fgColor, View.OnClickListener listener) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(fgColor);
        tv.setTextSize(12.5f);
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        tv.setPadding(dp(11), dp(6), dp(11), dp(6));
        tv.setBackground(rippleBg(roundedBg(Color.TRANSPARENT, 999, 0)));
        applyPressFeedback(tv, false);
        tv.setOnClickListener(listener);
        return tv;
    }

    private void addDivider(LinearLayout parent) {
        View div = new View(this);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 1);
        dlp.topMargin = dp(4);
        dlp.bottomMargin = dp(4);
        div.setLayoutParams(dlp);
        div.setBackgroundColor(cCardBorder);
        parent.addView(div);
    }

    private ToggleSwitch addSwitchRow(
            LinearLayout parent,
            String title,
            String subtitle,
            boolean initialChecked,
            java.util.function.Consumer<Boolean> onToggle,
            boolean addBottomDivider) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(8), 0, dp(8));

        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.rightMargin = dp(14);
        textCol.setLayoutParams(tlp);

        TextView tvTitle = new TextView(this);
        tvTitle.setText(title);
        tvTitle.setTextColor(cTextPrimary);
        tvTitle.setTextSize(14.5f);
        tvTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        textCol.addView(tvTitle);

        TextView tvSub = new TextView(this);
        tvSub.setText(subtitle);
        tvSub.setTextColor(cTextSecondary);
        tvSub.setTextSize(12f);
        tvSub.setPadding(0, dp(2), 0, 0);
        textCol.addView(tvSub);

        row.addView(textCol);

        ToggleSwitch sw = new ToggleSwitch(this);
        sw.setChecked(initialChecked);
        sw.setOnCheckedChangeListener(isChecked -> {
            if (!updatingUi) {
                onToggle.accept(isChecked);
            }
        });
        row.addView(sw);
        row.setOnClickListener(v -> sw.toggle());
        parent.addView(row);

        if (addBottomDivider) {
            addDivider(parent);
        }
        return sw;
    }

    private Drawable rippleBg(Drawable content) {
        int rippleColor = isDarkTheme
                ? Color.argb(46, 255, 255, 255)
                : Color.argb(30, 0, 0, 0);
        return new RippleDrawable(ColorStateList.valueOf(rippleColor), content, null);
    }

    private void applyPressFeedback(View v, boolean wrapRipple) {
        if (wrapRipple && v.getBackground() != null && !(v.getBackground() instanceof RippleDrawable)) {
            v.setBackground(rippleBg(v.getBackground()));
        }
        v.setOnTouchListener((view, event) -> {
            int act = event.getActionMasked();
            if (act == MotionEvent.ACTION_DOWN) {
                view.animate().scaleX(0.94f).scaleY(0.94f).setDuration(75)
                        .setInterpolator(new DecelerateInterpolator()).start();
            } else if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
                view.animate().scaleX(1f).scaleY(1f).setDuration(170)
                        .setInterpolator(new OvershootInterpolator(1.6f)).start();
            }
            return false;
        });
    }

    private GradientDrawable roundedBg(int fillColor, int radiusDp, int strokeColor) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(fillColor);
        gd.setCornerRadius(dp(radiusDp));
        if (strokeColor != 0) {
            gd.setStroke(Math.max(1, dp(1)), strokeColor);
        }
        return gd;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    // ==================== CUSTOM VECTOR WIDGETS ====================

    private class ThemeIconButton extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path moonPath = new Path();

        ThemeIconButton(Context ctx) {
            super(ctx);
            setClickable(true);
            setFocusable(true);
            setBackground(roundedBg(cCard, 999, cCardBorder));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float cx = getWidth() * 0.5f;
            float cy = getHeight() * 0.5f;
            float d = getResources().getDisplayMetrics().density;
            paint.setColor(cTextPrimary);

            if (isDarkTheme) {
                // Crisp sun icon indicating switch to light mode
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(1.6f * d);
                paint.setStrokeCap(Paint.Cap.ROUND);
                canvas.drawCircle(cx, cy, 4.2f * d, paint);
                for (int i = 0; i < 8; i++) {
                    double a = i * Math.PI / 4.0;
                    float r1 = 6.6f * d;
                    float r2 = 8.4f * d;
                    canvas.drawLine(
                            (float) (cx + Math.cos(a) * r1),
                            (float) (cy + Math.sin(a) * r1),
                            (float) (cx + Math.cos(a) * r2),
                            (float) (cy + Math.sin(a) * r2),
                            paint);
                }
            } else {
                // Crisp filled crescent moon icon using geometric arc difference
                paint.setStyle(Paint.Style.FILL);
                Path outer = new Path();
                float r = 7.4f * d;
                outer.addCircle(cx, cy, r, Path.Direction.CW);
                Path cut = new Path();
                cut.addCircle(cx + 3.8f * d, cy - 2.8f * d, r * 0.85f, Path.Direction.CW);
                outer.op(cut, Path.Op.DIFFERENCE);
                canvas.drawPath(outer, paint);
            }
        }
    }

    private class NavTabItem extends LinearLayout {
        private final NavGlyph glyph;
        private final TextView label;
        private final LinearLayout pill;

        NavTabItem(Context ctx, int tabIndex, String title) {
            super(ctx);
            setOrientation(VERTICAL);
            setGravity(Gravity.CENTER);
            setPadding(0, dp(4), 0, dp(4));

            pill = new LinearLayout(ctx);
            pill.setGravity(Gravity.CENTER);
            pill.setPadding(dp(16), dp(5), dp(16), dp(5));

            glyph = new NavGlyph(ctx, tabIndex);
            pill.addView(glyph, new LinearLayout.LayoutParams(dp(20), dp(20)));
            addView(pill, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            label = new TextView(ctx);
            label.setText(title);
            label.setTextSize(11f);
            label.setGravity(Gravity.CENTER);
            label.setPadding(0, dp(3), 0, 0);
            addView(label);
        }

        void setSelectedTab(boolean selected) {
            pill.setBackground(selected ? roundedBg(cAccentSoft, 999, 0) : null);
            glyph.setActive(selected);
            label.setTextColor(selected ? cAccentSoftText : cTextSecondary);
            label.setTypeface(Typeface.create("sans-serif-medium", selected ? Typeface.BOLD : Typeface.NORMAL));
        }
    }

    private class NavGlyph extends View {
        private final int tabIndex;
        private boolean active = false;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();

        NavGlyph(Context ctx, int tabIndex) {
            super(ctx);
            this.tabIndex = tabIndex;
        }

        void setActive(boolean value) {
            if (active != value) {
                active = value;
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            float d = getResources().getDisplayMetrics().density;
            paint.setColor(active ? cAccentSoftText : cTextSecondary);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1.8f * d);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            path.reset();

            if (tabIndex == TAB_HOME) {
                // Minimal home outline
                path.moveTo(w * 0.16f, h * 0.48f);
                path.lineTo(w * 0.50f, h * 0.18f);
                path.lineTo(w * 0.84f, h * 0.48f);
                path.lineTo(w * 0.84f, h * 0.84f);
                path.lineTo(w * 0.16f, h * 0.84f);
                path.close();
                canvas.drawPath(path, paint);
            } else if (tabIndex == TAB_FILTERS) {
                // Horizontal sliders
                canvas.drawLine(w * 0.16f, h * 0.30f, w * 0.84f, h * 0.30f, paint);
                canvas.drawLine(w * 0.16f, h * 0.70f, w * 0.84f, h * 0.70f, paint);
                paint.setStyle(Paint.Style.FILL);
                canvas.drawCircle(w * 0.65f, h * 0.30f, 2.5f * d, paint);
                canvas.drawCircle(w * 0.35f, h * 0.70f, 2.5f * d, paint);
            } else if (tabIndex == TAB_LOGS) {
                // Clean activity list lines
                canvas.drawLine(w * 0.18f, h * 0.28f, w * 0.82f, h * 0.28f, paint);
                canvas.drawLine(w * 0.18f, h * 0.50f, w * 0.82f, h * 0.50f, paint);
                canvas.drawLine(w * 0.18f, h * 0.72f, w * 0.62f, h * 0.72f, paint);
            } else {
                // Clean circle-i About icon
                canvas.drawCircle(w * 0.5f, h * 0.5f, w * 0.36f, paint);
                canvas.drawLine(w * 0.5f, h * 0.47f, w * 0.5f, h * 0.68f, paint);
                paint.setStyle(Paint.Style.FILL);
                canvas.drawCircle(w * 0.5f, h * 0.34f, 1.1f * d, paint);
            }
        }
    }

    private class ToggleSwitch extends View {
        private boolean checked = false;
        private float progress = 0f;
        private ValueAnimator anim;
        private java.util.function.Consumer<Boolean> listener;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF trackRect = new RectF();
        private final ArgbEvaluator argb = new ArgbEvaluator();

        ToggleSwitch(Context ctx) {
            super(ctx);
            setClickable(true);
            setFocusable(true);
            setOnClickListener(v -> toggle());
        }

        void setChecked(boolean value) {
            if (checked != value) {
                checked = value;
                progress = checked ? 1f : 0f;
                invalidate();
            }
        }

        void setOnCheckedChangeListener(java.util.function.Consumer<Boolean> l) {
            listener = l;
        }

        void toggle() {
            checked = !checked;
            if (anim != null) anim.cancel();
            anim = ValueAnimator.ofFloat(progress, checked ? 1f : 0f);
            anim.setDuration(180);
            anim.setInterpolator(new DecelerateInterpolator());
            anim.addUpdateListener(a -> {
                progress = (Float) a.getAnimatedValue();
                invalidate();
            });
            anim.start();
            if (listener != null) {
                listener.accept(checked);
            }
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            setMeasuredDimension(MainActivity.this.dp(50), MainActivity.this.dp(30));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            float stroke = dpf(1.3f);
            float halfStroke = stroke * 0.5f;
            trackRect.set(halfStroke, halfStroke, w - halfStroke, h - halfStroke);
            float r = h * 0.5f;

            paint.setStyle(Paint.Style.FILL);
            paint.setColor((Integer) argb.evaluate(progress, cTrackOff, cAccent));
            canvas.drawRoundRect(trackRect, r, r, paint);

            if (progress < 0.99f) {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(stroke);
                int borderColor = Color.argb(
                        Math.round(Color.alpha(cTrackOffBorder) * (1f - progress)),
                        Color.red(cTrackOffBorder),
                        Color.green(cTrackOffBorder),
                        Color.blue(cTrackOffBorder));
                paint.setColor(borderColor);
                canvas.drawRoundRect(trackRect, r, r, paint);
            }

            paint.setStyle(Paint.Style.FILL);
            paint.setColor((Integer) argb.evaluate(progress, cThumbOff, cOnAccent));
            float thumbR = h * (0.27f + (0.09f * progress));
            float minX = h * 0.5f;
            float maxX = w - h * 0.5f;
            float cx = minX + (maxX - minX) * progress;
            canvas.drawCircle(cx, h * 0.5f, thumbR, paint);
        }

        private float dpf(float v) {
            return v * getResources().getDisplayMetrics().density;
        }
    }
}
