package me.Navoei.customdiscsplugin.musiccenter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

/**
 * Resolves the real path of a music file and verifies that it stays inside the allowed musicdata directory.
 * <p>
 * The normalized path check done before playback is not enough for symlinks: a link inside musicdata can point to a
 * file outside of it. This guard is called on the file reading thread right before opening the stream.
 */
public final class MusicdataFileGuard {

    private MusicdataFileGuard() {
    }

    /**
     * Resolves the real path of the requested file and checks it is a regular file inside the allowed root.
     *
     * @param allowedRoot musicdata directory
     * @param requested normalized candidate file inside the directory
     * @return real path of the file
     * @throws IOException if the path does not exist, is not a regular file or escapes the allowed root
     */
    public static Path resolveContained(Path allowedRoot, Path requested) throws IOException {
        Objects.requireNonNull(allowedRoot, "allowedRoot");
        Objects.requireNonNull(requested, "requested");
        Path realRoot = allowedRoot.toRealPath();
        Path realFile = requested.toRealPath();
        if (!realFile.startsWith(realRoot)) {
            throw new IOException("Music file resolves outside musicdata: " + requested.getFileName());
        }
        if (!Files.isRegularFile(realFile)) {
            throw new IOException("Music path is not a regular file: " + requested.getFileName());
        }
        return realFile;
    }
}
