package com.emtdev.tus.core.defaults;

import com.emtdev.tus.core.spi.UploadLock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@Timeout(10)
class InMemoryUploadLockerTest {

    private final InMemoryUploadLocker locker = new InMemoryUploadLocker();

    @Test
    void waiterAsksHolderToReleaseAndThenGetsTheLock() throws Exception {
        CountDownLatch asked = new CountDownLatch(1);
        UploadLock held = locker.acquire("a", Duration.ZERO, true, asked::countDown).orElseThrow();
        Thread.ofVirtual().start(() -> {
            try {
                asked.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            held.close();
        });

        Optional<UploadLock> second = locker.acquire("a", Duration.ofSeconds(5), true, () -> { });

        assertThat(asked.await(0, TimeUnit.SECONDS)).isTrue();
        assertThat(second).isPresent();
        second.get().close();
        assertThat(locker.activeLocks()).isZero();
    }

    @Test
    @SuppressWarnings("try")
    void timesOutWhenHolderKeepsTheLock() throws Exception {
        try (UploadLock ignored = locker.acquire("a", Duration.ZERO, true, () -> { }).orElseThrow()) {
            assertThat(locker.acquire("a", Duration.ofMillis(50), true, () -> { })).isEmpty();
            assertThat(locker.activeLocks()).isEqualTo(1);
        }
        assertThat(locker.activeLocks()).isZero();
    }

    @Test
    void waitingWithoutRequestingReleaseLeavesTheHolderAlone() throws Exception {
        java.util.concurrent.atomic.AtomicBoolean asked = new java.util.concurrent.atomic.AtomicBoolean();
        try (UploadLock held = locker.acquire("a", Duration.ZERO, true, () -> asked.set(true)).orElseThrow()) {
            assertThat(locker.acquire("a", Duration.ofMillis(100), false, () -> { })).isEmpty();
            assertThat(asked).as("the holder must not be interrupted").isFalse();
            assertThat(held).isNotNull();
        }
    }

    @Test
    void differentUploadsDoNotBlockEachOtherAndCloseIsIdempotent() throws Exception {
        UploadLock a = locker.acquire("a", Duration.ZERO, true, () -> { }).orElseThrow();
        UploadLock b = locker.acquire("b", Duration.ZERO, true, () -> { }).orElseThrow();
        a.close();
        a.close();
        b.close();

        assertThat(locker.acquire("a", Duration.ZERO, true, () -> { })).isPresent();
    }
}
