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
import android.graphics.drawable.Icon;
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
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.WindowManager;
import android.widget.TextView;
import android.widget.Toast;

import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions;
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions;
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * 隐私设计（最高要求）：
 * - 没有三项明确同意（悬浮/录屏/联网翻译）直接自停，不运行。
 * - 截图只在本机内存里做 OCR，图片不上传、不保存、不写日志，用完即回收。
 * - 联网只发送 OCR 识别出的文字去免费翻译接口，不发送图片、不收集任何其他数据。
 * - 长按小球 / 通知栏「停止」立即停止并释放录屏；翻译缓存只在内存，停止即清空。
 *
 * v1.2 完善：中/日/韩/拉丁四语种 OCR 自动选优、转屏自动适配、截图降采样省内存、
 * 画面没变不重复识别、翻译失败退避重试、点小球切换显示（译文+原文/只译文/隐藏）、
 * 录屏令牌失效/悬浮权限被撤时安全停止不崩溃、受保护页面（黑屏）明确提示。
 */
public class OverlayService extends Service {
    private WindowManager wm;
    private TextView bubble, panel;
    private WindowManager.LayoutParams bubbleParams, panelParams;
    private MediaProjection projection;
    private VirtualDisplay virtualDisplay;
    private ImageReader reader;
    private final List<TextRecognizer> recognizers = new ArrayList<>();
    private int bestRecognizer = 0; // 上次识别最好的语种，下次先试它，省电省时
    private final Handler handler = new Handler(Looper.getMainLooper());
    private String lastText = "";
    private String lastZh = "", lastOriginal = "", lastWarning = "", lastSource = "";
    private int displayMode = 0; // 0=译文+原文 1=只译文 2=隐藏译文条
    private boolean running = false, busy = false;
    private long busySince = 0, nextAllowedAt = 0;
    private int failStreak = 0, unchangedStreak = 0;
    private int width, height, density;       // 屏幕真实尺寸
    private int capWidth, capHeight;          // 实际截图尺寸（降采样后）
    private long lastFrameSig = Long.MIN_VALUE;

    @Override public IBinder onBind(Intent intent) { return null; }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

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
        try {
            startForegroundWithStopButton();
            int resultCode = intent.getIntExtra("resultCode", 0);
            Intent data = intent.getParcelableExtra("data");
            MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            // Android 14+ 录屏令牌只能用一次：失效时这里抛异常，安全停止并提示重新开启，不崩溃
            projection = mpm.getMediaProjection(resultCode, data);
            if (projection == null) throw new IllegalStateException("projection null");
            projection.registerCallback(new MediaProjection.Callback() {
                @Override public void onStop() { stopSelf(); }
            }, handler);
            readScreenSize();
            createCapture();
            recognizers.add(TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS));
            recognizers.add(TextRecognition.getClient(new ChineseTextRecognizerOptions.Builder().build()));
            recognizers.add(TextRecognition.getClient(new JapaneseTextRecognizerOptions.Builder().build()));
            recognizers.add(TextRecognition.getClient(new KoreanTextRecognizerOptions.Builder().build()));
            showOverlay();
        } catch (Exception e) {
            Toast.makeText(this, "开启失败：录屏授权已失效或权限被撤，请重新打开软件开启", Toast.LENGTH_LONG).show();
            stopSelf();
            return START_NOT_STICKY;
        }
        handler.postDelayed(this::tick, 800);
        return START_NOT_STICKY;
    }

    private void readScreenSize() {
        DisplayMetrics dm = new DisplayMetrics();
        WindowManager w = (WindowManager) getSystemService(WINDOW_SERVICE);
        w.getDefaultDisplay().getRealMetrics(dm);
        width = dm.widthPixels; height = dm.heightPixels; density = dm.densityDpi;
        // 截图宽度封顶 1080：2K 屏全尺寸截图内存大、OCR 慢；1080 宽识别小字仍够用
        float scale = Math.min(1f, 1080f / Math.max(1, width));
        capWidth = Math.max(2, Math.round(width * scale));
        capHeight = Math.max(2, Math.round(height * scale));
    }

    private void createCapture() {
        reader = ImageReader.newInstance(capWidth, capHeight, PixelFormat.RGBA_8888, 2);
        virtualDisplay = projection.createVirtualDisplay("translator", capWidth, capHeight, density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.getSurface(), null, handler);
    }

    private void startForegroundWithStopButton() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.createNotificationChannel(new NotificationChannel("tr", "实时翻译", NotificationManager.IMPORTANCE_LOW));
        Intent stop = new Intent(this, OverlayService.class).setAction("STOP");
        PendingIntent pi = PendingIntent.getService(this, 1, stop,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification n = new Notification.Builder(this, "tr")
                .setContentTitle("实时翻译运行中")
                .setContentText("截图仅本机识别，不保存、不上传图片。点「译」小球切换显示，长按停止")
                .setSmallIcon(Icon.createWithResource(this, android.R.drawable.ic_dialog_info))
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
                        "停止", pi).build())
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(1, n);
        }
    }

    private WindowManager.LayoutParams params(int w, int h, int x, int y, boolean touchable) {
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(w, h,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | (touchable ? 0 : WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE),
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.x = x; lp.y = y;
        return lp;
    }

    private void showOverlay() {
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        panel = new TextView(this);
        panel.setText("正在识别…切到要翻译的软件。点「译」小球可切换显示，长按停止");
        panel.setTextColor(Color.WHITE);
        panel.setBackgroundColor(0xCC000000);
        panel.setPadding(dp(14), dp(10), dp(14), dp(10));
        panel.setTextSize(15);
        panel.setMaxLines(18);
        panel.setEllipsize(android.text.TextUtils.TruncateAt.END);
        panelParams = params(width - dp(16), WindowManager.LayoutParams.WRAP_CONTENT,
                dp(8), Math.max(0, height - dp(240)), false);
        wm.addView(panel, panelParams);

        bubble = new TextView(this);
        bubble.setText("译");
        bubble.setTextColor(Color.WHITE);
        bubble.setBackgroundColor(0xCC1565C0);
        bubble.setPadding(dp(16), dp(12), dp(16), dp(12));
        bubble.setTextSize(18);
        bubble.setContentDescription("实时翻译小球：点按切换显示，长按停止，拖动移动");
        bubbleParams = params(WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT, Math.max(0, width - dp(84)), height / 3, true);
        wm.addView(bubble, bubbleParams);

        bubble.setOnTouchListener(new android.view.View.OnTouchListener() {
            float downX, downY; int startX, startY; long downAt;
            @Override public boolean onTouch(android.view.View v, MotionEvent e) {
                switch (e.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = e.getRawX(); downY = e.getRawY();
                        startX = bubbleParams.x; startY = bubbleParams.y;
                        downAt = System.currentTimeMillis();
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        bubbleParams.x = Math.max(0, Math.min(width - dp(56), startX + (int) (e.getRawX() - downX)));
                        bubbleParams.y = Math.max(0, Math.min(height - dp(56), startY + (int) (e.getRawY() - downY)));
                        try { wm.updateViewLayout(bubble, bubbleParams); } catch (Exception ignored) {}
                        return true;
                    case MotionEvent.ACTION_UP:
                        boolean barelyMoved = Math.abs(e.getRawX() - downX) < dp(12)
                                && Math.abs(e.getRawY() - downY) < dp(12);
                        long held = System.currentTimeMillis() - downAt;
                        if (barelyMoved && held > 700) {          // 长按停止
                            v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
                            stopSelf();
                        } else if (barelyMoved && held <= 350) {  // 点按切换显示模式
                            displayMode = (displayMode + 1) % 3;
                            renderPanel();
                            String tip = displayMode == 0 ? "译文+原文" : displayMode == 1 ? "只看译文" : "已隐藏译文条";
                            Toast.makeText(OverlayService.this, tip, Toast.LENGTH_SHORT).show();
                        }
                        return true;
                }
                return false;
            }
        });
    }

    private void renderPanel() {
        if (panel == null) return;
        if (displayMode == 2) { panel.setVisibility(android.view.View.GONE); return; }
        panel.setVisibility(android.view.View.VISIBLE);
        if (lastZh.isEmpty()) return; // 还没译文时保留提示文字
        StringBuilder sb = new StringBuilder();
        sb.append("【译文】").append(lastZh);
        if (!lastWarning.isEmpty()) sb.append("\n").append(lastWarning);
        if (displayMode == 0 && !lastOriginal.isEmpty()) {
            sb.append("\n【原文·").append(lastSource).append("】")
              .append(lastOriginal.length() > 400 ? lastOriginal.substring(0, 400) + "…" : lastOriginal);
        }
        panel.setText(sb.toString());
    }

    private void tick() {
        if (!running) return;
        // 悬浮权限被用户中途撤掉：安全停止，不崩溃、不偷偷继续
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "悬浮窗权限已被关闭，实时翻译已停止", Toast.LENGTH_LONG).show();
            stopSelf();
            return;
        }
        // 看门狗：识别/翻译卡住超过 12 秒自动解锁，避免永远不刷新
        if (busy && System.currentTimeMillis() - busySince > 12_000) busy = false;
        checkScreenSizeChanged();
        if (!busy && System.currentTimeMillis() >= nextAllowedAt) captureAndTranslate();
        // 自适应间隔：画面一直没变就放慢（省电、少闪烁），变了就加快
        long delay = unchangedStreak >= 3 ? 4500 : 2200;
        handler.postDelayed(this::tick, delay);
    }

    /** 转屏/分屏导致尺寸变化时重建截图通道并把悬浮层拉回屏幕内。 */
    private void checkScreenSizeChanged() {
        int oldW = width, oldH = height;
        readScreenSize();
        if (width == oldW && height == oldH) return;
        try {
            if (virtualDisplay != null) virtualDisplay.release();
            if (reader != null) reader.close();
            createCapture();
            lastFrameSig = Long.MIN_VALUE;
            lastText = "";
            if (panel != null && panelParams != null) {
                panelParams.width = width - dp(16);
                panelParams.x = dp(8);
                panelParams.y = Math.min(panelParams.y, Math.max(0, height - dp(240)));
                wm.updateViewLayout(panel, panelParams);
            }
            if (bubble != null && bubbleParams != null) {
                bubbleParams.x = Math.min(bubbleParams.x, Math.max(0, width - dp(84)));
                bubbleParams.y = Math.min(bubbleParams.y, Math.max(0, height - dp(84)));
                wm.updateViewLayout(bubble, bubbleParams);
            }
        } catch (Exception e) {
            stopSelf();
        }
    }

    private void captureAndTranslate() {
        busy = true;
        busySince = System.currentTimeMillis();
        // 截图前先藏起悬浮层，避免把自己的译文再识别一遍
        if (bubble != null) bubble.setVisibility(android.view.View.INVISIBLE);
        if (panel != null) panel.setVisibility(android.view.View.INVISIBLE);
        handler.postDelayed(() -> {
            Bitmap bmp = grabFrame();
            if (bubble != null) bubble.setVisibility(android.view.View.VISIBLE);
            if (panel != null && displayMode != 2) panel.setVisibility(android.view.View.VISIBLE);
            if (!running) { if (bmp != null) bmp.recycle(); busy = false; return; }
            if (bmp == null) { busy = false; return; }
            if (isMostlyBlack(bmp)) { // 银行/DRM 等受保护页面系统禁止截屏，截到的是黑屏
                bmp.recycle();
                lastZh = "【当前页面受系统保护，无法截屏识别（如银行、视频版权页面），这是系统限制】";
                lastOriginal = ""; lastWarning = ""; lastSource = "";
                renderPanel();
                busy = false;
                return;
            }
            long sig = frameSignature(bmp);
            if (sig == lastFrameSig && !lastZh.isEmpty()) { // 画面没变，不重复识别翻译
                bmp.recycle();
                unchangedStreak++;
                busy = false;
                return;
            }
            lastFrameSig = sig;
            unchangedStreak = 0;
            recognizeBest(bmp, 0, "", -1);
        }, 150);
    }

    /**
     * 四语种 OCR 选优：先试上次最好的语种，结果够好就直接用（省电）；
     * 不够好再依次试其他语种，取识别文字最多的一版。bitmap 在全部结束后回收。
     */
    private void recognizeBest(Bitmap bmp, int tried, String bestText, int bestScore) {
        if (!running) { bmp.recycle(); busy = false; return; }
        if (tried >= recognizers.size()) { bmp.recycle(); onOcrDone(bestText); return; }
        int idx = (bestRecognizer + tried) % recognizers.size();
        try {
            recognizers.get(idx).process(InputImage.fromBitmap(bmp, 0))
                    .addOnSuccessListener(result -> {
                        String text = assembleText(result);
                        int score = letterCount(text);
                        String bt = bestText; int bs = bestScore;
                        if (score > bs) { bt = text; bs = score; bestRecognizer = idx; }
                        // 识别到足够多有效文字就不再试其他语种
                        if (bs >= 12) { bmp.recycle(); onOcrDone(bt); }
                        else recognizeBest(bmp, tried + 1, bt, bs);
                    })
                    .addOnFailureListener(e -> recognizeBest(bmp, tried + 1, bestText, bestScore));
        } catch (Exception e) {
            recognizeBest(bmp, tried + 1, bestText, bestScore);
        }
    }

    private void onOcrDone(String text) {
        if (!running) { busy = false; return; }
        if (text == null || text.isEmpty()) {
            lastZh = "【没识别到文字：请切到有文字的页面，或把字放大】";
            lastOriginal = ""; lastWarning = ""; lastSource = "";
            renderPanel();
            busy = false;
            return;
        }
        if (text.equals(lastText)) { busy = false; return; }
        if (mostlyChinese(text)) {
            lastText = text;
            lastZh = "【当前屏幕以中文为主，无需翻译】";
            lastOriginal = ""; lastWarning = ""; lastSource = "";
            renderPanel();
            busy = false;
            return;
        }
        lastText = text;
        final String original = text;
        Translator.toChinese(text, r -> handler.post(() -> {
            busy = false;
            if (!running || panel == null) return;
            if ("无".equals(r.source)) {
                // 翻译失败：不记为已处理，退避重试（间隔拉长，避免没网时反复请求耗电耗额度）
                lastText = "";
                lastFrameSig = Long.MIN_VALUE;
                failStreak++;
                nextAllowedAt = System.currentTimeMillis() + Math.min(30_000, 3_000L * failStreak);
                lastZh = r.zh + (failStreak >= 2 ? "\n（多次失败：请检查网络，或开启代理后再试）" : "");
                lastOriginal = original; lastWarning = r.warning; lastSource = r.source;
            } else {
                failStreak = 0;
                nextAllowedAt = 0;
                lastZh = r.zh; lastOriginal = original;
                lastWarning = r.warning; lastSource = r.source;
            }
            renderPanel();
        }));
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
            int rowPadding = rowStride - pixelStride * capWidth;
            Bitmap full = Bitmap.createBitmap(capWidth + rowPadding / pixelStride, capHeight, Bitmap.Config.ARGB_8888);
            full.copyPixelsFromBuffer(buffer);
            Bitmap cropped = Bitmap.createBitmap(full, 0, 0, capWidth, capHeight);
            if (cropped != full) full.recycle();
            return cropped;
        } catch (Exception e) {
            return null;
        } finally {
            if (image != null) image.close();
        }
    }

    /** 抽样判断是否整屏近黑（受保护页面）。 */
    private boolean isMostlyBlack(Bitmap bmp) {
        int dark = 0, total = 0;
        for (int y = bmp.getHeight() / 8; y < bmp.getHeight(); y += Math.max(1, bmp.getHeight() / 16)) {
            for (int x = bmp.getWidth() / 8; x < bmp.getWidth(); x += Math.max(1, bmp.getWidth() / 16)) {
                int c = bmp.getPixel(x, y);
                int lum = (Color.red(c) + Color.green(c) + Color.blue(c)) / 3;
                if (lum < 12) dark++;
                total++;
            }
        }
        return total > 0 && dark * 10 >= total * 9;
    }

    /** 画面指纹：抽样灰度哈希，画面没变时跳过 OCR。只在内存比对，不保存图片。 */
    private long frameSignature(Bitmap bmp) {
        long h = 1125899906842597L;
        for (int gy = 0; gy < 24; gy++) {
            for (int gx = 0; gx < 12; gx++) {
                int x = (gx * bmp.getWidth()) / 12;
                int y = (gy * bmp.getHeight()) / 24;
                int c = bmp.getPixel(Math.min(x, bmp.getWidth() - 1), Math.min(y, bmp.getHeight() - 1));
                int lum = (Color.red(c) + Color.green(c) + Color.blue(c)) / 3 / 16; // 粗量化，抗小抖动
                h = h * 31 + lum;
            }
        }
        return h;
    }

    private int letterCount(String s) {
        int n = 0;
        for (char c : s.toCharArray()) if (Character.isLetterOrDigit(c)) n++;
        return n;
    }

    /**
     * 按 OCR 段落块拼回整段文字再整段翻译（上下文完整，译文更准）：
     * 块内行与行用空格接（连字符断行直接拼），块与块之间空行分段；
     * 去掉重复行、乱码行、状态栏噪声行（纯时间/电量/日期），避免把噪声送去翻译。
     */
    private String assembleText(com.google.mlkit.vision.text.Text result) {
        StringBuilder out = new StringBuilder();
        java.util.Set<String> seenLines = new java.util.HashSet<>();
        java.util.List<com.google.mlkit.vision.text.Text.TextBlock> blocks =
                new ArrayList<>(result.getTextBlocks());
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
                if (t.isEmpty() || isGibberish(t) || isStatusBarNoise(t) || !seenLines.add(t)) continue;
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
        return letters == 0 || symbols > letters;
    }

    /** 状态栏噪声：纯时间、纯电量百分比、纯日期等整行丢弃。 */
    private boolean isStatusBarNoise(String t) {
        return t.matches("\\d{1,2}:\\d{2}(:\\d{2})?(\\s*[AP]M)?")
                || t.matches("\\d{1,3}%")
                || t.matches("\\d{4}[-/]\\d{1,2}[-/]\\d{1,2}")
                || t.length() == 1;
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
        Translator.clearCache(); // 翻译缓存只在内存，停止即清空，不留记录
        if (wm != null) {
            if (bubble != null) try { wm.removeView(bubble); } catch (Exception ignored) {}
            if (panel != null) try { wm.removeView(panel); } catch (Exception ignored) {}
        }
        bubble = null; panel = null;
        if (virtualDisplay != null) virtualDisplay.release();
        if (reader != null) reader.close();
        if (projection != null) try { projection.stop(); } catch (Exception ignored) {}
        for (TextRecognizer r : recognizers) try { r.close(); } catch (Exception ignored) {}
        recognizers.clear();
        lastText = ""; lastZh = ""; lastOriginal = "";
        super.onDestroy();
    }
}
