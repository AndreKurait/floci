package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.BoundedMaps;
import org.jboss.logging.Logger;

import java.util.BitSet;
import java.util.List;
import java.util.Map;

/**
 * Masks the sensitive data of log events with asterisks, one for each character, as the data protection policies of
 * their log group say: "If a log group has both its own data protection policy and an account-level data protection
 * policy, the two policies are cumulative".
 */
final class SensitiveDataMasker {

    private static final Logger LOG = Logger.getLogger(SensitiveDataMasker.class);
    private static final SensitiveDataMasker NONE = new SensitiveDataMasker(List.of());
    /** A policy of another age of Floci that is none, and does not say what to mask: every character is. */
    private static final SensitiveDataMasker ALL =
            new SensitiveDataMasker(List.of(SensitiveDataPattern.custom("(?s:.+)")));
    /** Compiled policies by their document, which each batch of events reads again. */
    private static final Map<String, SensitiveDataMasker> COMPILED = BoundedMaps.leastRecentlyUsed(100);

    private final List<SensitiveDataPattern> patterns;

    private SensitiveDataMasker(List<SensitiveDataPattern> patterns) {
        this.patterns = patterns;
    }

    /** The masker of the policies {@code documents} hold, one that masks nothing for none. */
    static SensitiveDataMasker of(List<String> documents) {
        return switch (documents.size()) {
            case 0 -> NONE;
            case 1 -> COMPILED.computeIfAbsent(documents.getFirst(), SensitiveDataMasker::compile);
            default -> new SensitiveDataMasker(documents.stream()
                    .map(document -> of(List.of(document)).patterns).flatMap(List::stream).toList());
        };
    }

    private static SensitiveDataMasker compile(String document) {
        try {
            return new SensitiveDataMasker(DataProtectionPolicyDocument.stored(document).patterns());
        } catch (AwsException e) {
            LOG.warnv("A stored data protection policy is not one, so log events are masked entirely until it is "
                    + "replaced or deleted: {0}", e.getMessage());
            return ALL;
        }
    }

    /** {@code text} with its sensitive data masked; the text itself where it has none. */
    String mask(String text) {
        if (text == null || patterns.isEmpty()) {
            return text;
        }
        BitSet found = new BitSet(text.length());
        patterns.forEach(pattern -> pattern.find(text, found));
        if (found.isEmpty()) {
            return text;
        }
        StringBuilder masked = new StringBuilder(text);
        found.stream().forEach(index -> masked.setCharAt(index, '*'));
        return masked.toString();
    }
}
