package me.Navoei.customdiscsplugin.musiccenter;

import java.nio.file.Path;
import java.util.Objects;

/**
 * Resolved playback source of a music center disc. Contains no Bukkit types.
 */
public sealed interface CenterTrack permits CenterTrack.CustomTrack, CenterTrack.VanillaTrack {

    String title();

    long durationTicks();

    float range();

    record CustomTrack(Path file, String title, float range) implements CenterTrack {
        public CustomTrack {
            Objects.requireNonNull(file, "file");
            Objects.requireNonNull(title, "title");
        }

        @Override
        public long durationTicks() {
            return -1L;
        }
    }

    record VanillaTrack(int songRegistryId, long durationTicks, String title, float range) implements CenterTrack {
        public VanillaTrack {
            Objects.requireNonNull(title, "title");
        }
    }
}
