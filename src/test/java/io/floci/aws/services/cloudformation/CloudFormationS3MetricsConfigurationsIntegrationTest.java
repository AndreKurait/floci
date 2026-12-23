package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.MetricsConfiguration;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class CloudFormationS3MetricsConfigurationsIntegrationTest {
    private final String stack = "bucket-metrics-" + UUID.randomUUID();
    private CloudFormationClient cfn;
    private S3Client s3;
    private String bucket;

    @BeforeEach
    void clients() {
        String account = String.format(Locale.ROOT, "%012d",
                ThreadLocalRandom.current().nextLong(1, 1_000_000_000_000L));
        cfn = AwsTestClients.create(CloudFormationClient.builder(), account, Region.US_EAST_1);
        s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), account, Region.US_EAST_1);
    }

    @AfterEach
    void cleanup() {
        try {
            if (cfn.describeStacks().stacks().stream().anyMatch(value -> stack.equals(value.stackName()))) {
                CfnStackWaits.deleteStack(cfn, stack);
            }
        } finally {
            s3.close();
            cfn.close();
        }
    }

    @Test
    void declaredConfigurationsAreReturnedByGetAndListWithTheirFilters() {
        ObjectNode template = template();
        ArrayNode configurations = configurations(template);
        configurations.addObject().put("Id", "everything");
        configurations.addObject().put("Id", "logs").put("Prefix", "logs/");
        ObjectNode scoped = configurations.addObject().put("Id", "scoped").put("Prefix", "p/");
        scoped.putArray("TagFilters").addObject().put("Key", "team").put("Value", "blue");
        configurations.addObject().put("Id", "tagged").putArray("TagFilters").addObject()
                .put("Key", "env").put("Value", "dev");
        CfnStackWaits.createStack(cfn, stack, template.toString(), "CREATE_COMPLETE");

        assertEquals(List.of("everything", "logs", "scoped", "tagged"), ids());
        assertNull(configuration("everything").filter());
        assertEquals("logs/", configuration("logs").filter().prefix());
        assertEquals("p/", configuration("scoped").filter().and().prefix());
        assertEquals("team", configuration("scoped").filter().and().tags().getFirst().key());
        assertEquals("blue", configuration("scoped").filter().and().tags().getFirst().value());
        assertEquals("env", configuration("tagged").filter().tag().key());
    }

    @Test
    void anUpdateRemovesTheIdsItDropsAndKeepsOnesAddedThroughS3() {
        ObjectNode template = template();
        configurations(template).addObject().put("Id", "keep").put("Prefix", "a/");
        configurations(template).addObject().put("Id", "drop");
        CfnStackWaits.createStack(cfn, stack, template.toString(), "CREATE_COMPLETE");
        s3.putBucketMetricsConfiguration(request -> request.bucket(bucket).id("external")
                .metricsConfiguration(MetricsConfiguration.builder().id("external").build()));

        ObjectNode updated = template();
        configurations(updated).addObject().put("Id", "keep").put("Prefix", "b/");
        configurations(updated).addObject().put("Id", "added");
        CfnStackWaits.updateStack(cfn, stack, updated.toString(), "UPDATE_COMPLETE");

        assertEquals(List.of("added", "external", "keep"), ids());
        assertEquals("b/", configuration("keep").filter().prefix());

        ObjectNode removed = template();
        removed.withObject("/Resources/Bucket/Properties").remove("MetricsConfigurations");
        removed.withObject("/Resources/Bucket/Properties").putArray("Tags")
                .addObject().put("Key", "generation").put("Value", "next");
        CfnStackWaits.updateStack(cfn, stack, removed.toString(), "UPDATE_COMPLETE");

        assertEquals(List.of("external"), ids());
    }

    @Test
    void aFailedUpdatePutsTheConfigurationsBack() {
        ObjectNode template = template();
        configurations(template).addObject().put("Id", "original").put("Prefix", "o/");
        CfnStackWaits.createStack(cfn, stack, template.toString(), "CREATE_COMPLETE");

        ObjectNode failed = template();
        configurations(failed).addObject().put("Id", "attempted");
        ObjectNode secret = failed.withObject("/Resources").putObject("Failure");
        secret.put("Type", "AWS::SecretsManager::Secret").put("DependsOn", "Bucket");
        secret.putObject("Properties").put("SecretString", "explicit")
                .putObject("GenerateSecretString").put("PasswordLength", 32);
        CfnStackWaits.updateStack(cfn, stack, failed.toString(), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(List.of("original"), ids());
        assertEquals("o/", configuration("original").filter().prefix());
    }

    @Test
    void aConfigurationWithoutAnIdFailsTheBucketAndLeavesNothingBehind() {
        ObjectNode template = template();
        configurations(template).addObject().put("Prefix", "logs/");
        CfnStackWaits.createStack(cfn, stack, template.toString(), "ROLLBACK_COMPLETE");

        assertTrue(cfn.describeStackEvents(request -> request.stackName(stack)).stackEvents().stream()
                        .anyMatch(event -> "Bucket".equals(event.logicalResourceId())
                                && "CREATE_FAILED".equals(event.resourceStatusAsString())
                                && event.resourceStatusReason().contains("required key [Id] not found")),
                "Expected CREATE_FAILED for Bucket naming the missing Id");
        assertTrue(s3.listBuckets().buckets().isEmpty(), "Creation rollback must remove the bucket");
    }

    private List<String> ids() {
        return s3.listBucketMetricsConfigurations(request -> request.bucket(bucket)).metricsConfigurationList()
                .stream().map(MetricsConfiguration::id).sorted().toList();
    }

    private MetricsConfiguration configuration(String id) {
        return s3.getBucketMetricsConfiguration(request -> request.bucket(bucket).id(id)).metricsConfiguration();
    }

    private ObjectNode template() {
        bucket = bucket != null ? bucket : "metrics-" + UUID.randomUUID();
        ObjectNode template = JacksonConfig.jsonMapper().createObjectNode();
        template.putObject("Resources").putObject("Bucket").put("Type", "AWS::S3::Bucket")
                .putObject("Properties").put("BucketName", bucket);
        return template;
    }

    private static ArrayNode configurations(ObjectNode template) {
        ObjectNode properties = template.withObject("/Resources/Bucket/Properties");
        return properties.has("MetricsConfigurations")
                ? (ArrayNode) properties.get("MetricsConfigurations") : properties.putArray("MetricsConfigurations");
    }
}
