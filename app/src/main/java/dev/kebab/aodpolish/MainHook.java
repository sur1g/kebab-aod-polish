package dev.kebab.aodpolish;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.hardware.SensorEvent;
import android.os.Handler;
import android.os.Message;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

import java.lang.reflect.Method;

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
    private static final long MIN_REAL_PICKUP_DEBOUNCE_MS = 400L;

    private static volatile long sLastAcceptedPickupMs = 0L;
    private static volatile boolean sSysUiHooked = false;

    private static void log(String msg) {
        Log.i(LTAG, msg);
        XposedBridge.log(LTAG + ": " + msg);
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (PKG_SYSTEMUI.equals(lpparam.packageName)) {
            hookSystemUi(lpparam.classLoader);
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

        // 1. Hook Handler.sendMessageDelayed(Message, long) (base method behind postDelayed)
        try {
            XposedHelpers.findAndHookMethod(
                    Handler.class,
                    "sendMessageDelayed",
                    Message.class,
                    long.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            long delay = (Long) param.args[1];
                            if (delay != 4000L && delay != 1200L) return;
                            Message msg = (Message) param.args[0];
                            if (msg == null) return;
                            Runnable cb = msg.getCallback();
                            String cbName = cb != null ? cb.getClass().getName() : "null";
                            if (cbName.startsWith("com.android.systemui.doze.DozeScreenState")) {
                                long newDelay = readDelayMs();
                                param.args[1] = newDelay;
                                log("sendMessageDelayed shortened " + cbName + " " + delay + "ms -> " + newDelay + "ms");
                            } else if (delay == 4000L) {
                                log("seen 4000ms msg cb=" + cbName + " what=" + msg.what);
                            }
                        }
                    });
            log("Hooked Handler.sendMessageDelayed");
        } catch (Throwable t) {
            log("Failed Handler.sendMessageDelayed: " + t);
        }

        // 2. Hook DozeScreenState.transitionTo unconditionally for diagnosis + backup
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
                                log("transitionTo " + oldName + " -> " + newName
                                        + " pending=" + pendingState + " hasCb=" + hasCb
                                        + " r=" + (pendingRunnable != null ? pendingRunnable.getClass().getName() : "null"));
                                if ("DOZE_AOD".equals(newName) && pendingState == DISPLAY_STATE_DOZE && hasCb) {
                                    int delayMs = readDelayMs();
                                    handler.removeCallbacks(pendingRunnable);
                                    if (delayMs <= 0) {
                                        handler.post(pendingRunnable);
                                    } else {
                                        handler.postDelayed(pendingRunnable, delayMs);
                                    }
                                    log("transitionTo forced delayMs=" + delayMs);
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

    private void hookOplusDoze(ClassLoader cl) {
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
    }
}
