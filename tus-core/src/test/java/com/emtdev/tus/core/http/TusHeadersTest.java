package com.emtdev.tus.core.http;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TusHeadersTest {

    @Test
    void lookupIsCaseInsensitive() {
        TusHeaders headers = TusHeaders.builder().add("Upload-Offset", "70").build();

        assertThat(headers.first("upload-offset")).contains("70");
        assertThat(headers.contains("UPLOAD-OFFSET")).isTrue();
    }

    @Test
    void keepsAllValuesInOrderAndMergesNamesDifferingInCase() {
        TusHeaders headers = TusHeaders.of(Map.of("X-A", List.of("1", "2")))
                .toBuilder().add("x-a", "3").build();

        assertThat(headers.all("X-A")).containsExactly("1", "2", "3");
        assertThat(headers.names()).hasSize(1);
    }

    @Test
    void builtInstanceIsImmutable() {
        TusHeaders.Builder builder = TusHeaders.builder().add("A", "1");
        TusHeaders headers = builder.build();
        builder.add("A", "2").add("B", "x");

        assertThat(headers.all("A")).containsExactly("1");
        assertThat(headers.contains("B")).isFalse();
        assertThatThrownBy(() -> headers.all("A").add("3")).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> headers.names().clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void rejectsHeaderInjection() {
        assertThatThrownBy(() -> TusHeaders.builder().add("Location", "/files/a\r\nSet-Cookie: x"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void absentHeaderIsEmptyNotNull() {
        assertThat(TusHeaders.empty().first("Upload-Length")).isEmpty();
        assertThat(TusHeaders.empty().all("Upload-Length")).isEmpty();
    }
}
