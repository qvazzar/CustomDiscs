package me.Navoei.customdiscsplugin.musiccenter;

public enum RepeatMode {
    OFF(0),
    QUEUE(1),
    ONE(2);

    private final int code;

    RepeatMode(int code) {
        this.code = code;
    }

    public int code() {
        return code;
    }

    public static RepeatMode fromDatabase(String value) {
        return RepeatMode.valueOf(value);
    }
}
