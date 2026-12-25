package me.Navoei.customdiscsplugin.musiccenter;

/**
 * Logical rejection of an exchange operation, not a storage failure.
 */
public class ExchangeRejectedException extends RuntimeException {

    private final ExchangeStatus status;

    public ExchangeRejectedException(ExchangeStatus status, String message) {
        super(message);
        this.status = status;
    }

    public ExchangeStatus status() {
        return status;
    }
}
