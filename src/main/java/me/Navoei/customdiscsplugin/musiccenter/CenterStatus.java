package me.Navoei.customdiscsplugin.musiccenter;

public enum CenterStatus {
    ACTIVE,
    DETACHED;

    public static CenterStatus fromDatabase(String value) {
        return CenterStatus.valueOf(value);
    }
}
