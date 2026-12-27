package com.abada.engine.core.model;

import com.abada.engine.expression.WorkflowExpressions;
import java.io.Serializable;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.scheduling.support.CronExpression;

/**
 * When a timer fires, as declared in the definition.
 *
 * @param kind how {@code value} reads
 * @param value an ISO-8601 duration (DURATION, EVERY), a date or an expression giving one (AT), or a
 *        five-field cron expression (CRON)
 * @param timezone the zone of a cron expression and of a date without an offset; UTC when null
 * @param from the first occurrence of an EVERY schedule; one interval after deployment when null
 * @param times how often an EVERY or CRON schedule fires in all; without end when null
 */
public record TimerSpec(Kind kind, String value, String timezone, String from, Integer times)
        implements Serializable {

    public enum Kind { DURATION, AT, CRON, EVERY }

    /** Shortest interval of a repeating schedule: due work is looked for once a minute by default. */
    public static final Duration MIN_EVERY = Duration.ofMinutes(1);
    public static final Duration MAX_EVERY = Duration.ofDays(366);
    public static final int MAX_TIMES = 1_000_000;

    private static final Pattern DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}.*");

    /** The declared or computed moment cannot be used; the message says why. */
    public static final class InvalidTimerException extends RuntimeException {
        public InvalidTimerException(String message) {
            super(message);
        }
    }

    public static TimerSpec duration(String value) {
        return new TimerSpec(Kind.DURATION, value, null, null, null);
    }

    /** True when an AT value is written as a date; false when it is an expression to evaluate. */
    public static boolean isDate(String value) {
        return DATE.matcher(value.strip()).matches();
    }

    /** Checks the declaration; throws {@link InvalidTimerException} naming what is wrong. */
    public void check() {
        ZoneId zone = zone();
        switch (kind) {
            case DURATION -> parseDuration(value);
            case AT -> {
                if (isDate(value)) parseMoment(value, zone);
                else WorkflowExpressions.compile(value);
            }
            case CRON -> {
                if (cron().next(ZonedDateTime.now(zone)) == null) {
                    throw new InvalidTimerException("cron expression '" + value + "' never fires");
                }
            }
            case EVERY -> {
                Duration every = parseDuration(value);
                if (every.compareTo(MIN_EVERY) < 0 || every.compareTo(MAX_EVERY) > 0) {
                    throw new InvalidTimerException("every must be between PT1M and P366D");
                }
                if (from != null) parseMoment(from, zone);
            }
        }
        if (times != null && (times < 1 || times > MAX_TIMES)) {
            throw new InvalidTimerException("times must be between 1 and " + MAX_TIMES);
        }
    }

    /** When a token that reaches a wait at {@code now} may leave it. A date in the past fires at once. */
    public Instant dueAt(Instant now, Map<String, Object> variables) {
        return switch (kind) {
            case DURATION -> now.plus(parseDuration(value));
            case AT -> isDate(value) ? parseMoment(value, zone()) : computed(variables);
            case CRON -> nextCron(now);
            case EVERY -> now.plus(parseDuration(value));
        };
    }

    /** The first occurrence of a start schedule deployed at {@code now}; null when there is none left. */
    public Instant first(Instant now) {
        return switch (kind) {
            case AT -> {
                Instant at = parseMoment(value, zone());
                yield at.isAfter(now) ? at : null;
            }
            case CRON -> nextCron(now);
            case EVERY -> {
                if (from == null) yield now.plus(parseDuration(value));
                Instant start = parseMoment(from, zone());
                yield start.isAfter(now) ? start : after(start, now);
            }
            case DURATION -> throw new IllegalStateException("a start schedule has no DURATION");
        };
    }

    /**
     * The occurrence after {@code previous} that is still to come at {@code now}, on the same rhythm:
     * occurrences missed while no engine ran are not caught up. Null when the schedule has ended.
     */
    public Instant after(Instant previous, Instant now) {
        return switch (kind) {
            case AT, DURATION -> null;
            case CRON -> nextCron(now.isAfter(previous) ? now : previous);
            case EVERY -> {
                Duration every = parseDuration(value);
                Instant next = previous.plus(every);
                if (next.isAfter(now)) yield next;
                long missed = Duration.between(previous, now).dividedBy(every);
                yield previous.plus(every.multipliedBy(missed + 1));
            }
        };
    }

    private Instant computed(Map<String, Object> variables) {
        Object result;
        try {
            result = WorkflowExpressions.compile(value).evaluate(variables);
        } catch (RuntimeException exception) {
            throw new InvalidTimerException("'" + value + "' could not be evaluated: " + exception.getMessage());
        }
        if (!(result instanceof String text) || !isDate(text)) {
            throw new InvalidTimerException("'" + value + "' does not give a date such as 2027-01-25T09:00:00Z");
        }
        return parseMoment(text, zone());
    }

    private Instant nextCron(Instant after) {
        ZonedDateTime next = cron().next(after.atZone(zone()));
        return next == null ? null : next.toInstant();
    }

    private CronExpression cron() {
        if (value.strip().split("\\s+").length != 5) {
            throw new InvalidTimerException("cron must have five fields: minute, hour, day of month, month and"
                    + " day of week, for example 0 8 * * MON-FRI");
        }
        try {
            return CronExpression.parse("0 " + value.strip());
        } catch (IllegalArgumentException exception) {
            throw new InvalidTimerException("cron expression '" + value + "' is not valid: "
                    + exception.getMessage());
        }
    }

    private ZoneId zone() {
        if (timezone == null) return java.time.ZoneOffset.UTC;
        try {
            return ZoneId.of(timezone);
        } catch (DateTimeException exception) {
            throw new InvalidTimerException("timezone '" + timezone + "' is not known; use a name such as"
                    + " Europe/Paris");
        }
    }

    private static Duration parseDuration(String value) {
        Duration parsed;
        try {
            parsed = Duration.parse(value);
        } catch (DateTimeException exception) {
            throw new InvalidTimerException("'" + value + "' is not an ISO-8601 duration such as PT4H or P2D");
        }
        return parsed;
    }

    private static Instant parseMoment(String raw, ZoneId zone) {
        String value = raw.strip();
        try {
            if (value.length() == 10) return LocalDate.parse(value).atStartOfDay(zone).toInstant();
            try {
                return OffsetDateTime.parse(value).toInstant();
            } catch (DateTimeException noOffset) {
                return LocalDateTime.parse(value).atZone(zone).toInstant();
            }
        } catch (DateTimeException exception) {
            throw new InvalidTimerException("'" + value + "' is not a date such as 2027-01-25,"
                    + " 2027-01-25T09:00 or 2027-01-25T09:00:00+01:00");
        }
    }
}
