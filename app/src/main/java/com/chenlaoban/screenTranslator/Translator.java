package com.chenlaoban.screenTranslator;

import org.json.JSONArray;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.io.OutputStream;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 免费翻译，真实准确优先（但任何机器翻译都不能保证 100% 准确）：
 * 1) 整段上下文翻译：按段落切分、整段一次送译，不逐词/逐行翻，避免断章取义。
 * 2) 术语/事实保护：网址、邮箱、代码标识、版本号、带单位数字、占位符先替换成占位标记，
 *    译完原样还原，防止被译错、改数字。常见品牌/技术词保留原文。
 * 3) 接口择优：优先 Google 免费接口；失败/质量差时依次切微软 Edge 免费接口、MyMemory，
 *    按质量分选较好的一个。默认不把同一段文字同时发给多家（少暴露）。
 *    （Google 接口在国内网络可能连不上，微软通道是为此准备的第二通道。）
 * 5) 内存缓存：同一段文字译过就不再重复请求（只存内存，停止服务即清空，不落盘）。
 * 6) 多段并行翻译、单接口失败自动重试一次，长屏幕出译文更快、更稳。
 * 4) 不确定标注：数字对不上、残留未译、用了备用接口等情况在结果里明确标注，提醒对照原文。
 * 都不用付费、不用注册 key。Google 为非官方免费网页接口，可能限流/失效。
 */
public class Translator {
    public static class Result {
        public final String zh;        // 译文（已还原术语）
        public final String source;    // 接口来源说明
        public final String warning;   // 不确定标注，没有则为 ""
        Result(String zh, String source, String warning) {
            this.zh = zh; this.source = source; this.warning = warning;
        }
    }
    public interface Callback { void onResult(Result r); }

    private static final int MAX_CHUNK = 800; // 单次送译上限（GET 网址长度有限），按段落/句子切，不硬截断句中

    // 内存缓存（最多 200 段）：只存内存、不落盘；服务停止时 clearCache() 清空
    private static final Map<String, Result> CACHE = Collections.synchronizedMap(
            new LinkedHashMap<String, Result>(64, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<String, Result> e) {
                    return size() > 200;
                }
            });
    public static void clearCache() { CACHE.clear(); }

    public static void toChinese(String text, Callback cb) {
        new Thread(() -> {
          try {
            List<String> chunks = splitByParagraph(text);
            // 多段并行（最多 3 线程），结果按原顺序拼回
            ExecutorService pool = Executors.newFixedThreadPool(Math.min(3, chunks.size()));
            List<Future<Result>> futures = new ArrayList<>();
            for (String chunk : chunks) futures.add(pool.submit(() -> translateChunkCached(chunk)));
            StringBuilder out = new StringBuilder();
            StringBuilder warn = new StringBuilder();
            String source = "Google";
            for (Future<Result> f : futures) {
                Result r = f.get();
                if (out.length() > 0) out.append("\n\n");
                out.append(r.zh);
                if (!"Google".equals(r.source)) source = r.source;
                if (!r.warning.isEmpty() && warn.indexOf(r.warning) < 0) {
                    if (warn.length() > 0) warn.append("；");
                    warn.append(r.warning);
                }
            }
            pool.shutdown();
            cb.onResult(new Result(out.toString(), source, warn.toString()));
          } catch (Exception e) {
            // 任何异常都必须回调，否则上层会一直等、停止刷新
            cb.onResult(new Result("（翻译失败，请对照原文，稍后再试）", "无", "本次未译出"));
          }
        }).start();
    }

    private static Result translateChunkCached(String chunk) {
        Result hit = CACHE.get(chunk);
        if (hit != null) return hit;
        Result r = translateChunk(chunk);
        if (!"无".equals(r.source)) CACHE.put(chunk, r); // 失败不缓存，下轮重试
        return r;
    }

    /** 按段落切；段落太长再按句末标点切，尽量不把一句话切成两半。 */
    static List<String> splitByParagraph(String text) {
        List<String> chunks = new ArrayList<>();
        for (String para : text.split("\n\\s*\n")) {
            String p = para.trim();
            if (p.isEmpty()) continue;
            while (p.length() > MAX_CHUNK) {
                int cut = -1;
                for (int i = Math.min(MAX_CHUNK, p.length() - 1); i > MAX_CHUNK / 2; i--) {
                    char c = p.charAt(i);
                    if (c == '.' || c == '!' || c == '?' || c == '。' || c == '！' || c == '？' || c == '\n') { cut = i + 1; break; }
                }
                if (cut < 0) cut = MAX_CHUNK;
                chunks.add(p.substring(0, cut).trim());
                p = p.substring(cut).trim();
            }
            if (!p.isEmpty()) chunks.add(p);
        }
        if (chunks.isEmpty()) chunks.add(text.trim());
        return chunks;
    }

    // ---- 术语/事实保护 ----
    private static final Pattern PROTECT = Pattern.compile(
            "(https?://\\S+|www\\.\\S+"                                   // 网址
            + "|[\\w.+-]+@[\\w-]+\\.[\\w.-]+"                              // 邮箱
            + "|\\{[^}]{1,30}\\}|%\\d*\\$?[sdif]|\\$\\{[^}]{1,30}\\}"      // 占位符
            + "|\\b\\w+(?:\\.\\w+){2,}\\b"                                  // 包名/域名式标识 a.b.c
            + "|\\bv?\\d+\\.\\d+(?:\\.\\d+){1,3}\\b"                         // 版本号 1.2.3
            + "|\\b\\d[\\d,]*(?:\\.\\d+)?\\s?(?:%|MB|GB|TB|KB|ms|s|min|h|km|m|cm|mm|kg|g|mAh|USD|CNY|RMB|\\$|€|£|¥)(?![A-Za-z0-9])" // 带单位数字
            + "|\\b[A-Z][A-Z0-9_]{2,}\\b"                                  // 全大写缩写 API/USB 等
            + "|\\b\\d{4}[-/]\\d{1,2}[-/]\\d{1,2}\\b|\\b\\d{1,2}:\\d{2}(?::\\d{2})?\\b" // 日期/时间原样保留
            + "|[$€£¥]\\s?\\d[\\d,]*(?:\\.\\d+)?"                                  // 货币金额 $19.99
            + "|\\b(?:Android|iPhone|iPad|iOS|macOS|Windows|Linux|GitHub|Google|Apple|Microsoft|"
            + "Bluetooth|Wi-Fi|USB|CPU|GPU|RAM|AI|API|SDK|URL|PDF|APK|App)\\b)");

    static class Protected {
        String text; final List<String> kept = new ArrayList<>();
    }
    static Protected protect(String s) {
        Protected p = new Protected();
        Matcher m = PROTECT.matcher(s);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String token = "ZXQ" + p.kept.size() + "QXZ";
            p.kept.add(m.group());
            m.appendReplacement(sb, Matcher.quoteReplacement(token));
        }
        m.appendTail(sb);
        p.text = sb.toString();
        return p;
    }
    static String restore(String s, List<String> kept) {
        String out = s;
        for (int i = 0; i < kept.size(); i++) {
            // 接口可能把标记改大小写或加空格，宽松匹配还原
            out = out.replaceAll("(?i)Z\\s*X\\s*Q\\s*" + i + "\\s*Q\\s*X\\s*Z",
                    Matcher.quoteReplacement(kept.get(i)));
        }
        return out;
    }

    private static Result translateChunk(String chunk) {
        Protected p = protect(chunk);
        String g = google(p.text);
        String gRestored = g == null ? null : restore(g, p.kept);
        int gScore = qualityScore(chunk, gRestored);
        String chosen = gRestored, source = "Google";
        // 择优：Google 失败或质量明显差，才依次试微软、MyMemory，避免同一文字发给多家
        if (gScore < 60) {
            String ms = microsoft(p.text);
            String msRestored = ms == null ? null : restore(ms, p.kept);
            int msScore = qualityScore(chunk, msRestored);
            if (msScore > gScore) { chosen = msRestored; source = "微软（备用接口）"; gScore = msScore; }
        }
        if (gScore < 60 && looksEnglish(chunk)) {
            String mm = myMemory(p.text);
            String mmRestored = mm == null ? null : restore(mm, p.kept);
            if (qualityScore(chunk, mmRestored) > gScore) { chosen = mmRestored; source = "MyMemory（备用接口）"; }
        }
        if (chosen == null) {
            return new Result("（翻译失败：免费接口限流或没网，请对照原文，稍后再试）", "无", "本次未译出");
        }
        String warn = uncertainty(chunk, chosen, source);
        for (String kept : p.kept) {
            if (!chosen.contains(kept)) { // 保护标记被接口吞掉，术语/数字可能已丢失
                warn = warn.isEmpty() ? "⚠专有名词/数字可能丢失，请对照原文"
                        : warn + "；⚠专有名词/数字可能丢失，请对照原文";
                break;
            }
        }
        return new Result(chosen, source, warn);
    }

    /** 质量分 0-100：有中文、残留英文少、数字齐全、长度合理则高。 */
    static int qualityScore(String src, String zh) {
        if (zh == null || zh.trim().isEmpty()) return 0;
        int score = 100;
        int zhChars = 0, latin = 0;
        for (char c : zh.toCharArray()) {
            if (c >= 0x4E00 && c <= 0x9FFF) zhChars++;
            else if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) latin++;
        }
        if (zhChars == 0) score -= 70;                       // 几乎没译成中文
        if (latin > zhChars * 2 && latin > 20) score -= 30;  // 残留大段英文
        if (!numbersPreserved(src, zh)) score -= 25;         // 数字对不上
        if (zh.trim().equals(src.trim())) score -= 60;       // 原样返回
        return Math.max(0, score);
    }

    static List<String> numbers(String s) {
        List<String> list = new ArrayList<>();
        Matcher m = Pattern.compile("\\d[\\d,]*(?:\\.\\d+)?").matcher(s);
        while (m.find()) list.add(m.group().replace(",", ""));
        return list;
    }
    static boolean numbersPreserved(String src, String zh) {
        List<String> a = numbers(src), b = numbers(zh);
        // 按集合比对：中文语序可能让数字换位置，换位不算错；个数/数值变了才提醒
        java.util.Collections.sort(a); java.util.Collections.sort(b);
        return a.equals(b);
    }

    static String uncertainty(String src, String zh, String source) {
        StringBuilder w = new StringBuilder();
        if (!numbersPreserved(src, zh)) w.append("⚠数字与原文可能不一致，请对照原文核对");
        int zhChars = 0, latin = 0;
        for (char c : zh.toCharArray()) {
            if (c >= 0x4E00 && c <= 0x9FFF) zhChars++;
            else if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) latin++;
        }
        if (latin > zhChars * 2 && latin > 20) {
            if (w.length() > 0) w.append("；");
            w.append("⚠有部分内容未译出");
        }
        if (source.contains("备用")) {
            if (w.length() > 0) w.append("；");
            w.append("⚠本次为备用接口，准确度较低");
        }
        return w.toString();
    }

    /** MyMemory 备用按英文源翻译；日/韩/俄等文字喂给它只会译错，宁可不用。 */
    static boolean looksEnglish(String s) {
        for (char c : s.toCharArray()) {
            if ((c >= 0x3040 && c <= 0x30FF) || (c >= 0xAC00 && c <= 0xD7AF)
                    || (c >= 0x0400 && c <= 0x04FF)) return false;
        }
        return true;
    }

    private static String get(String url) {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(6000); c.setReadTimeout(8000);
            c.setRequestProperty("User-Agent", "Mozilla/5.0");
            if (c.getResponseCode() != 200) { c.disconnect(); return null; }
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                char[] buf = new char[8192]; int n;
                while ((n = br.read(buf)) != -1) {
                    sb.append(buf, 0, n);
                    if (sb.length() > 1_000_000) return null; // 响应过大直接放弃，防内存被撑爆
                }
            } finally { c.disconnect(); }
            return sb.toString();
        } catch (Exception e) { return null; }
    }

    /** 带一次重试的 GET：网络抖动时不用等下一轮 2.5 秒。 */
    private static String getRetry(String url) {
        String r = get(url);
        if (r == null) {
            try { Thread.sleep(400); } catch (InterruptedException ignored) {}
            r = get(url);
        }
        return r;
    }

    private static String postJson(String url, String json, String authToken) {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(6000); c.setReadTimeout(8000);
            c.setRequestMethod("POST");
            c.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            c.setRequestProperty("User-Agent", "Mozilla/5.0");
            if (authToken != null) c.setRequestProperty("Authorization", "Bearer " + authToken);
            c.setDoOutput(true);
            try (OutputStream os = c.getOutputStream()) { os.write(json.getBytes(StandardCharsets.UTF_8)); }
            if (c.getResponseCode() != 200) { c.disconnect(); return null; }
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                char[] buf = new char[8192]; int n;
                while ((n = br.read(buf)) != -1) {
                    sb.append(buf, 0, n);
                    if (sb.length() > 1_000_000) return null;
                }
            } finally { c.disconnect(); }
            return sb.toString();
        } catch (Exception e) { return null; }
    }

    // 微软 Edge 免费翻译通道：先取匿名令牌（缓存 8 分钟），再 POST 翻译。不用注册、不用 key；
    // 同样是非官方免费通道，可能限流/失效，失败自动落到下一通道。
    private static volatile String msToken = null;
    private static volatile long msTokenAt = 0;
    private static String microsoft(String text) {
        try {
            if (msToken == null || System.currentTimeMillis() - msTokenAt > 8 * 60_000) {
                String t = getRetry("https://edge.microsoft.com/translate/auth");
                if (t == null || t.trim().isEmpty()) return null;
                msToken = t.trim(); msTokenAt = System.currentTimeMillis();
            }
            String json = "[{\"Text\":" + org.json.JSONObject.quote(text) + "}]";
            String body = postJson(
                "https://api-edge.cognitive.microsofttranslator.com/translate?from=auto&to=zh-Hans&api-version=3.0",
                json, msToken);
            if (body == null) { msToken = null; return null; } // 令牌可能过期，下次重取
            String out = new JSONArray(body).getJSONObject(0)
                    .getJSONArray("translations").getJSONObject(0).getString("text");
            return (out == null || out.trim().isEmpty()) ? null : out;
        } catch (Exception e) { return null; }
    }

    private static String google(String text) {
        try {
            String q = URLEncoder.encode(text, "UTF-8");
            String body = getRetry("https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=zh-CN&dt=t&q=" + q);
            if (body == null) return null;
            JSONArray parts = new JSONArray(body).getJSONArray(0);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < parts.length(); i++) sb.append(parts.getJSONArray(i).getString(0));
            return sb.length() == 0 ? null : sb.toString();
        } catch (Exception e) { return null; }
    }

    private static String myMemory(String text) {
        // MyMemory 单次上限约 500 字，超长整段送过去必失败，按 450 字分段送
        if (text.length() > 450) {
            StringBuilder all = new StringBuilder();
            for (int i = 0; i < text.length(); i += 450) {
                String part = myMemory(text.substring(i, Math.min(text.length(), i + 450)));
                if (part == null) return null;
                all.append(part);
            }
            return all.toString();
        }
        try {
            String q = URLEncoder.encode(text, "UTF-8");
            String body = getRetry("https://api.mymemory.translated.net/get?q=" + q + "&langpair=en|zh-CN");
            if (body == null || body.contains("MYMEMORY WARNING")) return null;
            String out = new org.json.JSONObject(body).getJSONObject("responseData").getString("translatedText");
            return (out == null || out.trim().isEmpty() || out.contains("MYMEMORY WARNING")) ? null : out;
        } catch (Exception e) { return null; }
    }
}
