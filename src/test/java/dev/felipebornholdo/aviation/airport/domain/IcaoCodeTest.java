package dev.felipebornholdo.aviation.airport.domain;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.*;

class IcaoCodeTest {
    @Test
    void usesOneCanonicalCacheKey() {
        assertThat(new IcaoCode("sBgR")).isEqualTo(new IcaoCode("SBGR"))
                .hasSameHashCodeAs(new IcaoCode("sbgr"));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"GRU", "SBGRR", "SÁGR", "S1GR", " SBGR", "SBGR ", "AßB", "SBGR,KJFK"})
    void rejectsInvalidInputBeforeNormalization(String value) {
        assertThatIllegalArgumentException().isThrownBy(() -> new IcaoCode(value));
    }
}
