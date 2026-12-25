package me.Navoei.customdiscsplugin.musiccenter;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Published snapshot of a loaded music center. Content changes are allowed only in {@link CenterLoadState#READY}.
 */
public record CenterSession(
        CenterPosition position,
        CenterRecord center,
        List<DiscRecord> discs,
        CenterLoadState state,
        String error
) {

    public CenterSession {
        Objects.requireNonNull(position, "position");
        Objects.requireNonNull(state, "state");
        discs = List.copyOf(Objects.requireNonNull(discs, "discs"));
    }

    public boolean isReady() {
        return state == CenterLoadState.READY && center != null;
    }

    public boolean isMutable() {
        return isReady() && center.status() == CenterStatus.ACTIVE;
    }

    public Optional<DiscRecord> discAt(int slot) {
        for (DiscRecord disc : discs) {
            if (disc.slot() == slot) {
                return Optional.of(disc);
            }
        }
        return Optional.empty();
    }

    public Optional<DiscRecord> discById(UUID discId) {
        for (DiscRecord disc : discs) {
            if (disc.id().equals(discId)) {
                return Optional.of(disc);
            }
        }
        return Optional.empty();
    }
}
