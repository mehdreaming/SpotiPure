package com.mehdreaming.spotipure;

import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.os.Bundle;

public final class ConfigState {
    public static final String MODULE_PKG = "com.mehdreaming.spotipure";
    public static final String TARGET_PKG = "com.spotify.music";
    public static final String PREF_NAME = "spotipure_prefs";
    public static final String UI_PREF_NAME = "spotipure_ui";

    public static final String ACTION_CONFIG_UPDATE = "com.mehdreaming.spotipure.CONFIG_UPDATE";
    public static final String ACTION_REQUEST_SYNC = "com.mehdreaming.spotipure.REQUEST_SYNC";
    public static final String ACTION_STATUS_UPDATE = "com.mehdreaming.spotipure.STATUS_UPDATE";
    public static final String ACTION_LOG_EVENT = "com.mehdreaming.spotipure.LOG_EVENT";

    public static final String KEY_MASTER_ENABLED = "masterEnabled";
    public static final String KEY_FILTER_AV_ADS = "filterAudioVideoAds";
    public static final String KEY_AUTO_SKIP = "autoSkipFailsafe";
    public static final String KEY_FILTER_SPONSORED = "filterSponsoredCards";
    public static final String KEY_VERBOSE_LOG = "verboseHookLog";
    public static final String KEY_UPDATED_AT = "updatedAt";
    public static final String KEY_THEME_MODE = "themeMode"; // 0=System, 1=Light, 2=Dark

    public static final int THEME_SYSTEM = 0;
    public static final int THEME_LIGHT = 1;
    public static final int THEME_DARK = 2;

    public boolean masterEnabled = true;
    public boolean filterAudioVideoAds = true;
    public boolean autoSkipFailsafe = true;
    public boolean filterSponsoredCards = true;
    public boolean verboseHookLog = false;
    public long updatedAt = 0L;

    public static ConfigState load(Context ctx) {
        return loadFromPrefs(getPrefs(ctx));
    }

    public static ConfigState loadFromPrefs(SharedPreferences prefs) {
        ConfigState s = new ConfigState();
        if (prefs == null) return s;
        s.masterEnabled = prefs.getBoolean(KEY_MASTER_ENABLED, true);
        s.filterAudioVideoAds = prefs.getBoolean(KEY_FILTER_AV_ADS, true);
        s.autoSkipFailsafe = prefs.getBoolean(KEY_AUTO_SKIP, true);
        s.filterSponsoredCards = prefs.getBoolean(KEY_FILTER_SPONSORED, true);
        s.verboseHookLog = prefs.getBoolean(KEY_VERBOSE_LOG, false);
        s.updatedAt = prefs.getLong(KEY_UPDATED_AT, 0L);
        return s;
    }

    public static ConfigState fromCursor(Cursor c) {
        ConfigState s = new ConfigState();
        if (c == null || !c.moveToFirst()) return s;
        int iMaster = c.getColumnIndex(KEY_MASTER_ENABLED);
        int iAv = c.getColumnIndex(KEY_FILTER_AV_ADS);
        int iSkip = c.getColumnIndex(KEY_AUTO_SKIP);
        int iSp = c.getColumnIndex(KEY_FILTER_SPONSORED);
        int iVerb = c.getColumnIndex(KEY_VERBOSE_LOG);
        int iTs = c.getColumnIndex(KEY_UPDATED_AT);
        if (iMaster >= 0) s.masterEnabled = c.getInt(iMaster) != 0;
        if (iAv >= 0) s.filterAudioVideoAds = c.getInt(iAv) != 0;
        if (iSkip >= 0) s.autoSkipFailsafe = c.getInt(iSkip) != 0;
        if (iSp >= 0) s.filterSponsoredCards = c.getInt(iSp) != 0;
        if (iVerb >= 0) s.verboseHookLog = c.getInt(iVerb) != 0;
        if (iTs >= 0) s.updatedAt = c.getLong(iTs);
        return s;
    }

    public ContentValues toContentValues() {
        ContentValues cv = new ContentValues();
        cv.put(KEY_MASTER_ENABLED, masterEnabled ? 1 : 0);
        cv.put(KEY_FILTER_AV_ADS, filterAudioVideoAds ? 1 : 0);
        cv.put(KEY_AUTO_SKIP, autoSkipFailsafe ? 1 : 0);
        cv.put(KEY_FILTER_SPONSORED, filterSponsoredCards ? 1 : 0);
        cv.put(KEY_VERBOSE_LOG, verboseHookLog ? 1 : 0);
        cv.put(KEY_UPDATED_AT, updatedAt > 0L ? updatedAt : System.currentTimeMillis());
        return cv;
    }

    public void saveAndBroadcast(Context ctx) {
        updatedAt = System.currentTimeMillis();
        SharedPreferences prefs = getPrefs(ctx);
        prefs.edit()
                .putBoolean(KEY_MASTER_ENABLED, masterEnabled)
                .putBoolean(KEY_FILTER_AV_ADS, filterAudioVideoAds)
                .putBoolean(KEY_AUTO_SKIP, autoSkipFailsafe)
                .putBoolean(KEY_FILTER_SPONSORED, filterSponsoredCards)
                .putBoolean(KEY_VERBOSE_LOG, verboseHookLog)
                .putLong(KEY_UPDATED_AT, updatedAt)
                .commit();
        try {
            ctx.getContentResolver().notifyChange(BridgeProvider.URI_CONFIG, null);
        } catch (Throwable ignored) {
        }
        pushBroadcast(ctx);
    }

    public void pushBroadcast(Context ctx) {
        Intent i = new Intent(ACTION_CONFIG_UPDATE);
        i.setPackage(TARGET_PKG);
        i.addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
        i.putExtra(KEY_MASTER_ENABLED, masterEnabled);
        i.putExtra(KEY_FILTER_AV_ADS, filterAudioVideoAds);
        i.putExtra(KEY_AUTO_SKIP, autoSkipFailsafe);
        i.putExtra(KEY_FILTER_SPONSORED, filterSponsoredCards);
        i.putExtra(KEY_VERBOSE_LOG, verboseHookLog);
        i.putExtra(KEY_UPDATED_AT, updatedAt);
        try {
            ctx.sendBroadcast(i);
        } catch (Throwable ignored) {
        }
    }

    public static ConfigState fromIntent(Intent i, ConfigState fallback) {
        ConfigState s = new ConfigState();
        Bundle extras = i != null ? i.getExtras() : null;
        s.masterEnabled = readBoolExtra(extras, KEY_MASTER_ENABLED, fallback.masterEnabled);
        s.filterAudioVideoAds = readBoolExtra(extras, KEY_FILTER_AV_ADS, fallback.filterAudioVideoAds);
        s.autoSkipFailsafe = readBoolExtra(extras, KEY_AUTO_SKIP, fallback.autoSkipFailsafe);
        s.filterSponsoredCards = readBoolExtra(extras, KEY_FILTER_SPONSORED, fallback.filterSponsoredCards);
        s.verboseHookLog = readBoolExtra(extras, KEY_VERBOSE_LOG, fallback.verboseHookLog);
        s.updatedAt = readLongExtra(extras, KEY_UPDATED_AT, System.currentTimeMillis());
        return s;
    }

    public static int loadThemeMode(Context ctx) {
        if (ctx == null) return THEME_SYSTEM;
        return ctx.getSharedPreferences(UI_PREF_NAME, Context.MODE_PRIVATE)
                .getInt(KEY_THEME_MODE, THEME_SYSTEM);
    }

    public static void saveThemeMode(Context ctx, int mode) {
        if (ctx == null) return;
        ctx.getSharedPreferences(UI_PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_THEME_MODE, mode)
                .apply();
    }

    public static boolean readBoolExtra(Bundle b, String key, boolean fallback) {
        if (b == null || !b.containsKey(key)) return fallback;
        Object v = b.get(key);
        if (v instanceof Boolean) return (Boolean) v;
        if (v instanceof Number) return ((Number) v).intValue() != 0;
        if (v instanceof String) {
            String sv = ((String) v).trim();
            if ("true".equalsIgnoreCase(sv) || "1".equals(sv)) return true;
            if ("false".equalsIgnoreCase(sv) || "0".equals(sv)) return false;
        }
        return fallback;
    }

    public static long readLongExtra(Bundle b, String key, long fallback) {
        if (b == null || !b.containsKey(key)) return fallback;
        Object v = b.get(key);
        if (v instanceof Number) return ((Number) v).longValue();
        if (v instanceof String) {
            try {
                return Long.parseLong(((String) v).trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return fallback;
    }

    @SuppressWarnings("deprecation")
    public static SharedPreferences getPrefs(Context ctx) {
        try {
            return ctx.getSharedPreferences(PREF_NAME, Context.MODE_WORLD_READABLE);
        } catch (SecurityException e) {
            return ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        }
    }
}
