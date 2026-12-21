package app.biliparse;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Locale;

/**
 * 图片下载与解码。
 *
 * 从 GalleryActivity 抽出来，给「统一预览页」和「图集页」共用。
 *
 * 关键点（都是踩过的坑）：
 * - 采样解码：最长边收敛到 targetPx。竖图按原尺寸解码能到 36MB，直接把堆撑爆。
 * - 内存：不用 BitmapFactory.decodeStream 一次读完（原图整张进堆），
 *   而是 mark/reset 读两遍：第一遍只读文件头算 inSampleSize，第二遍按采样解码。
 * - CDN 缩略图：认得出来的 CDN（快手/小红书/抖音）拼 imageView2 参数，省流量也省内存。
 * - 体积兜底：content-length 太大就退到更小的缩略图地址。
 */
public final class ImgLoader {

    /** 超过这个字节数就换更小的缩略图地址。 */
    public static final long MAX_ORIGINAL_BYTES = 12L * 1024 * 1024;
    /** mark/reset 的读取上限。 */
    private static final int MARK_LIMIT = 1 << 20;
    /** 缩略图最小宽度。 */
    private static final int THUMB_MIN_W = 320;
    /** 缩略图最大宽度。 */
    private static final int THUMB_MAX_W = 1440;

    private ImgLoader() {
    }

    /**
     * 给认得出的 CDN 拼缩略图参数（快手 yximgs / 小红书 xhscdn 等）。
     * 拼不出来就原样返回，走原来的地址。
     *
     * @param minW 缩略图宽度下限。网格要按格子实际大小取图（下限低），
     *             预览页要清晰大图（下限高）—— 两处需求不同，所以可调。
     */
    public static String thumbUrl(String url, int targetPx) {
        return thumbUrl(url, targetPx, THUMB_MIN_W);
    }

    public static String thumbUrl(String url, int targetPx, int minW) {
        if (url == null || url.isEmpty()) return url;
        String u = url.toLowerCase(Locale.US);
        boolean cdn = u.contains("yximgs.com") || u.contains("kwimgs.com") || u.contains("kwaidc.com")
                || u.contains("xhscdn.com") || u.contains("douyinpic.com");
        if (!cdn) return url;
        if (u.contains("imageview2")) return url;   // 已经是缩略图地址
        int w = Math.max(Math.max(1, minW), Math.min(THUMB_MAX_W, targetPx));
        return url + (url.contains("?") ? "&" : "?") + "imageView2/2/w/" + w;
    }

    public static HttpURLConnection openImage(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(12000);
        c.setReadTimeout(22000);
        c.setRequestProperty("User-Agent", Net.uaFor(url));
        String ref = Net.refererFor(url);
        if (ref != null) c.setRequestProperty("Referer", ref);
        c.setInstanceFollowRedirects(true);
        return c;
    }

    /**
     * 下载并解码一张图（采样到 targetPx 以内）。
     * 失败返回 null（调用方要能接受 null）。
     */
    public static Bitmap decode(String rawUrl, int targetPx) {
        return decode(rawUrl, targetPx, THUMB_MIN_W);
    }

    public static Bitmap decode(String rawUrl, int targetPx, int minThumbW) {
        if (rawUrl == null || rawUrl.isEmpty()) return null;
        HttpURLConnection c = null;
        BufferedInputStream in = null;
        String url = thumbUrl(rawUrl, targetPx, minThumbW);
        try {
            c = openImage(url);
            int code = c.getResponseCode();
            if (code != 200 && code != 206) return null;
            long len = c.getContentLengthLong();
            if (len > MAX_ORIGINAL_BYTES) {
                // 还是太大 → 再退一步，要更小的缩略图
                String small = thumbUrl(rawUrl, Math.max(minThumbW, targetPx / 2), minThumbW);
                if (!small.equals(url)) {
                    try { c.disconnect(); } catch (Throwable ignored) { }
                    url = small;
                    c = openImage(url);
                    code = c.getResponseCode();
                    if (code != 200 && code != 206) return null;
                }
            }

            in = new BufferedInputStream(c.getInputStream(), 128 * 1024);
            in.mark(MARK_LIMIT);
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeStream(in, null, o);
            if (o.outWidth <= 0 || o.outHeight <= 0) return null;
            int longest = Math.max(o.outWidth, o.outHeight);
            int sample = 1;
            // 最长边 / sample 收敛到 targetPx
            while (longest / sample > targetPx && sample < 64) sample *= 2;
            o.inJustDecodeBounds = false;
            o.inSampleSize = sample;
            try {
                in.reset();
            } catch (IOException e) {
                // 标记失效（解码器读过头了）→ 重开一次连接直接解码
                try { c.disconnect(); } catch (Throwable ignored) { }
                c = openImage(url);
                return BitmapFactory.decodeStream(c.getInputStream(), null, o);
            }
            return BitmapFactory.decodeStream(in, null, o);
        } catch (Throwable t) {
            return null;
        } finally {
            // 显式关流：只 disconnect 连接不保证释放本地 InputStream 的 fd
            if (in != null) {
                try { in.close(); } catch (Throwable ignored) { }
            }
            if (c != null) {
                try { c.disconnect(); } catch (Throwable ignored) { }
            }
        }
    }

    /** 从一张大图缩出缩略图。 */
    public static Bitmap thumbOf(Bitmap full, int targetPx) {
        try {
            if (full == null) return null;
            int t = Math.max(120, targetPx);
            int w = full.getWidth(), h = full.getHeight();
            float k = (float) t / Math.max(w, h);
            int nw = Math.max(1, Math.round(w * k));
            int nh = Math.max(1, Math.round(h * k));
            return Bitmap.createScaledBitmap(full, nw, nh, true);
        } catch (Throwable t) {
            return null;
        }
    }
}
