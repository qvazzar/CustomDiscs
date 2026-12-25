package me.Navoei.customdiscsplugin.language;

import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;

import java.util.HashMap;
import java.util.Map;

public enum Lang {
    PREFIX("prefix", "&8[&6CustomDiscs&8]&r"),
    INVALID_FILENAME("invalid-filename", "&cThis is an invalid filename!"),
    INVALID_FORMAT("invalid-format", "&cFile must be in wav, flac, or mp3 format!"),
    FILE_NOT_FOUND("file-not-found", "&cFile not found!"),
    NOT_HOLDING_CORRECT_ITEM("not-holding-correct-item", "&cYou must either hold a disc, goat horn or player head in your main hand."),
    CREATE_FILENAME("create-filename", "&7Your filename is: &a\"%filename%\"."),
    CREATE_CUSTOM_NAME("create-custom-name", "&7Your custom name is: &a\"%custom_name%\"."),
    DOWNLOADING_FILE("downloading-file", "&7Downloading file..."),
    FILE_TOO_LARGE("file-too-large", "&cThe file is larger than %max_download_size%MB."),
    SUCCESSFUL_DOWNLOAD("successful-download", "&aFile successfully downloaded to &7%file_path%&a."),
    CREATE_DISC("create-disc", "&aCreate a disc by doing &7/cd create %filename% \"Custom Lore\"&a."),
    DOWNLOAD_ERROR("download-error", "&cAn error has occurred while downloading."),
    NOW_PLAYING("now-playing","&6Now playing: %song_name%"),
    DISC_CONVERTED("disc-converted", "&aConverted disc to new format! &fThis is due to changes in newer Minecraft versions which introduced &7ToolTipDisplay&f."),
    INVALID_RANGE("invalid-range","&cYou need to chose a range between 1 and %range_value%"),
    CREATE_CUSTOM_RANGE("create-custom-range", "&7Your range is set to: &a\"%custom_range%\"."),
    NOT_HOLDING_CUSTOM_GOAT_HORN("not-holding-custom-goathorn", "&cYou must hold a custom goat horn in your main hand."),
    INVALID_COOLDOWN("invalid-cooldown","&cYou need to chose a cooldown between 1 and %cooldown_value% (in ticks)."),
    CREATE_CUSTOM_GOAT_COOLDOWN("create-custom-goat-cooldown", "&7Your goat horn cooldown is set to: &a\"%custom_goat_cooldown%\" ticks."),
    CUSTOM_MUSIC_DISABLED("custom-music-disabled", "&7Custom music discs are disabled in the configuration."),
    CUSTOM_HEAD_DISABLED("custom-head-disabled", "&7Custom player heads are disabled in the configuration."),
    CUSTOM_HORN_DISABLED("custom-horn-disabled", "&7Custom goat horns are disabled in the configuration."),
    INVALID_PROTOCOL("invalid-protocol", "&cOnly HTTP:// and HTTPS:// URL are allowed."),
    INVALID_FILENAME_LENGTH("invalid-filename-length", "&cThe maximum file name is restricted to %filename_length_value% characters."),
    FILEBIN_NO_AUDIO("filebin-no-audio", "&cNo supported audio file (wav/mp3/flac) found in this Filebin bin."),
    FILEBIN_API_ERROR("filebin-api-error", "&cFailed to access Filebin API. The bin may not exist or is unavailable."),
    FILE_ALREADY_EXISTS("file-already-exists", "&eA file named &7%filename%&e already exists, saving as &7%new_filename%&e instead."),
    SUBDIRECTORY_NOT_ALLOWED("subdirectory-not-allowed", "&cSubdirectories are not allowed in musicdata."),
    SUBDIRECTORY_DEPTH_EXCEEDED("subdirectory-depth-exceeded", "&cOnly one level of subdirectory is allowed in musicdata."),
    REVERT_SUCCESS("revert-success", "&aItem successfully reverted."),
    REVERT_NOT_CUSTOM("revert-not-custom", "&cThe item in your hand is not a custom disc, horn or head."),
    RELOAD_SUCCESS("reload-success", "&aConfiguration reloaded successfully."),
    UPDATE_AVAILABLE("update-available", "&eA new version of CustomDiscs is available: &6%latest_version% &7(current: %current_version%)"),
    SET_MODEL_SUCCESS("set-model-success", "&aCustom Model Data successfully applied."),
    REVERT_MODEL_SUCCESS("revert-model-success", "&aCustom Model Data successfully removed."),
    REVERT_MODEL_NOT_SET("revert-model-not-set", "&cThis item has no Custom Model Data set."),
    CUSTOM_MODEL_DATA_DISABLED("custom-model-data-disabled", "&7Custom Model Data feature is disabled in the configuration."),
    SET_MODEL_INVALID("set-model-invalid", "&cUnknown model name. Use a name or a valid value from models.yml."),
    MODEL_SELECTOR_EMPTY("model-selector-empty", "&cNo models are configured in models.yml for this item type."),
    MODEL_SELECTOR_TITLE("model-selector-title", "&8Custom Model Data"),
    MODEL_SELECTOR_PREVIOUS("model-selector-previous", "< Previous"),
    MODEL_SELECTOR_NEXT("model-selector-next", "Next >"),
    MUSIC_CENTER_FILE_UNAVAILABLE("music-center-file-unavailable", "&cCannot play %song_name%: the music file is missing or damaged."),
    MUSIC_CENTER_UNSUPPORTED_DISC("music-center-unsupported-disc", "&cCannot play %song_name%: this disc has no playable music."),
    MUSIC_CENTER_VANILLA_UNAVAILABLE("music-center-vanilla-unavailable", "&cCannot play %song_name%: this song is not available on the server."),
    MUSIC_CENTER_TITLE("music-center-title", "&8Music center"),
    MUSIC_CENTER_ACCESS_DENIED("music-center-access-denied", "&cYou do not have access to this music center."),
    MUSIC_CENTER_NOT_READY("music-center-not-ready", "&cThe music center is not ready yet."),
    MUSIC_CENTER_STALE("music-center-stale", "&eThe music center state changed. The menu was refreshed."),
    MUSIC_CENTER_BUSY("music-center-busy", "&eAn action is already in progress."),
    MUSIC_CENTER_PLAYER_INVENTORY_FULL("music-center-player-inventory-full", "&cYour inventory is full."),
    MUSIC_CENTER_LIBRARY_FULL("music-center-library-full", "&cThe music center library is full."),
    MUSIC_CENTER_SLOT_OCCUPIED("music-center-slot-occupied", "&cThat slot is occupied or reserved."),
    MUSIC_CENTER_DISC_NOT_FOUND("music-center-disc-not-found", "&cThat disc is no longer there."),
    MUSIC_CENTER_INVALID_ACTION("music-center-invalid-action", "&cThis action cannot be completed."),
    MUSIC_CENTER_ITEM_BLOCKED("music-center-item-blocked", "&cThis disc is blocked and requires administrator review."),
    MUSIC_CENTER_ACTION_FAILED("music-center-action-failed", "&cThe action failed. Try again later."),
    MUSIC_CENTER_TARGET_OCCUPIED("music-center-target-occupied", "&cChoose an empty slot."),
    MUSIC_CENTER_NOT_A_DISC("music-center-not-a-disc", "&cOnly a single music disc can be stored."),
    MUSIC_CENTER_UNKNOWN_TRACK("music-center-unknown-track", "Unknown track"),
    MUSIC_CENTER_TRACK_NONE("music-center-track-none", "&7No track selected"),
    MUSIC_CENTER_INFO_TRACK_NAME("music-center-info-track-name", "&6Current track"),
    MUSIC_CENTER_INFO_TRACK_TITLE("music-center-info-track-title", "&f%title%"),
    MUSIC_CENTER_INFO_TRACK_META("music-center-info-track-meta", "&7Slot: &f%slot% &7- Queue: &f%position%&7/&f%total%"),
    MUSIC_CENTER_INFO_STATE_NAME("music-center-info-state-name", "&ePlayback state"),
    MUSIC_CENTER_STATE_PLAYING("music-center-state-playing", "&aPlaying"),
    MUSIC_CENTER_STATE_STOPPED("music-center-state-stopped", "&cStopped"),
    MUSIC_CENTER_INFO_QUEUE_NAME("music-center-info-queue-name", "&eQueue"),
    MUSIC_CENTER_INFO_QUEUE_LORE("music-center-info-queue-lore", "&7Position: &f%position%&7/&f%total%"),
    MUSIC_CENTER_INFO_SHUFFLE_NAME("music-center-info-shuffle-name", "&eShuffle"),
    MUSIC_CENTER_INFO_REPEAT_NAME("music-center-info-repeat-name", "&eRepeat"),
    MUSIC_CENTER_MODE_ENABLED("music-center-mode-enabled", "&aEnabled"),
    MUSIC_CENTER_MODE_DISABLED("music-center-mode-disabled", "&cDisabled"),
    MUSIC_CENTER_REPEAT_OFF("music-center-repeat-off", "&cOff"),
    MUSIC_CENTER_REPEAT_QUEUE("music-center-repeat-queue", "&eQueue"),
    MUSIC_CENTER_REPEAT_ONE("music-center-repeat-one", "&eOne track"),
    MUSIC_CENTER_HINT_MOVE_NAME("music-center-hint-move-name", "&eMove a disc"),
    MUSIC_CENTER_HINT_MOVE_LORE("music-center-hint-move-lore", "&7Left-click a disc to select the source, then left-click the destination to move or swap it."),
    MUSIC_CENTER_HINT_MOVE_SELECTED_LIBRARY("music-center-hint-move-selected-library", "&aSelected slot %slot%: &f%title%"),
    MUSIC_CENTER_HINT_MOVE_SELECTED_PLAYER("music-center-hint-move-selected-player", "&aSelected inventory slot %slot%"),
    MUSIC_CENTER_HINT_MOVE_NONE("music-center-hint-move-none", "&7No source selected"),
    MUSIC_CENTER_HINT_SHIFT_NAME("music-center-hint-shift-name", "&eQuick transfer"),
    MUSIC_CENTER_HINT_SHIFT_LORE("music-center-hint-shift-lore", "&7Shift+left-click moves a disc between the center and your inventory."),
    MUSIC_CENTER_HINT_PLAY_NAME("music-center-hint-play-name", "&ePlay a disc"),
    MUSIC_CENTER_HINT_PLAY_LORE("music-center-hint-play-lore", "&7Right-click a disc with an empty cursor to start it."),
    MUSIC_CENTER_INFO_CENTER_NAME("music-center-info-center-name", "&eMusic center"),
    MUSIC_CENTER_INFO_CENTER_LORE("music-center-info-center-lore", "&7World: &f%world% &7Position: &f%x%&7, &f%y%&7, &f%z%"),
    MUSIC_CENTER_FILLER_NAME("music-center-filler-name", "&8"),
    MUSIC_CENTER_CONTROL_PREVIOUS_NAME("music-center-control-previous-name", "&ePrevious"),
    MUSIC_CENTER_CONTROL_PREVIOUS_LORE("music-center-control-previous-lore", "&7Go back in playback history."),
    MUSIC_CENTER_CONTROL_NEXT_NAME("music-center-control-next-name", "&eNext"),
    MUSIC_CENTER_CONTROL_NEXT_LORE("music-center-control-next-lore", "&7Play the next disc in the queue."),
    MUSIC_CENTER_CONTROL_START_NAME("music-center-control-start-name", "&aStart"),
    MUSIC_CENTER_CONTROL_START_LORE("music-center-control-start-lore", "&7Start playback from the selected disc."),
    MUSIC_CENTER_CONTROL_STOP_NAME("music-center-control-stop-name", "&cStop"),
    MUSIC_CENTER_CONTROL_STOP_LORE("music-center-control-stop-lore", "&7Stop playback without switching the disc."),
    MUSIC_CENTER_CONTROL_SHUFFLE_NAME("music-center-control-shuffle-name", "&eShuffle: %state%"),
    MUSIC_CENTER_CONTROL_SHUFFLE_LORE("music-center-control-shuffle-lore", "&7Toggle shuffle playback."),
    MUSIC_CENTER_CONTROL_REPEAT_NAME("music-center-control-repeat-name", "&eRepeat: %state%"),
    MUSIC_CENTER_CONTROL_REPEAT_LORE("music-center-control-repeat-lore", "&7Change the repeat mode."),
    MUSIC_CENTER_ITEM_CURRENT_MARK("music-center-item-current-mark", "&6Now playing"),
    MUSIC_CENTER_ITEM_SOURCE_MARK("music-center-item-source-mark", "&aSelected as source");

    private final String path;
    private final String def;
    private static Map<String, YamlConfiguration> langConfigs = new HashMap<>();
    private static String defaultLang = "en";

    Lang(String path, String start) {
        this.path = path;
        this.def = start;
    }

    public static void setLangs(Map<String, YamlConfiguration> langs, String defaultLang) {
        langConfigs = langs;
        Lang.defaultLang = defaultLang;
    }

    private String getString(String langCode) {
        YamlConfiguration langConfig = langConfigs.get(langCode);
        if (langConfig == null) langConfig = langConfigs.get(defaultLang);
        String message = langConfig != null ? langConfig.getString(this.path, this.def) : this.def;
        return (this == PREFIX) ? message + " " : message;
    }

    /** Returns the message in the server default language. Used for console output. */
    @Override
    public String toString() {
        return getString(defaultLang);
    }

    /** Returns the message in the player's client language, falling back to the server default. */
    public String forPlayer(Player player) {
        return getString(player.locale().getLanguage());
    }

    /** Returns the message in the sender's language (player locale if player, server default if console). */
    public String forSender(CommandSender sender) {
        if (sender instanceof Player player) return forPlayer(player);
        return toString();
    }

    /**
     * Get the default value of the path.
     * @return The default value of the path.
     */
    public String getDefault() {
        return this.def;
    }

    /**
     * Get the path to the string.
     * @return The path to the string.
     */
    public String getPath() {
        return this.path;
    }

}
