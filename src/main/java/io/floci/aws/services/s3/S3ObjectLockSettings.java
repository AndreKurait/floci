package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.XmlParser;
import io.floci.aws.core.common.XmlParser.XmlElement;
import io.floci.aws.services.s3.model.ObjectLockRetention;

import java.util.List;
import java.util.Map;

/**
 * Reads the Object Lock settings of a request, refusing the values S3 was recorded refusing with its answer. A stored
 * value that S3 does not know locks nothing, though the request that sent it was answered as done.
 */
final class S3ObjectLockSettings {

    private S3ObjectLockSettings() {
    }

    /**
     * The default retention an {@code ObjectLockConfiguration} asks for, null when it has none; its mode and period are
     * judged by {@link #checkedDefaultRetention}. S3 takes a {@code DefaultEventHold} without a period or a mode beside
     * it. Floci has no event holds, so its duration is read as the period of the mode, and without a mode as nothing.
     */
    static ObjectLockRetention defaultRetention(String configurationXml) {
        XmlElement configuration = document(configurationXml, "ObjectLockConfiguration", "ObjectLockEnabled", "Rule");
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

    /** The status of a {@code LegalHold}; the hold is {@code ON} or {@code OFF}. */
    static String legalHold(String legalHoldXml) {
        document(legalHoldXml, "LegalHold", "Status");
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

    static boolean isRetentionMode(String mode) {
        return "GOVERNANCE".equals(mode) || "COMPLIANCE".equals(mode);
    }

    static boolean isLegalHoldStatus(String status) {
        return "ON".equals(status) || "OFF".equals(status);
    }

    private static XmlElement document(String xml, String name, String... elements) {
        XmlElement root = XmlParser.parseDocumentElementTree(xml);
        if (root == null || !name.equals(root.name())) {
            throw S3Controller.malformedXml();
        }
        return only(root, elements);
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
