package io.floci.aws.services.ssm;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.ssm.model.Parameter;
import io.floci.aws.services.ssm.model.SsmAssociation;
import io.floci.aws.services.ssm.model.SsmDocument;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Tags are an authorization input: a refused store write must leave every reader the tags the store holds, for a
 * parameter, a document (through both of its tag paths) and an association, read through the service and through what
 * IAM reads ({@link SsmService#storedTags}).
 */
class SsmTagCommitTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final Map<String, String> SEED = Map.of("env", "prod", "team", "blue");
    private static final String PARAMETER = "/app/tagged";
    private static final String DOCUMENT = "tagged-doc";
    private static final String ASSOCIATION = "assoc-tagged";

    enum Kind { PARAMETER, DOCUMENT, DOCUMENT_LEGACY_PATH, ASSOCIATION }

    private final AtomicBoolean refuse = new AtomicBoolean();
    private Refusing<Parameter> parameters;
    private SsmService service;

    private final class Refusing<V> extends InMemoryStorage<String, V> {
        @Override
        public synchronized void put(String key, V value) {
            refuseWhenAsked();
            super.put(key, value);
        }

        @Override
        public synchronized void putAllAtomically(Map<String, V> entries) {
            refuseWhenAsked();
            super.putAllAtomically(entries);
        }

        private void refuseWhenAsked() {
            if (refuse.get()) {
                throw new IllegalStateException("the store refused the write");
            }
        }
    }

    @BeforeEach
    void setUp() {
        parameters = new Refusing<>();
        Refusing<SsmDocument> documents = new Refusing<>();
        Refusing<SsmAssociation> associations = new Refusing<>();
        service = new SsmService(parameters, new InMemoryStorage<>(), new InMemoryStorage<>(), documents,
                new InMemoryStorage<>(), associations, 5, new RegionResolver(REGION, ACCOUNT));
        service.putParameter(PARAMETER, "v", "String", null, false, SEED, REGION);
        service.createDocument(DOCUMENT, "{}", "Command", SEED, REGION);
        SsmAssociation association = new SsmAssociation();
        association.setAssociationId(ASSOCIATION);
        association.setTags(SEED);
        associations.put(REGION + "::" + ASSOCIATION, association);
    }

    private String arn(Kind kind) {
        String prefix = "arn:aws:ssm:" + REGION + ":" + ACCOUNT + ":";
        return switch (kind) {
            case PARAMETER -> prefix + "parameter" + PARAMETER;
            case DOCUMENT, DOCUMENT_LEGACY_PATH -> prefix + "document/" + DOCUMENT;
            case ASSOCIATION -> prefix + "association/" + ASSOCIATION;
        };
    }

    private void tag(Kind kind, Map<String, String> tags) {
        switch (kind) {
            case PARAMETER -> service.addTagsToResource("Parameter", PARAMETER, tags, REGION);
            case DOCUMENT -> service.addTagsToResource("Document", DOCUMENT, tags, REGION);
            case DOCUMENT_LEGACY_PATH -> service.addDocumentTags(DOCUMENT, tags, REGION);
            case ASSOCIATION -> service.addTagsToResource("Association", ASSOCIATION, tags, REGION);
        }
    }

    private void untag(Kind kind, List<String> keys) {
        switch (kind) {
            case PARAMETER -> service.removeTagsFromResource("Parameter", PARAMETER, keys, REGION);
            case DOCUMENT -> service.removeTagsFromResource("Document", DOCUMENT, keys, REGION);
            case DOCUMENT_LEGACY_PATH -> service.removeDocumentTags(DOCUMENT, keys, REGION);
            case ASSOCIATION -> service.removeTagsFromResource("Association", ASSOCIATION, keys, REGION);
        }
    }

    private Map<String, String> listed(Kind kind) {
        return switch (kind) {
            case PARAMETER -> service.listTagsForResource("Parameter", PARAMETER, REGION);
            case DOCUMENT -> service.listTagsForResource("Document", DOCUMENT, REGION);
            case DOCUMENT_LEGACY_PATH -> service.listDocumentTags(DOCUMENT, REGION);
            case ASSOCIATION -> service.listTagsForResource("Association", ASSOCIATION, REGION);
        };
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aRefusedTagWriteLeavesTheNextAuthorizationTheTagsTheStoreHolds(Kind kind) {
        refuse.set(true);

        assertThrows(IllegalStateException.class, () -> tag(kind, Map.of("env", "dev", "extra", "x")));

        assertEquals(SEED, new LinkedHashMap<>(listed(kind)));
        assertEquals(SEED, service.storedTags(arn(kind)));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aRefusedUntagLeavesTheTagInPlaceForTheNextAuthorization(Kind kind) {
        refuse.set(true);

        assertThrows(IllegalStateException.class, () -> untag(kind, List.of("env", "team")));

        assertEquals(SEED, new LinkedHashMap<>(listed(kind)));
        assertEquals(SEED, service.storedTags(arn(kind)));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aWriteAfterARefusedOneStartsFromTheTagsTheStoreHolds(Kind kind) {
        refuse.set(true);
        assertThrows(IllegalStateException.class, () -> tag(kind, Map.of("env", "dev")));
        assertThrows(IllegalStateException.class, () -> untag(kind, List.of("team")));
        refuse.set(false);

        tag(kind, Map.of("owner", "ops"));

        Map<String, String> expected = Map.of("env", "prod", "team", "blue", "owner", "ops");
        assertEquals(expected, new LinkedHashMap<>(listed(kind)));
        assertEquals(expected, service.storedTags(arn(kind)));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aSuccessfulWriteIsSeenByTheNextAuthorization(Kind kind) {
        tag(kind, Map.of("env", "dev"));
        untag(kind, List.of("team"));

        assertEquals(Map.of("env", "dev"), service.storedTags(arn(kind)));
    }

    @Test
    void aParametersTagMapAReaderTookIsNotChangedByALaterWrite() {
        Map<String, String> before = parameters.scan(key -> true).getFirst().getTags();

        service.addTagsToResource("Parameter", PARAMETER, Map.of("env", "dev"), REGION);
        Map<String, String> middle = parameters.scan(key -> true).getFirst().getTags();
        service.removeTagsFromResource("Parameter", PARAMETER, List.of("team"), REGION);

        assertEquals(SEED, before);
        assertEquals(Map.of("env", "dev", "team", "blue"), middle);
        assertNotSame(before, middle);
        assertThrows(UnsupportedOperationException.class, () -> middle.put("late", "write"));
    }
}
