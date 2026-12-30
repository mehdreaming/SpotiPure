package com.mehdreaming.spotipure;

import android.app.Activity;
import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInfo;
import android.database.Cursor;
import android.graphics.Rect;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.os.Build;
import android.os.Process;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import java.io.ByteArrayOutputStream;
import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XSharedPreferences;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Xposed/LSPosed/Vector module entry point for com.spotify.music (v9.2.10.3040 verified).
 * Intercepts Esperanto ad services, rewrites ProductState flags in-flight, hides sponsored
 * UI components, and reports telemetry + logs back to BridgeProvider.
 */
public class HookEntry implements IXposedHookLoadPackage {
    private static final String TAG = "SpotiPure";

    private static final String SVC_PRODUCT_STATE = "spotify.product_state.esperanto.proto.ProductState";
    private static final String SVC_CONTEXT_PLAYER = "spotify.player.esperanto.proto.ContextPlayer";
    private static final String PREFIX_ADS = "spotify.ads.esperanto.proto.";
    private static final String PREFIX_AD_DETECTION = "spotify.ad_detection.";

    private static volatile ConfigState state = new ConfigState();
    private static XSharedPreferences xPrefs = null;
    private static volatile Context appContext = null;
    private static volatile String targetVersion = "";

    private static final AtomicBoolean RECEIVER_REGISTERED = new AtomicBoolean(false);
    private static final AtomicInteger INSTALLED_HOOKS = new AtomicInteger(0);
    private static final AtomicLong BLOCKED_AUDIO_VIDEO = new AtomicLong(0L);
    private static final AtomicLong BLOCKED_SPONSORED = new AtomicLong(0L);
    private static final ExecutorService BRIDGE_EXEC = Executors.newSingleThreadExecutor();

    // Tracks callback/emitter instances to their Esperanto "service|method" identifier.
    private static final Map<Object, String> CALLBACK_ROUTES =
            Collections.synchronizedMap(new WeakHashMap<>());

    private static volatile Method mSingleJust = null;
    private static volatile Method mSingleSubscribe = null;
    private static volatile Method mSingleSubscribeBi = null;
    private static volatile Class<?> cRxBiConsumer = null;
    private static volatile Method mObsNever = null;
    private static volatile Method mObsEmpty = null;
    private static volatile Method mObsMap = null;
    private static volatile Class<?> cRxFunction = null;
    private static volatile Constructor<?> ctorCosmosResp = null;
    private static volatile Object cosmosUnresolvedLifetime = null;

    // Live ContextPlayer transport + audio ad mute/skip state
    private static volatile Object contextPlayerTransport = null;
    private static volatile Method mTransportCallSingle = null;
    private static volatile Class<?> cSeekToReq = null;
    private static final AtomicBoolean AD_MUTED_BY_US = new AtomicBoolean(false);
    private static volatile int savedMusicVolume = -1;
    private static volatile WeakReference<AudioTrack> lastAudioTrackRef = new WeakReference<>(null);
    private static final AtomicLong LAST_AD_SKIP_MS = new AtomicLong(0L);
    private static final AtomicBoolean PRODUCT_STATE_DIAG_LOGGED = new AtomicBoolean(false);
    private static volatile boolean bridgeProviderReachable = true;

    @Override
    public void handleLoadPackage(final XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        if (lpparam == null || !ConfigState.TARGET_PKG.equals(lpparam.packageName)) {
            return;
        }
        if (lpparam.processName != null && !ConfigState.TARGET_PKG.equals(lpparam.processName)) {
            return;
        }

        XposedBridge.log("[" + TAG + "] Attached to " + lpparam.packageName
                + " (pid=" + Process.myPid() + ")");
        reloadFromXPrefs();
        initRxReflection(lpparam.classLoader);
        hookApplicationLifecycle();
        installTargetHooks(lpparam.classLoader);
    }

    private static void initRxReflection(ClassLoader cl) {
        if (cl == null) return;
        try {
            Class<?> cSingle = XposedHelpers.findClassIfExists("io.reactivex.rxjava3.core.Single", cl);
            cRxBiConsumer = XposedHelpers.findClassIfExists("io.reactivex.rxjava3.functions.BiConsumer", cl);
            if (cSingle != null) {
                mSingleJust = cSingle.getMethod("just", Object.class);
                mSingleSubscribe = cSingle.getMethod("subscribe");
                if (cRxBiConsumer != null) {
                    mSingleSubscribeBi = cSingle.getMethod("subscribe", cRxBiConsumer);
                }
            }
            Class<?> cResp = XposedHelpers.findClassIfExists("com.spotify.cosmos.cosmos.Response", cl);
            if (cResp != null) {
                ctorCosmosResp = cResp.getConstructor(int.class, String.class, Map.class, byte[].class);
            }
            Class<?> cLifetime = XposedHelpers.findClassIfExists("com.spotify.cosmos.cosmos.Lifetime", cl);
            if (cLifetime != null) {
                cosmosUnresolvedLifetime = cLifetime.getField("UNRESOLVED").get(null);
            }
            Class<?> cTransport = XposedHelpers.findClassIfExists("com.spotify.esperanto.esperanto.Transport", cl);
            if (cTransport != null) {
                mTransportCallSingle = cTransport.getMethod("callSingle", String.class, String.class, byte[].class);
            }
            cSeekToReq = XposedHelpers.findClassIfExists(
                    "com.spotify.player.esperanto.proto.EsSeekTo$SeekToRequest", cl);
            Class<?> cObs = XposedHelpers.findClassIfExists("io.reactivex.rxjava3.core.Observable", cl);
            cRxFunction = XposedHelpers.findClassIfExists("io.reactivex.rxjava3.functions.Function", cl);
            if (cObs != null) {
                mObsNever = cObs.getMethod("never");
                mObsEmpty = cObs.getMethod("empty");
                if (cRxFunction != null) {
                    mObsMap = cObs.getMethod("map", cRxFunction);
                }
            }
        } catch (Throwable t) {
            XposedBridge.log("[" + TAG + "] Rx reflection init warning: " + t.getMessage());
        }
    }

    private static void reloadFromXPrefs() {
        try {
            if (xPrefs == null) {
                xPrefs = new XSharedPreferences(ConfigState.MODULE_PKG, ConfigState.PREF_NAME);
            } else {
                xPrefs.reload();
            }
            state = ConfigState.loadFromPrefs(xPrefs);
        } catch (Throwable t) {
            XposedBridge.log("[" + TAG + "] XSharedPreferences error: " + t.getMessage());
        }
    }

    private static void hookApplicationLifecycle() {
        XposedBridge.hookAllMethods(Application.class, "onCreate", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                Object thisObj = param.thisObject;
                if (!(thisObj instanceof Context)) return;
                appContext = ((Context) thisObj).getApplicationContext();
                if (appContext == null) appContext = (Context) thisObj;

                resolveTargetVersion(appContext);
                registerLiveConfigReceiver(appContext);
                syncConfigFromBridge(appContext);
                pushStatusAsync();
                emitLogAsync("I", "HookEntry",
                        "Attached to " + ConfigState.TARGET_PKG + " (" + targetVersion + "), hooks=" + INSTALLED_HOOKS.get());
            }
        });
    }

    private static void resolveTargetVersion(Context ctx) {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            targetVersion = pi.versionName + " (" + pi.getLongVersionCode() + ")";
        } catch (Throwable ignored) {
            targetVersion = "unknown";
        }
    }

    private static void registerLiveConfigReceiver(Context ctx) {
        if (!RECEIVER_REGISTERED.compareAndSet(false, true)) return;
        BroadcastReceiver rx = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent == null) return;
                String act = intent.getAction();
                if (ConfigState.ACTION_CONFIG_UPDATE.equals(act)) {
                    state = ConfigState.fromIntent(intent, state);
                    if (state.verboseHookLog) {
                        emitLogAsync("D", "Sync", "Live config updated: master=" + state.masterEnabled
                                + " av=" + state.filterAudioVideoAds
                                + " skip=" + state.autoSkipFailsafe
                                + " sp=" + state.filterSponsoredCards
                                + " verbose=" + state.verboseHookLog);
                    }
                    pushStatusAsync();
                } else if (ConfigState.ACTION_REQUEST_SYNC.equals(act)) {
                    pushStatusAsync();
                    if (state.verboseHookLog) {
                        emitLogAsync("D", "Sync", "Status sync requested (pid=" + Process.myPid() + ")");
                    }
                }
            }
        };
        IntentFilter filter = new IntentFilter(ConfigState.ACTION_CONFIG_UPDATE);
        filter.addAction(ConfigState.ACTION_REQUEST_SYNC);
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                ctx.registerReceiver(rx, filter, Context.RECEIVER_EXPORTED);
            } else {
                ctx.registerReceiver(rx, filter);
            }
        } catch (Throwable t) {
            XposedBridge.log("[" + TAG + "] Receiver register error: " + t.getMessage());
        }
    }

    private static void syncConfigFromBridge(final Context ctx) {
        BRIDGE_EXEC.execute(() -> {
            Cursor c = null;
            try {
                ContentResolver cr = ctx.getContentResolver();
                c = cr.query(BridgeProvider.URI_CONFIG, null, null, null, null);
                if (c != null && c.moveToFirst()) {
                    state = ConfigState.fromCursor(c);
                }
            } catch (Throwable ignored) {
            } finally {
                if (c != null) c.close();
            }
        });
    }

    private static void installTargetHooks(ClassLoader cl) {
        if (cl == null) return;
        int count = 0;
        count += installAudioVideoAdHooks(cl);
        count += installRemoteConfigHooks(cl);
        count += installSponsoredCardHooks(cl);
        INSTALLED_HOOKS.set(count);
        XposedBridge.log("[" + TAG + "] Installed " + count + " hook groups");
    }

    private static boolean isAdService(String service) {
        return service != null
                && (service.startsWith(PREFIX_ADS) || service.startsWith(PREFIX_AD_DETECTION));
    }

    private static boolean isProductStateService(String service) {
        return SVC_PRODUCT_STATE.equals(service);
    }

    // ==================== 1. ESPERANTO AD-SLOT & STREAM FILTER ====================

    private static int installAudioVideoAdHooks(final ClassLoader cl) {
        int hooked = 0;

        // 1a. CoroutineClientBase: callSingle / callSync
        Class<?> cCoroBase = XposedHelpers.findClassIfExists(
                "com.spotify.esperanto.esperanto.CoroutineClientBase", cl);
        if (cCoroBase != null) {
            XposedBridge.hookAllMethods(cCoroBase, "callSingle", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!state.masterEnabled || !state.filterAudioVideoAds) return;
                    if (param.args == null || param.args.length < 2) return;
                    String svc = asStr(param.args[0]);
                    String mtd = asStr(param.args[1]);
                    if (isAdService(svc)) {
                        recordAudioVideoFiltered("coroSingle " + svc + "." + mtd);
                        param.setResult(new byte[0]);
                    }
                }
            });
            XposedBridge.hookAllMethods(cCoroBase, "callSync", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!state.masterEnabled || !state.filterAudioVideoAds) return;
                    if (param.args == null || param.args.length < 2) return;
                    String svc = asStr(param.args[0]);
                    String mtd = asStr(param.args[1]);
                    if (isAdService(svc)) {
                        recordAudioVideoFiltered("coroSync " + svc + "." + mtd);
                        param.setResult(new byte[0]);
                    }
                }
            });
            hooked += 2;
        }

        // 1b. ClientBase: callSingle / callStream / callSync
        Class<?> cClientBase = XposedHelpers.findClassIfExists(
                "com.spotify.esperanto.esperanto.ClientBase", cl);
        if (cClientBase != null) {
            XposedBridge.hookAllMethods(cClientBase, "callSingle", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args != null && param.args.length >= 2) {
                        String svc = asStr(param.args[0]);
                        if (SVC_CONTEXT_PLAYER.equals(svc)) {
                            captureContextPlayerTransport(param.thisObject);
                        }
                    }
                    if (!state.masterEnabled || !state.filterAudioVideoAds) return;
                    if (param.args == null || param.args.length < 2) return;
                    String svc = asStr(param.args[0]);
                    String mtd = asStr(param.args[1]);
                    if (isAdService(svc) && mSingleJust != null) {
                        try {
                            Object emptySingle = mSingleJust.invoke(null, new byte[0]);
                            recordAudioVideoFiltered("rxSingle " + svc + "." + mtd);
                            param.setResult(emptySingle);
                        } catch (Throwable ignored) {
                        }
                    }
                }
            });
            XposedBridge.hookAllMethods(cClientBase, "callSync", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args != null && param.args.length >= 2) {
                        String svc = asStr(param.args[0]);
                        if (SVC_CONTEXT_PLAYER.equals(svc)) {
                            captureContextPlayerTransport(param.thisObject);
                        }
                    }
                    if (!state.masterEnabled || !state.filterAudioVideoAds) return;
                    if (param.args == null || param.args.length < 2) return;
                    String svc = asStr(param.args[0]);
                    String mtd = asStr(param.args[1]);
                    if (isAdService(svc)) {
                        recordAudioVideoFiltered("rxSync " + svc + "." + mtd);
                        param.setResult(new byte[0]);
                    }
                }
            });
            XposedBridge.hookAllMethods(cClientBase, "callStream", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args != null && param.args.length >= 2) {
                        String svc = asStr(param.args[0]);
                        if (SVC_CONTEXT_PLAYER.equals(svc)) {
                            captureContextPlayerTransport(param.thisObject);
                        }
                    }
                    if (!state.masterEnabled || !state.filterAudioVideoAds) return;
                    if (param.args == null || param.args.length < 2) return;
                    String svc = asStr(param.args[0]);
                    String mtd = asStr(param.args[1]);
                    if (isAdService(svc) && mObsNever != null) {
                        try {
                            Object neverObs = mObsNever.invoke(null);
                            recordAudioVideoFiltered("rxStream " + svc + "." + mtd);
                            param.setResult(neverObs);
                        } catch (Throwable ignored) {
                        }
                    }
                }
            });
            hooked += 3;
        }

        // 1c. NativeCoroutineTransport: access$startNativeStream / access$startNativeSingle / callSync
        Class<?> cNativeCoro = XposedHelpers.findClassIfExists(
                "com.spotify.esperanto.esperantoimpl.NativeCoroutineTransport", cl);
        if (cNativeCoro != null) {
            XposedBridge.hookAllMethods(cNativeCoro, "access$startNativeStream", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args == null || param.args.length < 5) return;
                    String svc = asStr(param.args[1]);
                    String mtd = asStr(param.args[2]);
                    Object cb = param.args[4];
                    if (cb != null && svc != null) {
                        CALLBACK_ROUTES.put(cb, svc + "|" + mtd);
                    }
                    if (state.masterEnabled && state.filterAudioVideoAds && isAdService(svc)) {
                        recordAudioVideoFiltered("coroStream " + svc + "." + mtd);
                        param.setResult(null);
                    }
                }
            });
            XposedBridge.hookAllMethods(cNativeCoro, "access$startNativeSingle", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args == null || param.args.length < 5) return;
                    String svc = asStr(param.args[1]);
                    String mtd = asStr(param.args[2]);
                    Object cb = param.args[4];
                    if (cb != null && svc != null) {
                        CALLBACK_ROUTES.put(cb, svc + "|" + mtd);
                    }
                }
            });
            XposedBridge.hookAllMethods(cNativeCoro, "callSync", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!state.masterEnabled || !state.filterAudioVideoAds) return;
                    if (param.args == null || param.args.length < 2) return;
                    String svc = asStr(param.args[0]);
                    String mtd = asStr(param.args[1]);
                    if (isAdService(svc)) {
                        recordAudioVideoFiltered("nativeCoroSync " + svc + "." + mtd);
                        param.setResult(new byte[0]);
                    }
                }
            });
            hooked += 3;
        }

        // 1d. CosmosCoroutineTransport & CosmosTransport fallback
        Class<?> cCosmosCoro = XposedHelpers.findClassIfExists(
                "com.spotify.esperanto.esperantocosmos.CosmosCoroutineTransport", cl);
        if (cCosmosCoro != null) {
            XposedBridge.hookAllMethods(cCosmosCoro, "callSingle", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!state.masterEnabled || !state.filterAudioVideoAds) return;
                    if (param.args == null || param.args.length < 2) return;
                    String svc = asStr(param.args[0]);
                    String mtd = asStr(param.args[1]);
                    if (isAdService(svc)) {
                        recordAudioVideoFiltered("cosmosCoroSingle " + svc + "." + mtd);
                        param.setResult(new byte[0]);
                    }
                }
            });
            XposedBridge.hookAllMethods(cCosmosCoro, "callSync", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!state.masterEnabled || !state.filterAudioVideoAds) return;
                    if (param.args == null || param.args.length < 2) return;
                    String svc = asStr(param.args[0]);
                    String mtd = asStr(param.args[1]);
                    if (isAdService(svc)) {
                        recordAudioVideoFiltered("cosmosCoroSync " + svc + "." + mtd);
                        param.setResult(new byte[0]);
                    }
                }
            });
            hooked += 2;
        }

        Class<?> cCosmos = XposedHelpers.findClassIfExists(
                "com.spotify.esperanto.esperantocosmos.CosmosTransport", cl);
        if (cCosmos != null) {
            XposedBridge.hookAllMethods(cCosmos, "call", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!state.masterEnabled || !state.filterAudioVideoAds) return;
                    if (param.args == null || param.args.length < 2) return;
                    String svc = asStr(param.args[0]);
                    String mtd = asStr(param.args[1]);
                    String action = param.args.length >= 4 ? asStr(param.args[3]) : "";
                    if (isAdService(svc)) {
                        if ("SUB".equalsIgnoreCase(action) && mObsNever != null) {
                            try {
                                recordAudioVideoFiltered("cosmosSub " + svc + "." + mtd);
                                param.setResult(mObsNever.invoke(null));
                            } catch (Throwable ignored) {
                            }
                        } else if (mObsEmpty != null) {
                            try {
                                recordAudioVideoFiltered("cosmosCall " + svc + "." + mtd);
                                param.setResult(mObsEmpty.invoke(null));
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                }
            });
            hooked++;
        }

        // 1e. VideoControlsOverlayView suppression
        Class<?> cVideoOverlay = XposedHelpers.findClassIfExists(
                "com.spotify.adsdisplay.uiusecases.videocontrolsoverlay.VideoControlsOverlayView", cl);
        if (cVideoOverlay != null) {
            hookViewCollapse(cVideoOverlay, false);
            hooked++;
        }

        // 1f. PlayerState ad-track detection -> instant audio mute + ContextPlayer SeekTo/SkipNext
        Class<?> cAutoPlayerState = XposedHelpers.findClassIfExists(
                "com.spotify.player.model.AutoValue_PlayerState", cl);
        if (cAutoPlayerState != null) {
            XposedBridge.hookAllConstructors(cAutoPlayerState, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!state.masterEnabled || !state.filterAudioVideoAds) {
                        restoreMusicMuteIfNeeded();
                        return;
                    }
                    if (state.autoSkipFailsafe) { handlePlayerStateUpdate(param.thisObject); } else { restoreMusicMuteIfNeeded(); }
                }
            });
            hooked++;
        }

        // 1g. MediaSession.setMetadata + AudioTrack play/setVolume failsafe mute
        try {
            XposedHelpers.findAndHookMethod(
                    MediaSession.class,
                    "setMetadata",
                    MediaMetadata.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (!state.masterEnabled || !state.filterAudioVideoAds || !state.autoSkipFailsafe) {
                                restoreMusicMuteIfNeeded();
                                return;
                            }
                            if (param.args == null || param.args.length < 1 || !(param.args[0] instanceof MediaMetadata)) {
                                return;
                            }
                            MediaMetadata md = (MediaMetadata) param.args[0];
                            if (isAdMediaMetadata(md)) {
                                muteMusicStream();
                                long dur = md.getLong(MediaMetadata.METADATA_KEY_DURATION);
                                triggerAdSkipAsync(dur > 0 ? dur : 60000L, "MediaSession ad metadata");
                            } else {
                                restoreMusicMuteIfNeeded();
                            }
                        }
                    });
            hooked++;
        } catch (Throwable t) {
            XposedBridge.log("[" + TAG + "] MediaSession hook warning: " + t.getMessage());
        }

        try {
            XposedBridge.hookAllMethods(AudioTrack.class, "play", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.thisObject instanceof AudioTrack) {
                        AudioTrack at = (AudioTrack) param.thisObject;
                        lastAudioTrackRef = new WeakReference<>(at);
                        if (state.masterEnabled && state.filterAudioVideoAds && state.autoSkipFailsafe && AD_MUTED_BY_US.get()) {
                            try {
                                at.setVolume(0f);
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                }
            });
            XposedHelpers.findAndHookMethod(AudioTrack.class, "setVolume", float.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.thisObject instanceof AudioTrack) {
                        lastAudioTrackRef = new WeakReference<>((AudioTrack) param.thisObject);
                    }
                    if (state.masterEnabled && state.filterAudioVideoAds && state.autoSkipFailsafe && AD_MUTED_BY_US.get()
                            && param.args != null && param.args.length == 1
                            && param.args[0] instanceof Float && ((Float) param.args[0]) > 0f) {
                        param.args[0] = 0f;
                    }
                }
            });
            hooked++;
        } catch (Throwable t) {
            XposedBridge.log("[" + TAG + "] AudioTrack hook warning: " + t.getMessage());
        }

        // 1h. NativeRouter.resolve pre-native Cosmos ad/logic request blocking
        Class<?> cNativeRouter = XposedHelpers.findClassIfExists(
                "com.spotify.cosmos.cosmosimpl.NativeRouter", cl);
        if (cNativeRouter != null) {
            XposedBridge.hookAllMethods(cNativeRouter, "resolve", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!state.masterEnabled || param.args == null || param.args.length < 2) return;
                    Object req = param.args[0];
                    Object cb = param.args[1];
                    if (req == null) return;
                    String uri = asStr(XposedHelpers.callMethod(req, "getUri"));
                    if (uri == null) return;
                    boolean blockAv = state.filterAudioVideoAds && isCosmosAdUri(uri);
                    boolean blockSp = state.filterSponsoredCards && isCosmosSponsoredUri(uri);
                    if ((blockAv || blockSp) && ctorCosmosResp != null) {
                        try {
                            byte[] body = blockSp ? "{}".getBytes(StandardCharsets.UTF_8) : new byte[0];
                            Object resp = ctorCosmosResp.newInstance(200, uri, Collections.emptyMap(), body);
                            if (cb != null) {
                                XposedHelpers.callMethod(cb, "onResolved", resp);
                            }
                            if (blockAv) {
                                recordAudioVideoFiltered("routerBlock " + uri);
                            } else {
                                recordSponsoredFiltered("routerSponsored " + uri);
                            }
                            if (cosmosUnresolvedLifetime != null) {
                                param.setResult(cosmosUnresolvedLifetime);
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                }
            });
            hooked++;
        }

        return hooked;
    }

    private static void captureContextPlayerTransport(Object clientBase) {
        if (clientBase == null) return;
        try {
            Object t = XposedHelpers.getObjectField(clientBase, "transport");
            if (t != null) {
                contextPlayerTransport = t;
            }
        } catch (Throwable ignored) {
        }
    }

    private static void handlePlayerStateUpdate(Object playerState) {
        if (playerState == null) return;
        try {
            boolean hasAdBreak = false;
            Object adBreakOpt = XposedHelpers.callMethod(playerState, "adBreakContext");
            if (adBreakOpt != null && Boolean.TRUE.equals(XposedHelpers.callMethod(adBreakOpt, "c"))) {
                hasAdBreak = true;
            }

            boolean hasAdTrack = false;
            String adReason = null;
            Object trackOpt = XposedHelpers.callMethod(playerState, "track");
            if (trackOpt != null && Boolean.TRUE.equals(XposedHelpers.callMethod(trackOpt, "c"))) {
                Object track = XposedHelpers.callMethod(trackOpt, "b");
                if (track != null) {
                    String uri = asStr(XposedHelpers.callMethod(track, "uri"));
                    String provider = asStr(XposedHelpers.callMethod(track, "provider"));
                    Object metaObj = XposedHelpers.callMethod(track, "metadata");
                    if (uri != null && uri.startsWith("spotify:ad:")) {
                        hasAdTrack = true;
                        adReason = "uri=" + uri;
                    } else if ("ad".equalsIgnoreCase(provider) || "ads".equalsIgnoreCase(provider)) {
                        hasAdTrack = true;
                        adReason = "provider=" + provider;
                    } else if (metaObj instanceof Map) {
                        Map<?, ?> meta = (Map<?, ?>) metaObj;
                        Object isAdVal = meta.get("is_advertisement");
                        if ("true".equalsIgnoreCase(String.valueOf(isAdVal))) {
                            hasAdTrack = true;
                            adReason = "is_advertisement=true";
                        }
                    }
                }
            }

            if (hasAdBreak || hasAdTrack) {
                muteMusicStream();
                long durMs = 60000L;
                try {
                    Object durOpt = XposedHelpers.callMethod(playerState, "duration");
                    if (durOpt != null && Boolean.TRUE.equals(XposedHelpers.callMethod(durOpt, "c"))) {
                        Object durVal = XposedHelpers.callMethod(durOpt, "b");
                        if (durVal instanceof Number) {
                            durMs = ((Number) durVal).longValue();
                        }
                    }
                } catch (Throwable ignored) {
                }
                triggerAdSkipAsync(durMs, (adReason != null ? adReason : "adBreakContext"));
            } else {
                restoreMusicMuteIfNeeded();
            }
        } catch (Throwable t) {
            if (state.verboseHookLog) {
                emitLogAsync("W", "AVFilter", "PlayerState check err: " + t.getMessage());
            }
        }
    }

    private static boolean isAdMediaMetadata(MediaMetadata md) {
        if (md == null) return false;
        String id = md.getString(MediaMetadata.METADATA_KEY_MEDIA_ID);
        String uri = md.getString(MediaMetadata.METADATA_KEY_MEDIA_URI);
        String title = md.getString(MediaMetadata.METADATA_KEY_TITLE);
        if (id != null && id.startsWith("spotify:ad:")) return true;
        if (uri != null && uri.startsWith("spotify:ad:")) return true;
        return title != null && "Advertisement".equalsIgnoreCase(title.trim());
    }

    private static void muteMusicStream() {
        AudioTrack at = lastAudioTrackRef.get();
        if (at != null) {
            try {
                at.setVolume(0f);
            } catch (Throwable ignored) {
            }
        }
        Context ctx = appContext;
        if (ctx == null) return;
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
            if (AD_MUTED_BY_US.compareAndSet(false, true)) {
                savedMusicVolume = cur;
            }
            if (cur > 0) {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0);
            }
        } catch (Throwable ignored) {
        }
    }

    private static void restoreMusicMuteIfNeeded() {
        if (!AD_MUTED_BY_US.compareAndSet(true, false)) return;
        AudioTrack at = lastAudioTrackRef.get();
        if (at != null) {
            try {
                at.setVolume(1.0f);
            } catch (Throwable ignored) {
            }
        }
        Context ctx = appContext;
        if (ctx == null) return;
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am != null && savedMusicVolume > 0) {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, savedMusicVolume, 0);
            }
            savedMusicVolume = -1;
        } catch (Throwable ignored) {
        }
    }

    private static void triggerAdSkipAsync(final long durMs, final String reason) {
        long now = System.currentTimeMillis();
        long prev = LAST_AD_SKIP_MS.get();
        if (now - prev < 400L) return;
        if (!LAST_AD_SKIP_MS.compareAndSet(prev, now)) return;

        recordAudioVideoFiltered("Audio ad muted & skipped (" + reason + ")");
        final Object transport = contextPlayerTransport;
        if (transport == null || mTransportCallSingle == null) {
            if (state.verboseHookLog) {
                emitLogAsync("W", "AVFilter", "Ad skip transport missing: transport="
                        + (transport != null ? transport.getClass().getSimpleName() : "null")
                        + " method=" + (mTransportCallSingle != null));
            }
            return;
        }

        BRIDGE_EXEC.execute(() -> {
            try {
                long seekTarget = Math.max(0L, durMs - 60L);
                byte[] seekBytes = buildSeekToBytes(seekTarget);
                Object seekSingle = mTransportCallSingle.invoke(
                        transport, SVC_CONTEXT_PLAYER, "SeekTo", seekBytes);
                subscribeLoggingSingle(seekSingle, "SeekTo(" + seekTarget + ")");
                try {
                    Thread.sleep(120L);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                Object skipSingle = mTransportCallSingle.invoke(
                        transport, SVC_CONTEXT_PLAYER, "SkipNext", buildSkipNextBytes());
                subscribeLoggingSingle(skipSingle, "SkipNext");
            } catch (Throwable t) {
                if (state.verboseHookLog) {
                    emitLogAsync("W", "AVFilter", "Ad skip/seek err: " + t.getMessage());
                }
            }
        });
    }

    private static void subscribeLoggingSingle(Object single, final String label) {
        if (single == null) return;
        try {
            if (mSingleSubscribeBi != null && cRxBiConsumer != null) {
                Object cb = Proxy.newProxyInstance(
                        cRxBiConsumer.getClassLoader(),
                        new Class<?>[]{cRxBiConsumer},
                        (proxy, method, args) -> {
                            if ("accept".equals(method.getName()) && args != null && args.length >= 2) {
                                Throwable err = args[1] instanceof Throwable ? (Throwable) args[1] : null;
                                if (err != null && state.verboseHookLog) {
                                    emitLogAsync("W", "AVFilter", label + " err: " + err.getMessage());
                                } else if (args[0] instanceof byte[] && ((byte[]) args[0]).length > 0 && state.verboseHookLog) {
                                    emitLogAsync("D", "AVFilter", label + " resp=" + ((byte[]) args[0]).length + "B");
                                }
                            }
                            return null;
                        });
                mSingleSubscribeBi.invoke(single, cb);
                return;
            }
            if (mSingleSubscribe != null) {
                mSingleSubscribe.invoke(single);
            }
        } catch (Throwable t) {
            if (state.verboseHookLog) {
                emitLogAsync("W", "AVFilter", label + " sub err: " + t.getMessage());
            }
        }
    }

    static byte[] buildSeekToBytes(long positionMs) {
        // EsSeekTo$SeekToRequest proto3:
        // field 1 (0x0a): EsCommandOptions$CommandOptions { field 1 override_restrictions=1, field 3 system_initiated=1 }
        // field 3 (0x18): int64 position
        // field 4 (0x20): enum relative = 0 (BEGINNING)
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0x0a);
        out.write(0x04);
        out.write(0x08);
        out.write(0x01);
        out.write(0x18);
        out.write(0x01);
        out.write(0x18);
        long v = Math.max(0L, positionMs);
        while ((v & ~0x7fL) != 0L) {
            out.write((int) ((v & 0x7fL) | 0x80L));
            v >>>= 7;
        }
        out.write((int) v);
        out.write(0x20);
        out.write(0x00);
        return out.toByteArray();
    }

    static byte[] buildSkipNextBytes() {
        // EsSkipNext$SkipNextRequest proto3 field 1 (0x0a): CommandOptions { override_restrictions=1, system_initiated=1 }
        return new byte[]{0x0a, 0x04, 0x08, 0x01, 0x18, 0x01};
    }

    // ==================== 2. PRODUCTSTATE IN-FLIGHT REWRITE ====================

    private static int installRemoteConfigHooks(final ClassLoader cl) {
        int hooked = 0;

        // 2a. ClientBase.callStream afterHookedMethod for ProductState Observable<byte[]>
        Class<?> cClientBase = XposedHelpers.findClassIfExists(
                "com.spotify.esperanto.esperanto.ClientBase", cl);
        if (cClientBase != null && mObsMap != null && cRxFunction != null) {
            XposedBridge.hookAllMethods(cClientBase, "callStream", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.args == null || param.args.length < 2) return;
                    String svc = asStr(param.args[0]);
                    if (!isProductStateService(svc)) return;
                    Object obs = param.getResult();
                    if (obs == null) return;
                    try {
                        Object mapper = Proxy.newProxyInstance(
                                cl,
                                new Class<?>[]{cRxFunction},
                                (proxy, method, args) -> {
                                    if ("apply".equals(method.getName()) && args != null && args.length == 1
                                            && args[0] instanceof byte[]) {
                                        return maybeRewriteProductState((byte[]) args[0], "rxSubValues");
                                    }
                                    return args != null && args.length > 0 ? args[0] : null;
                                });
                        param.setResult(mObsMap.invoke(obs, mapper));
                    } catch (Throwable t) {
                        XposedBridge.log("[" + TAG + "] ProductState wrap err: " + t.getMessage());
                    }
                }
            });
            XposedBridge.hookAllMethods(cClientBase, "callSync", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.args == null || param.args.length < 2) return;
                    if (!isProductStateService(asStr(param.args[0]))) return;
                    Object res = param.getResult();
                    if (res instanceof byte[]) {
                        param.setResult(maybeRewriteProductState((byte[]) res, "rxSyncValues"));
                    }
                }
            });
            hooked += 2;
        }

        // 2b. NativeCoroutineTransport StreamCallback / SingleCallback routes
        Class<?> cStreamCb = XposedHelpers.findClassIfExists(
                "com.spotify.esperanto.esperantoimpl.NativeCoroutineTransport$callStream$1$callback$1", cl);
        if (cStreamCb != null) {
            XposedBridge.hookAllMethods(cStreamCb, "send", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!state.masterEnabled) return;
                    String route = CALLBACK_ROUTES.get(param.thisObject);
                    if (route == null) return;
                    if (route.startsWith(SVC_PRODUCT_STATE + "|")) {
                        if (param.args != null && param.args.length > 0 && param.args[0] instanceof byte[]) {
                            param.args[0] = maybeRewriteProductState((byte[]) param.args[0], "coroSubValues");
                        }
                    } else if (state.filterAudioVideoAds && isAdService(route)) {
                        recordAudioVideoFiltered("streamCb " + route);
                        param.setResult(null);
                    }
                }
            });
            hooked++;
        }

        Class<?> cSingleCb = XposedHelpers.findClassIfExists(
                "com.spotify.esperanto.esperantoimpl.NativeCoroutineTransport$callSingle$2$callback$1", cl);
        if (cSingleCb != null) {
            XposedBridge.hookAllMethods(cSingleCb, "resume", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!state.masterEnabled) return;
                    String route = CALLBACK_ROUTES.get(param.thisObject);
                    if (route == null) return;
                    if (route.startsWith(SVC_PRODUCT_STATE + "|")) {
                        if (param.args != null && param.args.length > 0 && param.args[0] instanceof byte[]) {
                            param.args[0] = maybeRewriteProductState((byte[]) param.args[0], "coroSingleValues");
                        }
                    } else if (state.filterAudioVideoAds && isAdService(route)) {
                        if (param.args != null && param.args.length > 0) {
                            param.args[0] = new byte[0];
                        }
                        recordAudioVideoFiltered("singleCb " + route);
                    }
                }
            });
            hooked++;
        }

        // 2c. NativeTransport access$handleStreamSubscription fallback
        Class<?> cNativeTransport = XposedHelpers.findClassIfExists(
                "com.spotify.esperanto.esperantoimpl.NativeTransport", cl);
        if (cNativeTransport != null) {
            XposedBridge.hookAllMethods(cNativeTransport, "access$handleStreamSubscription", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!state.masterEnabled || !state.filterAudioVideoAds) return;
                    if (param.args == null || param.args.length < 4) return;
                    String svc = asStr(param.args[2]);
                    String mtd = asStr(param.args[3]);
                    if (isAdService(svc)) {
                        recordAudioVideoFiltered("nativeStream " + svc + "." + mtd);
                        param.setResult(null);
                    }
                }
            });
            hooked++;
        }

        // 2d. Cosmos Response constructor safety net (handles sp://ads, hm://ads, sp://esperanto/...)
        Class<?> cCosmosResp = XposedHelpers.findClassIfExists(
                "com.spotify.cosmos.cosmos.Response", cl);
        if (cCosmosResp != null) {
            XposedBridge.hookAllConstructors(cCosmosResp, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!state.masterEnabled || param.args == null || param.args.length < 4) return;
                    String uri = asStr(param.args[1]);
                    if (uri == null) return;
                    if (uri.contains(SVC_PRODUCT_STATE) && param.args[3] instanceof byte[]) {
                        param.args[3] = maybeRewriteProductState((byte[]) param.args[3], "cosmosResp");
                    } else if (state.filterAudioVideoAds && isCosmosAdUri(uri)) {
                        param.args[3] = new byte[0];
                        recordAudioVideoFiltered("cosmosResp " + uri);
                    } else if (state.filterSponsoredCards && isCosmosSponsoredUri(uri)) {
                        param.args[3] = "{}".getBytes(StandardCharsets.UTF_8);
                        recordSponsoredFiltered("cosmosSponsored " + uri);
                    }
                }
            });
            hooked++;
        }

        return hooked;
    }

    private static boolean isCosmosAdUri(String uri) {
        return uri.contains("spotify.ads.esperanto.proto.")
                || uri.contains("spotify.ad_detection.")
                || uri.startsWith("sp://ads/")
                || uri.startsWith("hm://ads/")
                || uri.contains("/ads/v")
                || uri.contains("ad-logic");
    }

    private static boolean isCosmosSponsoredUri(String uri) {
        return uri.contains("sponsored-recommendations")
                || uri.contains("sponsoredplaylist");
    }

    // ==================== 3. SPONSORED / BANNER UI FILTER ====================

    private static final String[] AD_VIEW_ID_NAMES = new String[]{
            "ad_tag",
            "advertiser",
            "native_ads_home_formats_playable_card"
    };

    private static final String[] AD_LAYOUT_NAMES = new String[]{
            "activity_marquee",
            "ads_mode_carousel_canvas_ad",
            "ads_mode_carousel_cover_art",
            "ads_mode_controls_row_layout",
            "ads_mode_overlay",
            "ads_mode_page_layout",
            "ads_nowplaying_player_overlay_header",
            "ad_npb_attachment_layout",
            "carousel_cta_ad_card",
            "default_cta_ad_card",
            "floating_cta_ad_card_npb",
            "fragment_marquee_overlay_container",
            "fragment_marquee_overlay_container_tablet",
            "image_scroll_card_cta_ad_card",
            "leavebehindads_dialog_fragment",
            "leavebehindads_fragment"
    };

    private static volatile int[] cachedAdViewIds = null;
    private static final Set<Integer> KNOWN_AD_LAYOUTS = Collections.synchronizedSet(new HashSet<>());
    private static final Set<Integer> KNOWN_SAFE_LAYOUTS = Collections.synchronizedSet(new HashSet<>());
    private static final AtomicBoolean IDS_RESOLVED = new AtomicBoolean(false);

    private static void ensureAdIdsResolved(Context ctx) {
        if (ctx == null || !IDS_RESOLVED.compareAndSet(false, true)) return;
        try {
            android.content.res.Resources res = ctx.getResources();
            String pkg = ctx.getPackageName();
            int[] ids = new int[AD_VIEW_ID_NAMES.length];
            int count = 0;
            for (String name : AD_VIEW_ID_NAMES) {
                int id = res.getIdentifier(name, "id", pkg);
                if (id != 0) ids[count++] = id;
            }
            int[] trimmed = new int[count];
            System.arraycopy(ids, 0, trimmed, 0, count);
            cachedAdViewIds = trimmed;

            for (String layoutName : AD_LAYOUT_NAMES) {
                int lid = res.getIdentifier(layoutName, "layout", pkg);
                if (lid != 0) KNOWN_AD_LAYOUTS.add(lid);
            }
        } catch (Throwable t) {
            XposedBridge.log("[" + TAG + "] Resource ID resolve error: " + t.getMessage());
        }
    }

    private static boolean hasAdMarker(View root) {
        if (root == null) return false;
        int[] ids = cachedAdViewIds;
        if (ids == null || ids.length == 0) return false;
        for (int id : ids) {
            if (root.findViewById(id) != null) {
                return true;
            }
        }
        return false;
    }

    private static void collapseViewZero(View v, String reason) {
        if (v == null) return;
        boolean changed = (v.getVisibility() != View.GONE);
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        if (lp != null && (lp.height != 0 || lp.width != 0)) {
            lp.height = 0;
            lp.width = 0;
            if (lp instanceof ViewGroup.MarginLayoutParams) {
                ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) lp;
                mlp.topMargin = 0;
                mlp.bottomMargin = 0;
                mlp.leftMargin = 0;
                mlp.rightMargin = 0;
            }
            v.setLayoutParams(lp);
            changed = true;
        } else if (lp == null) {
            v.setLayoutParams(new ViewGroup.LayoutParams(0, 0));
            changed = true;
        }
        v.setVisibility(View.GONE);
        if (changed && reason != null) {
            recordSponsoredFiltered(reason);
        }
    }

    private static int installSponsoredCardHooks(ClassLoader cl) {
        int hooked = 0;

        Class<?> cAdTag = XposedHelpers.findClassIfExists(
                "com.spotify.adsdisplay.uiusecases.adtag.AdTagView", cl);
        if (cAdTag != null) {
            hookViewCollapse(cAdTag, true);
            hooked++;
        }

        Class<?> cCmp = XposedHelpers.findClassIfExists(
                "com.spotify.adsdisplay.products.cmp.CMPActivity", cl);
        if (cCmp != null) {
            XposedBridge.hookAllMethods(cCmp, "onCreate", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (state.masterEnabled && state.filterSponsoredCards
                            && param.thisObject instanceof Activity) {
                        recordSponsoredFiltered("CMPActivity suppressed");
                        ((Activity) param.thisObject).finish();
                    }
                }
            });
            hooked++;
        }

        // Collapse Home/Feed native ad cards inside RecyclerView before layout pass
        // and zero ItemDecoration insets for collapsed ad items so no padding gap remains.
        Class<?> cRecyclerView = XposedHelpers.findClassIfExists(
                "androidx.recyclerview.widget.RecyclerView", cl);
        if (cRecyclerView != null) {
            XposedBridge.hookAllMethods(cRecyclerView, "onLayout", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!state.masterEnabled || !state.filterSponsoredCards) return;
                    if (!(param.thisObject instanceof ViewGroup)) return;
                    ViewGroup rv = (ViewGroup) param.thisObject;
                    ensureAdIdsResolved(rv.getContext());
                    int n = rv.getChildCount();
                    for (int i = 0; i < n; i++) {
                        View child = rv.getChildAt(i);
                        if (hasAdMarker(child)) {
                            collapseViewZero(child, "RecyclerView ad banner collapsed");
                        }
                    }
                }
            });
            try {
                XposedHelpers.findAndHookMethod(
                        cRecyclerView,
                        "W",
                        View.class,
                        new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) {
                                if (!state.masterEnabled || !state.filterSponsoredCards) return;
                                if (param.args == null || param.args.length < 1 || !(param.args[0] instanceof View)) return;
                                View child = (View) param.args[0];
                                ensureAdIdsResolved(child.getContext());
                                if (hasAdMarker(child)) {
                                    Object res = param.getResult();
                                    if (res instanceof Rect) {
                                        ((Rect) res).set(0, 0, 0, 0);
                                    }
                                }
                            }
                        });
                hooked++;
            } catch (Throwable ignored) {
            }
            hooked++;
        }

        // Catch standalone inflated ad layouts (marquee / CTA ad cards / overlay banners)
        try {
            XposedHelpers.findAndHookMethod(
                    LayoutInflater.class,
                    "inflate",
                    int.class,
                    ViewGroup.class,
                    boolean.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            if (!state.masterEnabled || !state.filterSponsoredCards) return;
                            if (param.args == null || param.args.length < 3) return;
                            int resId = (Integer) param.args[0];
                            boolean attachToRoot = (Boolean) param.args[2];
                            Object resObj = param.getResult();
                            if (!(resObj instanceof View)) return;
                            View view = (View) resObj;
                            ensureAdIdsResolved(view.getContext());

                            if (KNOWN_SAFE_LAYOUTS.contains(resId)) {
                                return;
                            }
                            if (KNOWN_AD_LAYOUTS.contains(resId)) {
                                if (!attachToRoot) {
                                    collapseViewZero(view, "LayoutInflater ad layout 0x" + Integer.toHexString(resId));
                                }
                                return;
                            }
                            if (!attachToRoot) {
                                if (hasAdMarker(view)) {
                                    KNOWN_AD_LAYOUTS.add(resId);
                                    collapseViewZero(view, "LayoutInflater ad card 0x" + Integer.toHexString(resId));
                                } else {
                                    KNOWN_SAFE_LAYOUTS.add(resId);
                                }
                            }
                        }
                    });
            hooked++;
        } catch (Throwable t) {
            XposedBridge.log("[" + TAG + "] LayoutInflater hook warning: " + t.getMessage());
        }

        return hooked;
    }

    private static void hookViewCollapse(Class<?> viewCls, final boolean sponsoredCategory) {
        XposedBridge.hookAllMethods(viewCls, "onAttachedToWindow", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                boolean enabled = state.masterEnabled
                        && (sponsoredCategory ? state.filterSponsoredCards : state.filterAudioVideoAds);
                if (enabled && param.thisObject instanceof View) {
                    View v = (View) param.thisObject;
                    if (v.getVisibility() != View.GONE) {
                        v.setVisibility(View.GONE);
                        if (sponsoredCategory) {
                            recordSponsoredFiltered(viewCls.getSimpleName() + " collapsed");
                        } else {
                            recordAudioVideoFiltered(viewCls.getSimpleName() + " collapsed");
                        }
                    }
                }
            }
        });
        XposedBridge.hookAllMethods(viewCls, "setVisibility", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                boolean enabled = state.masterEnabled
                        && (sponsoredCategory ? state.filterSponsoredCards : state.filterAudioVideoAds);
                if (enabled && param.args != null && param.args.length == 1
                        && param.args[0] instanceof Integer && ((Integer) param.args[0]) != View.GONE) {
                    param.args[0] = View.GONE;
                }
            }
        });
    }

    // ==================== PROTOBUF WIRE REWRITER (GetValuesResponse) ====================

    static void applyProductStateOverrides(Map<String, String> map) {
        if (map == null) return;
        // Suppress ad delivery & free-tier streaming/shuffle ad rules without altering
        // account tier keys ("type", "catalogue") so "Your plan" renders normally.
        map.put("ads", "0");
        map.put("audio-ads", "0");
        map.put("video-ads", "0");
        map.put("ad-formats-preroll-video", "0");
        map.put("ab-ad-player-targeting", "0");
        map.put("ad-session-persistence", "0");
        map.put("streaming-rules", "");
        map.put("on-demand", "1");
        map.put("pick-and-shuffle", "0");
        map.put("shuffle-restricted", "0");
        map.put("nft-disabled", "1");
    }

    private static byte[] maybeRewriteProductState(byte[] raw, String source) {
        if (raw == null || !state.masterEnabled) return raw;
        if (!state.filterAudioVideoAds) return raw;
        try {
            Map<String, String> map = decodeStringMapField1(raw);
            if (state.verboseHookLog && PRODUCT_STATE_DIAG_LOGGED.compareAndSet(false, true)) {
                StringBuilder sb = new StringBuilder("PS keys:");
                for (Map.Entry<String, String> e : map.entrySet()) {
                    String k = e.getKey();
                    if (k.contains("ad") || k.contains("rule") || k.contains("shuffle")
                            || k.contains("demand") || k.equals("type") || k.equals("catalogue")
                            || k.contains("nft")) {
                        sb.append(' ').append(k).append('=').append(e.getValue());
                    }
                }
                emitLogAsync("D", "ProductState", sb.toString());
            }
            applyProductStateOverrides(map);
            byte[] out = encodeStringMapField1(map);
            recordAudioVideoFiltered("ProductState ad flags cleared via " + source + " (keys=" + map.size() + ")");
            return out;
        } catch (Throwable t) {
            if (state.verboseHookLog) {
                emitLogAsync("W", "ProductState", "Wire rewrite skipped: " + t.getMessage());
            }
            return raw;
        }
    }

    static Map<String, String> decodeStringMapField1(byte[] data) {
        Map<String, String> out = new LinkedHashMap<>();
        int pos = 0;
        while (pos < data.length) {
            int[] tagRes = readVarint(data, pos);
            int tag = tagRes[0];
            pos = tagRes[1];
            int fieldNum = tag >>> 3;
            int wireType = tag & 0x07;
            if (wireType == 2) {
                int[] lenRes = readVarint(data, pos);
                int len = lenRes[0];
                pos = lenRes[1];
                if (len < 0 || pos + len > data.length) break;
                if (fieldNum == 1) {
                    parseMapEntry(data, pos, pos + len, out);
                }
                pos += len;
            } else if (wireType == 0) {
                pos = readVarint(data, pos)[1];
            } else if (wireType == 1) {
                pos += 8;
            } else if (wireType == 5) {
                pos += 4;
            } else {
                break;
            }
        }
        return out;
    }

    private static void parseMapEntry(byte[] data, int start, int end, Map<String, String> out) {
        String key = null;
        String val = "";
        int pos = start;
        while (pos < end) {
            int[] tagRes = readVarint(data, pos);
            int tag = tagRes[0];
            pos = tagRes[1];
            int fieldNum = tag >>> 3;
            int wireType = tag & 0x07;
            if (wireType == 2) {
                int[] lenRes = readVarint(data, pos);
                int len = lenRes[0];
                pos = lenRes[1];
                if (len < 0 || pos + len > end) break;
                String s = new String(data, pos, len, StandardCharsets.UTF_8);
                if (fieldNum == 1) key = s;
                else if (fieldNum == 2) val = s;
                pos += len;
            } else if (wireType == 0) {
                pos = readVarint(data, pos)[1];
            } else if (wireType == 1) {
                pos += 8;
            } else if (wireType == 5) {
                pos += 4;
            } else {
                break;
            }
        }
        if (key != null) {
            out.put(key, val);
        }
    }

    static byte[] encodeStringMapField1(Map<String, String> map) {
        ByteArrayOutputStream root = new ByteArrayOutputStream();
        ByteArrayOutputStream entry = new ByteArrayOutputStream();
        for (Map.Entry<String, String> e : map.entrySet()) {
            entry.reset();
            byte[] kb = e.getKey().getBytes(StandardCharsets.UTF_8);
            byte[] vb = (e.getValue() != null ? e.getValue() : "").getBytes(StandardCharsets.UTF_8);
            entry.write(0x0a);
            writeVarint(entry, kb.length);
            entry.write(kb, 0, kb.length);
            entry.write(0x12);
            writeVarint(entry, vb.length);
            entry.write(vb, 0, vb.length);

            byte[] eb = entry.toByteArray();
            root.write(0x0a);
            writeVarint(root, eb.length);
            root.write(eb, 0, eb.length);
        }
        return root.toByteArray();
    }

    private static int[] readVarint(byte[] buf, int pos) {
        int val = 0;
        int shift = 0;
        while (pos < buf.length && shift < 35) {
            int b = buf[pos++] & 0xff;
            val |= (b & 0x7f) << shift;
            if ((b & 0x80) == 0) {
                return new int[]{val, pos};
            }
            shift += 7;
        }
        return new int[]{val, buf.length};
    }

    private static void writeVarint(ByteArrayOutputStream out, int v) {
        int u = v;
        while ((u & ~0x7f) != 0) {
            out.write((u & 0x7f) | 0x80);
            u >>>= 7;
        }
        out.write(u);
    }

    private static String asStr(Object o) {
        return o instanceof String ? (String) o : null;
    }

    // ==================== TELEMETRY & DIAGNOSTIC BRIDGE ====================

    private static final AtomicLong LAST_KEY_LOG_MS = new AtomicLong(0L);

    protected static void recordAudioVideoFiltered(String detail) {
        BLOCKED_AUDIO_VIDEO.incrementAndGet();
        boolean important = detail != null && (detail.startsWith("Audio ad")
                || detail.startsWith("routerBlock")
                || detail.startsWith("ProductState ad flags cleared via cosmosResp"));
        if (state.verboseHookLog || important) {
            if (!state.verboseHookLog && detail.startsWith("ProductState")) {
                long now = System.currentTimeMillis();
                long prev = LAST_KEY_LOG_MS.get();
                if (now - prev >= 15000L && LAST_KEY_LOG_MS.compareAndSet(prev, now)) {
                    emitLogAsync("I", "AVFilter", detail);
                }
            } else {
                emitLogAsync("I", "AVFilter", detail);
            }
        }
        pushStatusAsync();
    }

    protected static void recordSponsoredFiltered(String detail) {
        BLOCKED_SPONSORED.incrementAndGet();
        boolean important = detail != null && (detail.startsWith("RecyclerView")
                || detail.startsWith("LayoutInflater")
                || detail.startsWith("CMPActivity")
                || detail.startsWith("routerSponsored"));
        if (state.verboseHookLog || important) {
            emitLogAsync("I", "CardFilter", detail);
        }
        pushStatusAsync();
    }

    private static void pushStatusAsync() {
        final Context ctx = appContext;
        if (ctx == null) return;
        BRIDGE_EXEC.execute(() -> {
            ContentValues cv = new ContentValues();
            cv.put("hookLoaded", 1);
            cv.put("targetVersion", targetVersion);
            cv.put("targetPid", Process.myPid());
            cv.put("hookCount", INSTALLED_HOOKS.get());
            cv.put("blockedAudioVideo", BLOCKED_AUDIO_VIDEO.get());
            cv.put("blockedSponsored", BLOCKED_SPONSORED.get());
            cv.put("hookedTargets", ConfigState.TARGET_PKG);
            cv.put("updatedAt", System.currentTimeMillis());
            boolean inserted = false;
            if (bridgeProviderReachable) {
                try {
                    ctx.getContentResolver().insert(BridgeProvider.URI_STATUS, cv);
                    inserted = true;
                } catch (IllegalArgumentException missing) {
                    bridgeProviderReachable = false;
                } catch (Throwable ignored) {
                }
            }
            if (!inserted) {
                Intent i = new Intent(ConfigState.ACTION_STATUS_UPDATE);
                i.setPackage(ConfigState.MODULE_PKG);
                i.putExtra("hookLoaded", true);
                i.putExtra("targetVersion", targetVersion);
                i.putExtra("targetPid", Process.myPid());
                i.putExtra("hookCount", INSTALLED_HOOKS.get());
                i.putExtra("blockedAudioVideo", BLOCKED_AUDIO_VIDEO.get());
                i.putExtra("blockedSponsored", BLOCKED_SPONSORED.get());
                i.putExtra("hookedTargets", ConfigState.TARGET_PKG);
                i.putExtra("updatedAt", System.currentTimeMillis());
                try {
                    ctx.sendBroadcast(i);
                } catch (Throwable ignored) {
                }
            }
        });
    }

    private static void emitLogAsync(final String level, final String tag, final String message) {
        XposedBridge.log("[" + TAG + "/" + tag + "] " + message);
        final Context ctx = appContext;
        if (ctx == null || message == null || message.isEmpty()) return;
        BRIDGE_EXEC.execute(() -> {
            long ts = System.currentTimeMillis();
            ContentValues cv = new ContentValues();
            cv.put("ts", ts);
            cv.put("level", level);
            cv.put("tag", tag);
            cv.put("message", message);
            boolean inserted = false;
            if (bridgeProviderReachable) {
                try {
                    ctx.getContentResolver().insert(BridgeProvider.URI_LOGS, cv);
                    inserted = true;
                } catch (IllegalArgumentException missing) {
                    bridgeProviderReachable = false;
                } catch (Throwable ignored) {
                }
            }
            if (!inserted) {
                Intent i = new Intent(ConfigState.ACTION_LOG_EVENT);
                i.setPackage(ConfigState.MODULE_PKG);
                i.putExtra("ts", ts);
                i.putExtra("level", level);
                i.putExtra("tag", tag);
                i.putExtra("message", message);
                try {
                    ctx.sendBroadcast(i);
                } catch (Throwable ignored) {
                }
            }
        });
    }
}
