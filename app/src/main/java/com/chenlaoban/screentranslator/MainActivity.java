package com.chenlaoban.screentranslator;

import android.app.Activity;
import android.content.Intent;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import android.Manifest;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.PowerManager;

/**
 * 最高要求：不侵犯用户任何权益。
 * 三项同意默认不勾，必须用户逐项明确勾选；任一项不同意，软件不运行。
 * 不收集、不保存、不上传多余数据：截图只在本机识别文字，图片不上传；
 * 联网只把识别出的文字发给免费翻译接口。
 */
public class MainActivity extends Activity {
    private static final int REQ_CAPTURE = 1001;
    private CheckBox consentOverlay, consentCapture, consentNetwork;
    private boolean pendingCapture = false;
    private boolean pendingOverlay = false; // 去系统设置开悬浮窗，回来自动继续，不用重走流程
    private boolean starting = false;       // 防连点重复弹录屏确认

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(20 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("手机实时翻译\n\n开启前请逐项确认。不同意任何一项，软件不会运行，也不会偷偷开启。\n");
        title.setTextSize(17);
        root.addView(title);

        consentOverlay = addConsent(root,
                "我同意悬浮窗：翻译结果盖在别的软件上面显示。不做其他事。");
        consentCapture = addConsent(root,
                "我同意录屏截图：每 2.5 秒截一次屏，只在本机识别文字。图片不保存、不上传、不记录。系统还会再弹窗确认一次。");
        consentNetwork = addConsent(root,
                "我同意联网翻译：识别出的屏幕文字会通过网址参数（GET）发给第三方免费接口（Google，失败时微软、MyMemory），对方能看到这些文字和您的 IP 地址，其服务器日志可能留存，留存多久按对方政策，本软件无法删除。本软件不发图片、不发账号、不另外收集数据。译文只缓存在内存里，停止即清空，不落盘。注意：屏幕上的聊天、账号等私密文字也会被识别发送，敏感页面请先停止，不要开启。");

        TextView note = new TextView(this);
        note.setText("\n随时可停：长按屏幕上的「译」小球，或点通知栏「停止」，立即停止并释放录屏。停止后不留任何记录。\n");
        root.addView(note);

        Button start = new Button(this);
        start.setText("三项都同意，开启实时翻译");
        start.setOnClickListener(v -> startFlow());
        root.addView(start);

        // 撤回任一项同意 = 立即停止正在运行的翻译（同意可随时撤回）
        android.widget.CompoundButton.OnCheckedChangeListener revoke = (b, checked) -> {
            if (!checked) stopService(new Intent(this, OverlayService.class));
        };
        consentOverlay.setOnCheckedChangeListener(revoke);
        consentCapture.setOnCheckedChangeListener(revoke);
        consentNetwork.setOnCheckedChangeListener(revoke);

        // 可选：国产系统后台杀进程很凶，加入电池优化白名单可减少翻译中途被杀；不给也能用
        Button battery = new Button(this);
        battery.setText("可选：允许后台运行（防被系统杀掉）");
        battery.setOnClickListener(v -> {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null && pm.isIgnoringBatteryOptimizations(getPackageName())) {
                Toast.makeText(this, "已允许后台运行", Toast.LENGTH_SHORT).show();
            } else {
                try {
                    startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:" + getPackageName())));
                } catch (Exception e) {
                    Toast.makeText(this, "请在系统设置-电池里把「实时翻译」设为不限制", Toast.LENGTH_LONG).show();
                }
            }
        });
        root.addView(battery);

        Button stop = new Button(this);
        stop.setText("停止");
        stop.setOnClickListener(v -> stopService(new Intent(this, OverlayService.class)));
        root.addView(stop);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(root);
        setContentView(scroll);
    }

    private CheckBox addConsent(LinearLayout root, String text) {
        CheckBox cb = new CheckBox(this);
        cb.setText(text);
        cb.setChecked(false); // 默认不同意，必须本人明确勾选
        root.addView(cb);
        return cb;
    }

    @Override protected void onResume() {
        super.onResume();
        // 从悬浮窗设置页回来：已授权且三项同意还在，就自动继续开启，不用再点一次
        if (pendingOverlay && Settings.canDrawOverlays(this)
                && consentOverlay.isChecked() && consentCapture.isChecked() && consentNetwork.isChecked()) {
            pendingOverlay = false;
            startFlow();
        }
    }

    private void startFlow() {
        if (starting) return;
        if (!consentOverlay.isChecked() || !consentCapture.isChecked() || !consentNetwork.isChecked()) {
            Toast.makeText(this, "三项都勾选同意才能开启；不同意就不运行", Toast.LENGTH_LONG).show();
            return;
        }
        if (!Settings.canDrawOverlays(this)) {
            pendingOverlay = true;
            Toast.makeText(this, "先在系统设置里允许悬浮窗，回来会自动继续开启", Toast.LENGTH_LONG).show();
            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName())));
            return;
        }
        // 通知权限（可选）：给了才能在通知栏看到运行状态和「停止」；不给也能长按小球停止，不强制。
        // 先等通知弹窗处理完再弹录屏确认，两个系统弹窗同时弹会互相取消。
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            pendingCapture = true;
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1002);
            return;
        }
        requestCapture();
    }

    private void requestCapture() {
        starting = true;
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE);
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        // 通知给不给都继续（可选权限），但三项同意若已被撤回则不开启
        if (requestCode == 1002 && pendingCapture) {
            pendingCapture = false;
            if (consentOverlay.isChecked() && consentCapture.isChecked() && consentNetwork.isChecked()) {
                requestCapture();
            }
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_CAPTURE && resultCode == RESULT_OK && data != null) {
            Intent svc = new Intent(this, OverlayService.class);
            svc.putExtra("resultCode", resultCode);
            svc.putExtra("data", data);
            svc.putExtra("consentOverlay", consentOverlay.isChecked());
            svc.putExtra("consentCapture", consentCapture.isChecked());
            svc.putExtra("consentNetwork", consentNetwork.isChecked());
            startForegroundService(svc);
            Toast.makeText(this, "已开启，切到要翻译的软件", Toast.LENGTH_SHORT).show();
            moveTaskToBack(true);
        } else if (requestCode == REQ_CAPTURE) {
            Toast.makeText(this, "您没同意录屏，软件不运行", Toast.LENGTH_SHORT).show();
        }
    }
}
