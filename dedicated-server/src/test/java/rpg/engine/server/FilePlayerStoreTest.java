package rpg.engine.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class FilePlayerStoreTest {

    @Test
    void savesAndReloadsUnicodeKeysAcrossRepeatedWrites(@TempDir Path tmp) {
        FilePlayerStore store = new FilePlayerStore(tmp.resolve("players"));
        assertNull(store.load("герой"));

        String first = "{\"hp\":100,\"name\":\"Герой\",\"region\":\"default\"}";
        String second = "{\"hp\":85,\"name\":\"Герой\",\"region\":\"forest\"}";

        store.save("герой", first);
        assertEquals(first, store.load("герой"));

        // Overwrite existing file cleanly (verifies Windows NTFS REPLACE_EXISTING path).
        store.save("герой", second);
        assertEquals(second, store.load("герой"));
    }
}
