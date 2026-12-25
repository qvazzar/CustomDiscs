package me.Navoei.customdiscsplugin.musiccenter;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class MusicdataFileGuardTest {

    @TempDir
    Path tempDir;

    @Test
    void resolveContained_regularFileInside_returnsRealPath() throws IOException {
        Path root = Files.createDirectories(tempDir.resolve("musicdata"));
        Path file = root.resolve("song.wav");
        Files.writeString(file, "audio");

        assertEquals(file.toRealPath(), MusicdataFileGuard.resolveContained(root, file));
    }

    @Test
    void resolveContained_missingFile_throws() throws IOException {
        Path root = Files.createDirectories(tempDir.resolve("musicdata"));
        Path missing = root.resolve("missing.wav");

        assertThrows(IOException.class, () -> MusicdataFileGuard.resolveContained(root, missing));
    }

    @Test
    void resolveContained_symlinkOutsideRoot_rejected() throws IOException {
        Path root = Files.createDirectories(tempDir.resolve("musicdata"));
        Path outside = tempDir.resolve("outside.wav");
        Files.writeString(outside, "outside");
        Path link = root.resolve("link.wav");
        try {
            Files.createSymbolicLink(link, outside);
        } catch (UnsupportedOperationException | IOException e) {
            Assumptions.assumeTrue(false, "Symbolic links are not supported in this environment: " + e);
            return;
        }

        assertThrows(IOException.class, () -> MusicdataFileGuard.resolveContained(root, link));
    }
}
