package io.floci.aws.services.dynamodb;

import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.testing.RefusingStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.floci.aws.testing.TagCommitAssertions.assertRefusedWritesLeaveTags;
import static io.floci.aws.testing.TagCommitAssertions.assertWritesReplaceTheMap;
import static io.floci.aws.testing.TagCommitAssertions.tags;

/** Tags are an authorization input: a refused store write must leave every reader the tags the store holds. */
class DynamoDbTagCommitTest {
    private static final String REGION = "us-east-1";

    private RefusingStore<TableDefinition> tables;
    private DynamoDbService service;
    private String arn;

    @BeforeEach
    void setUp() {
        tables = new RefusingStore<>();
        service = new DynamoDbService(tables);
        arn = service.createTable("tagged", List.of(new KeySchemaElement("pk", "HASH")),
                List.of(new AttributeDefinition("pk", "S")), 5L, 5L, REGION).getTableArn();
        service.tagResource(arn, tags(), REGION);
    }

    @Test
    void aRefusedTagWriteLeavesTheTagsTheStoreHolds() {
        assertRefusedWritesLeaveTags(tables::refuse, tags -> service.tagResource(arn, tags, REGION),
                keys -> service.untagResource(arn, keys, REGION), () -> service.storedTags(arn),
                () -> service.listTagsOfResource(arn, REGION));
    }

    @Test
    void aWriteReplacesTheMapWhole() {
        assertWritesReplaceTheMap(() -> tables.scan(key -> true).getFirst().getTags(),
                tags -> service.tagResource(arn, tags, REGION), keys -> service.untagResource(arn, keys, REGION));
    }
}
