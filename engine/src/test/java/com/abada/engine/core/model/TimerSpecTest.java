package com.abada.engine.core.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.abada.engine.core.model.TimerSpec.InvalidTimerException;
import com.abada.engine.core.model.TimerSpec.Kind;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class TimerSpecTest {
    private static final Instant NOW = Instant.parse("2027-01-08T10:00:00Z"); // a Friday

    @ParameterizedTest
    @CsvSource({
            "2027-01-25,                2027-01-24T23:00:00Z",
            "2027-01-25T09:00,          2027-01-25T08:00:00Z",
            "2027-01-25T09:00:00+03:00, 2027-01-25T06:00:00Z",
            "2027-07-01T09:00,          2027-07-01T07:00:00Z"})
    void aDateWithoutAnOffsetIsReadInTheTimezone(String date, Instant expected) {
        assertThat(spec(Kind.AT, date, "Europe/Paris").dueAt(NOW, Map.of())).isEqualTo(expected);
        assertThat(spec(Kind.AT, "${due}", "Europe/Paris").dueAt(NOW, Map.of("due", date))).isEqualTo(expected);
    }

    @Test
    void cronFollowsTheTimezoneAndItsDaylightSaving() {
        TimerSpec mornings = spec(Kind.CRON, "0 8 * * MON-FRI", "Europe/Paris");
        assertThat(mornings.first(NOW)).isEqualTo("2027-01-11T07:00:00Z");
        assertThat(mornings.after(Instant.parse("2027-03-26T07:00:00Z"), Instant.parse("2027-03-26T07:00:05Z")))
                .isEqualTo("2027-03-29T06:00:00Z");
    }

    @Test
    void missedOccurrencesAreSkippedOnTheSameRhythm() {
        TimerSpec every = new TimerSpec(Kind.EVERY, "PT2H", null, "2027-01-08T05:00:00Z", null);
        assertThat(every.first(NOW)).isEqualTo("2027-01-08T11:00:00Z");
        assertThat(every.after(Instant.parse("2027-01-08T05:00:00Z"), NOW)).isEqualTo("2027-01-08T11:00:00Z");
        assertThat(every.after(Instant.parse("2027-01-08T10:00:00Z"), NOW)).isEqualTo("2027-01-08T12:00:00Z");
        assertThat(spec(Kind.EVERY, "P1D", null).first(NOW)).isEqualTo("2027-01-09T10:00:00Z");
    }

    @Test
    void aPastStartDateNeverComes() {
        assertThat(spec(Kind.AT, "2027-01-01", null).first(NOW)).isNull();
        assertThat(spec(Kind.AT, "2027-02-01", null).after(Instant.parse("2027-02-01T00:00:00Z"), NOW)).isNull();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "CRON|0 0 8 * * *||five fields",
            "CRON|61 8 * * *||not valid",
            "CRON|0 0 30 2 *||never fires",
            "CRON|0 8 * * *|Mars/Olympus|not known",
            "AT|2027-02-31||is not a date",
            "EVERY|PT30S||between PT1M and P366D",
            "EVERY|-PT1H||between PT1M and P366D",
            "DURATION|two days||ISO-8601"})
    void refusesWhatCannotFire(Kind kind, String value, String zone, String message) {
        assertThatThrownBy(() -> spec(kind, value, zone).check()).isInstanceOf(InvalidTimerException.class)
                .hasMessageContaining(message);
    }

    @Test
    void anExpressionThatGivesNoDateSaysSo() {
        TimerSpec due = spec(Kind.AT, "${due}", null);
        due.check();
        assertThatThrownBy(() -> due.dueAt(NOW, Map.of("due", "soon"))).isInstanceOf(InvalidTimerException.class)
                .hasMessageContaining("does not give a date");
        assertThatThrownBy(() -> due.dueAt(NOW, Map.of())).isInstanceOf(InvalidTimerException.class);
    }

    private static TimerSpec spec(Kind kind, String value, String zone) {
        return new TimerSpec(kind, value, zone, null, null);
    }
}
