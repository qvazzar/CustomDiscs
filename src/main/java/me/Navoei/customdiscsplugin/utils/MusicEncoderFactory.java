package me.Navoei.customdiscsplugin.utils;

import me.Navoei.customdiscsplugin.CustomDiscs;

import de.maxhenkel.voicechat.api.VoicechatApi;
import de.maxhenkel.voicechat.api.opus.MusicEncoderSettings;
import de.maxhenkel.voicechat.api.opus.OpusEncoder;
import de.maxhenkel.voicechat.api.opus.OpusEncoderMode;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Creates the opus encoder used for music playback.
 * <p>
 * The music encoder classes and methods only exist in Simple Voice Chat builds that support them, so all references
 * are kept in this class: a regular build then fails inside the factory method instead of when the caller is loaded.
 */
public final class MusicEncoderFactory {

    private static final AtomicBoolean FALLBACK_WARNING_LOGGED = new AtomicBoolean(false);

    private MusicEncoderFactory() {
    }

    /**
     * Creates a music encoder with the given settings.
     *
     * @param api the voice chat API
     * @param bitrate the bitrate in bits per second, or -1 to let the encoder choose
     * @param complexity the encoder complexity
     * @param vbr if variable bitrate should be used
     * @param fec if inband forward error correction should be used
     * @return the created encoder; the default AUDIO encoder if the server does not support music encoders
     */
    public static OpusEncoder create(VoicechatApi api, int bitrate, int complexity, boolean vbr, boolean fec) {
        try {
            return api.createMusicEncoder(new MusicEncoderSettings(bitrate, complexity, vbr, fec));
        } catch (UnsupportedOperationException | LinkageError e) {
            Logger pluginLogger = CustomDiscs.getInstance().getLogger();
            if (FALLBACK_WARNING_LOGGED.compareAndSet(false, true)) {
                pluginLogger.warning("Simple Voice Chat does not support music encoders, falling back to the default AUDIO encoder. Encoder settings from config.yml are ignored.");
                if (CustomDiscs.isDebugMode()) {
                    pluginLogger.log(Level.WARNING, "Music encoder creation failed: ", e);
                }
            }
            return api.createEncoder(OpusEncoderMode.AUDIO);
        }
    }
}
