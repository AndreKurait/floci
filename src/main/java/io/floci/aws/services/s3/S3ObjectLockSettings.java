package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.XmlParser;
import io.floci.aws.core.common.XmlParser.XmlElement;
import io.floci.aws.services.s3.model.ObjectLockRetention;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Reads the Object Lock settings of a request, refusing the values S3 was recorded refusing with its answer. A stored
 * value that S3 does not know locks nothing, though the request that sent it was answered as done.
 */
final class S3ObjectLockSettings {

    /** S3 was recorded naming the date it refuses in this form, on Pacific time. */
    private static final DateTimeFormatter REFUSED_DATE =
            DateTimeFormatter.ofPattern("EEE MMM dd HH:mm:ss zzz yyyy", Locale.US)
                    .withZone(ZoneId.of("America/Los_Angeles"));

    private S3ObjectLockSettings() {
    }

    /**
     * The default retention an {@code ObjectLockConfiguration} asks for, null when it has none; its mode and period are
     * judged by {@link #checkedDefaultRetention}. S3 takes a {@code DefaultEventHold} without a period or a mode beside
     * it. Floci has no event holds, so its duration is read as the period of the mode, and without a mode as nothing.
     */
    static ObjectLockRetention defaultRetention(String configurationXml) {
        XmlElement configuration = only(document(configurationXml), "ObjectLockEnabled", "Rule");
        if (!"Enabled".equals(text(configuration, "ObjectLockEnabled"))) {
            throw S3Controller.malformedXml();
        }
        XmlElement rule = configuration.child("Rule");
        if (rule == null) {
            return null;
        }
        XmlElement retention = only(rule, "DefaultRetention").child("DefaultRetention");
        if (retention == null) {
            throw S3Controller.malformedXml();
        }
        String mode = text(only(retention, "Mode", "Days", "Years", "DefaultEventHold"), "Mode");
        XmlElement period = period(retention);
        XmlElement eventHold = retention.child("DefaultEventHold");
        if (period == null && eventHold != null) {
            if (mode == null) {
                return null;
            }
            period = period(only(eventHold, "Days", "Years"));
        }
        if (!isRetentionMode(mode)) {
            throw S3Controller.malformedXml();
        }
        return period == null ? new ObjectLockRetention(mode, null, 0)
                : new ObjectLockRetention(mode, period.name(), count(period));
    }

    /** The default retention of these values, null for none at all; one that is not whole is refused. */
    static ObjectLockRetention checkedDefaultRetention(String mode, String unit, int value) {
        if ((mode == null || mode.isBlank()) && unit == null) {
            return null;
        }
        if (!isRetentionMode(mode)) {
            throw S3Controller.malformedXml();
        }
        if (unit == null) {
            throw new AwsException("InvalidRequest",
                    "DefaultRetention must specify a fixed retention (Days or Years) or a DefaultEventHold.", 400);
        }
        if (value <= 0) {
            throw new AwsException("InvalidArgument", "Default retention period must be a positive integer value.",
                    400, Map.of("ArgumentName", unit, "ArgumentValue", Integer.toString(value)));
        }
        return new ObjectLockRetention(mode, unit, value);
    }

    /** The status of a {@code LegalHold}, read as the policy check reads it ({@link S3ObjectActions}). */
    static String legalHold(String legalHoldXml) {
        only(document(legalHoldXml), "Status");
        String status = XmlParser.extractFirst(legalHoldXml, "Status", null);
        if (!isLegalHoldStatus(status)) {
            throw S3Controller.malformedXml();
        }
        return status;
    }

    /** Refuses a legal hold an object is created with that is neither {@code ON} nor {@code OFF}. */
    static void requireLegalHoldHeader(String status) {
        if (status != null && !isLegalHoldStatus(status)) {
            throw new AwsException("InvalidArgument", "Legal Hold must be either of 'ON' or 'OFF'", 400,
                    Map.of("ArgumentName", "x-amz-object-lock-legal-hold", "ArgumentValue", status));
        }
    }

    /** The retain-until date an object is created with, null for none; S3 takes one in the future. */
    static Instant retainUntilHeader(String date, Instant now) {
        if (date == null) {
            return null;
        }
        String header = "x-amz-object-lock-retain-until-date";
        try {
            Instant retainUntil = Instant.parse(date);
            if (!retainUntil.isAfter(now)) {
                throw retainUntilNotInTheFuture(header, date);
            }
            return retainUntil;
        } catch (DateTimeParseException e) {
            throw new AwsException("InvalidArgument", "The retain until date must be provided in ISO 8601 format", 400,
                    Map.of("ArgumentName", header, "ArgumentValue", date));
        }
    }

    /**
     * Refuses a {@code Retention} that would leave the object without the protection it asks for: a date that is not
     * in the future, and an event hold on its own, which Floci does not have and which S3 sets beside the retention
     * in place.
     */
    static void requireRetentionThatHolds(String retentionXml, String mode, Instant retainUntil, Instant now) {
        if (mode == null && retainUntil == null) {
            if (!document(retentionXml).children().isEmpty()) {
                throw new AwsException("NotImplemented", "Floci does not support Object Lock event holds.", 501);
            }
        } else if (isRetentionMode(mode) && retainUntil != null && !retainUntil.isAfter(now)) {
            throw retainUntilNotInTheFuture("RetainUntilDate", REFUSED_DATE.format(retainUntil));
        }
    }

    private static AwsException retainUntilNotInTheFuture(String name, String date) {
        return new AwsException("InvalidArgument", "The retain until date must be in the future!", 400,
                Map.of("ArgumentName", name, "ArgumentValue", date));
    }

    static boolean isRetentionMode(String mode) {
        return "GOVERNANCE".equals(mode) || "COMPLIANCE".equals(mode);
    }

    static boolean isLegalHoldStatus(String status) {
        return "ON".equals(status) || "OFF".equals(status);
    }

    private static XmlElement document(String xml) {
        XmlElement root = XmlParser.parseDocumentElementTree(xml);
        if (root == null) {
            throw S3Controller.malformedXml();
        }
        return root;
    }

    /** {@code parent}, refused when it holds an element of another name, which the schema does not have. */
    private static XmlElement only(XmlElement parent, String... elements) {
        List<String> known = List.of(elements);
        if (!parent.children().stream().allMatch(child -> known.contains(child.name()))) {
            throw S3Controller.malformedXml();
        }
        return parent;
    }

    private static String text(XmlElement parent, String name) {
        XmlElement element = parent.child(name);
        return element == null ? null : only(element).text();
    }

    /** The {@code Days} or {@code Years} of {@code container}, null when it has neither; S3 takes one, not both. */
    private static XmlElement period(XmlElement container) {
        XmlElement days = container.child("Days");
        XmlElement years = container.child("Years");
        if (days != null && years != null) {
            throw S3Controller.malformedXml();
        }
        return days != null ? days : years;
    }

    /** The number {@code period} holds; S3 was recorded reading an empty one as 0. */
    private static int count(XmlElement period) {
        String text = only(period).text();
        try {
            return text.isEmpty() ? 0 : Integer.parseInt(text);
        } catch (NumberFormatException e) {
            throw S3Controller.malformedXml();
        }
    }
}
