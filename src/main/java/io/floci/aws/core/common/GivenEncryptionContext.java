package io.floci.aws.core.common;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The encryption context the request being served gives for its service's requests to AWS KMS: its pairs, the namespace
 * of the service it is for, null where it gives none, and the context of each resource it encrypted something for, by
 * ARN.
 */
public record GivenEncryptionContext(String namespace, Map<String, String> pairs,
                                     Map<String, Map<String, String>> pending) {

    public GivenEncryptionContext(String namespace, Map<String, String> pairs) {
        this(namespace, pairs, new ConcurrentHashMap<>());
    }

    /** What a request gives that names no context. */
    public static GivenEncryptionContext nothing() {
        return new GivenEncryptionContext(null, Map.of());
    }
}
