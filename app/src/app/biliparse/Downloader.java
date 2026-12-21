package app.biliparse;

import app.biliparse.model.Stream;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecInfo.CodecCapabilities;
import android.media.MediaExtractor;
import android.media.Image;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 下载 DASH 音视频并合成为 MP4。
 * 用 MediaExtractor + MediaMuxer 直接复制轨道，不重新编码（等价 ffmpeg -c copy）。
 */
public class Downloader {

    /**
     * HTTP 状态码错误。带上状态码，调用方才能区分「直链过期（403/401/429）」和别的错。
     */
    public static class HttpStatusException extends Exception {
        public final int code;

        public HttpStatusException(int code, String msg) {
            super(msg);
            this.code = code;
        }
    }

    /** 直链过期的典型状态码：链接过期 / 被风控 / 被限流。 */
    public static boolean isExpiredLink(int code) {
        return code == 401 || code == 403 || code == 429;
    }

    public interface Progress {
        /** pct: 0..100，stage: 当前阶段，detail: 细节（字节数 / 剩余时间） */
        void onProgress(int pct, String stage, String detail);
    }

    public Downloader() {
    }

    /**
     * 临时文件名后缀：并发两个下载任务时不能共用固定名，否则会互相覆盖、写出损坏的 MP4。
     */
    private static String uniq() {
        return Long.toString(System.nanoTime(), 36) + "-" + Long.toString(Thread.currentThread().getId(), 36);
    }

    /**
     * 清理上次下载被杀留下的残缺临时文件。
     * 临时名每次都带 nanoTime 不同，进程被杀时 finally 的 delete 不执行，
     * 老文件永远不会被下次命中 —— 按固定前缀扫一遍删掉，避免长期累积。
     * 只删自己认识的临时前缀，不动别的文件。
     */
    private static void cleanStaleTemp(File dir) {
        if (dir == null || !dir.isDirectory()) return;
        String[] prefixes = {"v-", "a-", "out-", "single-", "img_", "aud_"};
        File[] files = dir.listFiles();
        if (files == null) return;
        long now = System.currentTimeMillis();
        for (File f : files) {
            String n = f.getName();
            for (String p : prefixes) {
                if (n.startsWith(p) && now - f.lastModified() > 60_000L) {
                    // 超过 1 分钟的临时文件：不可能是当前正在下的任务
                    try { f.delete(); } catch (Throwable ignored) { }
                    break;
                }
            }
        }
    }

    /** 完整流程：下载两条流 → 合成 → 写入下载目录。返回可播放的 Uri。 */
    public Uri run(Context ctx, Stream stream, String baseName, Progress cb) throws Exception {
        File dir = new File(ctx.getCacheDir(), "m4s");
        if (!dir.exists() && !dir.mkdirs()) throw new Exception("无法创建临时目录");
        cleanStaleTemp(dir);
        String tag = uniq();
        File vf = new File(dir, "v-" + tag + ".m4s");
        File af = new File(dir, "a-" + tag + ".m4s");
        File out = new File(dir, "out-" + tag + ".mp4");
        try {
            // 音频 URL 必须是非空串：Engine.pickStream 在无音轨时可能填 ""，
            // 只判 null 会把空串拿去 download("") → MalformedURLException。
            boolean hasAudio = stream.audioUrl != null && !stream.audioUrl.isEmpty();
            long vsize = download(stream.videoUrl, vf, 2, hasAudio ? 64 : 86, cb, "下载视频流");
            long asize = 0;
            if (hasAudio) {
                asize = download(stream.audioUrl, af, 66, 22, cb, "下载音频流");
            }
            merge(vf, hasAudio ? af : null, out, cb);
            cb.onProgress(97, "写入下载目录", fmt(vsize + asize) + " · 请稍候");
            Uri uri = save(ctx, out, baseName);
            cb.onProgress(100, "完成", fmt(vsize + asize) + " · 已保存到「" + destLabel(ctx) + "」");
            return uri;
        } finally {
            vf.delete();
            af.delete();
            out.delete();
        }
    }

    private long download(String url, File dest, int basePct, int spanPct, Progress cb, String stage) throws Exception {
        return downloadTo(url, dest, basePct, spanPct, cb, stage,
                "https://www.bilibili.com/", BiliApi.UA);
    }

    /**
     * 高清下载模式：DASH 取流 → 视频解码后重编码成无 B 帧 → 与原始音轨合成。
     * 比直接拷贝慢很多，但播放端不需要处理 B 帧重排，任何播放器都不卡。
     */
    public Uri runReencode(Context ctx, Stream stream, String baseName, Progress cb) throws Exception {
        File dir = new File(ctx.getCacheDir(), "m4s");
        if (!dir.exists() && !dir.mkdirs()) throw new Exception("无法创建临时目录");
        cleanStaleTemp(dir);
        String tag = uniq();
        File vf = new File(dir, "v-" + tag + ".m4s");
        File af = new File(dir, "a-" + tag + ".m4s");
        File out = new File(dir, "out-" + tag + ".mp4");
        try {
            boolean hasAudio = stream.audioUrl != null && !stream.audioUrl.isEmpty();
            long vsize = download(stream.videoUrl, vf, 2, 62, cb, "下载视频流");
            long asize = 0;
            if (hasAudio) asize = download(stream.audioUrl, af, 64, 20, cb, "下载音频流");
            cb.onProgress(84, "转码中", "正在去掉 B 帧，比直接下载慢，请稍候");
            try {
                mergeReencode(vf, hasAudio ? af : null, out, cb);
            } catch (Throwable e) {
                // 设备不支持某些编码格式/色彩空间时，重编码会失败；
                // 视频流已经下好了，回退到直接合并，至少保证能下载成功（可能仍有卡顿）。
                out.delete();
                merge(vf, hasAudio ? af : null, out, cb);
            }
            cb.onProgress(97, "写入下载目录", fmt(vsize + asize) + " · 请稍候");
            Uri uri = save(ctx, out, baseName);
            cb.onProgress(100, "完成", fmt(vsize + asize) + " · 已保存到「" + destLabel(ctx) + "」");
            return uri;
        } finally {
            vf.delete();
            af.delete();
            out.delete();
        }
    }

    /** 图片/音频通用的 YUV420 平面拷贝：按 cropRect 取可见区域，缩放到编码器对齐后的尺寸。 */
    private static void copyYuv420(Image img, ByteBuffer dst, int dstW, int dstH) {
        Image.Plane[] planes = img.getPlanes();
        android.graphics.Rect crop = img.getCropRect();
        if (planes == null || planes.length < 3 || crop == null) return;
        int cw = Math.max(1, crop.width()), ch = Math.max(1, crop.height());
        dst.clear();
        for (int p = 0; p < 3; p++) {
            int sw = (p == 0) ? cw : cw / 2;
            int sh = (p == 0) ? ch : ch / 2;
            int dw = (p == 0) ? dstW : dstW / 2;
            int dh = (p == 0) ? dstH : dstH / 2;
            if (sw < 1 || sh < 1) continue;
            Image.Plane plane = planes[p];
            ByteBuffer src = plane.getBuffer();
            int rowStride = plane.getRowStride();
            int pixelStride = Math.max(1, plane.getPixelStride());
            int base = src.position() + crop.top * rowStride + crop.left * pixelStride;
            for (int row = 0; row < dh; row++) {
                int sy = Math.min(row, sh - 1);
                int pos = base + sy * rowStride;
                for (int col = 0; col < dw; col++) {
                    int sx = Math.min(col, sw - 1);
                    int at = pos + sx * pixelStride;
                    byte v = 0;
                    if (at >= 0 && at < src.limit()) {
                        v = src.get(at);
                    }
                    dst.put(v);
                }
            }
        }
    }

    /** 解码 + 重编码（Baseline Profile 无 B 帧）+ 合成音轨。 */
    private void mergeReencode(File vf, File af, File out, Progress cb) throws Exception {
        MediaExtractor vx = new MediaExtractor();
        MediaExtractor ax = null;
        MediaCodec dec = null, enc = null;
        MediaMuxer mux = null;
        long started = SystemClock.elapsedRealtime();
        try {
            vx.setDataSource(vf.getAbsolutePath());
            int vTrack = firstTrack(vx, "video/");
            if (vTrack < 0) throw new Exception("视频流解析失败");
            MediaFormat vfmt = vx.getTrackFormat(vTrack);
            vx.selectTrack(vTrack);
            String mime = vfmt.getString(MediaFormat.KEY_MIME);
            if (mime == null) throw new Exception("视频编码格式未知");

            int w = vfmt.getInteger(MediaFormat.KEY_WIDTH);
            int h = vfmt.getInteger(MediaFormat.KEY_HEIGHT);
            int ew = (w + 15) & ~15, eh = (h + 15) & ~15;
            int fps = 25;
            if (vfmt.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                float f = vfmt.getFloat(MediaFormat.KEY_FRAME_RATE);
                if (f > 0 && f <= 60) fps = Math.round(f);
            }
            int bitrate = vfmt.containsKey(MediaFormat.KEY_BIT_RATE)
                    ? vfmt.getInteger(MediaFormat.KEY_BIT_RATE) : 0;
            if (bitrate <= 0 || bitrate > 20000000) bitrate = Math.min(8000000, w * h * 5);

            MediaFormat dfmt = new MediaFormat();
            dfmt.setString(MediaFormat.KEY_MIME, mime);
            dfmt.setInteger(MediaFormat.KEY_WIDTH, w);
            dfmt.setInteger(MediaFormat.KEY_HEIGHT, h);
            dfmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, CodecCapabilities.COLOR_FormatYUV420Flexible);
            dec = MediaCodec.createDecoderByType(mime);
            dec.configure(dfmt, null, null, 0);
            dec.start();

            MediaFormat efmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, ew, eh);
            efmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, CodecCapabilities.COLOR_FormatYUV420Flexible);
            efmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
            efmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
            efmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
            if (Build.VERSION.SDK_INT >= 21) {
                efmt.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
            }
            enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            enc.configure(efmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            enc.start();

            // 音轨先准备好，但要等编码器吐出 INFO_OUTPUT_FORMAT_CHANGED（那时 getOutputFormat 才完整）
            // 才能建 muxer 并 addTrack，否则 addTrack 会拿到不完整的格式直接抛异常。
            int aOut = -1;
            if (af != null && af.exists()) {
                ax = new MediaExtractor();
                ax.setDataSource(af.getAbsolutePath());
                int at = firstTrack(ax, "audio/");
                if (at >= 0) {
                    ax.selectTrack(at);
                } else {
                    try { ax.release(); } catch (Exception ignored) { }
                    ax = null;
                }
            }
            MediaFormat aFmt = null;
            if (ax != null) {
                for (int i = 0; i < ax.getTrackCount(); i++) {
                    MediaFormat f = ax.getTrackFormat(i);
                    String m = f.getString(MediaFormat.KEY_MIME);
                    if (m != null && m.startsWith("audio/")) { aFmt = f; break; }
                }
            }

            MediaCodec.BufferInfo dInfo = new MediaCodec.BufferInfo();
            MediaCodec.BufferInfo eInfo = new MediaCodec.BufferInfo();
            boolean vEos = false, encEosSent = false, encEos = false;
            boolean muxReady = false;
            int vOut = -1;
            long lastPts = -1;
            int frames = 0;

            while (!encEos) {
                if (!vEos) {
                    int idx = dec.dequeueInputBuffer(10000);
                    if (idx >= 0) {
                        ByteBuffer in = dec.getInputBuffer(idx);
                        in.clear();
                        int sz = vx.readSampleData(in, 0);
                        long pts = vx.getSampleTime();
                        int flags = (vx.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                                ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                        if (sz < 0) {
                            dec.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            vEos = true;
                        } else {
                            dec.queueInputBuffer(idx, 0, sz, pts, flags);
                            vx.advance();
                        }
                    }
                }

                int o = dec.dequeueOutputBuffer(dInfo, 0);
                if (o >= 0) {
                    if ((dInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && dInfo.size > 0) {
                        Image img = dec.getOutputImage(o);
                        if (img != null) {
                            int ei = enc.dequeueInputBuffer(10000);
                            if (ei >= 0) {
                                ByteBuffer dst = enc.getInputBuffer(ei);
                                copyYuv420(img, dst, ew, eh);
                                enc.queueInputBuffer(ei, 0, ew * eh * 3 / 2,
                                        dInfo.presentationTimeUs, 0);
                                frames++;
                            }
                            img.close();
                        }
                    }
                    dec.releaseOutputBuffer(o, false);
                    if ((dInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0 && !encEosSent) {
                        int ei = enc.dequeueInputBuffer(10000);
                        if (ei >= 0) {
                            enc.queueInputBuffer(ei, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            encEosSent = true;
                        }
                    }
                }

                int eo = enc.dequeueOutputBuffer(eInfo, 0);
                if (eo == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    mux = new MediaMuxer(out.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
                    vOut = mux.addTrack(enc.getOutputFormat());
                    if (aFmt != null) aOut = mux.addTrack(aFmt);
                    mux.start();
                    muxReady = true;
                } else if (eo >= 0) {
                    if (eInfo.size > 0 && muxReady) {
                        long pts = eInfo.presentationTimeUs;
                        if (pts <= lastPts) pts = lastPts + 1;
                        lastPts = pts;
                        MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
                        bi.set(0, eInfo.size, pts, eInfo.flags);
                        ByteBuffer buf = enc.getOutputBuffer(eo);
                        mux.writeSampleData(vOut, buf, bi);
                    }
                    enc.releaseOutputBuffer(eo, false);
                    if ((eInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) encEos = true;
                }

                if (frames > 0 && frames % 90 == 0) {
                    cb.onProgress(84 + (int) (10 * Math.min(1.0,
                            (double) frames / Math.max(1.0, (double) durOf(vfmt) / 40000.0))),
                            "转码中", "已处理 " + frames + " 帧 · " + eta(started, frames * 40000L, durOf(vfmt)));
                }
            }

            // 音轨原样写入：AAC 没有 B 帧，PTS 单调，不需要重编码
            if (muxReady && ax != null && aOut >= 0) {
                MediaCodec.BufferInfo ai = new MediaCodec.BufferInfo();
                ByteBuffer abuf = ByteBuffer.allocateDirect(2 * 1024 * 1024);
                long lastA = -1;
                while (true) {
                    abuf.clear();
                    int sz = ax.readSampleData(abuf, 0);
                    if (sz < 0) break;
                    long pts = ax.getSampleTime();
                    if (pts <= lastA) pts = lastA + 1;
                    lastA = pts;
                    ai.set(0, sz, pts, 0);
                    mux.writeSampleData(aOut, abuf, ai);
                    ax.advance();
                }
            }
            cb.onProgress(95, "合并音视频", "收尾…");
        } finally {
            try { if (mux != null) { mux.stop(); mux.release(); } } catch (Exception ignored) { }
            try { if (dec != null) { dec.stop(); dec.release(); } } catch (Exception ignored) { }
            try { if (enc != null) { enc.stop(); enc.release(); } } catch (Exception ignored) { }
            try { vx.release(); } catch (Exception ignored) { }
            try { if (ax != null) ax.release(); } catch (Exception ignored) { }
        }
    }

    private static long durOf(MediaFormat f) {
        try { return f.containsKey(MediaFormat.KEY_DURATION) ? f.getLong(MediaFormat.KEY_DURATION) : 0; }
        catch (Throwable ignored) { return 0; }
    }

    private static long downloadTo(String url, File dest, int basePct, int spanPct, Progress cb,
                                   String stage, String referer, String ua) throws Exception {
        url = Provider.https(url); // targetSdk 34 默认禁明文，http 直链会被系统拦截
        // 不做断点续传：缓存临时文件只服务当前这一次下载，进程被杀后残留的半截文件
        // 若被下次「另一个视频」续传，会静默拼出损坏的 MP4。缓存文件本就不该跨任务复用。
        if (dest.exists() && !dest.delete()) {
            throw new Exception("无法清理旧的临时文件");
        }
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        InputStream in = null;
        java.io.RandomAccessFile raf = null;
        try {
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            c.setRequestProperty("User-Agent", ua);
            if (referer != null && !referer.isEmpty()) c.setRequestProperty("Referer", referer);
            c.setInstanceFollowRedirects(true);
            int code = c.getResponseCode();
            if (code != 200 && code != 206) {
                throw new HttpStatusException(code, "下载失败（HTTP " + code + "）");
            }
            long total = c.getContentLengthLong();
            in = c.getInputStream();
            raf = new java.io.RandomAccessFile(dest, "rw");
            byte[] buf = new byte[65536];
            long done = 0;
            long lastTick = 0;
            long lastDone = 0;
            int lastPct = -1;
            int n;
            while ((n = in.read(buf)) > 0) {
                raf.write(buf, 0, n);
                done += n;
                long now = SystemClock.elapsedRealtime();
                if (total > 0) {
                    int pct = basePct + (int) (spanPct * done / total);
                    if (pct != lastPct && now - lastTick >= 80) {
                        lastPct = pct;
                        long elapsed = now - lastTick;
                        lastTick = now;
                        cb.onProgress(pct, stage, fmt(done) + " / " + fmt(total)
                                + speedBetween(lastDone, done, elapsed));
                    }
                } else if (now - lastTick >= 400) {
                    long elapsed = now - lastTick;
                    lastTick = now;
                    cb.onProgress(basePct, stage, "已下载 " + fmt(done) + speedBetween(lastDone, done, elapsed));
                }
                lastDone = done;
            }
            if (total > 0) cb.onProgress(basePct + spanPct, stage, fmt(done) + " / " + fmt(total));
            return done;
        } finally {
            if (raf != null) try { raf.close(); } catch (Exception ignored) { }
            if (in != null) try { in.close(); } catch (Exception ignored) { }
            c.disconnect();
        }
    }

    /** 区间下载速度：不足 0.5 秒不猜，避免数字乱跳。 */
    private static String speedBetween(long from, long to, long ms) {
        if (ms < 500) return "";
        long bps = (to - from) * 1000 / ms;
        if (bps <= 0) return "";
        if (bps >= 1024 * 1024) {
            return " · " + String.format(java.util.Locale.US, "%.1f MB/s", bps / 1048576.0);
        }
        return " · " + (bps / 1024) + " KB/s";
    }

    private static String fmt(long b) {
        if (b >= 1073741824L) return String.format(java.util.Locale.US, "%.1f GB", b / 1073741824.0);
        return String.format(java.util.Locale.US, "%.1f MB", b / 1048576.0);
    }

    private void merge(File vf, File af, File out, Progress cb) throws Exception {
        MediaExtractor vx = new MediaExtractor();
        MediaExtractor ax = null;
        MediaMuxer mux = null;
        long started = SystemClock.elapsedRealtime();
        try {
            vx.setDataSource(vf.getAbsolutePath());
            int vTrack = firstTrack(vx, "video/");
            if (vTrack < 0) throw new Exception("视频流解析失败");
            MediaFormat vFormat = vx.getTrackFormat(vTrack);

            int aTrackAll = -1;
            MediaFormat aFormat = null;
            if (af != null && af.exists()) {
                ax = new MediaExtractor();
                ax.setDataSource(af.getAbsolutePath());
                aTrackAll = firstTrack(ax, "audio/");
                if (aTrackAll >= 0) aFormat = ax.getTrackFormat(aTrackAll);
            }

            long vDur = vFormat.containsKey(MediaFormat.KEY_DURATION) ? vFormat.getLong(MediaFormat.KEY_DURATION) : 0;
            long aDur = aFormat != null && aFormat.containsKey(MediaFormat.KEY_DURATION)
                    ? aFormat.getLong(MediaFormat.KEY_DURATION) : 0;
            final long durUs = Math.max(vDur, aDur);

            mux = new MediaMuxer(out.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int vOut = mux.addTrack(vFormat);
            int aOut = aFormat != null ? mux.addTrack(aFormat) : -1;
            mux.start();

            vx.selectTrack(vTrack);
            if (ax != null && aTrackAll >= 0) ax.selectTrack(aTrackAll);

            // B站 DASH 的视频是 H.264 High，实测约 84% 是 B 帧：解码顺序的 PTS 会回退
            // （0, 0.16, 0.08, 0.04, 0.12…）。AOSP MPEG4Writer 遇到回退直接判文件损坏，
            // 所以必须给 MediaMuxer 单调递增的时间戳；但旧代码钳成「上一帧+1微秒」，
            // 把 B 帧全挤在 1 微秒里 → 播放周期性卡顿。
            // 正确做法：保持解码顺序不变（B 帧必须按解码顺序写，否则引用未来帧无法解码），
            // 只把时间戳换成「按真实 PTS 排序后的时间轴」——帧间隔正常、总时长不变、
            // A/V 时间轴对齐；没有 B 帧的流排序前后一致，不会有回归。
            long[] vPts = monotonicPts(collectPts(vf, "video/"));
            long[] aPts = (ax != null && aTrackAll >= 0)
                    ? monotonicPts(collectPts(af, "audio/")) : new long[0];
            if (aPts.length == 0) {
                try { ax.release(); } catch (Exception ignored) { }
                ax = null;
                aOut = -1;
            }

            cb.onProgress(88, "合并音视频", "0:00" + (durUs > 0 ? " / " + fmtDur(durUs / 1000000) : ""));

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            ByteBuffer buf = ByteBuffer.allocateDirect(2 * 1024 * 1024);

            int vIdx = 0, aIdx = 0;
            long lastVideoPts = -1, lastAudioPts = -1;
            int written = 0;

            while (vIdx < vPts.length || aIdx < aPts.length) {
                long vUs = vIdx < vPts.length ? vPts[vIdx] : Long.MAX_VALUE;
                long aUs = aIdx < aPts.length ? aPts[aIdx] : Long.MAX_VALUE;

                if (vUs <= aUs) {
                    buf.clear();
                    int sz = vx.readSampleData(buf, 0);
                    if (sz < 0) { vIdx = vPts.length; continue; }
                    info.offset = 0;
                    info.size = sz;
                    long pts = vPts[vIdx];
                    if (pts <= lastVideoPts) pts = lastVideoPts + 1; // 兜底：重复 PTS 也不能让 muxer 报错
                    lastVideoPts = pts;
                    info.presentationTimeUs = pts;
                    info.flags = (vx.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                            ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                    mux.writeSampleData(vOut, buf, info);
                    vIdx++;
                    vx.advance();
                } else {
                    buf.clear();
                    int sz = ax.readSampleData(buf, 0);
                    if (sz < 0) { aIdx = aPts.length; continue; }
                    info.offset = 0;
                    info.size = sz;
                    long pts = aPts[aIdx];
                    if (pts <= lastAudioPts) pts = lastAudioPts + 1;
                    lastAudioPts = pts;
                    info.presentationTimeUs = pts;
                    info.flags = 0;
                    mux.writeSampleData(aOut, buf, info);
                    aIdx++;
                    ax.advance();
                }
                written++;
                if (written % 60 == 0) {
                    long pos = Math.max(vIdx < vPts.length ? vPts[vIdx] : vPts[vPts.length - 1],
                            aIdx < aPts.length ? aPts[aIdx] : (aPts.length > 0 ? aPts[aPts.length - 1] : 0));
                    if (durUs > 0) {
                        int pct = 88 + (int) (9 * Math.min(pos, durUs) / durUs);
                        cb.onProgress(pct, "合并音视频", fmtDur(pos / 1000000) + " / " + fmtDur(durUs / 1000000) + eta(started, pos, durUs));
                    } else {
                        cb.onProgress(92, "合并音视频", "已写入 " + written + " 帧");
                    }
                }
            }
            cb.onProgress(96, "合并音视频", "收尾…");
        } finally {
            try { if (mux != null) { mux.stop(); mux.release(); } } catch (Exception ignored) { }
            try { vx.release(); } catch (Exception ignored) { }
            try { if (ax != null) ax.release(); } catch (Exception ignored) { }
        }
    }

    /**
     * 读一条轨道所有样本的 PTS（解码顺序）。
     * 缓冲必须够装下整个样本：AOSP 的 MediaExtractor.readSampleData 遇到缓冲不足会返回错误，
     * JNI 层抛的是「无消息的 IllegalArgumentException」——表现就是下载突然失败且看不到原因。
     */
    private long[] collectPts(File f, String mimePrefix) throws Exception {
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(f.getAbsolutePath());
            int track = firstTrack(ex, mimePrefix);
            if (track < 0) throw new Exception("找不到 " + mimePrefix + " 轨道");
            ex.selectTrack(track);
            List<Long> list = new ArrayList<Long>();
            ByteBuffer scratch = ByteBuffer.allocateDirect(2 * 1024 * 1024);
            while (true) {
                scratch.clear();
                if (ex.readSampleData(scratch, 0) < 0) break;
                long pts = ex.getSampleTime();
                list.add(pts < 0 ? 0L : pts);
                if (!ex.advance()) break;
            }
            long[] out = new long[list.size()];
            for (int i = 0; i < out.length; i++) out[i] = list.get(i);
            return out;
        } finally {
            ex.release();
        }
    }

    /**
     * 把解码顺序的 PTS 映射成单调递增的时间轴：排序后按原下标依次取用。
     * 样本本身仍按解码顺序写入（B 帧的参考关系不能打乱），只换时间戳。
     * 纯 JVM 可测，独立成方法便于回归验证。
     */
    static long[] monotonicPts(long[] decodeOrderPts) {
        long[] sorted = decodeOrderPts.clone();
        Arrays.sort(sorted);
        return sorted;
    }

    /** 按已用时间线性外推剩余时间；样本少时不猜。 */
    private static String eta(long startedMs, long posUs, long durUs) {
        long elapsed = SystemClock.elapsedRealtime() - startedMs;
        if (posUs <= 0 || elapsed < 700) return "";
        long remainSec = (long) ((double) elapsed * (durUs - posUs) / posUs / 1000.0);
        if (remainSec <= 0) return " · 即将完成";
        if (remainSec > 3600) remainSec = 3600;
        return " · 剩约 " + remainSec + " 秒";
    }

    private static String fmtDur(long sec) {
        long m = sec / 60, s2 = sec % 60;
        return m + (s2 < 10 ? ":0" : ":") + s2;
    }

    private int firstTrack(MediaExtractor ex, String prefix) {
        for (int i = 0; i < ex.getTrackCount(); i++) {
            MediaFormat f = ex.getTrackFormat(i);
            String mime = f.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith(prefix)) return i;
        }
        return -1;
    }

    /** 抖音这类单文件 mp4：直接下、直接存，不需要合并音轨。 */
    public static Uri runSingle(Context ctx, String url, String baseName, Progress cb) throws Exception {
        File dir = new File(ctx.getCacheDir(), "m4s");
        if (!dir.exists() && !dir.mkdirs()) throw new Exception("无法创建临时目录");
        cleanStaleTemp(dir);
        File f = new File(dir, "single-" + uniq() + ".mp4");
        try {
            long size = downloadTo(url, f, 2, 93, cb, "下载视频",
                    Engine.refererFor(url), Engine.uaFor(url));
            cb.onProgress(97, "写入下载目录", fmt(size) + " · 请稍候");
            Uri uri = save(ctx, f, baseName);
            cb.onProgress(100, "完成", fmt(size) + " · 已保存到「" + destLabel(ctx) + "」");
            return uri;
        } finally {
            f.delete();
        }
    }

    /** 用户选过文件夹就存那儿；返回 null 表示没选或写入失败，回退默认目录。 */
    private static Uri saveToTree(Context ctx, File src, String name, String mime) {
        String tree = Prefs.get(ctx).downloadTree();
        if (tree.isEmpty()) return null;
        Uri target = null;
        try {
            Uri treeUri = Uri.parse(tree);
            ContentResolver cr = ctx.getContentResolver();
            String docId = DocumentsContract.getTreeDocumentId(treeUri);
            Uri parent = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId);
            target = DocumentsContract.createDocument(cr, parent, mime, name);
            if (target == null) return null;
            OutputStream os = cr.openOutputStream(target);
            copy(src, os);
            return target;
        } catch (Exception e) {
            // 写入失败（磁盘满等）会留下一个空文档，删掉再回退默认目录
            if (target != null) {
                try {
                    DocumentsContract.deleteDocument(ctx.getContentResolver(), target);
                } catch (Exception ignored) {
                }
            }
            return null;
        }
    }

    static String destLabel(Context ctx) {
        String tree = Prefs.get(ctx).downloadTree();
        if (tree.isEmpty()) return "下载/BiliParser";
        try {
            String id = DocumentsContract.getTreeDocumentId(Uri.parse(tree));
            int colon = id.indexOf(':');
            String path = colon >= 0 ? id.substring(colon + 1) : id;
            return path.isEmpty() ? "所选文件夹" : path;
        } catch (Exception e) {
            return "所选文件夹";
        }
    }

    /**
     * 下载封面 / 图文原图，存进「下载/BiliParser」或用户选的目录。
     * 扩展名和 MIME 按文件头判（小红书图文常是 webp，不能一律写 .jpg）。
     */
    public static Uri saveImage(Context ctx, String url, String baseName) throws Exception {
        // 临时文件名带随机后缀：图文批量保存和封面下载可能前后脚跑，避免互相覆盖
        File tmp = new File(ctx.getCacheDir(), "img_" + System.nanoTime() + ".tmp");
        try {
            int code = fetchTo(url, tmp, true);
            if (code == 403 || code == 401) code = fetchTo(url, tmp, false);
            if (code != 200 && code != 206) throw new HttpStatusException(code, "图片下载失败（HTTP " + code + "）");

            String[] kind = sniffImage(tmp, url); // {扩展名, MIME}
            String name = safeName(baseName) + "." + kind[0];
            Uri custom = saveToTree(ctx, tmp, name, kind[1]);
            if (custom != null) return custom;
            return saveToDownloads(ctx, tmp, name, kind[1]);
        } finally {
            tmp.delete();
        }
    }

    /**
     * 保存图集背景音乐（快手图集/动图的 m4a）。
     * 存到「下载/BiliParser」，扩展名按文件头判（m4a / mp3 / ogg）。
     */
    public static Uri saveAudio(Context ctx, String url, String baseName) throws Exception {
        File tmp = new File(ctx.getCacheDir(), "aud_" + System.nanoTime() + ".tmp");
        try {
            int code = fetchTo(url, tmp, true);
            if (code == 403 || code == 401) code = fetchTo(url, tmp, false);
            if (code != 200 && code != 206) throw new HttpStatusException(code, "音频下载失败（HTTP " + code + "）");

            String[] kind = sniffAudio(tmp, url); // {扩展名, MIME}
            String name = safeName(baseName) + "." + kind[0];
            Uri custom = saveToTree(ctx, tmp, name, kind[1]);
            if (custom != null) return custom;
            return saveToDownloads(ctx, tmp, name, kind[1]);
        } finally {
            tmp.delete();
        }
    }

    /** 按文件头判音频格式，返回 {扩展名, MIME}。 */
    static String[] sniffAudio(File f, String url) {
        byte[] h = new byte[16];
        int n = 0;
        try {
            FileInputStream in = new FileInputStream(f);
            try {
                n = in.read(h);
            } finally {
                in.close();
            }
        } catch (Exception ignored) {
        }
        if (n >= 12 && h[4] == 'f' && h[5] == 't' && h[6] == 'y' && h[7] == 'p') {
            return new String[]{"m4a", "audio/mp4"};
        }
        if (n >= 3 && h[0] == 'I' && h[1] == 'D' && h[2] == '3') {
            return new String[]{"mp3", "audio/mpeg"};
        }
        if (n >= 2 && (h[0] & 0xFF) == 0xFF && (h[1] & 0xE0) == 0xE0) {
            return new String[]{"mp3", "audio/mpeg"};
        }
        if (n >= 4 && h[0] == 'O' && h[1] == 'g' && h[2] == 'g' && h[3] == 'S') {
            return new String[]{"ogg", "audio/ogg"};
        }
        if (n >= 4 && h[0] == 'R' && h[1] == 'I' && h[2] == 'F' && h[3] == 'F') {
            return new String[]{"wav", "audio/wav"};
        }
        String u = url == null ? "" : url.toLowerCase(java.util.Locale.US);
        int q = u.indexOf('?');
        if (q >= 0) u = u.substring(0, q);
        if (u.endsWith(".mp3")) return new String[]{"mp3", "audio/mpeg"};
        if (u.endsWith(".ogg")) return new String[]{"ogg", "audio/ogg"};
        if (u.endsWith(".wav")) return new String[]{"wav", "audio/wav"};
        return new String[]{"m4a", "audio/mp4"};
    }

    /**
     * 按文件头判图片真实格式，返回 {扩展名, MIME}。
     * 判不出来时看 URL 后缀，最后退回 jpg（保证相册能打开）。
     */
    static String[] sniffImage(File f, String url) {
        byte[] h = new byte[16];
        int n = 0;
        try {
            FileInputStream in = new FileInputStream(f);
            try {
                n = in.read(h);
            } finally {
                in.close();
            }
        } catch (Exception ignored) {
        }
        if (n >= 3 && (h[0] & 0xFF) == 0xFF && (h[1] & 0xFF) == 0xD8 && (h[2] & 0xFF) == 0xFF) {
            return new String[]{"jpg", "image/jpeg"};
        }
        if (n >= 4 && (h[0] & 0xFF) == 0x89 && h[1] == 'P' && h[2] == 'N' && h[3] == 'G') {
            return new String[]{"png", "image/png"};
        }
        if (n >= 4 && h[0] == 'G' && h[1] == 'I' && h[2] == 'F' && h[3] == '8') {
            return new String[]{"gif", "image/gif"};
        }
        if (n >= 12 && h[0] == 'R' && h[1] == 'I' && h[2] == 'F' && h[3] == 'F'
                && h[8] == 'W' && h[9] == 'E' && h[10] == 'B' && h[11] == 'P') {
            return new String[]{"webp", "image/webp"};
        }
        if (n >= 12 && h[4] == 'f' && h[5] == 't' && h[6] == 'y' && h[7] == 'p') {
            String brand = new String(h, 8, 4); // ASCII 品牌码，平台默认字符集足够
            if (brand.startsWith("avi")) return new String[]{"avif", "image/avif"};
            if (brand.startsWith("hei") || brand.startsWith("hev")
                    || brand.startsWith("mif1") || brand.startsWith("msf1")) {
                return new String[]{"heic", "image/heic"};
            }
        }
        if (n >= 2 && h[0] == 'B' && h[1] == 'M') {
            return new String[]{"bmp", "image/bmp"};
        }
        // 文件头不认识：按 URL 后缀兜底（接口有时候直接给带后缀的原图地址）
        String u = url == null ? "" : url.toLowerCase(java.util.Locale.US);
        int q = u.indexOf('?');
        if (q >= 0) u = u.substring(0, q);
        if (u.endsWith(".png")) return new String[]{"png", "image/png"};
        if (u.endsWith(".webp")) return new String[]{"webp", "image/webp"};
        if (u.endsWith(".gif")) return new String[]{"gif", "image/gif"};
        if (u.endsWith(".jpeg") || u.endsWith(".jpg")) return new String[]{"jpg", "image/jpeg"};
        return new String[]{"jpg", "image/jpeg"};
    }

    private static int fetchTo(String url, File dest, boolean withReferer) throws Exception {
        url = Provider.https(url); // 同上：http 在 targetSdk 34 会被拦截
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            c.setRequestProperty("User-Agent", Engine.uaFor(url));
            String ref = withReferer ? Engine.refererFor(url) : null;
            if (ref != null) c.setRequestProperty("Referer", ref);
            c.setInstanceFollowRedirects(true);
            int code = c.getResponseCode();
            if (code != 200 && code != 206) return code;
            // try-with-resources：read/write 抛异常时两个句柄也会关闭，
            // 否则网络抖动/磁盘满会泄漏 fd（批量保存图片时多次失败会耗尽 fd）。
            try (InputStream in = c.getInputStream();
                 FileOutputStream fos = new FileOutputStream(dest)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) fos.write(buf, 0, n);
            }
            return code;
        } finally {
            c.disconnect();
        }
    }

    private static Uri save(Context ctx, File src, String baseName) throws Exception {
        String name = safeName(baseName) + ".mp4";
        Uri custom = saveToTree(ctx, src, name, "video/mp4");
        if (custom != null) return custom;
        return saveToDownloads(ctx, src, name, "video/mp4");
    }

    /**
     * 把临时文件写进 MediaStore.Downloads（API 29+）。失败时删除 pending 条目，避免不可见的孤儿占空间。
     * 调用方应先尝试 saveToTree（自定义目录），失败/未选才走这里。
     */
    private static Uri saveToDownloads(Context ctx, File src, String name, String mime) throws Exception {
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Downloads.DISPLAY_NAME, name);
            cv.put(MediaStore.Downloads.MIME_TYPE, mime);
            cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/BiliParser");
            cv.put(MediaStore.Downloads.IS_PENDING, 1);
            ContentResolver cr = ctx.getContentResolver();
            Uri uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
            if (uri == null) throw new Exception("无法写入下载目录");
            try {
                OutputStream os = cr.openOutputStream(uri);
                copy(src, os);
            } catch (Exception e) {
                try { cr.delete(uri, null, null); } catch (Exception ignored) { }
                throw e;
            }
            cv.clear();
            cv.put(MediaStore.Downloads.IS_PENDING, 0);
            int updated = cr.update(uri, cv, null, null);
            if (updated <= 0) {
                // 复位失败（行被外部删/provider 异常）→ 文件停在 pending=1，
                // 用户「下载完成」但 Downloads 里看不到。删掉条目并报错，别留孤儿。
                try { cr.delete(uri, null, null); } catch (Exception ignored) { }
                throw new Exception("写入下载目录失败（无法完成文件）");
            }
            return uri;
        }
        File dir = new File(ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "BiliParser");
        if (dir == null || (!dir.exists() && !dir.mkdirs())) throw new Exception("无法创建下载目录");
        File dst = new File(dir, name);
        FileOutputStream fos = new FileOutputStream(dst);
        copy(src, fos);
        return Uri.fromFile(dst);
    }

    private static void copy(File src, OutputStream os) throws Exception {
        // in 构造也可能失败；全部纳入 finally，避免异常路径上句柄泄漏
        FileInputStream in = null;
        try {
            in = new FileInputStream(src);
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
        } finally {
            if (in != null) try { in.close(); } catch (Exception ignored) { }
            try { os.close(); } catch (Exception ignored) { }
        }
    }

    private static String safeName(String s) {
        String t = s == null ? "" : s;
        t = t.replaceAll("[\\\\/:*?\"<>|\\r\\n]", "_");
        t = t.trim();
        // 前导点会生成隐藏文件，纯 "." / ".." 还会被 SAF 当特殊名拒掉
        t = t.replaceAll("^[.]+", "");
        if (t.length() > 80) t = t.substring(0, 80);
        t = t.trim();
        // 清洗完可能是空串（原名全是非法字符/点/空白）→ 兜底，免得生成 ".mp4" 这种隐藏文件
        return t.isEmpty() ? "bilibili" : t;
    }
}
