package app.biliparse;

/** 内置解析层版本号，由 build.sh 从 core-version.txt 生成，热更内核版本更高时优先用内核。 */
public final class CoreVersion {
    public static final int CORE = 10;

    private CoreVersion() {
    }
}
