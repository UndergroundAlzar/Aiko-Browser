package app.aikobrowser;

import java.io.*;
import java.net.InetSocketAddress;
import java.net.URL;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import com.sun.net.httpserver.HttpServer;

/** Host regression for both legacy inputs and every durable queue transition. */
public final class DownloadQueueCheck {
    private static final String ADDRESS = "https://example.org/archive.bin";
    private static final String ROW = "content://media/external/downloads/42";

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("aiko-queue-");
        try {
            migration(dir);
            transitions(dir.toFile());
            legacyPublishing(Files.createDirectory(dir.resolve("publishing")));
            legacyComplete(Files.createDirectory(dir.resolve("complete")));
            stagedRecovery(Files.createDirectory(dir.resolve("staged")));
            invalidLegacy(Files.createDirectory(dir.resolve("invalid")));
            System.out.println("PASS legacy partial, publishing and completed imports; durable order, independent repeated URLs, pause, drop, retry, crash recovery and completion");
        } finally {
            try (java.util.stream.Stream<Path> paths = Files.walk(dir)) {
                for (Path path : (Iterable<Path>) paths.sorted(Comparator.reverseOrder())::iterator) Files.delete(path);
            }
        }
    }

    private static DownloadRecord task(String name, int lanes) throws Exception {
        return new DownloadRecord(new URL(ADDRESS), name, "UA", lanes);
    }

    /** Ignores Range like a non-resumable download. Once expired, even a probe is counted. */
    private static final class Origin implements AutoCloseable {
        final HttpServer server;
        final AtomicInteger requests = new AtomicInteger();
        final byte[] body = new byte[73_117];
        final URL url;
        volatile boolean expired;

        Origin() throws IOException {
            new Random(91).nextBytes(body);
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            url = new URL("http://127.0.0.1:" + server.getAddress().getPort() + "/one-time");
            server.createContext("/one-time", exchange -> {
                requests.incrementAndGet();
                try {
                    if (expired) exchange.sendResponseHeaders(410, -1);
                    else {
                        exchange.sendResponseHeaders(200, body.length);
                        exchange.getResponseBody().write(body);
                    }
                } finally { exchange.close(); }
            });
            server.start();
        }

        @Override public void close() { server.stop(0); }
    }

    private static void migration(Path dir) throws Exception {
        // Hand-encode the v0.5.0 layout independently of the new reader/writer.
        try (DataOutputStream out = new DataOutputStream(Files.newOutputStream(dir.resolve("current.job")))) {
            out.writeInt(1);
            out.writeUTF(ADDRESS);
            out.writeUTF("旧文件.bin");
            out.writeUTF("legacy agent");
            out.writeInt(128);
            out.writeInt(0);
            out.writeUTF("");
            out.writeLong(-1);
        }
        String partName = "fcddd774f4aa431e0329fddc82efeb47e4143ef396dfa89153088c6cf2c10bbd.part";
        Files.write(dir.resolve(partName), new byte[]{1, 2, 3});
        Files.write(dir.resolve(partName + ".state"), new byte[]{4});
        DownloadQueue queue = new DownloadQueue(dir.toFile());
        check(!queue.running() && queue.head().record.lanes == 128, "old head waits for explicit resume");
        check(queue.head().record.userAgent.equals("legacy agent"), "legacy user agent intact");
        check(queue.head().part(dir.toFile()).toPath().equals(dir.resolve(partName)), "old .part path preserved");
        check(Files.readAllBytes(dir.resolve(partName))[2] == 3 && Files.readAllBytes(dir.resolve(partName + ".state"))[0] == 4,
                "migration never rewrites old ranges");
    }

    private static void transitions(File dir) throws Exception {
        DownloadQueue queue = new DownloadQueue(dir);
        queue.enqueue(task("repeated.bin", 1));
        queue.enqueue(task("drop.bin", 8));
        DownloadQueue.Entry old = queue.head(), repeat = queue.pending().get(1), drop = queue.pending().get(2);
        check(!queue.running() && !old.part(dir).equals(repeat.part(dir)), "enqueue behind pause / distinct private files");
        check(!queue.dropWaiting(old.id) && queue.dropWaiting(drop.id), "drop only waiting rows");
        queue.setRunning(true);
        queue.enqueue(task("repeated.bin", 128));
        DownloadQueue.Entry again = queue.pending().get(2);
        check(!again.part(dir).equals(repeat.part(dir)), "new repeated submissions own separate staging files");
        queue = new DownloadQueue(dir);
        check(queue.running() && queue.pending().size() == 3 && queue.pending().get(1).id.equals(repeat.id)
                && queue.pending().get(2).id.equals(again.id), "reopen preserves FIFO");
        queue.setRunning(false);
        check(!new DownloadQueue(dir).running(), "user pause/error survives restart");
        queue.setRunning(true);
        queue.staged(old.id, 3);
        queue.publishing(old.id, ROW, 3);
        queue = new DownloadQueue(dir);
        check(queue.head().record.output.equals(ROW) && queue.head().record.size == 3, "resume same pending MediaStore row");
        check(queue.head().record.phase == DownloadRecord.PUBLISHING, "interrupted publish remains head");
        // The provider has cleared IS_PENDING, then the process dies before the local commit.
        queue.complete(old.id);
        queue = new DownloadQueue(dir);
        check(queue.running() && queue.head().id.equals(repeat.id) && queue.history().size() == 1
                && queue.history().get(0).record.output.equals(ROW), "completion and next head committed together");
        try { queue.complete(old.id); throw new AssertionError("duplicate completion"); }
        catch (IOException expected) { }
        check(!queue.dropWaiting(repeat.id), "stale removal cannot drop the promoted head");
        // A failed journal write must change neither disk state nor the live snapshot.
        Path part = repeat.part(dir).toPath();
        Path checkpoint = Path.of(part + ".state");
        byte[] prefix = {0, 9, 8, 7}, offsets = {3, 1, 2};
        Files.write(part, prefix);
        Files.write(checkpoint, offsets);
        File draft = new File(dir, "queue.tmp");
        Files.createDirectory(draft.toPath());
        try { queue.cancelHead(repeat.id); throw new AssertionError("commit should fail"); }
        catch (IOException expected) { }
        check(queue.head().id.equals(repeat.id) && new DownloadQueue(dir).head().id.equals(repeat.id), "failed commit is retryable");
        check(Arrays.equals(prefix, Files.readAllBytes(part)) && Arrays.equals(offsets, Files.readAllBytes(checkpoint)),
                "failed cancellation preserves the part and checkpoint");
        Files.delete(draft.toPath());
        queue.cancelHead(repeat.id);
        check(queue.running() && new DownloadQueue(dir).head().id.equals(again.id), "cancellation durably promotes successor before cleanup");
        new RangeDownload(repeat.record.url, part.toFile(), 1, "UA", null).discard();
        check(!Files.exists(part) && !Files.exists(checkpoint), "removed task's private files can be reclaimed");
        Files.write(again.part(dir).toPath(), new byte[17]);
        queue.staged(again.id, 17);
        queue.publishing(again.id, ROW + "1", 17);
        queue.complete(again.id);
        task("stale.bin", 9).write(dir);
        queue = new DownloadQueue(dir);
        check(queue.head() == null && !queue.running() && queue.history().size() == 2, "stale legacy record cannot replay");
        check(queue.history().get(0).record.size == 17 && queue.history().get(1).record.size == 3, "completed sizes/URIs retained");
        queue.enqueue(task("next", 3));
        check(queue.running() && queue.pending().size() == 1, "submission restarts idle queue");
    }

    private static void stagedRecovery(Path dir) throws Exception {
        File folder = dir.toFile();
        try (Origin origin = new Origin()) {
            DownloadQueue queue = new DownloadQueue(folder);
            queue.enqueue(new DownloadRecord(origin.url, "oneshot.bin", "UA", 1));
            DownloadQueue.Entry entry = queue.head();
            File part = entry.part(folder);
            RangeDownload transfer = new RangeDownload(origin.url, part, 1, "UA", null);
            check(transfer.transfer() && !transfer.resumable, "ordinary HTTP 200 body reached EOF");
            check(transfer.downloaded() == transfer.total && Arrays.equals(origin.body, Files.readAllBytes(part.toPath())), "received complete original bytes");
            origin.expired = true;
            int requestsAtEof = origin.requests.get();
            check(requestsAtEof >= 1, "loopback origin observed the initial transfer");

            // A pause reaches the metadata executor after EOF, before preparation for MediaStore.
            queue.setRunning(false);
            queue.staged(entry.id, transfer.total);
            DownloadQueue paused = new DownloadQueue(folder);
            check(!paused.running() && paused.head().record.phase == DownloadRecord.STAGED, "EOF remains staged across a paused restart");
            check(paused.head().record.output.isEmpty() && paused.head().record.size == origin.body.length, "staged size is durable before a URI exists");
            paused.setRunning(true);
            // Failure recording the inserted URI must retain STAGED, so provider insertion can be retried.
            Files.createDirectory(dir.resolve("queue.tmp"));
            try { expectIOException(() -> paused.publishing(entry.id, ROW, origin.body.length), "failed pending-row commit"); }
            finally { Files.delete(dir.resolve("queue.tmp")); }
            DownloadQueue retry = new DownloadQueue(folder);
            DownloadQueue.Entry restored = retry.head();
            check(restored.record.phase == DownloadRecord.STAGED && restored.record.output.isEmpty(), "failed publish retains local-only retry after process death");
            check(Arrays.equals(origin.body, Files.readAllBytes(part.toPath())), "failed publication preserves body");

            // The local publication guard must reject a shortened body before reserving a row.
            try (RandomAccessFile damaged = new RandomAccessFile(part, "rw")) { damaged.setLength(origin.body.length - 1); }
            expectIOException(() -> restored.requireBody(folder, restored.record.size), "truncated staged body");
            check(Files.size(part.toPath()) == origin.body.length - 1 && retry.history().isEmpty(), "validation does not overwrite or report success");
            Files.write(part.toPath(), origin.body);
            restored.requireBody(folder, restored.record.size);
            retry.publishing(restored.id, ROW, restored.record.size);
            Path published = dir.resolve("provider-output.bin");
            Files.copy(restored.part(folder).toPath(), published);
            retry.complete(restored.id);
            DownloadQueue done = new DownloadQueue(folder);
            check(done.pending().isEmpty() && done.history().get(0).record.output.equals(ROW), "offline publication committed once");
            check(Arrays.equals(origin.body, Files.readAllBytes(published)), "original body published byte for byte");
            check(origin.requests.get() == requestsAtEof, "offline retry made zero additional origin requests");
        }
    }

    @FunctionalInterface private interface IOAction { void run() throws IOException; }

    private static void expectIOException(IOAction action, String label) throws IOException {
        try { action.run(); }
        catch (IOException expected) { return; }
        throw new AssertionError("Expected rejection: " + label);
    }

    private static void invalidLegacy(Path dir) throws Exception {
        Path legacy = dir.resolve("current.job");
        byte[] original = {9, 0, 8, 1};
        Path part = dir.resolve("fcddd774f4aa431e0329fddc82efeb47e4143ef396dfa89153088c6cf2c10bbd.part");
        Files.write(part, original);
        task("broken.bin", 1).publication(DownloadRecord.PUBLISHING, "", original.length).write(dir.toFile());
        byte[] malformed = Files.readAllBytes(legacy);
        for (byte[] input : new byte[][] {malformed, Arrays.copyOf(malformed, 7)}) {
            Files.write(legacy, input);
            expectIOException(() -> new DownloadQueue(dir.toFile()), "invalid/truncated legacy job");
            check(Arrays.equals(original, Files.readAllBytes(part)) && Arrays.equals(input, Files.readAllBytes(legacy)), "legacy recovery keeps original evidence");
            check(!Files.exists(dir.resolve("queue.bin")), "failed migration leaves no new queue");
        }
    }

    private static void legacyPublishing(Path dir) throws Exception {
        task("interrupted.bin", 2).publication(DownloadRecord.PUBLISHING, ROW, 3).write(dir.toFile());
        DownloadQueue queue = new DownloadQueue(dir.toFile());
        check(queue.head().record.phase == DownloadRecord.PUBLISHING && queue.head().record.output.equals(ROW), "legacy pending row");
    }

    private static void legacyComplete(Path dir) throws Exception {
        task("done.bin", 4).publication(DownloadRecord.COMPLETE, ROW, 7).write(dir.toFile());
        DownloadQueue queue = new DownloadQueue(dir.toFile());
        check(queue.head() == null && queue.history().size() == 1 && queue.history().get(0).record.output.equals(ROW), "legacy finished item");
    }

    private static void check(boolean ok, String why) { if (!ok) throw new AssertionError(why); }
}
