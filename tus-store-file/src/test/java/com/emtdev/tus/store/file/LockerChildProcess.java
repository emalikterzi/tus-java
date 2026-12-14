package com.emtdev.tus.store.file;

import com.emtdev.tus.core.spi.UploadLock;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;

/**
 * A second "server" in its own JVM for {@link FileUploadLockerTest}: talks over stdin/stdout.
 * <pre>
 * hold &lt;dir&gt; &lt;id&gt; &lt;autoRelease&gt;   acquire (10 s), print LOCKED; print RELEASE_REQUESTED when asked,
 *                                    and if autoRelease release and print RELEASED.
 *                                    stdin "release" releases, "crash" halts without releasing.
 * try &lt;dir&gt; &lt;id&gt; &lt;timeoutMs&gt; &lt;requestRelease&gt;   print LOCKED or TIMEOUT, release, exit
 * </pre>
 */
public final class LockerChildProcess {

    private LockerChildProcess() {
    }

    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args[1]);
        String id = args[2];
        try (FileUploadLocker locker = FileUploadLocker.builder(dir)
                .retryInterval(Duration.ofMillis(10))
                .releaseCheckInterval(Duration.ofMillis(50))
                .build()) {
            switch (args[0]) {
                case "hold" -> hold(locker, id, Boolean.parseBoolean(args[3]));
                case "try" -> {
                    Optional<UploadLock> lock = locker.acquire(id, Duration.ofMillis(Long.parseLong(args[3])),
                            Boolean.parseBoolean(args[4]), () -> { });
                    say(lock.isPresent() ? "LOCKED" : "TIMEOUT");
                    lock.ifPresent(UploadLock::close);
                }
                default -> throw new IllegalArgumentException(args[0]);
            }
        }
    }

    private static void hold(FileUploadLocker locker, String id, boolean autoRelease) throws Exception {
        UploadLock[] held = new UploadLock[1];
        Optional<UploadLock> lock = locker.acquire(id, Duration.ofSeconds(10), false, () -> {
            say("RELEASE_REQUESTED");
            if (autoRelease) {
                held[0].close();
                say("RELEASED");
            }
        });
        if (lock.isEmpty()) {
            say("TIMEOUT");
            return;
        }
        held[0] = lock.get();
        say("LOCKED");
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        for (String line; (line = in.readLine()) != null; ) {
            switch (line.trim()) {
                case "release" -> {
                    held[0].close();
                    say("RELEASED");
                }
                case "crash" -> Runtime.getRuntime().halt(3);
                default -> { }
            }
        }
        held[0].close();
    }

    private static synchronized void say(String line) {
        System.out.println(line);
        System.out.flush();
    }
}
