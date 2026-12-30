package com.mehdreaming.spotipure;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.UriMatcher;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Local ContentProvider bridge exposing runtime config (/config), live hook telemetry (/status),
 * and a ring-buffered diagnostic log store (/logs) at content://com.mehdreaming.spotipure.bridge.
 */
public final class BridgeProvider extends ContentProvider {
    public static final String AUTHORITY = "com.mehdreaming.spotipure.bridge";
    public static final Uri URI_CONFIG = Uri.parse("content://" + AUTHORITY + "/config");
    public static final Uri URI_STATUS = Uri.parse("content://" + AUTHORITY + "/status");
    public static final Uri URI_LOGS = Uri.parse("content://" + AUTHORITY + "/logs");

    public static final String STATUS_PREF = "spotipure_status";
    public static final String LOG_PREF = "spotipure_logs";
    private static final String KEY_LOG_ENTRIES = "entries";
    private static final int MAX_LOG_ENTRIES = 200;
    private static final Object LOG_LOCK = new Object();

    private static final int CODE_CONFIG = 1;
    private static final int CODE_STATUS = 2;
    private static final int CODE_LOGS = 3;

    private static final UriMatcher MATCHER = new UriMatcher(UriMatcher.NO_MATCH);
    static {
        MATCHER.addURI(AUTHORITY, "config", CODE_CONFIG);
        MATCHER.addURI(AUTHORITY, "status", CODE_STATUS);
        MATCHER.addURI(AUTHORITY, "logs", CODE_LOGS);
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    private int matchUri(Uri uri) {
        if (uri == null) return CODE_STATUS;
        int m = MATCHER.match(uri);
        if (m != UriMatcher.NO_MATCH) return m;
        String path = uri.getPath();
        if (path != null) {
            if (path.endsWith("/config") || "config".equals(path)) return CODE_CONFIG;
            if (path.endsWith("/logs") || "logs".equals(path)) return CODE_LOGS;
        }
        return CODE_STATUS;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        Context ctx = getContext();
        int code = matchUri(uri);
        if (code == CODE_CONFIG) {
            MatrixCursor mc = new MatrixCursor(new String[]{
                    ConfigState.KEY_MASTER_ENABLED,
                    ConfigState.KEY_FILTER_AV_ADS,
                    ConfigState.KEY_AUTO_SKIP,
                    ConfigState.KEY_FILTER_SPONSORED,
                    ConfigState.KEY_VERBOSE_LOG,
                    ConfigState.KEY_UPDATED_AT
            });
            if (ctx != null) {
                ConfigState cfg = ConfigState.load(ctx);
                mc.addRow(new Object[]{
                        cfg.masterEnabled ? 1 : 0,
                        cfg.filterAudioVideoAds ? 1 : 0,
                        cfg.autoSkipFailsafe ? 1 : 0,
                        cfg.filterSponsoredCards ? 1 : 0,
                        cfg.verboseHookLog ? 1 : 0,
                        cfg.updatedAt
                });
            }
            return mc;
        }

        if (code == CODE_LOGS) {
            MatrixCursor mc = new MatrixCursor(new String[]{"id", "ts", "level", "tag", "message"});
            if (ctx != null) {
                JSONArray arr = readLogArray(ctx);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject obj = arr.optJSONObject(i);
                    if (obj == null) continue;
                    mc.addRow(new Object[]{
                            i,
                            obj.optLong("ts", 0L),
                            obj.optString("level", "I"),
                            obj.optString("tag", "Hook"),
                            obj.optString("message", "")
                    });
                }
            }
            return mc;
        }

        MatrixCursor mc = new MatrixCursor(new String[]{
                "hookLoaded", "targetVersion", "targetPid", "hookCount",
                "blockedAudioVideo", "blockedSponsored", "hookedTargets", "updatedAt"
        });
        if (ctx != null) {
            SharedPreferences sp = ctx.getSharedPreferences(STATUS_PREF, Context.MODE_PRIVATE);
            mc.addRow(new Object[]{
                    sp.getBoolean("hookLoaded", false) ? 1 : 0,
                    sp.getString("targetVersion", ""),
                    sp.getInt("targetPid", 0),
                    sp.getInt("hookCount", 0),
                    sp.getLong("blockedAudioVideo", 0L),
                    sp.getLong("blockedSponsored", 0L),
                    sp.getString("hookedTargets", ""),
                    sp.getLong("updatedAt", 0L)
            });
        }
        return mc;
    }

    @Override
    public String getType(Uri uri) {
        int code = matchUri(uri);
        if (code == CODE_CONFIG) return "vnd.android.cursor.item/vnd.mehdreaming.spotipure.config";
        if (code == CODE_LOGS) return "vnd.android.cursor.dir/vnd.mehdreaming.spotipure.logs";
        return "vnd.android.cursor.item/vnd.mehdreaming.spotipure.status";
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        if (applyWrite(uri, values) > 0 && uri != null) {
            return Uri.withAppendedPath(uri, "1");
        }
        return null;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return applyWrite(uri, values);
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        Context ctx = getContext();
        if (ctx == null) return 0;
        if (matchUri(uri) == CODE_LOGS) {
            clearLogs(ctx);
            return 1;
        }
        return 0;
    }

    private int applyWrite(Uri uri, ContentValues values) {
        Context ctx = getContext();
        if (ctx == null || values == null) return 0;
        int code = matchUri(uri);

        if (code == CODE_CONFIG) {
            ConfigState cfg = ConfigState.load(ctx);
            cfg.masterEnabled = readBool(values, ConfigState.KEY_MASTER_ENABLED, cfg.masterEnabled);
            cfg.filterAudioVideoAds = readBool(values, ConfigState.KEY_FILTER_AV_ADS, cfg.filterAudioVideoAds);
            cfg.autoSkipFailsafe = readBool(values, ConfigState.KEY_AUTO_SKIP, cfg.autoSkipFailsafe);
            cfg.filterSponsoredCards = readBool(values, ConfigState.KEY_FILTER_SPONSORED, cfg.filterSponsoredCards);
            cfg.verboseHookLog = readBool(values, ConfigState.KEY_VERBOSE_LOG, cfg.verboseHookLog);
            cfg.saveAndBroadcast(ctx);
            return 1;
        }

        if (code == CODE_LOGS) {
            String level = values.containsKey("level") ? values.getAsString("level") : "I";
            String tag = values.containsKey("tag") ? values.getAsString("tag") : "Hook";
            String msg = values.containsKey("message") ? values.getAsString("message") : "";
            long ts = values.containsKey("ts") ? readLong(values, "ts", System.currentTimeMillis()) : System.currentTimeMillis();
            if (msg != null && !msg.isEmpty()) {
                appendLog(ctx, ts, level, tag, msg);
                return 1;
            }
            return 0;
        }

        SharedPreferences sp = ctx.getSharedPreferences(STATUS_PREF, Context.MODE_PRIVATE);
        SharedPreferences.Editor ed = sp.edit();
        if (values.containsKey("hookLoaded")) ed.putBoolean("hookLoaded", readBool(values, "hookLoaded", true));
        if (values.containsKey("targetVersion")) ed.putString("targetVersion", safeStr(values.getAsString("targetVersion")));
        if (values.containsKey("targetPid")) ed.putInt("targetPid", readInt(values, "targetPid", 0));
        if (values.containsKey("hookCount")) ed.putInt("hookCount", readInt(values, "hookCount", 0));
        if (values.containsKey("blockedAudioVideo")) ed.putLong("blockedAudioVideo", readLong(values, "blockedAudioVideo", 0L));
        if (values.containsKey("blockedSponsored")) ed.putLong("blockedSponsored", readLong(values, "blockedSponsored", 0L));
        if (values.containsKey("hookedTargets")) ed.putString("hookedTargets", safeStr(values.getAsString("hookedTargets")));
        long ts = values.containsKey("updatedAt") ? readLong(values, "updatedAt", System.currentTimeMillis()) : System.currentTimeMillis();
        ed.putLong("updatedAt", ts);
        ed.commit();
        try {
            ctx.getContentResolver().notifyChange(URI_STATUS, null);
        } catch (Throwable ignored) {
        }
        return 1;
    }

    public static void appendLog(Context ctx, long ts, String level, String tag, String message) {
        if (ctx == null || message == null || message.isEmpty()) return;
        synchronized (LOG_LOCK) {
            try {
                JSONArray arr = readLogArray(ctx);
                JSONObject item = new JSONObject();
                item.put("ts", ts > 0L ? ts : System.currentTimeMillis());
                item.put("level", level != null && !level.isEmpty() ? level : "I");
                item.put("tag", tag != null && !tag.isEmpty() ? tag : "Hook");
                item.put("message", message);
                arr.put(item);

                if (arr.length() > MAX_LOG_ENTRIES) {
                    JSONArray trimmed = new JSONArray();
                    int start = arr.length() - MAX_LOG_ENTRIES;
                    for (int i = start; i < arr.length(); i++) {
                        trimmed.put(arr.get(i));
                    }
                    arr = trimmed;
                }

                SharedPreferences lp = ctx.getSharedPreferences(LOG_PREF, Context.MODE_PRIVATE);
                lp.edit().putString(KEY_LOG_ENTRIES, arr.toString()).commit();
                ctx.getContentResolver().notifyChange(URI_LOGS, null);
            } catch (Throwable ignored) {
            }
        }
    }

    public static void clearLogs(Context ctx) {
        if (ctx == null) return;
        synchronized (LOG_LOCK) {
            SharedPreferences lp = ctx.getSharedPreferences(LOG_PREF, Context.MODE_PRIVATE);
            lp.edit().putString(KEY_LOG_ENTRIES, "[]").commit();
            try {
                ctx.getContentResolver().notifyChange(URI_LOGS, null);
            } catch (Throwable ignored) {
            }
        }
    }

    public static JSONArray readLogArray(Context ctx) {
        synchronized (LOG_LOCK) {
            try {
                SharedPreferences lp = ctx.getSharedPreferences(LOG_PREF, Context.MODE_PRIVATE);
                String raw = lp.getString(KEY_LOG_ENTRIES, "[]");
                return new JSONArray(raw);
            } catch (Throwable t) {
                return new JSONArray();
            }
        }
    }

    public static String formatLogsForDisplay(Cursor c, String tagFilter) {
        if (c == null || c.getCount() == 0) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        SimpleDateFormat fmt = new SimpleDateFormat("HH:mm:ss", Locale.US);
        int iTs = c.getColumnIndex("ts");
        int iLevel = c.getColumnIndex("level");
        int iTag = c.getColumnIndex("tag");
        int iMsg = c.getColumnIndex("message");
        while (c.moveToNext()) {
            long ts = iTs >= 0 ? c.getLong(iTs) : 0L;
            String lvl = iLevel >= 0 ? c.getString(iLevel) : "I";
            String tag = iTag >= 0 ? c.getString(iTag) : "Hook";
            String msg = iMsg >= 0 ? c.getString(iMsg) : "";
            if (tagFilter != null && !tagFilter.isEmpty() && !tagFilter.equalsIgnoreCase(tag)) {
                continue;
            }
            sb.append(fmt.format(new Date(ts)))
              .append(" [").append(tag).append('/').append(lvl).append("] ")
              .append(msg).append('\n');
        }
        return sb.toString().trim();
    }

    private static String safeStr(String s) {
        return s != null ? s : "";
    }

    private static boolean readBool(ContentValues cv, String key, boolean fallback) {
        if (!cv.containsKey(key)) return fallback;
        Object v = cv.get(key);
        if (v instanceof Boolean) return (Boolean) v;
        if (v instanceof Number) return ((Number) v).intValue() != 0;
        if (v instanceof String) {
            String s = ((String) v).trim();
            if ("true".equalsIgnoreCase(s) || "1".equals(s)) return true;
            if ("false".equalsIgnoreCase(s) || "0".equals(s)) return false;
        }
        return fallback;
    }

    private static int readInt(ContentValues cv, String key, int fallback) {
        if (!cv.containsKey(key)) return fallback;
        Object v = cv.get(key);
        if (v instanceof Number) return ((Number) v).intValue();
        if (v instanceof String) {
            try { return Integer.parseInt(((String) v).trim()); } catch (NumberFormatException ignored) {}
        }
        return fallback;
    }

    private static long readLong(ContentValues cv, String key, long fallback) {
        if (!cv.containsKey(key)) return fallback;
        Object v = cv.get(key);
        if (v instanceof Number) return ((Number) v).longValue();
        if (v instanceof String) {
            try { return Long.parseLong(((String) v).trim()); } catch (NumberFormatException ignored) {}
        }
        return fallback;
    }
}
