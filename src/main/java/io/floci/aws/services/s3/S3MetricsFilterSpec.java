package io.floci.aws.services.s3;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.core.common.XmlParser.XmlElement;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * The filter of one stored bucket metrics configuration, read back from the form {@link S3MetricsConfiguration}
 * stored it in: which objects' requests the configuration's metrics count. A configuration without a filter counts
 * every request to the bucket, bucket-level ones included. A filter, by prefix, tags or access point, counts only
 * requests that name an object, so a bucket-level request such as a listing is not counted by it, and one with an
 * {@code AccessPointArn} only those made through that access point.
 */
record S3MetricsFilterSpec(String id, String prefix, Map<String, String> tags, String accessPointArn) {

    /** Empty when the stored document names no id. */
    static Optional<S3MetricsFilterSpec> parse(String storedConfiguration) {
        XmlElement root = XmlParser.parseDocumentElementTree(
                "<MetricsConfiguration>" + storedConfiguration + "</MetricsConfiguration>");
        XmlElement id = root == null ? null : root.child("Id");
        if (id == null || id.text().isBlank()) {
            return Optional.empty();
        }
        String prefix = null;
        String accessPointArn = null;
        Map<String, String> tags = new LinkedHashMap<>();
        XmlElement filter = root.child("Filter");
        if (filter != null) {
            XmlElement conjunction = filter.child("And");
            for (XmlElement predicate : conjunction != null ? conjunction.children() : filter.children()) {
                switch (predicate.name()) {
                    case "Prefix" -> prefix = predicate.rawText();
                    case "AccessPointArn" -> accessPointArn = predicate.text();
                    case "Tag" -> {
                        XmlElement key = predicate.child("Key");
                        XmlElement value = predicate.child("Value");
                        if (key != null && value != null) {
                            tags.put(key.rawText(), value.rawText());
                        }
                    }
                    default -> { }
                }
            }
        }
        return Optional.of(new S3MetricsFilterSpec(id.text(), prefix, Map.copyOf(tags), accessPointArn));
    }

    /**
     * Whether a request to the object {@code key} (null: the bucket itself) holding {@code objectTags} counts, made
     * through the access point {@code madeThrough}, or to the bucket for null.
     */
    boolean matches(String key, Map<String, String> objectTags, String madeThrough) {
        if (prefix == null && tags.isEmpty() && accessPointArn == null) {
            return true;
        }
        if (key == null || key.isEmpty() || accessPointArn != null && !accessPointArn.equals(madeThrough)) {
            return false;
        }
        if (prefix != null && !key.startsWith(prefix)) {
            return false;
        }
        for (Map.Entry<String, String> tag : tags.entrySet()) {
            if (!tag.getValue().equals(objectTags.get(tag.getKey()))) {
                return false;
            }
        }
        return true;
    }

    boolean needsObjectTags() {
        return !tags.isEmpty();
    }
}
