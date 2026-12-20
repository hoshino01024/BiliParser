package app.biliparse.model;

/** 播放流：DASH 时音频轨单独给，单文件时只有 videoUrl。 */
public final class Stream {
    public String videoUrl;
    public String audioUrl;
}
