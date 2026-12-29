package io.floci.aws.services.amazonmq;

import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.core.SdkPojo;
import software.amazon.awssdk.services.mq.MqClient;
import software.amazon.awssdk.services.mq.model.Configuration;
import software.amazon.awssdk.services.mq.model.ConfigurationRevision;
import software.amazon.awssdk.services.mq.model.CreateConfigurationResponse;
import software.amazon.awssdk.services.mq.model.DescribeConfigurationResponse;
import software.amazon.awssdk.services.mq.model.DescribeConfigurationRevisionResponse;
import software.amazon.awssdk.services.mq.model.EngineType;
import software.amazon.awssdk.services.mq.model.ListConfigurationRevisionsResponse;
import software.amazon.awssdk.services.mq.model.ListConfigurationsResponse;
import software.amazon.awssdk.services.mq.model.UpdateConfigurationResponse;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Amazon MQ configurations and their revisions through the SDK, in an account of the test's own. */
@QuarkusTest
class AmazonMqConfigurationSdkIntegrationTest {

    private static final String VERSION = "3.13";

    @RegisterExtension
    final TestAccount account = new TestAccount();
    private final MqClient mq = account.client(MqClient.builder());

    @Test
    void independentConfigurationsRetainEveryRevisionAndListMetadata() {
        CreateConfigurationResponse a = create("lineage-a", "a");
        CreateConfigurationResponse b = create("lineage-b", "b");
        DescribeConfigurationRevisionResponse a1 = revision(a, 1);
        DescribeConfigurationRevisionResponse b1 = revision(b, 1);
        assertEquals(a1.data(), b1.data());
        assertDocument(a1, """
                # Management header is set to true to enable Content-Type-Options, Frame-Options, and HSTS headers by default
                secure.management.http.headers.enabled = true
                # Default RabbitMQ delivery acknowledgement timeout is 30 minutes
                consumer_timeout = 1800000
                """, "Auto-generated default for lineage-a on RabbitMQ " + VERSION);

        append(a, "consumer_timeout = 3600000\n", "a-second", 2);
        DescribeConfigurationRevisionResponse a2 = revision(a, 2);
        append(b, "heartbeat = 120\n", "b-second", 2);
        DescribeConfigurationRevisionResponse b2 = revision(b, 2);
        append(a, "consumer_timeout = 1800000\n", "a-third", 3);
        DescribeConfigurationRevisionResponse a3 = revision(a, 3);
        assertDocument(a2, "consumer_timeout = 3600000\n", "a-second");
        assertDocument(a3, "consumer_timeout = 1800000\n", "a-third");
        assertDocument(b2, "heartbeat = 120\n", "b-second");

        assertSdkFieldsEqual(a1, revision(a, 1));
        assertSdkFieldsEqual(a2, revision(a, 2));
        assertSdkFieldsEqual(a3, revision(a, 3));
        assertSdkFieldsEqual(b1, revision(b, 1));
        assertSdkFieldsEqual(b2, revision(b, 2));
        assertEquals(List.of(1, 2, 3), revisions(a));
        assertEquals(List.of(1, 2), revisions(b));
        assertListed(a, "a", 3);
        assertListed(b, "b", 2);
    }

    @Test
    void describeUsesTypedEnumsAndPreservesCreationIdentity() {
        CreateConfigurationResponse created = create("metadata", "metadata");
        DescribeConfigurationResponse first = describe(created);
        // AWS spells both unlike the SDK's own values.
        assertEquals("RabbitMQ", first.engineTypeAsString());
        assertEquals("simple", first.authenticationStrategyAsString());
        assertEquals(VERSION, first.engineVersion());
        assertEquals("Auto-generated default for metadata on RabbitMQ " + VERSION, first.latestRevision().description());
        assertEquals(1, first.latestRevision().revision());
        assertNotNull(first.latestRevision().created());

        append(created, "heartbeat = 120\n", "stored-description", 2);

        DescribeConfigurationResponse second = describe(created);
        assertEquals(first.tags(), second.tags());
        assertEquals("stored-description", second.latestRevision().description());
        assertEquals(2, second.latestRevision().revision());
    }

    @Test
    void sameNameCanLabelTwoDistinctConfigurationIdentities() {
        CreateConfigurationResponse first = create("shared", "first");
        CreateConfigurationResponse second = create("shared", "second");
        assertNotEquals(first.id(), second.id());
        assertNotEquals(first.arn(), second.arn());
        assertEquals("shared", describe(first).name());
        assertEquals("shared", describe(second).name());
    }

    @Test
    void invalidNameIsRefusedWithoutPublishingAnOwnedConfiguration() {
        assertAwsError("BadRequestException", 400, () -> mq.createConfiguration(r -> r.name("in valid")
                .engineType(EngineType.RABBITMQ).engineVersion(VERSION)));
        assertEquals(List.of(), configurations());
    }

    @Test
    void invalidBase64DoesNotAdvanceOrReplaceTheStoredRevision() {
        CreateConfigurationResponse created = create("invalid-data", "invalid-data");
        append(created, "heartbeat = 120\n", "accepted", 2);
        DescribeConfigurationResponse before = describe(created);
        DescribeConfigurationRevisionResponse stored = revision(created, 2);

        assertAwsError("BadRequestException", 400, () -> mq.updateConfiguration(r -> r.configurationId(created.id())
                .data("not!base64").description("must-not-publish")));

        assertSdkFieldsEqual(before, describe(created));
        assertSdkFieldsEqual(stored, revision(created, 2));
        assertEquals(List.of(1, 2), revisions(created));
    }

    @Test
    void nonexistentConfigurationReturnsModeledNotFound() {
        assertAwsError("NotFoundException", 404, () -> mq.describeConfiguration(r -> r.configurationId("c-missing")));
        assertEquals(List.of(), configurations());
    }

    @Test
    void nonexistentRevisionDoesNotCreateOrAdvanceConfigurationState() {
        CreateConfigurationResponse created = create("missing-revision", "missing-revision");
        DescribeConfigurationResponse before = describe(created);

        assertAwsError("NotFoundException", 404, () -> mq.describeConfigurationRevision(r -> r
                .configurationId(created.id()).configurationRevision("2")));

        assertSdkFieldsEqual(before, describe(created));
        assertEquals(List.of(1), revisions(created));
    }

    @Test
    void deletedIdentityRejectsUpdateAndLeavesItsSiblingUnchanged() {
        CreateConfigurationResponse deleted = create("retired", "retired");
        CreateConfigurationResponse sibling = create("survivor", "survivor");
        append(deleted, "consumer_timeout = 1800000\n", "retired-second", 2);
        append(sibling, "heartbeat = 120\n", "survivor-second", 2);
        DescribeConfigurationResponse siblingBefore = describe(sibling);
        DescribeConfigurationRevisionResponse siblingRevision = revision(sibling, 2);

        assertEquals(deleted.id(), mq.deleteConfiguration(r -> r.configurationId(deleted.id())).configurationId());

        assertAwsError("ConflictException", 409, () -> mq.updateConfiguration(r -> r.configurationId(deleted.id())
                .data(encode("heartbeat = 60\n")).description("cannot-resurrect")));
        assertAwsError("NotFoundException", 404, () -> mq.describeConfiguration(r -> r.configurationId(deleted.id())));
        assertSdkFieldsEqual(siblingBefore, describe(sibling));
        assertSdkFieldsEqual(siblingRevision, revision(sibling, 2));
        assertEquals(List.of(sibling.id()), configurations().stream().map(Configuration::id).toList());
    }

    /** Creates a RabbitMQ configuration with the tag {@code slot}, and checks the answer and what is described then. */
    private CreateConfigurationResponse create(String name, String slot) {
        CreateConfigurationResponse created = mq.createConfiguration(r -> r.name(name).engineType(EngineType.RABBITMQ)
                .engineVersion(VERSION).tags(Map.of("slot", slot)));
        assertFalse(created.id().isBlank());
        assertTrue(created.arn().endsWith(":configuration:" + created.id()), created.arn());
        assertEquals(name, created.name());
        assertNotNull(created.created());
        assertEquals("simple", created.authenticationStrategyAsString());
        assertEquals(1, created.latestRevision().revision());
        assertEquals(Map.of("slot", slot), describe(created).tags());
        return created;
    }

    private DescribeConfigurationResponse describe(CreateConfigurationResponse created) {
        DescribeConfigurationResponse described = mq.describeConfiguration(r -> r.configurationId(created.id()));
        assertEquals(List.of(created.id(), created.arn(), created.created(), created.name()),
                List.of(described.id(), described.arn(), described.created(), described.name()));
        return described;
    }

    private DescribeConfigurationRevisionResponse revision(CreateConfigurationResponse created, int number) {
        DescribeConfigurationRevisionResponse revision = mq.describeConfigurationRevision(r -> r
                .configurationId(created.id()).configurationRevision(Integer.toString(number)));
        assertEquals(created.id(), revision.configurationId());
        assertNotNull(revision.created());
        return revision;
    }

    private void append(CreateConfigurationResponse created, String document, String description, int expected) {
        UpdateConfigurationResponse updated = mq.updateConfiguration(r -> r.configurationId(created.id())
                .data(encode(document)).description(description));
        assertEquals(List.of(created.id(), created.arn(), created.created(), created.name()),
                List.of(updated.id(), updated.arn(), updated.created(), updated.name()));
        assertEquals(expected, updated.latestRevision().revision());
        assertEquals(description, updated.latestRevision().description());
        assertNotNull(updated.latestRevision().created());
        assertEquals(List.of(), updated.warnings());
    }

    private List<Integer> revisions(CreateConfigurationResponse created) {
        ListConfigurationRevisionsResponse page = mq.listConfigurationRevisions(r -> r
                .configurationId(created.id()).maxResults(100));
        assertNull(page.nextToken());
        return page.revisions().stream().map(ConfigurationRevision::revision).toList();
    }

    private List<Configuration> configurations() {
        ListConfigurationsResponse page = mq.listConfigurations(r -> r.maxResults(100));
        assertNull(page.nextToken());
        return page.configurations();
    }

    private void assertListed(CreateConfigurationResponse created, String slot, int latest) {
        Configuration listed = configurations().stream().filter(row -> created.id().equals(row.id()))
                .findFirst().orElseThrow();
        assertEquals(created.arn(), listed.arn());
        assertEquals(Map.of("slot", slot), listed.tags());
        assertEquals(latest, listed.latestRevision().revision());
    }

    private static void assertSdkFieldsEqual(SdkPojo expected, SdkPojo actual) {
        assertTrue(expected.equalsBySdkFields(actual), () -> "Expected " + expected + " but received " + actual);
    }

    private static void assertDocument(DescribeConfigurationRevisionResponse revision, String document,
                                       String description) {
        assertEquals(document, new String(Base64.getDecoder().decode(revision.data()), StandardCharsets.UTF_8));
        assertEquals(description, revision.description());
    }

    private static String encode(String value) {
        return Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }
}
