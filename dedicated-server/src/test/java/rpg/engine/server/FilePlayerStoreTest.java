package rpg.engine.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class FilePlayerStoreTest {

    @Test
    void savesAndReloadsUnicodeKeysAcrossRepeatedWrites(@TempDir Path tmp) throws Exception {
        FilePlayerStore store = new FilePlayerStore(tmp.resolve("players"));
        assertNull(store.load("герой"));

        String first = "{\"hp\":100,\"name\":\"Герой\",\"region\":\"default\"}";
        String second = "{\"hp\":85,\"name\":\"Герой\",\"region\":\"forest\"}";

        store.save("герой", first);
        assertEquals(first, store.load("герой"));

        // Overwrite existing file cleanly (verifies Windows NTFS REPLACE_EXISTING path)
        // and leaves no stray .tmp files behind.
        store.save("герой", second);
        assertEquals(second, store.load("герой"));

        try (var files = Files.list(tmp.resolve("players"))) {
            assertTrue(files.noneMatch(p -> p.getFileName().toString().endsWith(".tmp")),
                    "temporary save file should not remain after atomic move");
        }
    }

    @Test
    void serverConfigDoesNotWarnWhenRegionsDirectoryHasMaps(@TempDir Path tmp) throws Exception {
        Path regionsDir = tmp.resolve("host").resolve("regions");
        Files.createDirectories(regionsDir);
        Files.writeString(regionsDir.resolve("default.rmap"), "placeholder");

        List<String> warnings = new ArrayList<>();
        ServerConfig.resolve(tmp, 27800, 20, warnings::add);
        assertTrue(warnings.isEmpty(), "expected no warning when host/regions has maps, got: " + warnings);
    }
}
