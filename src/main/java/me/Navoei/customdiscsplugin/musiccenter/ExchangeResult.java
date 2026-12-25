package me.Navoei.customdiscsplugin.musiccenter;

/**
 * Result of an exchange or lifecycle operation.
 */
public record ExchangeResult(ExchangeStatus status, JournalEntry operation, String message) {

    public boolean isSuccess() {
        return status == ExchangeStatus.OK;
    }
}
