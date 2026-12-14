package com.emtdev.tus.core.upload;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class UploadMetadataTest {

    @Test
    void parsesSpecExample() {
        UploadMetadata metadata = UploadMetadata.parse("filename d29ybGRfZG9taW5hdGlvbl9wbGFuLnBkZg==,is_confidential");

        assertThat(metadata.keys()).containsExactly("filename", "is_confidential");
        assertThat(metadata.string("filename")).contains("world_domination_plan.pdf");
        assertThat(metadata.bytes("is_confidential")).hasValueSatisfying(b -> assertThat(b).isEmpty());
    }

    @Test
    void echoesClientValueVerbatim() {
        String header = "b Yg==, a YQ==";

        assertThat(UploadMetadata.parse(header).headerValue()).isEqualTo(header);
    }

    @Test
    void modificationsReturnCopiesAndRebuildHeader() {
        UploadMetadata original = UploadMetadata.parse("a YQ==,flag");
        UploadMetadata changed = original.with("filename", "x.pdf").without("flag");

        assertThat(original.keys()).containsExactly("a", "flag");
        assertThat(changed.headerValue()).isEqualTo("a YQ==,filename eC5wZGY=");
        assertThat(UploadMetadata.parse(changed.headerValue())).isEqualTo(changed);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",                 // at least one pair
            "a YQ==,",          // empty pair
            "a YQ==,a Yg==",    // duplicate key
            "a not*base64",     // invalid base64
            "a YQ== Yg==",      // two values
            "k\u0001ey YQ==",   // control character in key
    })
    void rejectsInvalidHeaders(String header) {
        assertThatThrownBy(() -> UploadMetadata.parse(header)).isInstanceOf(IllegalArgumentException.class);
    }
}
