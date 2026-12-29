package io.floci.aws.services.ssm;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.ssm.model.Parameter;
import io.floci.aws.services.ssm.model.SsmAssociation;
import io.floci.aws.services.ssm.model.SsmDocument;
import io.floci.aws.testing.RefusingStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.TagCommitAssertions.assertRefusedWritesLeaveTags;
import static io.floci.aws.testing.TagCommitAssertions.assertWritesReplaceTheMap;
import static io.floci.aws.testing.TagCommitAssertions.tags;

/**
 * Tags are an authorization input: a refused store write must leave every reader the tags the store holds, for a
 * parameter, a document (through both of its tag paths) and an association, read through the service and through what
 * IAM reads ({@link SsmService#storedTags}).
 */
class SsmTagCommitTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String PARAMETER = "/app/tagged";
    private static final String DOCUMENT = "tagged-doc";
    private static final String ASSOCIATION = "assoc-tagged";

    enum Kind { PARAMETER, DOCUMENT, DOCUMENT_LEGACY_PATH, ASSOCIATION }

    private final RefusingStore<Parameter> parameters = new RefusingStore<>();
    private final RefusingStore<SsmDocument> documents = new RefusingStore<>();
    private final RefusingStore<SsmAssociation> associations = new RefusingStore<>();
    private SsmService service;

    @BeforeEach
    void setUp() {
        service = new SsmService(parameters, new InMemoryStorage<>(), new InMemoryStorage<>(), documents,
                new InMemoryStorage<>(), associations, 5, new RegionResolver(REGION, ACCOUNT));
        service.putParameter(PARAMETER, "v", "String", null, false, tags(), REGION);
        service.createDocument(DOCUMENT, "{}", "Command", tags(), REGION);
        SsmAssociation association = new SsmAssociation();
        association.setAssociationId(ASSOCIATION);
        association.setTags(tags());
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
    void aRefusedTagWriteLeavesTheTagsTheStoreHolds(Kind kind) {
        assertRefusedWritesLeaveTags(refuse -> List.of(parameters, documents, associations)
                        .forEach(store -> store.refuse(refuse)), tags -> tag(kind, tags), keys -> untag(kind, keys),
                () -> service.storedTags(arn(kind)), () -> new LinkedHashMap<>(listed(kind)));
    }

    @Test
    void aWriteReplacesTheMapOfAParameterWhole() {
        assertWritesReplaceTheMap(() -> parameters.scan(key -> true).getFirst().getTags(),
                tags -> tag(Kind.PARAMETER, tags), keys -> untag(Kind.PARAMETER, keys));
    }
}
