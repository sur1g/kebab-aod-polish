package dev.kebab.aodpolish;

import android.app.Activity;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.InputStreamReader;

public class ConfigActivity extends Activity {
    private static final String KEY_TIMEOUT_SEC = "kebab_aod_timeout_sec";
    private static final String KEY_PUTDOWN_SLEEP = "kebab_aod_putdown";

    private TextView mStatus;
    private Switch mPutdownSwitch;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle("Kebab AOD Polish 设置");

        int pad = dp(20);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);

        mStatus = new TextView(this);
        mStatus.setTextSize(16f);
        mStatus.setPadding(0, 0, 0, dp(16));
        root.addView(mStatus);

        TextView tip = new TextView(this);
        tip.setText("AOD 定时息屏（息屏后自动压制 AOD，免重启即时生效）");
        tip.setTextSize(14f);
        tip.setPadding(0, 0, 0, dp(8));
        root.addView(tip);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(makeTimeoutButton("5 分钟", 300));
        row.addView(makeTimeoutButton("10 分钟", 600));
        row.addView(makeTimeoutButton("暂停定时", 0));
        root.addView(row);

        mPutdownSwitch = new Switch(this);
        mPutdownSwitch.setText("抬手亮锁屏后平放秒回 AOD");
        mPutdownSwitch.setTextSize(15f);
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        sp.topMargin = dp(24);
        mPutdownSwitch.setLayoutParams(sp);
        mPutdownSwitch.setChecked(readGlobalInt(KEY_PUTDOWN_SLEEP, 1) == 1);
        mPutdownSwitch.setOnCheckedChangeListener((btn, checked) -> {
            writeGlobalInt(KEY_PUTDOWN_SLEEP, checked ? 1 : 0);
            refreshStatus();
        });
        root.addView(mPutdownSwitch);

        TextView note = new TextView(this);
        note.setText("\n说明：\n• 修改配置依赖一次 Root 授权写入系统 Global 设置。\n• 也可以通过 adb 执行：\n  settings put global kebab_aod_timeout_sec 300\n  settings put global kebab_aod_putdown 1");
        note.setTextSize(12.5f);
        note.setPadding(0, dp(12), 0, 0);
        root.addView(note);

        setContentView(root);
        refreshStatus();
    }

    private Button makeTimeoutButton(String label, int seconds) {
        Button b = new Button(this);
        b.setText(label);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.leftMargin = dp(4);
        lp.rightMargin = dp(4);
        b.setLayoutParams(lp);
        b.setOnClickListener(v -> {
            writeGlobalInt(KEY_TIMEOUT_SEC, seconds);
            refreshStatus();
        });
        return b;
    }

    private void refreshStatus() {
        int sec = readGlobalInt(KEY_TIMEOUT_SEC, 300);
        int pd = readGlobalInt(KEY_PUTDOWN_SLEEP, 1);
        String tStr = (sec <= 0) ? "已暂停" : (sec % 60 == 0 ? (sec / 60) + " 分钟" : sec + " 秒");
        mStatus.setText("当前定时：" + tStr + "\n平放回 AOD：" + (pd == 1 ? "已开启" : "已关闭"));
    }

    private int readGlobalInt(String key, int def) {
        try {
            return Settings.Global.getInt(getContentResolver(), key, def);
        } catch (Throwable ignored) {
            return def;
        }
    }

    private void writeGlobalInt(String key, int val) {
        new Thread(() -> {
            boolean ok = false;
            try {
                Process p = new ProcessBuilder("su", "-c", "settings put global " + key + " " + val)
                        .redirectErrorStream(true)
                        .start();
                try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                    while (br.readLine() != null) {
                        // drain
                    }
                }
                ok = (p.waitFor() == 0);
            } catch (Throwable ignored) {
            }
            boolean finalOk = ok;
            runOnUiThread(() -> {
                refreshStatus();
                Toast.makeText(this,
                        finalOk ? "已保存：" + key + "=" + val : "保存失败，请确认已在 KernelSU 授予 Root",
                        Toast.LENGTH_SHORT).show();
            });
        }).start();
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
