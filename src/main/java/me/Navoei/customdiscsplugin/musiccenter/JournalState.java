package me.Navoei.customdiscsplugin.musiccenter;

public enum JournalState {
    PREPARED,
    COMMITTED,
    DISPUTED,
    CONFIRMED,
    ABORTED;

    public static JournalState fromDatabase(String value) {
        return JournalState.valueOf(value);
    }
}
