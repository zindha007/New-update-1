package com.chargez.batteryguard;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.MediaPlayer;
import android.media.RingtoneManager;
import android.media.audiofx.LoudnessEnhancer;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.service.quicksettings.TileService;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;

import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public class BatteryGuardService extends Service {
    public static final String CHANNEL_ID = "chargez_guard_channel";
    public static final String CHANNEL_SILENT_ID = "chargez_guard_silent_channel";
    public static final String PREFS = "chargez_prefs";
    public static final String KEY_GUARD_ENABLED = "guardEnabled";
    public static final String KEY_NOTIF_ENABLED = "notificationsEnabled";
    public static final String ACTION_START = "com.chargez.batteryguard.ACTION_START";
    public static final String ACTION_STOP = "com.chargez.batteryguard.ACTION_STOP";
    public static final String ACTION_STOP_ALARM = "com.chargez.batteryguard.ACTION_STOP_ALARM";
    public static final int NOTIF_ID = 101;

    public static volatile boolean isRunning = false;
    public static volatile boolean startRequested = false;

    private static final Object AUDIO_LOCK = new Object();
    private static final Handler mainHandler = new Handler(Looper.getMainLooper());

    private static MediaPlayer activeBgPlayer;
    private static AudioTrack activeBgTrack;
    private static MediaPlayer activeVoicePlayer;
    private static LoudnessEnhancer activeVoiceLoudness;
    private static Vibrator activeVibrator;
    private static TextToSpeech activeTts;
    private static Context appCtxForAudio;
    private static Object activeFocusRequest;

    private static int savedAlarmVol = -1;
    private static float bgVolUp = 0.75f;
    private static float bgVolDown = 0.22f;
    private static float bgVolCurrent = 0.75f;
    private static boolean duckEnabled = true;
    private static boolean voiceCurrentlySpeaking = false;
    private static int duckRampGeneration = 0;

    private static int alarmSessionId = 0;
    private static volatile boolean alarmCurrentlyActive = false;
    private static volatile boolean activeAlarmIsTest = false;
    private static volatile boolean activeAlarmIsVoicePreview = false;
    private static volatile boolean activeHasBgOrVibe = false;
    private static volatile BatteryGuardService activeInstance = null;
    private static String lastTriggeredType = "";
    private static long lastTriggeredMs = 0L;

    private boolean receiverRegistered = false;
    private String lastNotifText = "Monitoring battery & heat...";
    private int lastTriggeredTarget = -1;
    private boolean lastTriggeredFull100 = false;
    private long lastHeatAlarmTime = 0L;
    private long lastLowAlarmTime = 0L;
    private boolean wasCharging = false;
    private boolean firstBroadcast = true;

    public static boolean isAlarmActive() {
        return alarmCurrentlyActive && !activeAlarmIsVoicePreview;
    }

    public static boolean isNotificationEnabled(Context ctx) {
        SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREFS, MODE_PRIVATE);
        return sp.getBoolean(KEY_NOTIF_ENABLED, true);
    }

    public static void setNotificationEnabled(Context ctx, boolean enabled) {
        Context appCtx = ctx.getApplicationContext();
        SharedPreferences sp = appCtx.getSharedPreferences(PREFS, MODE_PRIVATE);
        sp.edit().putBoolean(KEY_NOTIF_ENABLED, enabled).apply();
        ensureChannels(appCtx);
        refreshNotificationSafe();
    }

    private static boolean shouldStopOnUnplug(boolean justUnplugged, boolean charging) {
        synchronized (AUDIO_LOCK) {
            if (!alarmCurrentlyActive || activeAlarmIsTest || activeAlarmIsVoicePreview) return false;
            if (justUnplugged && !"low".equals(lastTriggeredType)) return true;
            return !charging && "full".equals(lastTriggeredType);
        }
    }

    public static void refreshNotificationSafe() {
        final BatteryGuardService svc = activeInstance;
        if (svc == null) return;
        mainHandler.post(() -> {
            if (!isRunning || !isGuardEnabled(svc)) return;
            try {
                svc.createChannel();
                svc.startForegroundCompat(svc.buildNotification(svc.lastNotifText));
            } catch (Exception ignored) {
                try {
                    NotificationManager nm = (NotificationManager) svc.getSystemService(NOTIFICATION_SERVICE);
                    if (nm != null) nm.notify(NOTIF_ID, svc.buildNotification(svc.lastNotifText));
                } catch (Exception ignored2) {}
            }
        });
    }

    public static boolean isGuardEnabled(Context ctx) {
        SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREFS, MODE_PRIVATE);
        if (!sp.contains(KEY_GUARD_ENABLED)) {
            return sp.getBoolean("fullAlarm", true);
        }
        return sp.getBoolean(KEY_GUARD_ENABLED, true);
    }

    public static void setGuardEnabled(Context ctx, boolean enabled) {
        SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREFS, MODE_PRIVATE);
        SharedPreferences.Editor ed = sp.edit().putBoolean(KEY_GUARD_ENABLED, enabled);
        if (enabled) {
            boolean full = sp.getBoolean("fullAlarm", true);
            boolean heat = sp.getBoolean("heatAlarm", true);
            boolean low = sp.getBoolean("lowAlarm", false);
            if (!full && !heat && !low) {
                ed.putBoolean("fullAlarm", true);
            }
        }
        ed.commit();
        requestTileRefresh(ctx);
    }

    public static void requestTileRefresh(Context ctx) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                TileService.requestListeningState(
                    ctx.getApplicationContext(),
                    new ComponentName(ctx.getApplicationContext(), ChargeZTileService.class)
                );
            }
        } catch (Exception ignored) {}
    }

    public static boolean startGuard(Context ctx) {
        Context appCtx = ctx.getApplicationContext();
        try {
            Intent svc = new Intent(appCtx, BatteryGuardService.class);
            svc.setAction(ACTION_START);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                appCtx.startForegroundService(svc);
            } else {
                appCtx.startService(svc);
            }
            startRequested = true;
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public static void stopGuard(Context ctx) {
        Context appCtx = ctx.getApplicationContext();
        isRunning = false;
        startRequested = false;
        stopAlarm();
        try {
            Intent svc = new Intent(appCtx, BatteryGuardService.class);
            svc.setAction(ACTION_STOP);
            appCtx.stopService(svc);
        } catch (Exception ignored) {}
        try {
            NotificationManager nm = (NotificationManager) appCtx.getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(NOTIF_ID);
        } catch (Exception ignored) {}
        requestTileRefresh(appCtx);
    }

    private final BroadcastReceiver batteryReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            if (!isGuardEnabled(context)) {
                shutdownSelfCleanly();
                return;
            }
            String action = intent.getAction();
            SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);

            if (Intent.ACTION_POWER_CONNECTED.equals(action)) {
                if (sp.getBoolean("autoOpenOnPlug", true)) {
                    openMainActivity(context);
                }
                return;
            }

            int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            if (level < 0 || scale <= 0) return;
            int pct = Math.max(0, Math.min(100, Math.round((level * 100f) / scale)));
            float tempC = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 300) / 10f;
            int status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
            boolean charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL;

            int targetPct = sp.getInt("targetPct", 80);
            boolean fullAlarm = sp.getBoolean("fullAlarm", true);
            boolean heatAlarm = sp.getBoolean("heatAlarm", true);
            int heatLimit = sp.getInt("heatLimit", 42);
            boolean lowAlarm = sp.getBoolean("lowAlarm", false);
            int lowLimit = sp.getInt("lowLimit", 20);
            boolean autoStopUnplug = sp.getBoolean("autoStopUnplug", true);
            boolean autoOpenOnPlug = sp.getBoolean("autoOpenOnPlug", true);

            boolean justUnplugged = !firstBroadcast && wasCharging && !charging;
            if (!firstBroadcast && charging && !wasCharging && autoOpenOnPlug) {
                openMainActivity(context);
            }
            wasCharging = charging;
            firstBroadcast = false;

            updateNotification(pct, tempC, targetPct, charging);

            if (autoStopUnplug && shouldStopOnUnplug(justUnplugged, charging)) {
                stopAlarm();
            }

            if (!charging || pct < targetPct) {
                lastTriggeredTarget = -1;
            }
            if (!charging || pct < 98) {
                lastTriggeredFull100 = false;
            }
            if (charging || pct > lowLimit + 2) {
                lastLowAlarmTime = 0L;
            }

            long now = System.currentTimeMillis();
            if (fullAlarm && charging) {
                if ((pct >= 100 || status == BatteryManager.BATTERY_STATUS_FULL) && targetPct < 100 && !lastTriggeredFull100) {
                    lastTriggeredFull100 = true;
                    lastTriggeredTarget = targetPct;
                    String msg = buildVoiceMessage(context, "charge_full", Math.max(pct, 100), tempC);
                    playAlarmInternal(context, msg, "full", false, false);
                    return;
                }
                if (pct >= targetPct && lastTriggeredTarget != targetPct) {
                    lastTriggeredTarget = targetPct;
                    boolean isFull100 = pct >= 100 || status == BatteryManager.BATTERY_STATUS_FULL;
                    if (isFull100) lastTriggeredFull100 = true;
                    String msg = buildVoiceMessage(context, isFull100 ? "charge_full" : "full", pct, tempC);
                    playAlarmInternal(context, msg, "full", false, false);
                    return;
                }
            }
            if (heatAlarm && tempC >= heatLimit && (now - lastHeatAlarmTime > 180000L)) {
                lastHeatAlarmTime = now;
                String msg = buildVoiceMessage(context, "heat", pct, tempC);
                playAlarmInternal(context, msg, "heat", false, false);
            } else if (lowAlarm && !charging && pct > 0 && pct <= lowLimit && (now - lastLowAlarmTime > 300000L)) {
                lastLowAlarmTime = now;
                String msg = buildVoiceMessage(context, "low", pct, tempC);
                playAlarmInternal(context, msg, "low", false, false);
            }
        }
    };

    private void openMainActivity(Context context) {
        try {
            Intent launch = new Intent(context, MainActivity.class);
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            context.startActivity(launch);
        } catch (Exception ignored) {}
    }

    public static String normalizeSlot(String raw) {
        if ("heat".equals(raw)) return "heat";
        if ("low".equals(raw)) return "low";
        if ("voice".equals(raw)) return "voice";
        return "full";
    }

    public static String normalizeStyle(String raw) {
        if (raw == null) return "female_aria";
        switch (raw) {
            case "female_aria":
            case "female_maya":
            case "male_atlas":
            case "male_liam":
            case "custom_voice":
                return raw;
            case "hero":
            case "boss":
            case "butler":
            case "jarvis":
            case "bhai":
                return "male_atlas";
            default:
                return "female_aria";
        }
    }

    public static String normalizeGender(String raw, String style) {
        if ("custom".equals(raw) || "custom_voice".equals(style)) return "custom";
        if ("male".equals(raw) || "male_atlas".equals(style) || "male_liam".equals(style)) return "male";
        return "female";
    }

    public static String normalizeBoostLevel(String raw) {
        if ("normal".equals(raw)) return "normal";
        if ("high".equals(raw)) return "high";
        return "max";
    }

    public static String normalizeBgTone(String raw) {
        if ("soft_bell".equals(raw)) return "soft_bell";
        if ("pulse".equals(raw)) return "pulse";
        if ("radar".equals(raw)) return "radar";
        return "system";
    }

    public static String normalizeAlertMode(String raw) {
        if ("voice_only".equals(raw)) return "voice_only";
        if ("sound_only".equals(raw)) return "sound_only";
        if ("vibrate_only".equals(raw)) return "vibrate_only";
        if ("voice_vibrate".equals(raw) || "sound_vibrate".equals(raw)) return "voice_tone";
        return "voice_tone";
    }

    public static String normalizeLangTag(String raw) {
        if (raw == null) return "en-IN";
        String cleaned = raw.trim().replace('_', '-');
        if (cleaned.isEmpty() || !cleaned.matches("^[A-Za-z]{2,3}(-[A-Za-z0-9]{2,8})*$")) {
            return "en-IN";
        }
        return cleaned;
    }

    public static void setLiveMixVolumes(Context ctx, int bgUpPct, int bgDownPct, boolean duck) {
        int up = Math.max(15, Math.min(100, bgUpPct));
        int down = Math.max(5, Math.min(60, bgDownPct));
        if (down > up - 5) down = Math.max(5, up - 5);
        synchronized (AUDIO_LOCK) {
            bgVolUp = up / 100f;
            bgVolDown = down / 100f;
            duckEnabled = duck;
            if (alarmCurrentlyActive) {
                float target = (duckEnabled && voiceCurrentlySpeaking) ? bgVolDown : bgVolUp;
                bgVolCurrent = target;
                duckRampGeneration++;
                setBgVolumeImmediateLocked(target);
            }
        }
    }

    private static float fallbackPitchFor(String style) {
        if ("female_maya".equals(style)) return 1.15f;
        if ("male_atlas".equals(style)) return 0.85f;
        if ("male_liam".equals(style)) return 0.93f;
        return 1.08f;
    }

    private static float nativePitchFor(String style) {
        if ("female_maya".equals(style)) return 1.05f;
        if ("male_atlas".equals(style)) return 0.96f;
        if ("male_liam".equals(style)) return 1.02f;
        return 1.00f;
    }

    private static float rateFor(String style) {
        if ("female_maya".equals(style)) return 1.01f;
        if ("male_atlas".equals(style)) return 0.95f;
        if ("male_liam".equals(style)) return 0.99f;
        return 0.97f;
    }

    public static String buildVoiceMessage(Context ctx, String alarmType, int pct, float tempC) {
        SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREFS, MODE_PRIVATE);
        String lang = normalizeLangTag(sp.getString("voiceLang", "en-IN"));
        String baseLang = lang.toLowerCase(Locale.US);
        int dash = baseLang.indexOf('-');
        if (dash > 0) baseLang = baseLang.substring(0, dash);

        String pctStr = String.valueOf(pct);
        String tempStr = String.format(Locale.US, "%.1f", tempC);

        String tpl = "";
        if ("heat".equals(alarmType)) {
            tpl = sp.getString("tplHeat", "");
            if (tpl == null || tpl.trim().isEmpty()) {
                if ("ta".equals(baseLang)) {
                    tpl = "\u0b8e\u0b9a\u0bcd\u0b9a\u0bb0\u0bbf\u0b95\u0bcd\u0b95\u0bc8! \u0baa\u0bc7\u0b9f\u0bcd\u0b9f\u0bb0\u0bbf \u0bb5\u0bc6\u0baa\u0bcd\u0baa\u0bae\u0bcd {temp} \u0b9f\u0bbf\u0b95\u0bbf\u0bb0\u0bbf. \u0b9a\u0bbe\u0bb0\u0bcd\u0b9c\u0bb0\u0bc8 \u0b85\u0b95\u0bb1\u0bcd\u0bb1\u0bbf \u0b95\u0bc1\u0bb3\u0bbf\u0bb0 \u0bb5\u0bc8\u0b95\u0bcd\u0b95\u0bb5\u0bc1\u0bae\u0bcd.";
                } else if ("hi".equals(baseLang)) {
                    tpl = "\u091a\u0947\u0924\u093e\u0935\u0928\u0940! \u092c\u0948\u091f\u0930\u0940 \u0915\u093e \u0924\u093e\u092a\u092e\u093e\u0928 {temp} \u0921\u093f\u0917\u094d\u0930\u0940 \u0939\u0948\u0964 \u0915\u0943\u092a\u092f\u093e \u091a\u093e\u0930\u094d\u091c\u0930 \u0939\u091f\u093e\u090f\u0902\u0964";
                } else {
                    tpl = "Warning! Battery heat {temp} degrees. Please unplug and cool down.";
                }
            }
        } else if ("low".equals(alarmType)) {
            tpl = sp.getString("tplLow", "");
            if (tpl == null || tpl.trim().isEmpty()) {
                if ("ta".equals(baseLang)) {
                    tpl = "\u0baa\u0bc7\u0b9f\u0bcd\u0b9f\u0bb0\u0bbf \u0b95\u0bc1\u0bb1\u0bc8\u0ba8\u0bcd\u0ba4\u0bc1\u0bb3\u0bcd\u0bb3\u0ba4\u0bc1. {pct} \u0b9a\u0ba4\u0bb5\u0bc0\u0ba4\u0bae\u0bcd \u0b89\u0bb3\u0bcd\u0bb3\u0ba4\u0bc1. \u0b9a\u0bbe\u0bb0\u0bcd\u0b9c\u0bcd \u0baa\u0bcb\u0b9f\u0bb5\u0bc1\u0bae\u0bcd.";
                } else if ("hi".equals(baseLang)) {
                    tpl = "\u092c\u0948\u091f\u0930\u0940 \u0915\u092e \u0939\u0948\u0964 {pct} \u092a\u094d\u0930\u0924\u093f\u0936\u0924 \u092c\u091a\u0940 \u0939\u0948\u0964 \u0915\u0943\u092a\u092f\u093e \u091a\u093e\u0930\u094d\u091c\u0930 \u0932\u0917\u093e\u090f\u0902\u0964";
                } else {
                    tpl = "Battery down. {pct} percent left. Please plug in your charger.";
                }
            }
        } else if ("charge_full".equals(alarmType) || pct >= 100) {
            tpl = sp.getString("tplFull", "");
            if (tpl == null || tpl.trim().isEmpty()) {
                if ("ta".equals(baseLang)) {
                    tpl = "\u0baa\u0bc7\u0b9f\u0bcd\u0b9f\u0bb0\u0bbf {pct} \u0b9a\u0ba4\u0bb5\u0bc0\u0ba4\u0bae\u0bcd \u0b8e\u0b9f\u0bcd\u0b9f\u0bbf\u0baf\u0ba4\u0bc1. \u0b9a\u0bbe\u0bb0\u0bcd\u0b9c\u0bcd \u0bae\u0bc1\u0bb4\u0bc1\u0bae\u0bc8\u0baf\u0bbe\u0ba9\u0ba4\u0bc1. \u0b9a\u0bbe\u0bb0\u0bcd\u0b9c\u0bb0\u0bc8 \u0b85\u0b95\u0bb1\u0bcd\u0bb1\u0bb5\u0bc1\u0bae\u0bcd.";
                } else if ("hi".equals(baseLang)) {
                    tpl = "\u092c\u0948\u091f\u0930\u0940 {pct} \u092a\u094d\u0930\u0924\u093f\u0936\u0924 \u092a\u0939\u0941\u0902\u091a \u0917\u0908 \u0939\u0948\u0964 \u091a\u093e\u0930\u094d\u091c \u092b\u0941\u0932 \u0939\u094b \u0917\u092f\u093e \u0939\u0948\u0964 \u0915\u0943\u092a\u092f\u093e \u091a\u093e\u0930\u094d\u091c\u0930 \u0939\u091f\u093e\u090f\u0902\u0964";
                } else {
                    tpl = "Battery {pct} percent reached. Charge full. Please unplug your charger.";
                }
            }
        } else {
            tpl = sp.getString("tplReached", "");
            if (tpl == null || tpl.trim().isEmpty()) {
                if ("ta".equals(baseLang)) {
                    tpl = "\u0baa\u0bc7\u0b9f\u0bcd\u0b9f\u0bb0\u0bbf {pct} \u0b9a\u0ba4\u0bb5\u0bc0\u0ba4\u0bae\u0bcd \u0b8e\u0b9f\u0bcd\u0b9f\u0bbf\u0baf\u0ba4\u0bc1. \u0ba4\u0baf\u0bb5\u0bc1\u0b9a\u0bc6\u0baf\u0bcd\u0ba4\u0bc1 \u0b9a\u0bbe\u0bb0\u0bcd\u0b9c\u0bb0\u0bc8 \u0b85\u0b95\u0bb1\u0bcd\u0bb1\u0bb5\u0bc1\u0bae\u0bcd.";
                } else if ("hi".equals(baseLang)) {
                    tpl = "\u092c\u0948\u091f\u0930\u0940 {pct} \u092a\u094d\u0930\u0924\u093f\u0936\u0924 \u092a\u0939\u0941\u0902\u091a \u0917\u0908 \u0939\u0948\u0964 \u0915\u0943\u092a\u092f\u093e \u091a\u093e\u0930\u094d\u091c\u0930 \u0939\u091f\u093e\u090f\u0902\u0964";
                } else {
                    tpl = "Battery {pct} percent reached. Please unplug your charger.";
                }
            }
        }
        return tpl.replace("{pct}", pctStr).replace("{temp}", tempStr);
    }

    private static String detectVoiceGender(Voice v) {
        try {
            StringBuilder sb = new StringBuilder();
            if (v.getName() != null) sb.append(v.getName().toLowerCase(Locale.US)).append(' ');
            Set<String> feats = v.getFeatures();
            if (feats != null) {
                for (String f : feats) {
                    if (f != null) sb.append(f.toLowerCase(Locale.US)).append(' ');
                }
            }
            String s = sb.toString();
            if (s.contains("female") || s.contains("woman") || s.contains("girl")
                || s.contains("-f-") || s.contains("_f_") || s.contains("#f") || s.contains("f00")) {
                return "female";
            }
            if (s.contains("male") || s.contains("man") || s.contains("boy")
                || s.contains("-m-") || s.contains("_m_") || s.contains("#m") || s.contains("m00")) {
                return "male";
            }
        } catch (Exception ignored) {}
        return "unknown";
    }

    private static boolean selectBestOfflineVoice(TextToSpeech tts, Locale target, String wantGender, int variantIndex) {
        try {
            Set<Voice> voices = tts.getVoices();
            if (voices == null || voices.isEmpty()) return false;
            String wantLang = target.getLanguage();
            String wantCountry = target.getCountry();

            List<Voice> genderMatched = new ArrayList<>();
            List<Voice> allMatched = new ArrayList<>();

            for (Voice v : voices) {
                if (v == null || v.getLocale() == null) continue;
                if (!wantLang.equalsIgnoreCase(v.getLocale().getLanguage())) continue;
                if (v.isNetworkConnectionRequired()) continue;
                Set<String> feats = v.getFeatures();
                if (feats != null && feats.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)) continue;
                allMatched.add(v);
                String g = detectVoiceGender(v);
                if (wantGender != null && wantGender.equals(g)) {
                    genderMatched.add(v);
                }
            }

            List<Voice> pool = !genderMatched.isEmpty() ? genderMatched : allMatched;
            if (pool.isEmpty()) return false;

            Collections.sort(pool, (a, b) -> {
                int sa = a.getQuality();
                int sb = b.getQuality();
                if (wantCountry != null && !wantCountry.isEmpty()) {
                    if (wantCountry.equalsIgnoreCase(a.getLocale().getCountry())) sa += 1000;
                    if (wantCountry.equalsIgnoreCase(b.getLocale().getCountry())) sb += 1000;
                }
                if (sb != sa) return Integer.compare(sb, sa);
                String na = a.getName() != null ? a.getName() : "";
                String nb = b.getName() != null ? b.getName() : "";
                return na.compareTo(nb);
            });

            int idx = Math.max(0, variantIndex) % pool.size();
            Voice chosen = pool.get(idx);
            tts.setVoice(chosen);
            return !genderMatched.isEmpty();
        } catch (Exception ignored) {
            return false;
        }
    }

    private static void setBgVolumeImmediateLocked(float vol) {
        float v = Math.max(0.05f, Math.min(1.0f, vol));
        if (activeBgPlayer != null) {
            try { activeBgPlayer.setVolume(v, v); } catch (Exception ignored) {}
        }
        if (activeBgTrack != null) {
            try { activeBgTrack.setVolume(v); } catch (Exception ignored) {}
        }
    }

    private static void rampBgVolumeLocked(float targetVol, int durationMs, int mySession) {
        final float to = Math.max(0.05f, Math.min(1.0f, targetVol));
        final float from = Math.max(0.05f, Math.min(1.0f, bgVolCurrent));
        final int gen = ++duckRampGeneration;
        if (Math.abs(to - from) < 0.01f || durationMs <= 20) {
            bgVolCurrent = to;
            setBgVolumeImmediateLocked(to);
            return;
        }
        final int steps = Math.max(4, Math.min(18, durationMs / 20));
        final long stepMs = Math.max(16L, durationMs / steps);
        for (int i = 1; i <= steps; i++) {
            final int step = i;
            mainHandler.postDelayed(() -> {
                synchronized (AUDIO_LOCK) {
                    if (mySession != alarmSessionId || !alarmCurrentlyActive || gen != duckRampGeneration) return;
                    float t = step / (float) steps;
                    float eased = 1f - (1f - t) * (1f - t);
                    float v = from + (to - from) * eased;
                    bgVolCurrent = v;
                    setBgVolumeImmediateLocked(v);
                }
            }, step * stepMs);
        }
    }

    private static boolean startSynthBgTrackLocked(String toneId, float initialVol) {
        try {
            releaseBgTrackLocked();
            int sr = 22050;
            int totalMs;
            double[] freqs;
            double[] starts;
            double[] durs;
            if ("pulse".equals(toneId)) {
                totalMs = 1200;
                freqs = new double[]{587.33, 880.0, 587.33, 880.0};
                starts = new double[]{0.0, 0.0, 0.24, 0.24};
                durs = new double[]{0.18, 0.18, 0.22, 0.22};
            } else if ("radar".equals(toneId)) {
                totalMs = 1400;
                freqs = new double[]{1046.5, 1046.5, 1318.51};
                starts = new double[]{0.0, 0.16, 0.34};
                durs = new double[]{0.12, 0.12, 0.28};
            } else {
                totalMs = 1800;
                freqs = new double[]{523.25, 659.25, 783.99, 1046.5};
                starts = new double[]{0.0, 0.08, 0.16, 0.28};
                durs = new double[]{0.65, 0.62, 0.65, 0.78};
            }
            int samples = (sr * totalMs) / 1000;
            short[] pcm = new short[samples];
            for (int i = 0; i < samples; i++) {
                double sec = i / (double) sr;
                double sum = 0.0;
                for (int n = 0; n < freqs.length; n++) {
                    double dt = sec - starts[n];
                    if (dt >= 0.0 && dt < durs[n]) {
                        double env = dt < 0.012 ? (dt / 0.012) : Math.exp(-5.0 * (dt - 0.012) / durs[n]);
                        sum += Math.sin(2.0 * Math.PI * freqs[n] * dt) * env * 0.28;
                    }
                }
                if (sum > 0.90) sum = 0.90;
                if (sum < -0.90) sum = -0.90;
                pcm[i] = (short) (sum * 32767.0);
            }
            AudioTrack track = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build())
                .setAudioFormat(new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sr)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build())
                .setBufferSizeInBytes(pcm.length * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build();
            track.write(pcm, 0, pcm.length);
            track.setLoopPoints(0, pcm.length, -1);
            float v = Math.max(0.05f, Math.min(1.0f, initialVol));
            track.setVolume(v);
            track.play();
            activeBgTrack = track;
            return true;
        } catch (Throwable ignored) {
            releaseBgTrackLocked();
            return false;
        }
    }

    private static boolean startBgMediaPlayerLocked(Context appCtx, Uri uri, float initialVol) {
        try {
            releaseBgPlayerLocked();
            MediaPlayer mp = new MediaPlayer();
            mp.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build());
            mp.setDataSource(appCtx, uri);
            mp.setLooping(true);
            float v = Math.max(0.05f, Math.min(1.0f, initialVol));
            mp.setVolume(v, v);
            mp.prepare();
            mp.start();
            activeBgPlayer = mp;
            return true;
        } catch (Exception ignored) {
            releaseBgPlayerLocked();
            return false;
        }
    }

    private static boolean startBackgroundAlarmLocked(Context appCtx, SharedPreferences sp, String slot, String toneId, float initialVol) {
        String customUriStr = sp.getString("toneUri_" + slot, "");
        if (customUriStr != null && !customUriStr.isEmpty()) {
            try {
                if (startBgMediaPlayerLocked(appCtx, Uri.parse(customUriStr), initialVol)) {
                    return true;
                }
            } catch (Exception ignored) {}
        }
        if ("soft_bell".equals(toneId) || "pulse".equals(toneId) || "radar".equals(toneId)) {
            return startSynthBgTrackLocked(toneId, initialVol);
        }
        try {
            Uri sysUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM);
            if (sysUri == null) sysUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE);
            if (sysUri != null && startBgMediaPlayerLocked(appCtx, sysUri, initialVol)) {
                return true;
            }
        } catch (Exception ignored) {}
        return startSynthBgTrackLocked("soft_bell", initialVol);
    }

    private static void releaseBgPlayerLocked() {
        if (activeBgPlayer != null) {
            try { if (activeBgPlayer.isPlaying()) activeBgPlayer.stop(); } catch (Exception ignored) {}
            try { activeBgPlayer.release(); } catch (Exception ignored) {}
            activeBgPlayer = null;
        }
    }

    private static void releaseBgTrackLocked() {
        if (activeBgTrack != null) {
            try { activeBgTrack.stop(); } catch (Exception ignored) {}
            try { activeBgTrack.release(); } catch (Exception ignored) {}
            activeBgTrack = null;
        }
    }

    private static void releaseVoicePlayerLocked() {
        if (activeVoicePlayer != null) {
            try { if (activeVoicePlayer.isPlaying()) activeVoicePlayer.stop(); } catch (Exception ignored) {}
            try { activeVoicePlayer.release(); } catch (Exception ignored) {}
            activeVoicePlayer = null;
        }
    }

    private static void releaseVoiceLoudnessLocked() {
        if (activeVoiceLoudness != null) {
            try { activeVoiceLoudness.setEnabled(false); } catch (Throwable ignored) {}
            try { activeVoiceLoudness.release(); } catch (Throwable ignored) {}
            activeVoiceLoudness = null;
        }
    }

    private static void attachVoiceLoudnessLocked(int audioSessionId, String boostLevel) {
        releaseVoiceLoudnessLocked();
        if (audioSessionId <= 0 || audioSessionId == AudioManager.ERROR) return;
        int gainMb = 0;
        if ("max".equals(boostLevel)) gainMb = 650;
        else if ("high".equals(boostLevel)) gainMb = 350;
        if (gainMb <= 0) return;
        try {
            LoudnessEnhancer le = new LoudnessEnhancer(audioSessionId);
            le.setTargetGain(gainMb);
            le.setEnabled(true);
            activeVoiceLoudness = le;
        } catch (Throwable ignored) {
            releaseVoiceLoudnessLocked();
        }
    }

    public static void playAlarm(Context ctx, String fallbackMessage, String alarmType) {
        Context appCtx = ctx.getApplicationContext();
        SharedPreferences sp = appCtx.getSharedPreferences(PREFS, MODE_PRIVATE);
        int pct = sp.getInt("targetPct", 80);
        float tempC = (float) sp.getInt("heatLimit", 42);
        try {
            Intent sticky = appCtx.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (sticky != null) {
                int level = sticky.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = sticky.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                if (level >= 0 && scale > 0) pct = Math.round((level * 100f) / scale);
                tempC = sticky.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 300) / 10f;
            }
        } catch (Exception ignored) {}
        String msgType = ("charge_full".equals(alarmType) || "heat".equals(alarmType) || "low".equals(alarmType))
            ? alarmType : (pct >= 100 ? "charge_full" : "full");
        String msg = buildVoiceMessage(appCtx, msgType, pct, tempC);
        playAlarmInternal(appCtx, msg, normalizeSlot(alarmType), false, false);
    }

    public static void playAlarmTest(Context ctx, String alarmType) {
        Context appCtx = ctx.getApplicationContext();
        SharedPreferences sp = appCtx.getSharedPreferences(PREFS, MODE_PRIVATE);
        boolean isChargeFull = "charge_full".equals(alarmType);
        String slot = normalizeSlot(alarmType);
        int pct = isChargeFull ? 100 : ("low".equals(slot) ? sp.getInt("lowLimit", 20) : sp.getInt("targetPct", 80));
        float tempC = (float) sp.getInt("heatLimit", 42);
        String msgType = isChargeFull ? "charge_full" : ("voice".equals(slot) ? "full" : slot);
        String msg = buildVoiceMessage(appCtx, msgType, pct, tempC);
        playAlarmInternal(appCtx, msg, "voice".equals(slot) ? "full" : slot, true, false);
    }

    public static void speakVoiceOnly(Context ctx, String alarmType) {
        Context appCtx = ctx.getApplicationContext();
        SharedPreferences sp = appCtx.getSharedPreferences(PREFS, MODE_PRIVATE);
        boolean isChargeFull = "charge_full".equals(alarmType);
        String slot = normalizeSlot(alarmType);
        int pct = isChargeFull ? 100 : ("low".equals(slot) ? sp.getInt("lowLimit", 20) : sp.getInt("targetPct", 80));
        float tempC = (float) sp.getInt("heatLimit", 42);
        String msgType = isChargeFull ? "charge_full" : ("voice".equals(slot) ? "full" : slot);
        String msg = buildVoiceMessage(appCtx, msgType, pct, tempC);
        playAlarmInternal(appCtx, msg, "voice".equals(slot) ? "full" : slot, true, true);
    }

    @SuppressWarnings("deprecation")
    private static void playAlarmInternal(Context ctx, String voiceMessage, String alarmType, boolean isTest, boolean voicePreviewOnly) {
        synchronized (AUDIO_LOCK) {
            try {
                Context appCtx = ctx.getApplicationContext();
                appCtxForAudio = appCtx;
                String slot = ("heat".equals(alarmType) || "low".equals(alarmType)) ? alarmType : "full";
                long now = System.currentTimeMillis();
                if (!isTest && !voicePreviewOnly && alarmCurrentlyActive && slot.equals(lastTriggeredType) && (now - lastTriggeredMs) < 4000L) {
                    return;
                }
                lastTriggeredType = slot;
                lastTriggeredMs = now;

                stopAlarmLocked(false);
                final int mySession = ++alarmSessionId;
                alarmCurrentlyActive = true;
                activeAlarmIsTest = isTest;
                activeAlarmIsVoicePreview = voicePreviewOnly;
                voiceCurrentlySpeaking = false;

                SharedPreferences sp = appCtx.getSharedPreferences(PREFS, MODE_PRIVATE);
                String rawMode = sp.getString("alertMode", "voice_tone");
                String alertMode = normalizeAlertMode(rawMode);
                String boostLevel = normalizeBoostLevel(sp.getString("voiceBoostLevel", "max"));
                String bgToneId = normalizeBgTone(sp.getString("bgToneId", "system"));
                int bgUpPct = Math.max(15, Math.min(100, sp.getInt("bgVolumePct", 75)));
                int bgDownPct = Math.max(5, Math.min(60, sp.getInt("bgDuckPct", 22)));
                if (bgDownPct > bgUpPct - 5) bgDownPct = Math.max(5, bgUpPct - 5);
                bgVolUp = bgUpPct / 100f;
                bgVolDown = bgDownPct / 100f;
                bgVolCurrent = bgVolUp;
                duckEnabled = sp.getBoolean("duckEnabled", true);
                boolean duckExternal = sp.getBoolean("duckExternalMedia", true);
                boolean vibrateOnAlarm = sp.getBoolean("vibrateOnAlarm", false)
                    || "voice_vibrate".equals(rawMode) || "sound_vibrate".equals(rawMode);

                boolean playBg = !voicePreviewOnly && ("voice_tone".equals(alertMode) || "sound_only".equals(alertMode));
                boolean playVoice = voicePreviewOnly || "voice_tone".equals(alertMode) || "voice_only".equals(alertMode);
                boolean doVibrate = !voicePreviewOnly && ("vibrate_only".equals(alertMode) || vibrateOnAlarm);

                if (playBg || playVoice) {
                    requestAlarmAudioFocus(appCtx, duckExternal);
                    boostAlarmStreamIfNeeded(appCtx, boostLevel, playVoice);
                }

                boolean bgStarted = false;
                if (playBg) {
                    bgStarted = startBackgroundAlarmLocked(appCtx, sp, slot, bgToneId, bgVolUp);
                }

                activeHasBgOrVibe = bgStarted || doVibrate;
                if (!voicePreviewOnly) {
                    refreshNotificationSafe();
                }

                if (doVibrate) {
                    activeVibrator = (Vibrator) appCtx.getSystemService(Context.VIBRATOR_SERVICE);
                    if (activeVibrator != null && activeVibrator.hasVibrator()) {
                        long[] pattern = {0, 420, 300, 420, 620};
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            activeVibrator.vibrate(VibrationEffect.createWaveform(pattern, 0));
                        } else {
                            @SuppressWarnings("deprecation")
                            long[] p = pattern;
                            activeVibrator.vibrate(p, 0);
                        }
                    }
                }

                if (playVoice) {
                    final long leadDelayMs = bgStarted ? 320L : 40L;
                    final boolean hasBg = bgStarted;
                    mainHandler.postDelayed(() -> {
                        synchronized (AUDIO_LOCK) {
                            if (mySession != alarmSessionId || !alarmCurrentlyActive) return;
                            startVoiceLayerLocked(appCtx, sp, voiceMessage, boostLevel, mySession, voicePreviewOnly, hasBg);
                        }
                    }, leadDelayMs);
                }
            } catch (Exception ignored) {}
        }
    }

    private static void onVoiceSpeechStartLocked(int mySession, boolean hasBg) {
        if (mySession != alarmSessionId || !alarmCurrentlyActive || voiceCurrentlySpeaking) return;
        voiceCurrentlySpeaking = true;
        if (duckEnabled && hasBg) {
            rampBgVolumeLocked(bgVolDown, 180, mySession);
        }
    }

    private static void onVoiceSpeechEndLocked(int mySession, boolean hasBg) {
        if (mySession != alarmSessionId || !alarmCurrentlyActive || !voiceCurrentlySpeaking) return;
        voiceCurrentlySpeaking = false;
        if (duckEnabled && hasBg) {
            rampBgVolumeLocked(bgVolUp, 320, mySession);
        }
    }

    private static void startVoiceLayerLocked(
        Context appCtx,
        SharedPreferences sp,
        String message,
        String boostLevel,
        int mySession,
        boolean voicePreviewOnly,
        boolean hasBg
    ) {
        String style = normalizeStyle(sp.getString("voiceStyle", "female_aria"));
        if ("custom_voice".equals(style)) {
            String voiceUriStr = sp.getString("toneUri_voice", "");
            if (voiceUriStr != null && !voiceUriStr.isEmpty()) {
                int maxRepeats = voicePreviewOnly ? 1 : 12;
                int[] count = {0};
                if (playCustomVoiceOnceLocked(appCtx, Uri.parse(voiceUriStr), boostLevel, mySession, voicePreviewOnly, hasBg, count, maxRepeats)) {
                    return;
                }
            }
            style = "female_aria";
        }
        startTtsAnnouncementLocked(appCtx, sp, style, message, boostLevel, mySession, voicePreviewOnly, hasBg);
    }

    private static boolean playCustomVoiceOnceLocked(
        Context appCtx,
        Uri voiceUri,
        String boostLevel,
        int mySession,
        boolean voicePreviewOnly,
        boolean hasBg,
        int[] count,
        int maxRepeats
    ) {
        try {
            releaseVoicePlayerLocked();
            MediaPlayer vp = new MediaPlayer();
            vp.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build());
            vp.setDataSource(appCtx, voiceUri);
            vp.setLooping(false);
            vp.setVolume(1.0f, 1.0f);
            vp.prepare();
            attachVoiceLoudnessLocked(vp.getAudioSessionId(), boostLevel);
            vp.setOnCompletionListener(mp -> {
                synchronized (AUDIO_LOCK) {
                    releaseVoicePlayerLocked();
                    onVoiceSpeechEndLocked(mySession, hasBg);
                    if (mySession != alarmSessionId || !alarmCurrentlyActive) return;
                    if (voicePreviewOnly || (count[0] >= maxRepeats && !activeHasBgOrVibe)) {
                        mainHandler.postDelayed(() -> {
                            synchronized (AUDIO_LOCK) {
                                if (mySession == alarmSessionId) stopAlarmLocked(true);
                            }
                        }, 200L);
                        return;
                    }
                    if (count[0] < maxRepeats) {
                        mainHandler.postDelayed(() -> {
                            synchronized (AUDIO_LOCK) {
                                if (mySession != alarmSessionId || !alarmCurrentlyActive) return;
                                playCustomVoiceOnceLocked(appCtx, voiceUri, boostLevel, mySession, false, hasBg, count, maxRepeats);
                            }
                        }, 2800L);
                    }
                }
            });
            vp.setOnErrorListener((mp, what, extra) -> {
                synchronized (AUDIO_LOCK) {
                    releaseVoicePlayerLocked();
                    onVoiceSpeechEndLocked(mySession, hasBg);
                    if (voicePreviewOnly && mySession == alarmSessionId) stopAlarmLocked(true);
                }
                return true;
            });
            count[0]++;
            onVoiceSpeechStartLocked(mySession, hasBg);
            vp.start();
            activeVoicePlayer = vp;
            return true;
        } catch (Exception ignored) {
            releaseVoicePlayerLocked();
            onVoiceSpeechEndLocked(mySession, hasBg);
            return false;
        }
    }

    @SuppressWarnings("deprecation")
    private static void requestAlarmAudioFocus(Context appCtx, boolean duckExternal) {
        try {
            AudioManager am = (AudioManager) appCtx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            int gainType = duckExternal
                ? AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
                : AudioManager.AUDIOFOCUS_GAIN_TRANSIENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                AudioFocusRequest req = new AudioFocusRequest.Builder(gainType)
                    .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build())
                    .setAcceptsDelayedFocusGain(false)
                    .setWillPauseWhenDucked(false)
                    .build();
                activeFocusRequest = req;
                am.requestAudioFocus(req);
            } else {
                am.requestAudioFocus(null, AudioManager.STREAM_ALARM, gainType);
            }
        } catch (Exception ignored) {}
    }

    @SuppressWarnings("deprecation")
    private static void abandonAlarmAudioFocus(Context appCtx) {
        try {
            if (appCtx == null) return;
            AudioManager am = (AudioManager) appCtx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && activeFocusRequest instanceof AudioFocusRequest) {
                am.abandonAudioFocusRequest((AudioFocusRequest) activeFocusRequest);
                activeFocusRequest = null;
            } else {
                am.abandonAudioFocus(null);
            }
        } catch (Exception ignored) {}
    }

    private static void boostAlarmStreamIfNeeded(Context appCtx, String boostLevel, boolean hasVoice) {
        try {
            AudioManager am = (AudioManager) appCtx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            int maxVol = am.getStreamMaxVolume(AudioManager.STREAM_ALARM);
            int curVol = am.getStreamVolume(AudioManager.STREAM_ALARM);
            if (savedAlarmVol < 0) {
                savedAlarmVol = curVol;
            }
            float ratio = "max".equals(boostLevel) ? 1.0f : ("high".equals(boostLevel) ? 0.90f : 0.78f);
            int targetVol = Math.max(curVol, Math.min(maxVol, Math.round(maxVol * ratio)));
            if ("max".equals(boostLevel) && hasVoice) {
                targetVol = maxVol;
            }
            if (targetVol > curVol) {
                am.setStreamVolume(AudioManager.STREAM_ALARM, targetVol, 0);
            }
        } catch (Exception ignored) {}
    }

    private static void restoreAlarmStreamVolume(Context appCtx) {
        if (savedAlarmVol < 0 || appCtx == null) return;
        try {
            AudioManager am = (AudioManager) appCtx.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                am.setStreamVolume(AudioManager.STREAM_ALARM, savedAlarmVol, 0);
            }
        } catch (Exception ignored) {}
        savedAlarmVol = -1;
    }

    private static void startTtsAnnouncementLocked(
        Context appCtx,
        SharedPreferences sp,
        String style,
        String message,
        String boostLevel,
        int mySession,
        boolean voicePreviewOnly,
        boolean hasBg
    ) {
        if (message == null || message.trim().isEmpty()) return;
        final String langTag = normalizeLangTag(sp.getString("voiceLang", "en-IN"));
        final String gender = normalizeGender(sp.getString("voiceGender", "female"), style);
        final int variant = Math.max(0, Math.min(1, sp.getInt("voiceVariant",
            ("female_maya".equals(style) || "male_liam".equals(style)) ? 1 : 0)));
        final int maxRepeats = voicePreviewOnly ? 1 : 12;
        final int[] spokenCount = {0};

        final TextToSpeech[] holder = new TextToSpeech[1];
        holder[0] = new TextToSpeech(appCtx, status -> {
            synchronized (AUDIO_LOCK) {
                if (status != TextToSpeech.SUCCESS || mySession != alarmSessionId || !alarmCurrentlyActive) {
                    if (holder[0] != null) {
                        try { holder[0].shutdown(); } catch (Exception ignored) {}
                    }
                    onVoiceSpeechEndLocked(mySession, hasBg);
                    if (voicePreviewOnly && mySession == alarmSessionId) {
                        stopAlarmLocked(true);
                    }
                    return;
                }
                TextToSpeech tts = holder[0];
                activeTts = tts;
                try {
                    tts.setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build());

                    Locale targetLocale = Locale.forLanguageTag(langTag);
                    int langRes = tts.setLanguage(targetLocale);
                    if (langRes == TextToSpeech.LANG_MISSING_DATA || langRes == TextToSpeech.LANG_NOT_SUPPORTED) {
                        String base = targetLocale.getLanguage();
                        if (base != null && !base.isEmpty()) {
                            Locale baseLoc = new Locale(base);
                            int baseRes = tts.setLanguage(baseLoc);
                            if (baseRes != TextToSpeech.LANG_MISSING_DATA && baseRes != TextToSpeech.LANG_NOT_SUPPORTED) {
                                targetLocale = baseLoc;
                                langRes = baseRes;
                            }
                        }
                    }
                    if (langRes == TextToSpeech.LANG_MISSING_DATA || langRes == TextToSpeech.LANG_NOT_SUPPORTED) {
                        targetLocale = new Locale("en", "IN");
                        int inRes = tts.setLanguage(targetLocale);
                        if (inRes == TextToSpeech.LANG_MISSING_DATA || inRes == TextToSpeech.LANG_NOT_SUPPORTED) {
                            targetLocale = Locale.US;
                            tts.setLanguage(targetLocale);
                        }
                    }

                    boolean matchedGender = selectBestOfflineVoice(tts, targetLocale, gender, variant);
                    tts.setPitch(matchedGender ? nativePitchFor(style) : fallbackPitchFor(style));
                    tts.setSpeechRate(rateFor(style));

                    final Bundle params = new Bundle();
                    params.putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_ALARM);
                    params.putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f);

                    try {
                        AudioManager am = (AudioManager) appCtx.getSystemService(Context.AUDIO_SERVICE);
                        if (am != null) {
                            int ttsSessionId = am.generateAudioSessionId();
                            if (ttsSessionId > 0 && ttsSessionId != AudioManager.ERROR) {
                                params.putInt(TextToSpeech.Engine.KEY_PARAM_SESSION_ID, ttsSessionId);
                                attachVoiceLoudnessLocked(ttsSessionId, boostLevel);
                            }
                        }
                    } catch (Throwable ignored) {}

                    tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                        @Override
                        public void onStart(String utteranceId) {
                            if (utteranceId == null || utteranceId.endsWith("_lead")) return;
                            synchronized (AUDIO_LOCK) {
                                onVoiceSpeechStartLocked(mySession, hasBg);
                            }
                        }

                        @Override
                        public void onDone(String utteranceId) {
                            if (utteranceId == null || utteranceId.endsWith("_lead")) return;
                            handleUtteranceFinished(mySession, voicePreviewOnly, hasBg, spokenCount, maxRepeats, message, params);
                        }

                        @SuppressWarnings("deprecation")
                        @Override
                        public void onError(String utteranceId) {
                            if (utteranceId == null || utteranceId.endsWith("_lead")) return;
                            handleUtteranceFinished(mySession, voicePreviewOnly, hasBg, spokenCount, maxRepeats, message, params);
                        }

                        @Override
                        public void onError(String utteranceId, int errorCode) {
                            if (utteranceId == null || utteranceId.endsWith("_lead")) return;
                            handleUtteranceFinished(mySession, voicePreviewOnly, hasBg, spokenCount, maxRepeats, message, params);
                        }
                    });

                    spokenCount[0] = 1;
                    String prefix = "chargez_tts_" + mySession + "_1";
                    onVoiceSpeechStartLocked(mySession, hasBg);
                    tts.playSilentUtterance(120L, TextToSpeech.QUEUE_FLUSH, prefix + "_lead");
                    tts.speak(message, TextToSpeech.QUEUE_ADD, params, prefix);
                } catch (Exception ignored) {
                    onVoiceSpeechEndLocked(mySession, hasBg);
                    if ((voicePreviewOnly || !activeHasBgOrVibe) && mySession == alarmSessionId) {
                        stopAlarmLocked(true);
                    }
                }
            }
        });
    }

    private static void handleUtteranceFinished(
        int mySession,
        boolean voicePreviewOnly,
        boolean hasBg,
        int[] spokenCount,
        int maxRepeats,
        String message,
        Bundle params
    ) {
        synchronized (AUDIO_LOCK) {
            onVoiceSpeechEndLocked(mySession, hasBg);
        }
        if (voicePreviewOnly || (spokenCount[0] >= maxRepeats && !activeHasBgOrVibe)) {
            mainHandler.postDelayed(() -> {
                synchronized (AUDIO_LOCK) {
                    if (mySession == alarmSessionId) {
                        stopAlarmLocked(true);
                    }
                }
            }, 220L);
            return;
        }
        if (spokenCount[0] >= maxRepeats) return;
        mainHandler.postDelayed(() -> {
            synchronized (AUDIO_LOCK) {
                if (mySession != alarmSessionId || !alarmCurrentlyActive || activeTts == null) return;
                spokenCount[0]++;
                try {
                    String prefix = "chargez_tts_" + mySession + "_" + spokenCount[0];
                    onVoiceSpeechStartLocked(mySession, hasBg);
                    activeTts.playSilentUtterance(120L, TextToSpeech.QUEUE_FLUSH, prefix + "_lead");
                    activeTts.speak(message, TextToSpeech.QUEUE_ADD, params, prefix);
                } catch (Exception ignored) {}
            }
        }, 2800L);
    }

    public static void stopAlarm() {
        synchronized (AUDIO_LOCK) {
            stopAlarmLocked(true);
        }
    }

    private static void stopAlarmLocked(boolean restoreAudio) {
        boolean wasActive = alarmCurrentlyActive && !activeAlarmIsVoicePreview;
        alarmSessionId++;
        duckRampGeneration++;
        alarmCurrentlyActive = false;
        activeAlarmIsTest = false;
        activeAlarmIsVoicePreview = false;
        activeHasBgOrVibe = false;
        voiceCurrentlySpeaking = false;
        mainHandler.removeCallbacksAndMessages(null);
        try {
            releaseVoiceLoudnessLocked();
            releaseVoicePlayerLocked();
            releaseBgPlayerLocked();
            releaseBgTrackLocked();
            if (activeVibrator != null) {
                activeVibrator.cancel();
                activeVibrator = null;
            }
            if (activeTts != null) {
                try { activeTts.stop(); } catch (Exception ignored) {}
                try { activeTts.shutdown(); } catch (Exception ignored) {}
                activeTts = null;
            }
        } catch (Exception ignored) {}
        if (restoreAudio) {
            restoreAlarmStreamVolume(appCtxForAudio);
            abandonAlarmAudioFocus(appCtxForAudio);
            if (wasActive) {
                refreshNotificationSafe();
            }
        }
    }

    private void startForegroundCompat(Notification notif) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIF_ID, notif);
        }
    }

    private void shutdownSelfCleanly() {
        isRunning = false;
        startRequested = false;
        if (activeInstance == this) activeInstance = null;
        stopAlarm();
        try {
            if (receiverRegistered) {
                unregisterReceiver(batteryReceiver);
                receiverRegistered = false;
            }
        } catch (Exception ignored) {}
        try {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } catch (Exception ignored) {}
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(NOTIF_ID);
        } catch (Exception ignored) {}
        requestTileRefresh(this);
        stopSelf();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        startForegroundCompat(buildNotification("Monitoring battery & heat..."));
        if (!isGuardEnabled(this)) {
            shutdownSelfCleanly();
            return;
        }
        isRunning = true;
        startRequested = false;
        activeInstance = this;
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_BATTERY_CHANGED);
        filter.addAction(Intent.ACTION_POWER_CONNECTED);
        ContextCompat.registerReceiver(this, batteryReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED);
        receiverRegistered = true;
        requestTileRefresh(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_STOP_ALARM.equals(action)) {
            stopAlarm();
            if (!isGuardEnabled(this)) {
                shutdownSelfCleanly();
                return START_NOT_STICKY;
            }
            refreshNotificationSafe();
            return START_STICKY;
        }
        if (ACTION_STOP.equals(action) || !isGuardEnabled(this)) {
            setGuardEnabled(this, false);
            shutdownSelfCleanly();
            return START_NOT_STICKY;
        }
        createChannel();
        isRunning = true;
        startRequested = false;
        activeInstance = this;
        startForegroundCompat(buildNotification(lastNotifText));
        if (!receiverRegistered) {
            IntentFilter filter = new IntentFilter();
            filter.addAction(Intent.ACTION_BATTERY_CHANGED);
            filter.addAction(Intent.ACTION_POWER_CONNECTED);
            ContextCompat.registerReceiver(this, batteryReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED);
            receiverRegistered = true;
        }
        requestTileRefresh(this);
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        isRunning = false;
        startRequested = false;
        if (activeInstance == this) activeInstance = null;
        try {
            if (receiverRegistered) {
                unregisterReceiver(batteryReceiver);
                receiverRegistered = false;
            }
        } catch (Exception ignored) {}
        stopAlarm();
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(NOTIF_ID);
        } catch (Exception ignored) {}
        requestTileRefresh(this);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    public static void ensureChannels(Context ctx) {
        if (ctx == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        try {
            NotificationManager nm = ctx.getApplicationContext().getSystemService(NotificationManager.class);
            if (nm == null) return;
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "ChargeZ Battery Monitor", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);

            NotificationChannel silent = new NotificationChannel(CHANNEL_SILENT_ID, "ChargeZ Silent Guard", NotificationManager.IMPORTANCE_MIN);
            silent.setShowBadge(false);
            silent.setSound(null, null);
            silent.enableVibration(false);
            silent.setLockscreenVisibility(Notification.VISIBILITY_SECRET);
            nm.createNotificationChannel(silent);
        } catch (Exception ignored) {}
    }

    private void createChannel() {
        ensureChannels(this);
    }

    private Notification buildNotification(String text) {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        boolean showNotif = isNotificationEnabled(this);
        if (!showNotif) {
            return new NotificationCompat.Builder(this, CHANNEL_SILENT_ID)
                .setContentTitle("ChargeZ")
                .setContentText("Running quietly in background")
                .setSmallIcon(R.drawable.ic_tile_chargez)
                .setContentIntent(pi)
                .setPriority(NotificationCompat.PRIORITY_MIN)
                .setVisibility(NotificationCompat.VISIBILITY_SECRET)
                .setSilent(true)
                .setShowWhen(false)
                .setOngoing(false)
                .setOnlyAlertOnce(true)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_DEFERRED)
                .build();
        }

        Intent stopGuardIntent = new Intent(this, BatteryGuardService.class);
        stopGuardIntent.setAction(ACTION_STOP);
        PendingIntent stopGuardPi = PendingIntent.getService(this, 102, stopGuardIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        boolean ringing = isAlarmActive();
        NotificationCompat.Builder builder = new NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(ringing ? "ChargeZ Alarm Ringing" : "ChargeZ Guard Active")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_tile_chargez)
            .setContentIntent(pi)
            .setOngoing(true)
            .setOnlyAlertOnce(true);

        if (ringing) {
            Intent stopAlarmIntent = new Intent(this, BatteryGuardService.class);
            stopAlarmIntent.setAction(ACTION_STOP_ALARM);
            PendingIntent stopAlarmPi = PendingIntent.getService(this, 103, stopAlarmIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            builder.addAction(0, "Stop Alarm", stopAlarmPi);
        }
        return builder.addAction(0, "Turn Off", stopGuardPi).build();
    }

    private void updateNotification(int pct, float tempC, int targetPct, boolean charging) {
        if (!isRunning || !isGuardEnabled(this)) return;
        String msg = pct + "% \u00b7 " + String.format(Locale.US, "%.1f", tempC) + "\u00b0C \u00b7 " + (charging ? "Alarm at " + targetPct + "%" : "On Battery");
        lastNotifText = msg;
        if (!isNotificationEnabled(this)) return;
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIF_ID, buildNotification(msg));
        } catch (Exception ignored) {}
    }
}
