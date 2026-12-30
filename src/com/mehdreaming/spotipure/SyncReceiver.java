package com.mehdreaming.spotipure;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;

/**
 * Syncs config updates, hook telemetry, and diagnostic log events between the
 * hooked target process and SpotiPure's ContentProvider/XSharedPreferences.
 */
public class SyncReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) return;
        String act = intent.getAction();
        if (ConfigState.ACTION_REQUEST_SYNC.equals(act)) {
            ConfigState.load(context).pushBroadcast(context);
        } else if (ConfigState.ACTION_CONFIG_UPDATE.equals(act)) {
            ConfigState prev = ConfigState.load(context);
            ConfigState next = ConfigState.fromIntent(intent, prev);
            next.saveAndBroadcast(context);
        } else if (ConfigState.ACTION_STATUS_UPDATE.equals(act)) {
            Bundle b = intent.getExtras();
            SharedPreferences sp = context.getSharedPreferences(BridgeProvider.STATUS_PREF, Context.MODE_PRIVATE);
            SharedPreferences.Editor ed = sp.edit();
            ed.putBoolean("hookLoaded", ConfigState.readBoolExtra(b, "hookLoaded", true));
            String ver = intent.getStringExtra("targetVersion");
            if (ver != null) ed.putString("targetVersion", ver);
            ed.putInt("targetPid", intent.getIntExtra("targetPid", 0));
            ed.putInt("hookCount", intent.getIntExtra("hookCount", 0));
            ed.putLong("blockedAudioVideo", ConfigState.readLongExtra(b, "blockedAudioVideo", 0L));
            ed.putLong("blockedSponsored", ConfigState.readLongExtra(b, "blockedSponsored", 0L));
            String targets = intent.getStringExtra("hookedTargets");
            if (targets != null) ed.putString("hookedTargets", targets);
            ed.putLong("updatedAt", ConfigState.readLongExtra(b, "updatedAt", System.currentTimeMillis()));
            ed.commit();
            try {
                context.getContentResolver().notifyChange(BridgeProvider.URI_STATUS, null);
            } catch (Throwable ignored) {
            }
        } else if (ConfigState.ACTION_LOG_EVENT.equals(act)) {
            long ts = intent.getLongExtra("ts", System.currentTimeMillis());
            String level = intent.getStringExtra("level");
            String tag = intent.getStringExtra("tag");
            String msg = intent.getStringExtra("message");
            BridgeProvider.appendLog(context, ts, level, tag, msg);
        }
    }
}
