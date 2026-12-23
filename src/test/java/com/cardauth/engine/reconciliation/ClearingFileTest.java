package com.cardauth.engine.reconciliation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cardauth.engine.error.ApiException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Reading the network's file. No database. */
class ClearingFileTest {

    private static final String HEADER = "HEADER,2026-01-31,2026-01-31T18:00:00Z\n";

    @Test
    void aFileSurvivesReadingAndWriting() {
        String text = HEADER + "c1,a1,1000\nc2,a1,500\nTRAILER,2,1500\n";
        ClearingFile file = ClearingFile.parse(text);
        assertThat(file.presentments()).containsExactly(new Presentment("c1", "a1", 1_000), new Presentment("c2", "a1", 500));
        assertThat(file.toCsv()).isEqualTo(text);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "",
        HEADER + "c1,a1,1000",                          // cut short
        HEADER + "c1,a1,1000\nTRAILER,2,1500",          // a record went missing
        HEADER + "c1,a1,1000\nTRAILER,1,999",           // total is off
        HEADER + "c1,a1,10.00\nTRAILER,1,1000",         // not cents
        HEADER + "c1,a1,-5\nTRAILER,1,-5",
        HEADER + "c1,,5\nTRAILER,1,5",                  // which authorization?
        "HEADER,2026-01-31,2026-02-02T18:00:00Z\nTRAILER,0,0", // cutoff on another day
        "HEADER,yesterday,2026-01-31T18:00:00Z\nTRAILER,0,0"})
    void brokenFilesAreRejected(String text) {
        assertThatThrownBy(() -> ClearingFile.parse(text)).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.code()).isEqualTo("invalid_clearing_file"));
    }
}
