package com.chenlaoban.screenTranslator;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.WindowManager;
import android.widget.TextView;

import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;

import java.nio.ByteBuffer;

/**
 * 隐私设计（最高要求）：
 * - 没有三项明确同意（悬浮/录屏/联网翻译）直接自停，不运行。
 * - 截图只在本机内存里做 OCR，图片不上传、不保存、不写日志，用完即回收。
 * - 联网只发送 OCR 识别出的文字去免费翻译接口，不发送图片、不收集任何其他数据。
 * - 长按小球 / 通知栏「停止」立即停止并释放录屏。
 */
public class OverlayService extends Service {
    private WindowManager wm;
    private TextView bubble, panel;
    private MediaProjection projection;
    private VirtualDisplay virtualDisplay;
    private ImageReader reader;
    private TextRecognizer recognizer;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private String lastText = "";
    private boolean running = false, busy = false;
    private int width, height, density;

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && "STOP".equals(intent.getAction())) { stopSelf(); return START_NOT_STICKY; }
        // 同意门：任一项没明确同意，绝不运行
        if (intent == null
                || !intent.getBooleanExtra("consentOverlay", false)
                || !intent.getBooleanExtra("consentCapture", false)
                || !intent.getBooleanExtra("consentNetwork", false)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (running) return START_NOT_STICKY;
        running = true;

        startForegroundWithStopButton();

        int resultCode = intent.getIntExtra("resultCode", 0);
        Intent data = intent.getParcelableExtra("data");
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        projection = mpm.getMediaProjection(resultCode, data);
        projection.registerCallback(new MediaProjection.Callback() {
            @Override public void onStop() { stopSelf(); }
        }, handler);

        DisplayMetrics dm = getResources().getDisplayMetrics();
        width = dm.widthPixels; height = dm.heightPixels; density = dm.densityDpi;
        reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2);
        virtualDisplay = projection.createVirtualDisplay("translator", width, height, density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.getSurface(), null, handler);
        recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS);

        try { showOverlay(); } catch (Exception e) { stopSelf(); return START_NOT_STICKY; }
        handler.postDelayed(this::tick, 800);
        return START_NOT_STICKY;
    }

    private void startForegroundWithStopButton() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.createNotificationChannel(new NotificationChannel("tr", "实时翻译", NotificationManager.IMPORTANCE_LOW));
        Intent stop = new Intent(this, OverlayService.class).setAction("STOP");
        PendingIntent pi = PendingIntent.getService(this, 1, stop, PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, "tr")
                .setContentTitle("实时翻译运行中")
                .setContentText("截图仅本机识别，不保存、不上传图片")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .addAction(new Notification.Action.Builder(null, "停止", pi).build())
                .build();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(1, n);
        }
    }

    private WindowManager.LayoutParams params(int w, int h, int x, int y) { return params(w, h, x, y, false); }
    private WindowManager.LayoutParams params(int w, int h, int x, int y, boolean touchable) {
        return new WindowManager.LayoutParams(w, h,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | (touchable ? 0 : WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE),
                PixelFormat.TRANSLUCENT) {{
            gravity = Gravity.TOP | Gravity.START; this.x = x; this.y = y;
        }};
    }

    private void showOverlay() {
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        panel = new TextView(this);
        panel.setText("正在识别…切到要翻译的软件");
        panel.setTextColor(Color.WHITE);
        panel.setBackgroundColor(0xCC000000);
        panel.setPadding(28, 20, 28, 20);
        panel.setTextSize(15);
        panel.setMaxLines(14);
        panel.setEllipsize(android.text.TextUtils.TruncateAt.END);
        wm.addView(panel, params(width - 40, WindowManager.LayoutParams.WRAP_CONTENT, 20,
                Math.max(0, height - 520)));

        bubble = new TextView(this);
        bubble.setText("译");
        bubble.setTextColor(Color.WHITE);
        bubble.setBackgroundColor(0xCC1565C0);
        bubble.setPadding(36, 28, 36, 28);
        bubble.setTextSize(18);
        WindowManager.LayoutParams bp = params(WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT, width - 220, height / 3, true);
        wm.addView(bubble, bp); // bubble uses touchable params below

        bubble.setOnTouchListener(new android.view.View.OnTouchListener() {
            float downX, downY; int startX, startY; long downAt;
            @Override public boolean onTouch(android.view.View v, MotionEvent e) {
                switch (e.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = e.getRawX(); downY = e.getRawY();
                        startX = bp.x; startY = bp.y; downAt = System.currentTimeMillis();
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        bp.x = Math.max(0, Math.min(width - 120, startX + (int) (e.getRawX() - downX)));
                        bp.y = Math.max(0, Math.min(height - 120, startY + (int) (e.getRawY() - downY)));
                        wm.updateViewLayout(bubble, bp);
                        return true;
                    case MotionEvent.ACTION_UP:
                        // 长按停止：按住超 700ms 且几乎没移动才算，避免慢慢拖动时误停
                        boolean barelyMoved = Math.abs(e.getRawX() - downX) < 24
                                && Math.abs(e.getRawY() - downY) < 24;
                        if (barelyMoved && System.currentTimeMillis() - downAt > 700) stopSelf();
                        return true;
                }
                return false;
            }
        });
    }

    private void tick() {
        if (!running) return;
        if (!busy) captureAndTranslate();
        handler.postDelayed(this::tick, 2500); // 每 2.5 秒实时刷新
    }

    private void captureAndTranslate() {
        busy = true;
        // 截图前先藏起悬浮层，避免把自己的译文再识别一遍
        bubble.setVisibility(android.view.View.INVISIBLE);
        panel.setVisibility(android.view.View.INVISIBLE);
        handler.postDelayed(() -> {
            Bitmap bmp = grabFrame();
            bubble.setVisibility(android.view.View.VISIBLE);
            panel.setVisibility(android.view.View.VISIBLE);
            if (bmp == null) { busy = false; return; }
            try {
            recognizer.process(InputImage.fromBitmap(bmp, 0))
                    .addOnSuccessListener(result -> {
                        bmp.recycle(); // 图片用完即销毁，不保存、不上传
                        String text = assembleText(result);
                        if (text.isEmpty() || text.equals(lastText)) { busy = false; return; }
                        if (mostlyChinese(text)) {
                            lastText = text;
                            panel.setText("【当前屏幕以中文为主，无需翻译】");
                            busy = false; return;
                        }
                        lastText = text;
                        final String original = text;
                        Translator.toChinese(text, r -> handler.post(() -> {
                            busy = false;
                            if (!running || panel == null) return;
                            // 翻译失败不记为已处理，下一轮同屏会自动重试
                            if ("无".equals(r.source)) lastText = "";
                            // 原文对照显示：译文在上、原文在下，不确定处明确标注
                            StringBuilder sb = new StringBuilder();
                            sb.append("【译文】").append(r.zh);
                            if (!r.warning.isEmpty()) sb.append("\n").append(r.warning);
                            sb.append("\n【原文·").append(r.source).append("】")
                              .append(original.length() > 600 ? original.substring(0, 600) + "…" : original);
                            panel.setText(sb.toString());
                        }));
                    })
                    .addOnFailureListener(e -> { bmp.recycle(); busy = false; });
            } catch (Exception e) { bmp.recycle(); busy = false; }
        }, 150);
    }

    private Bitmap grabFrame() {
        Image image = null;
        try {
            image = reader.acquireLatestImage();
            if (image == null) return null;
            Image.Plane plane = image.getPlanes()[0];
            ByteBuffer buffer = plane.getBuffer();
            int pixelStride = plane.getPixelStride();
            int rowStride = plane.getRowStride();
            int rowPadding = rowStride - pixelStride * width;
            Bitmap full = Bitmap.createBitmap(width + rowPadding / pixelStride, height, Bitmap.Config.ARGB_8888);
            full.copyPixelsFromBuffer(buffer);
            Bitmap cropped = Bitmap.createBitmap(full, 0, 0, width, height);
            if (cropped != full) full.recycle();
            return cropped;
        } catch (Exception e) {
            return null;
        } finally {
            if (image != null) image.close();
        }
    }

    /**
     * 按 OCR 段落块拼回整段文字再整段翻译（上下文完整，译文更准）：
     * 块内行与行用空格接（连字符断行直接拼），块与块之间空行分段；
     * 去掉重复行和明显乱码行（符号占比过高），避免把噪声送去翻译。
     */
    private String assembleText(com.google.mlkit.vision.text.Text result) {
        StringBuilder out = new StringBuilder();
        java.util.Set<String> seenLines = new java.util.HashSet<>();
        // 按阅读顺序排段落（上→下、左→右），OCR 返回顺序不保证，乱序会让整段译文错位
        java.util.List<com.google.mlkit.vision.text.Text.TextBlock> blocks =
                new java.util.ArrayList<>(result.getTextBlocks());
        blocks.sort((a, b) -> {
            android.graphics.Rect ra = a.getBoundingBox(), rb = b.getBoundingBox();
            if (ra == null || rb == null) return 0;
            int dy = ra.top - rb.top;
            return Math.abs(dy) > 24 ? dy : ra.left - rb.left;
        });
        for (com.google.mlkit.vision.text.Text.TextBlock block : blocks) {
            StringBuilder para = new StringBuilder();
            for (com.google.mlkit.vision.text.Text.Line line : block.getLines()) {
                String t = line.getText().trim().replaceAll("\\s+", " ");
                if (t.isEmpty() || isGibberish(t) || !seenLines.add(t)) continue;
                if (para.length() == 0) para.append(t);
                else if (para.charAt(para.length() - 1) == '-') { para.setLength(para.length() - 1); para.append(t); }
                else para.append(' ').append(t);
            }
            if (para.length() > 0) {
                if (out.length() > 0) out.append("\n\n");
                out.append(para);
            }
            if (out.length() > 4000) break;
        }
        String text = out.toString().trim();
        return text.length() > 4000 ? text.substring(0, 4000) : text;
    }

    private boolean isGibberish(String t) {
        int letters = 0, symbols = 0;
        for (char c : t.toCharArray()) {
            if (Character.isLetterOrDigit(c)) letters++;
            else if (!Character.isWhitespace(c)) symbols++;
        }
        return letters == 0 || symbols > letters; // 符号比文字还多，多半是图标/噪声误识别
    }

    private boolean mostlyChinese(String s) {
        int zh = 0, letters = 0;
        for (char c : s.toCharArray()) {
            if (c >= 0x4E00 && c <= 0x9FFF) zh++;
            if (Character.isLetter(c)) letters++;
        }
        return letters > 0 && zh * 2 > letters;
    }

    @Override public void onDestroy() {
        running = false;
        handler.removeCallbacksAndMessages(null);
        if (wm != null) {
            if (bubble != null) try { wm.removeView(bubble); } catch (Exception ignored) {}
            if (panel != null) try { wm.removeView(panel); } catch (Exception ignored) {}
        }
        if (virtualDisplay != null) virtualDisplay.release();
        if (reader != null) reader.close();
        if (projection != null) projection.stop();
        if (recognizer != null) recognizer.close();
        lastText = "";
        super.onDestroy();
    }
}
