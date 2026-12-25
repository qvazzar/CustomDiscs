package me.Navoei.customdiscsplugin.musiccenter;

import java.util.Objects;

/**
 * Result of resolving a stored disc item into a playable track.
 */
public sealed interface TrackResolution permits TrackResolution.Playable, TrackResolution.Unavailable {

    record Playable(CenterTrack track) implements TrackResolution {
        public Playable {
            Objects.requireNonNull(track, "track");
        }
    }

    record Unavailable(CenterTrackProblem problem, String title, String detail) implements TrackResolution {
        public Unavailable {
            Objects.requireNonNull(problem, "problem");
            title = title == null || title.isBlank() ? "Unknown" : title;
            detail = detail == null ? "" : detail;
        }
    }
}
