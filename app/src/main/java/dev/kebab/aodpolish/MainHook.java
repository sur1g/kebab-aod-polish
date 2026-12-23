package dev.kebab.aodpolish;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.hardware.SensorEvent;
import android.os.Handler;
import android.os.SystemClock;
import android.provider.Settings;

import java.lang.reflect.Method;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class MainHook implements IXposedHookLoadPackage {
    private static final String TAG = "KebabAodPolish: ";
    private static final String PKG_SYSTEMUI = "com.android.systemui";
    private static final String PKG_OPLUS_DOZE = "org.lineageos.settings.doze";
    private static final int DISPLAY_STATE_DOZE = 3;
    private static final long MIN_REAL_PICKUP_DEBOUNCE_MS = 400L;

    private static volatile long sLastAcceptedPickupMs = 0L;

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
        try {
            Class<?> dozeScreenState = XposedHelpers.findClass(
                    "com.android.systemui.doze.DozeScreenState", cl);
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
                                Object oldStateObj = param.args[0];
                                Object newStateObj = param.args[1];
                                String oldName = oldStateObj != null ? oldStateObj.toString() : "null";
                                String newName = newStateObj != null ? newStateObj.toString() : "null";

                                Handler handler = (Handler) XposedHelpers.getObjectField(self, "mHandler");
                                Runnable pendingRunnable = (Runnable) XposedHelpers.getObjectField(self, "mApplyPendingScreenState");
                                int pendingState = XposedHelpers.getIntField(self, "mPendingScreenState");

                                boolean hasCb = handler != null && pendingRunnable != null && handler.hasCallbacks(pendingRunnable);
                                if ("DOZE_AOD".equals(newName) && pendingState == DISPLAY_STATE_DOZE && hasCb) {
                                    int delayMs = readDelayMs();
                                    handler.removeCallbacks(pendingRunnable);
                                    if (delayMs <= 0) {
                                        handler.post(pendingRunnable);
                                    } else {
                                        handler.postDelayed(pendingRunnable, delayMs);
                                    }
                                    XposedBridge.log(TAG + "Shortened DOZE transition " + oldName + " -> " + newName
                                            + " (pendingState=" + pendingState + ", delayMs=" + delayMs + ")");
                                }
                            } catch (Throwable t) {
                                XposedBridge.log(TAG + "transitionTo hook err: " + t);
                            }
                        }
                    });
            XposedBridge.log(TAG + "Hooked SystemUI DozeScreenState.transitionTo");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Failed to hook SystemUI: " + t);
        }
    }

    private void hookOplusDoze(ClassLoader cl) {
        // 1. Fix PickupSensor 2500ms cooldown bug (value=1.0 put-down resets entryTimestamp)
        try {
            Class<?> pickupSensor = XposedHelpers.findClass(
                    "org.lineageos.settings.doze.PickupSensor", cl);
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
                                        // Debounce double-fires from a single gesture
                                        param.setResult(null);
                                        return;
                                    }
                                    sLastAcceptedPickupMs = now;
                                    // Clear cooldown so genuine pickups never get dropped
                                    XposedHelpers.setLongField(param.thisObject, "entryTimestamp", 0L);
                                    XposedBridge.log(TAG + "PickupSensor fast-pass val=" + val);
                                }
                            } catch (Throwable t) {
                                XposedBridge.log(TAG + "PickupSensor hook err: " + t);
                            }
                        }
                    });
            XposedBridge.log(TAG + "Hooked OplusDoze PickupSensor.onSensorChanged");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Failed to hook PickupSensor: " + t);
        }

        // 2. Ensure DozeService starts on BOOT_COMPLETED even when doze_always_on=1
        try {
            Class<?> receiver = XposedHelpers.findClass(
                    "org.lineageos.settings.doze.BootCompletedReceiver", cl);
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
                                    XposedBridge.log(TAG + "Started OplusDoze/.DozeService on boot (AOD=1)");
                                }
                            } catch (Throwable t) {
                                XposedBridge.log(TAG + "BootCompletedReceiver hook err: " + t);
                            }
                        }
                    });
            XposedBridge.log(TAG + "Hooked OplusDoze BootCompletedReceiver.onReceive");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Failed to hook BootCompletedReceiver: " + t);
        }
    }
}
