package org.naruprof.vertx.reference;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;

/**
 * The original LearnHarness (pinned baseline, production standalone server) run as a peer.
 *
 * <p>It implements every route of the compatibility inventory exactly, so it is the fidelity
 * truth for Vert.x before NARU exists. Each instance gets an ephemeral port and a fresh, private
 * data directory ({@code LH_DATA_DIR}, {@code LH_AUTH_FILE}); environment provider keys are
 * ignored ({@code LH_IGNORE_ENV_KEYS=1}). Browser-only mode, as for {@code next start}.
 *
 * <p>Build it once with {@code scripts/reference-peer.sh}. Location overrides:
 * {@code -Dreference.server=<…/.next/standalone>} and {@code -Dreference.node=<node binary>}.
 */
public final class ReferencePeer implements AutoCloseable {
    private static final Duration READY_TIMEOUT = Duration.ofSeconds(60);

    private final Process process;
    private final Path home;
    private final int port;

    private ReferencePeer(Process process, Path home, int port) {
        this.process = process;
        this.home = home;
        this.port = port;
    }

    /** Starts a fresh baseline server, or aborts (skips) the calling test when it is not built. */
    public static ReferencePeer start() {
        Path standalone = Path.of(System.getProperty("reference.server",
                Path.of(".reference", "learnharness", ".next", "standalone").toAbsolutePath().toString()));
        Assumptions.assumeTrue(Files.isRegularFile(standalone.resolve("server.js")),
                "reference baseline not built: run scripts/reference-peer.sh (" + standalone + ")");
        String node = System.getProperty("reference.node", "node");
        try {
            Path home = Files.createTempDirectory("naruprof-reference-");
            Files.createDirectories(home.resolve("data"));
            int port = freePort();
            ProcessBuilder builder = new ProcessBuilder(node, "server.js")
                    .directory(standalone.toFile())
                    .redirectErrorStream(true)
                    .redirectOutput(home.resolve("server.log").toFile());
            Map<String, String> env = builder.environment();
            env.keySet().removeIf(name -> name.startsWith("LH_") || name.endsWith("_API_KEY"));
            env.put("PORT", Integer.toString(port));
            env.put("HOSTNAME", "127.0.0.1");
            env.put("NODE_ENV", "production");
            env.put("NEXT_TELEMETRY_DISABLED", "1");
            env.put("LH_DATA_DIR", home.resolve("data").toString());
            env.put("LH_AUTH_FILE", home.resolve("auth.json").toString());
            env.put("LH_IGNORE_ENV_KEYS", "1");
            ReferencePeer peer = new ReferencePeer(builder.start(), home, port);
            peer.awaitReady();
            return peer;
        } catch (IOException error) {
            throw new IllegalStateException("Unable to start the reference peer", error);
        }
    }

    public int port() {
        return port;
    }

    public URI uri() {
        return URI.create("http://127.0.0.1:" + port);
    }

    public Path log() {
        return home.resolve("server.log");
    }

    private void awaitReady() {
        long deadline = System.nanoTime() + READY_TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            if (!process.isAlive()) {
                throw new IllegalStateException("reference peer exited early; see " + log());
            }
            try {
                HttpURLConnection connection = (HttpURLConnection) uri().resolve("/api/settings").toURL().openConnection();
                connection.setConnectTimeout(500);
                connection.setReadTimeout(5_000);
                if (connection.getResponseCode() == 200) {
                    connection.disconnect();
                    return;
                }
            } catch (IOException notYet) {
                // still starting
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(error);
            }
        }
        close();
        throw new IllegalStateException("reference peer not ready within " + READY_TIMEOUT + "; see " + log());
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    @Override
    public void close() {
        // Plugin sidecars and workers are children of the server: stop the whole tree.
        process.descendants().forEach(ProcessHandle::destroy);
        process.destroy();
        try {
            if (!process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
        if (!Boolean.getBoolean("reference.keep")) {
            try (Stream<Path> files = Files.walk(home)) {
                files.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
            } catch (IOException ignored) {
                // best effort temp cleanup
            }
        }
    }
}
