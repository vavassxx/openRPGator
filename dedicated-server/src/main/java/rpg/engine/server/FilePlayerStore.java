package rpg.engine.server;

import rpg.engine.script.PlayerStore;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;

/** Simple atomic per-user JSON files. User names are encoded as SHA-256 file names. */
public final class FilePlayerStore implements PlayerStore {
    private final Path dir;
    public FilePlayerStore(Path dir) { this.dir = dir; try { Files.createDirectories(dir); } catch (IOException e) { throw new UncheckedIOException(e); } }
    private Path file(String key) {
        try { var md=java.security.MessageDigest.getInstance("SHA-256"); byte[] d=md.digest(key.getBytes(StandardCharsets.UTF_8)); StringBuilder b=new StringBuilder(); for(byte x:d)b.append(String.format("%02x",x)); return dir.resolve(b+".json"); }
        catch(Exception e){ throw new IllegalStateException(e); }
    }
    @Override public synchronized String load(String key) {
        try { Path p=file(key); if(!Files.isRegularFile(p)) return null; try (InputStream in = Files.newInputStream(p)) { return new String(in.readAllBytes(), StandardCharsets.UTF_8); } }
        catch(IOException e){ System.err.println("[save] load failed: "+e.getMessage()); return null; }
    }
    private static final int MOVE_ATTEMPTS = 4;
    private static final long MOVE_RETRY_MS = 25;

    @Override public synchronized void save(String key, String json) {
        Path p = file(key);
        Path tmp = dir.resolve(p.getFileName() + ".tmp");
        try {
            Files.writeString(tmp, json, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            moveWithRetry(tmp, p);
        } catch (IOException e) {
            try { Files.deleteIfExists(tmp); } catch (IOException ignored) { }
            System.err.println("[save] write failed: " + e.getMessage());
        }
    }

    private static void moveWithRetry(Path tmp, Path target) throws IOException {
        IOException last = null;
        for (int attempt = 0; attempt < MOVE_ATTEMPTS; attempt++) {
            try {
                try {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                }
                return;
            } catch (AccessDeniedException e) {
                // On Windows NTFS, antivirus/indexer hooks can briefly hold a handle on the new .tmp or target file.
                last = e;
                try { Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING); return; }
                catch (AccessDeniedException retryErr) { last = retryErr; }
                if (attempt + 1 < MOVE_ATTEMPTS) {
                    try { Thread.sleep(MOVE_RETRY_MS); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); throw last; }
                }
            }
        }
        throw last;
    }
}
