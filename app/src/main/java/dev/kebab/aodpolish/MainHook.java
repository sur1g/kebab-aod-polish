package dev.kebab.aodpolish;

import android.app.AlarmManager;
import android.app.KeyguardManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

import java.lang.reflect.Method;
import java.util.List;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class MainHook implements IXposedHookLoadPackage {
    private static final String LTAG = "KebabAodPolish";
    private static final String PKG_SYSTEMUI = "com.android.systemui";
    private static final String PKG_OPLUS_DOZE = "org.lineageos.settings.doze";

    private static final int DISPLAY_STATE_DOZE = 3;
    private static final int DISPLAY_STATE_DOZE_SUSPEND = 4;
    private static final long MIN_REAL_PICKUP_DEBOUNCE_MS = 400L;
    private static final long FAST_PICKUP_WINDOW_MS = 2500L;

    static final String KEY_TIMEOUT_SEC = "kebab_aod_timeout_sec";
    static final String KEY_PUTDOWN_SLEEP = "kebab_aod_putdown";
    static final int DEFAULT_TIMEOUT_SEC = 300;
    static final int DEFAULT_PUTDOWN_SLEEP = 1;

    private static final String ACTION_AOD_TIMEOUT = "dev.kebab.aodpolish.ACTION_AOD_TIMEOUT";
    private static final String SUPPRESS_TOKEN = "aod_timeout";
    private static final int SUPPRESS_NONE = 0;
    private static final int SUPPRESS_AOD = 2;
    private static final long PUTDOWN_WINDOW_MS = 10_500L;
    private static final long PUTDOWN_MIN_AFTER_WAKE_MS = 500L;
    private static final int TYPE_DEVICE_ORIENTATION = 27;

    private static volatile long sLastAcceptedPickupMs = 0L;
    private static volatile boolean sSysUiHooked = false;
    private static volatile boolean sBatteryHooked = false;
    private static volatile boolean sOplusDozeHooked = false;
    private static volatile float sLastLoggedPackVoltage = -1f;
    private static AodController sController = null;

    private static void log(String msg) {
        Log.i(LTAG, msg);
        XposedBridge.log(LTAG + ": " + msg);
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (PKG_SYSTEMUI.equals(lpparam.packageName)) {
            hookSystemUi(lpparam.classLoader);
            hookBatteryStatus(lpparam.classLoader);
        } else if (PKG_OPLUS_DOZE.equals(lpparam.packageName)) {
            hookOplusDoze(lpparam.classLoader);
        }
    }

    private static int readDelayMs() {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method getInt = sp.getMethod("getInt", String.class, int.class);
            int val = (int) getInt.invoke(null, "debug.kebab.aod_delay", 0);
            if (val < 0) return 0;
            if (val > 4000) return 4000;
            return val;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private void hookSystemUi(ClassLoader cl) {
        Class<?> dozeScreenState = XposedHelpers.findClassIfExists(
                "com.android.systemui.doze.DozeScreenState", cl);
        if (dozeScreenState == null || sSysUiHooked) {
            return;
        }
        sSysUiHooked = true;

        try {
            Class<?> dozeState = XposedHelpers.findClass(
                    "com.android.systemui.doze.DozeMachine$State", cl);
            XposedHelpers.findAndHookMethod(
                    dozeScreenState,
                    "transitionTo",
                    dozeState,
                    dozeState,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                Object self = param.thisObject;
                                String oldName = String.valueOf(param.args[0]);
                                String newName = String.valueOf(param.args[1]);
                                Handler handler = (Handler) XposedHelpers.getObjectField(self, "mHandler");
                                Runnable pendingRunnable = (Runnable) XposedHelpers.getObjectField(self, "mApplyPendingScreenState");
                                int pendingState = XposedHelpers.getIntField(self, "mPendingScreenState");
                                boolean hasCb = handler != null && pendingRunnable != null && handler.hasCallbacks(pendingRunnable);

                                if ("DOZE_AOD".equals(newName)
                                        && (pendingState == DISPLAY_STATE_DOZE || pendingState == DISPLAY_STATE_DOZE_SUSPEND)
                                        && hasCb) {
                                    int delayMs = readDelayMs();
                                    handler.removeCallbacks(pendingRunnable);
                                    if (delayMs <= 0) {
                                        handler.post(pendingRunnable);
                                    } else {
                                        handler.postDelayed(pendingRunnable, delayMs);
                                    }
                                    log("Shortened " + oldName + " -> " + newName
                                            + " (pending=" + pendingState + ", delayMs=" + delayMs + ")");
                                }
                            } catch (Throwable t) {
                                log("transitionTo err: " + t);
                            }
                        }
                    });
            log("Hooked DozeScreenState.transitionTo");
        } catch (Throwable t) {
            log("Failed transitionTo: " + t);
        }
    }

    private void hookBatteryStatus(ClassLoader cl) {
        Class<?> batteryStatus = XposedHelpers.findClassIfExists(
                "com.android.settingslib.fuelgauge.BatteryStatus", cl);
        if (batteryStatus == null || sBatteryHooked) {
            return;
        }
        sBatteryHooked = true;

        try {
            XposedHelpers.findAndHookConstructor(
                    batteryStatus,
                    Intent.class,
                    boolean.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                Object self = param.thisObject;
                                float voltage = XposedHelpers.getFloatField(self, "maxChargingVoltage");
                                float current = XposedHelpers.getFloatField(self, "maxChargingCurrent");
                                if (voltage > 0f && voltage < 4_800_000f) {
                                    float packVoltage = voltage * 2f;
                                    XposedHelpers.setFloatField(self, "maxChargingVoltage", packVoltage);
                                    float packWattage;
                                    if (current > 0f) {
                                        packWattage = Math.round((current * 0.001d) * (packVoltage * 0.001d));
                                        XposedHelpers.setFloatField(self, "maxChargingWattage", packWattage);
                                    } else {
                                        float wattage = XposedHelpers.getFloatField(self, "maxChargingWattage");
                                        packWattage = wattage > 0f ? wattage * 2f : wattage;
                                        if (wattage > 0f) {
                                            XposedHelpers.setFloatField(self, "maxChargingWattage", packWattage);
                                        }
                                    }
                                    if (Math.abs(packVoltage - sLastLoggedPackVoltage) >= 100_000f) {
                                        sLastLoggedPackVoltage = packVoltage;
                                        log("2S battery fix: I=" + current + "mA, V="
                                                + (voltage / 1_000_000f) + "->" + (packVoltage / 1_000_000f)
                                                + "V, W=" + (packWattage / 1_000f) + "W");
                                    }
                                }
                            } catch (Throwable t) {
                                log("BatteryStatus err: " + t);
                            }
                        }
                    });
            log("Hooked BatteryStatus.<init> for 2S dual-cell fix");
        } catch (Throwable t) {
            log("Failed BatteryStatus.<init>: " + t);
        }
    }

    private void hookOplusDoze(ClassLoader cl) {
        if (sOplusDozeHooked) {
            return;
        }
        sOplusDozeHooked = true;

        Class<?> pickupSensor = XposedHelpers.findClassIfExists(
                "org.lineageos.settings.doze.PickupSensor", cl);
        if (pickupSensor != null) {
            try {
                XposedHelpers.findAndHookMethod(
                        pickupSensor,
                        "onSensorChanged",
                        SensorEvent.class,
                        new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                try {
                                    SensorEvent event = (SensorEvent) param.args[0];
                                    if (event == null || event.values == null || event.values.length == 0) {
                                        return;
                                    }
                                    float target = XposedHelpers.getFloatField(param.thisObject, "sensorValue");
                                    float val = event.values[0];
                                    if (Float.compare(val, target) == 0) {
                                        long now = SystemClock.elapsedRealtime();
                                        if (now - sLastAcceptedPickupMs < MIN_REAL_PICKUP_DEBOUNCE_MS) {
                                            param.setResult(null);
                                            return;
                                        }
                                        sLastAcceptedPickupMs = now;
                                        XposedHelpers.setLongField(param.thisObject, "entryTimestamp", 0L);
                                        log("PickupSensor fast-pass val=" + val);
                                    }
                                } catch (Throwable t) {
                                    log("PickupSensor err: " + t);
                                }
                            }
                        });
                log("Hooked OplusDoze PickupSensor.onSensorChanged");
            } catch (Throwable t) {
                log("Failed PickupSensor: " + t);
            }
        }

        Class<?> receiver = XposedHelpers.findClassIfExists(
                "org.lineageos.settings.doze.BootCompletedReceiver", cl);
        if (receiver != null) {
            try {
                XposedHelpers.findAndHookMethod(
                        receiver,
                        "onReceive",
                        Context.class,
                        Intent.class,
                        new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) {
                                try {
                                    Context ctx = (Context) param.args[0];
                                    if (ctx == null) return;
                                    int aod = Settings.Secure.getInt(ctx.getContentResolver(), "doze_always_on", 0);
                                    if (aod == 1) {
                                        Intent svc = new Intent();
                                        svc.setComponent(new ComponentName(
                                                PKG_OPLUS_DOZE,
                                                "org.lineageos.settings.doze.DozeService"));
                                        ctx.startService(svc);
                                        log("Started OplusDoze/.DozeService on boot (AOD=1)");
                                    }
                                } catch (Throwable t) {
                                    log("BootCompletedReceiver err: " + t);
                                }
                            }
                        });
                log("Hooked OplusDoze BootCompletedReceiver.onReceive");
            } catch (Throwable t) {
                log("Failed BootCompletedReceiver: " + t);
            }
        }

        Class<?> dozeService = XposedHelpers.findClassIfExists(
                "org.lineageos.settings.doze.DozeService", cl);
        if (dozeService != null) {
            try {
                XposedHelpers.findAndHookMethod(
                        dozeService,
                        "onCreate",
                        new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) {
                                try {
                                    Service svc = (Service) param.thisObject;
                                    if (sController != null) {
                                        sController.destroy();
                                    }
                                    sController = new AodController(svc.getApplicationContext());
                                    sController.start();
                                } catch (Throwable t) {
                                    log("DozeService.onCreate err: " + t);
                                }
                            }
                        });
                XposedHelpers.findAndHookMethod(
                        dozeService,
                        "onDestroy",
                        new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                try {
                                    if (sController != null) {
                                        sController.destroy();
                                        sController = null;
                                    }
                                } catch (Throwable t) {
                                    log("DozeService.onDestroy err: " + t);
                                }
                            }
                        });
                log("Hooked OplusDoze DozeService lifecycle for AOD timeout & put-down");
            } catch (Throwable t) {
                log("Failed DozeService hook: " + t);
            }
        }
    }

    /**
     * Event-driven AOD timeout & put-down-to-AOD controller running inside
     * org.lineageos.settings.doze (uid 1000, persistent system process).
     * Zero logcat listeners, zero FIFO, zero dumpsys polling.
     */
    private static final class AodController {
        private final Context mContext;
        private final PowerManager mPowerManager;
        private final AlarmManager mAlarmManager;
        private final SensorManager mSensorManager;
        private final KeyguardManager mKeyguardManager;
        private final Handler mHandler = new Handler(Looper.getMainLooper());
        private final PendingIntent mTimeoutIntent;
        private final Sensor mOrientSensor;

        private boolean mStarted = false;
        private boolean mAodSuppressed = false;
        private boolean mPutdownRegistered = false;
        private boolean mSeenUpright = false;
        private long mWakeElapsedMs = 0L;

        private final Runnable mStopPutdownTask = this::unregisterPutdown;

        private final BroadcastReceiver mReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent == null || intent.getAction() == null) return;
                String action = intent.getAction();
                try {
                    if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                        handleScreenOff();
                    } else if (Intent.ACTION_SCREEN_ON.equals(action)) {
                        handleScreenOn();
                    } else if (Intent.ACTION_USER_PRESENT.equals(action)) {
                        unregisterPutdown();
                    } else if (ACTION_AOD_TIMEOUT.equals(action)) {
                        handleTimeoutAlarm();
                    }
                } catch (Throwable t) {
                    log("AodController onReceive(" + action + ") err: " + t);
                }
            }
        };

        private final SensorEventListener mOrientListener = new SensorEventListener() {
            @Override
            public void onSensorChanged(SensorEvent event) {
                if (event == null || event.values == null || event.values.length == 0) return;
                try {
                    if (!mPutdownRegistered) return;
                    if (mKeyguardManager != null && !mKeyguardManager.isKeyguardLocked()) {
                        unregisterPutdown();
                        return;
                    }
                    int val = Math.round(event.values[0]);
                    long sinceWake = SystemClock.elapsedRealtime() - mWakeElapsedMs;
                    if (val >= 0 && val <= 3) {
                        mSeenUpright = true;
                    } else if ((val == 4 || val == 5) && mSeenUpright && sinceWake >= PUTDOWN_MIN_AFTER_WAKE_MS) {
                        unregisterPutdown();
                        goToSleep();
                        log("Put-down detected (orient=" + val + ", " + sinceWake + "ms), sleep to AOD");
                    }
                } catch (Throwable t) {
                    log("orientListener err: " + t);
                }
            }

            @Override
            public void onAccuracyChanged(Sensor sensor, int accuracy) {
            }
        };

        AodController(Context ctx) {
            mContext = ctx;
            mPowerManager = ctx.getSystemService(PowerManager.class);
            mAlarmManager = ctx.getSystemService(AlarmManager.class);
            mSensorManager = ctx.getSystemService(SensorManager.class);
            mKeyguardManager = ctx.getSystemService(KeyguardManager.class);

            Intent alarmIntent = new Intent(ACTION_AOD_TIMEOUT).setPackage(ctx.getPackageName());
            mTimeoutIntent = PendingIntent.getBroadcast(
                    ctx,
                    1001,
                    alarmIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

            Sensor picked = null;
            if (mSensorManager != null) {
                List<Sensor> list = mSensorManager.getSensorList(TYPE_DEVICE_ORIENTATION);
                for (Sensor s : list) {
                    if (s.isWakeUpSensor()) {
                        picked = s;
                        break;
                    }
                }
                if (picked == null && !list.isEmpty()) {
                    picked = list.get(0);
                }
            }
            mOrientSensor = picked;
        }

        void start() {
            if (mStarted) return;
            mStarted = true;

            IntentFilter filter = new IntentFilter();
            filter.addAction(Intent.ACTION_SCREEN_OFF);
            filter.addAction(Intent.ACTION_SCREEN_ON);
            filter.addAction(Intent.ACTION_USER_PRESENT);
            filter.addAction(ACTION_AOD_TIMEOUT);

            if (Build.VERSION.SDK_INT >= 33) {
                mContext.registerReceiver(mReceiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                mContext.registerReceiver(mReceiver, filter);
            }

            setAmbientSuppression(SUPPRESS_NONE);
            mAodSuppressed = false;

            if (mPowerManager != null && !mPowerManager.isInteractive()) {
                scheduleTimeoutIfEnabled();
            }

            int timeoutSec = readGlobalInt(KEY_TIMEOUT_SEC, DEFAULT_TIMEOUT_SEC);
            int putdown = readGlobalInt(KEY_PUTDOWN_SLEEP, DEFAULT_PUTDOWN_SLEEP);
            log("AodController v2.0.0 started (timeout=" + timeoutSec + "s, putdown=" + putdown
                    + ", orientSensor=" + (mOrientSensor != null ? mOrientSensor.getName() : "none") + ")");
        }

        void destroy() {
            if (!mStarted) return;
            mStarted = false;
            cancelTimeout();
            unregisterPutdown();
            setAmbientSuppression(SUPPRESS_NONE);
            mAodSuppressed = false;
            try {
                mContext.unregisterReceiver(mReceiver);
            } catch (Throwable ignored) {
            }
            log("AodController stopped");
        }

        private void handleScreenOff() {
            unregisterPutdown();
            mAodSuppressed = false;
            scheduleTimeoutIfEnabled();
        }

        private void handleScreenOn() {
            cancelTimeout();
            if (mAodSuppressed) {
                setAmbientSuppression(SUPPRESS_NONE);
                mAodSuppressed = false;
                log("Screen on, unsuppressed AOD");
            }
            registerPutdownIfEnabled();
        }

        private void handleTimeoutAlarm() {
            if (mPowerManager != null && mPowerManager.isInteractive()) {
                return;
            }
            if (!isAodEnabled()) {
                return;
            }
            int timeoutSec = readGlobalInt(KEY_TIMEOUT_SEC, DEFAULT_TIMEOUT_SEC);
            if (timeoutSec <= 0) {
                return;
            }
            if (setAmbientSuppression(SUPPRESS_AOD)) {
                mAodSuppressed = true;
                log("AOD timeout reached (" + timeoutSec + "s), suppressed AOD");
            }
        }

        private void scheduleTimeoutIfEnabled() {
            cancelTimeout();
            if (mAlarmManager == null) return;
            if (!isAodEnabled()) return;
            int timeoutSec = readGlobalInt(KEY_TIMEOUT_SEC, DEFAULT_TIMEOUT_SEC);
            if (timeoutSec <= 0) return;

            long triggerAt = SystemClock.elapsedRealtime() + (timeoutSec * 1000L);
            try {
                mAlarmManager.setExactAndAllowWhileIdle(
                        AlarmManager.ELAPSED_REALTIME_WAKEUP,
                        triggerAt,
                        mTimeoutIntent);
                log("Screen off, scheduled AOD timeout in " + timeoutSec + "s");
            } catch (Throwable t) {
                log("scheduleTimeout err: " + t);
            }
        }

        private void cancelTimeout() {
            if (mAlarmManager != null) {
                try {
                    mAlarmManager.cancel(mTimeoutIntent);
                } catch (Throwable ignored) {
                }
            }
        }

        private void registerPutdownIfEnabled() {
            unregisterPutdown();
            if (mSensorManager == null || mOrientSensor == null) return;
            if (!isAodEnabled()) return;
            if (readGlobalInt(KEY_PUTDOWN_SLEEP, DEFAULT_PUTDOWN_SLEEP) != 1) return;
            if (mKeyguardManager != null && !mKeyguardManager.isKeyguardLocked()) return;

            long now = SystemClock.elapsedRealtime();
            mWakeElapsedMs = now;
            mSeenUpright = (sLastAcceptedPickupMs > 0L && (now - sLastAcceptedPickupMs) <= FAST_PICKUP_WINDOW_MS);

            try {
                mSensorManager.registerListener(mOrientListener, mOrientSensor, SensorManager.SENSOR_DELAY_NORMAL, mHandler);
                mPutdownRegistered = true;
                mHandler.postDelayed(mStopPutdownTask, PUTDOWN_WINDOW_MS);
            } catch (Throwable t) {
                log("registerPutdown err: " + t);
            }
        }

        private void unregisterPutdown() {
            mHandler.removeCallbacks(mStopPutdownTask);
            if (mPutdownRegistered && mSensorManager != null) {
                try {
                    mSensorManager.unregisterListener(mOrientListener);
                } catch (Throwable ignored) {
                }
            }
            mPutdownRegistered = false;
            mSeenUpright = false;
        }

        private boolean isAodEnabled() {
            try {
                return Settings.Secure.getInt(mContext.getContentResolver(), "doze_always_on", 0) == 1;
            } catch (Throwable ignored) {
                return false;
            }
        }

        private int readGlobalInt(String key, int def) {
            try {
                ContentResolver cr = mContext.getContentResolver();
                return Settings.Global.getInt(cr, key, def);
            } catch (Throwable ignored) {
                return def;
            }
        }

        private boolean setAmbientSuppression(int behavior) {
            if (mPowerManager == null) return false;
            // Android 17+ API: suppressAmbientDisplayBehavior(String token, int behavior)
            // where 0=none, 1=dream, 2=aod, 3=all
            try {
                Method m = PowerManager.class.getMethod("suppressAmbientDisplayBehavior", String.class, int.class);
                m.invoke(mPowerManager, SUPPRESS_TOKEN, behavior);
                return true;
            } catch (NoSuchMethodException ignored) {
            } catch (Throwable t) {
                log("PowerManager.suppressAmbientDisplayBehavior err: " + t);
            }

            try {
                Object pmSvc = XposedHelpers.getObjectField(mPowerManager, "mService");
                if (pmSvc != null) {
                    Method m = pmSvc.getClass().getMethod("suppressAmbientDisplayBehavior", String.class, int.class);
                    m.invoke(pmSvc, SUPPRESS_TOKEN, behavior);
                    return true;
                }
            } catch (NoSuchMethodException ignored) {
            } catch (Throwable t) {
                log("IPowerManager.suppressAmbientDisplayBehavior err: " + t);
            }

            try {
                Method m = PowerManager.class.getMethod("suppressAmbientDisplay", String.class, boolean.class);
                m.invoke(mPowerManager, SUPPRESS_TOKEN, behavior != SUPPRESS_NONE);
                return true;
            } catch (Throwable t) {
                log("suppressAmbientDisplay fallback err: " + t);
                return false;
            }
        }

        private void goToSleep() {
            if (mPowerManager == null) return;
            try {
                Method m = PowerManager.class.getMethod("goToSleep", long.class);
                m.invoke(mPowerManager, SystemClock.uptimeMillis());
            } catch (Throwable t) {
                log("goToSleep err: " + t);
            }
        }
    }
}
