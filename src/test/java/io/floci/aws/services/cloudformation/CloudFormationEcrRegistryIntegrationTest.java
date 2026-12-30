package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.ecr.EcrClient;
import software.amazon.awssdk.services.ecr.model.EncryptionType;
import software.amazon.awssdk.services.ecr.model.ImageTagMutability;
import software.amazon.awssdk.services.ecr.model.ImageTagMutabilityExclusionFilter;
import software.amazon.awssdk.services.ecr.model.PullThroughCacheRule;
import software.amazon.awssdk.services.ecr.model.PullThroughCacheRuleNotFoundException;
import software.amazon.awssdk.services.ecr.model.RCTAppliedFor;
import software.amazon.awssdk.services.ecr.model.RegistryScanningConfiguration;
import software.amazon.awssdk.services.ecr.model.ReplicationRule;
import software.amazon.awssdk.services.ecr.model.RepositoryCreationTemplate;
import software.amazon.awssdk.services.ecr.model.ScanFrequency;
import software.amazon.awssdk.services.ecr.model.ScanType;

import java.util.List;
import java.util.UUID;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The registry settings, creation templates and pull through cache rules of ECR in a stack, read through the SDK. */
@QuarkusTest
class CloudFormationEcrRegistryIntegrationTest {

    // A Region of its own: the replication and scanning configurations are the registry's only ones there.
    private static final Region REGION = Region.EU_NORTH_1;
    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/" + REGION + "/cloudformation/aws4_request";

    private final String id = "r" + UUID.randomUUID().toString().substring(0, 8);
    private final String stackName = "cfn-ecr-registry-" + id;
    private CloudFormationClient cfn;
    private EcrClient ecr;

    @BeforeEach
    void clients() {
        cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", REGION);
        ecr = AwsTestClients.create(EcrClient.builder(), "test", REGION);
    }

    @AfterEach
    void closeClients() {
        ecr.close();
        cfn.close();
    }

    @Test
    void theReplicationConfigurationIsPutChangedAndClearedWithTheStack() {
        String before = replication("us-west-2", "{\"Enabled\": \"true\"}");
        Stack stack = CfnStackWaits.createStack(cfn, stackName, template(before, ""), "CREATE_COMPLETE");
        assertEquals("000000000000", CfnStackWaits.output(stack, "Ref"));
        List<ReplicationRule> made = replicationRules();
        assertEquals("us-west-2", made.getFirst().destinations().getFirst().region());
        assertEquals("000000000000", made.getFirst().destinations().getFirst().registryId());
        assertEquals("prod", made.getFirst().repositoryFilters().getFirst().filter());
        assertTrue(made.getFirst().deleteReplication().enabled());

        String after = replication("us-east-2", "{\"Enabled\": false}");
        CfnStackWaits.updateStack(cfn, stackName, template(after, CfnStackWaits.failingResourceAfter("It")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(made, replicationRules());
        CfnStackWaits.updateStack(cfn, stackName, template(after, ""), "UPDATE_COMPLETE");
        assertEquals("us-east-2", replicationRules().getFirst().destinations().getFirst().region());

        CfnStackWaits.deleteStack(cfn, stackName);
        assertEquals(List.of(), replicationRules());
    }

    private static String replication(String region, String deletion) {
        return """
                "AWS::ECR::ReplicationConfiguration", "Properties": {"ReplicationConfiguration": {"Rules": [{
                    "Destinations": [{"Region": "%s", "RegistryId": {"Ref": "AWS::AccountId"}}],
                    "RepositoryFilters": [{"Filter": "prod", "FilterType": "PREFIX_MATCH"}],
                    "DeleteReplication": %s}]}}""".formatted(region, deletion);
    }

    private List<ReplicationRule> replicationRules() {
        return ecr.describeRegistry(request -> { }).replicationConfiguration().rules();
    }

    @Test
    void theScanningConfigurationIsPutChangedAndResetWithTheStack() {
        CfnStackWaits.createStack(cfn, stackName, template(scanning("ENHANCED", "CONTINUOUS_SCAN"), ""),
                "CREATE_COMPLETE");
        RegistryScanningConfiguration made = scanningConfiguration();
        assertEquals(ScanType.ENHANCED, made.scanType());
        assertEquals(ScanFrequency.CONTINUOUS_SCAN, made.rules().getFirst().scanFrequency());
        assertEquals("*", made.rules().getFirst().repositoryFilters().getFirst().filter());

        String after = scanning("BASIC", "SCAN_ON_PUSH");
        CfnStackWaits.updateStack(cfn, stackName, template(after, CfnStackWaits.failingResourceAfter("It")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(made, scanningConfiguration());
        CfnStackWaits.updateStack(cfn, stackName, template(after, ""), "UPDATE_COMPLETE");
        assertEquals(ScanType.BASIC, scanningConfiguration().scanType());

        CfnStackWaits.deleteStack(cfn, stackName);
        assertEquals(ScanType.BASIC, scanningConfiguration().scanType());
        assertEquals(List.of(), scanningConfiguration().rules());
    }

    private static String scanning(String type, String frequency) {
        return """
                "AWS::ECR::RegistryScanningConfiguration", "Properties": {"ScanType": "%s", "Rules": [{
                    "ScanFrequency": "%s", "RepositoryFilters": [{"Filter": "*", "FilterType": "WILDCARD"}]}]}"""
                .formatted(type, frequency);
    }

    private RegistryScanningConfiguration scanningConfiguration() {
        return ecr.getRegistryScanningConfiguration(request -> { }).scanningConfiguration();
    }

    @Test
    void aCreationTemplateIsMadeChangedReplacedAndRemovedWithTheStack() {
        String before = "\"AppliedFor\": [\"REPLICATION\"], \"Description\": \"before\","
                + "\"ImageTagMutability\": \"IMMUTABLE_WITH_EXCLUSION\", \"ImageTagMutabilityExclusionFilters\": ["
                + "{\"ImageTagMutabilityExclusionFilterType\": \"WILDCARD\","
                + " \"ImageTagMutabilityExclusionFilterValue\": \"dev-*\"}],"
                + "\"RepositoryPolicy\": \"{}\", \"LifecyclePolicy\": \"{}\","
                + "\"CustomRoleArn\": \"arn:aws:iam::000000000000:role/ecr\","
                + "\"EncryptionConfiguration\": {\"EncryptionType\": \"KMS\"},"
                + "\"ResourceTags\": [{\"Key\": \"stage\", \"Value\": \"old\"}]";
        CfnStackWaits.createStack(cfn, stackName, template(creationTemplate(id, before), ""), "CREATE_COMPLETE");
        RepositoryCreationTemplate made = creationTemplates(id).getFirst();
        assertEquals("before", made.description());
        assertEquals(ImageTagMutability.IMMUTABLE_WITH_EXCLUSION, made.imageTagMutability());
        assertEquals(List.of(ImageTagMutabilityExclusionFilter.builder().filterType("WILDCARD").filter("dev-*").build()),
                made.imageTagMutabilityExclusionFilters());
        assertEquals(EncryptionType.KMS, made.encryptionConfiguration().encryptionType());
        assertEquals("arn:aws:iam::000000000000:role/ecr", made.customRoleArn());
        assertEquals("stage", made.resourceTags().getFirst().key());

        String after = "\"AppliedFor\": [\"CREATE_ON_PUSH\"]";
        CfnStackWaits.updateStack(cfn, stackName, template(creationTemplate(id, after),
                CfnStackWaits.failingResourceAfter("It")), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(made, creationTemplates(id).getFirst().toBuilder().updatedAt(made.updatedAt()).build());

        CfnStackWaits.updateStack(cfn, stackName, template(creationTemplate(id, after), ""), "UPDATE_COMPLETE");
        RepositoryCreationTemplate updated = creationTemplates(id).getFirst();
        assertEquals(List.of(RCTAppliedFor.CREATE_ON_PUSH), updated.appliedFor());
        assertNull(updated.description());
        assertNull(updated.customRoleArn());
        assertNull(updated.repositoryPolicy());
        assertNull(updated.lifecyclePolicy());
        assertEquals(ImageTagMutability.MUTABLE, updated.imageTagMutability());
        assertEquals(List.of(), updated.imageTagMutabilityExclusionFilters());
        assertEquals(EncryptionType.AES256, updated.encryptionConfiguration().encryptionType());
        assertEquals(List.of(), updated.resourceTags());

        CfnStackWaits.updateStack(cfn, stackName, template(creationTemplate(id + "/next", after), ""),
                "UPDATE_COMPLETE");
        assertEquals(List.of(), creationTemplates(id));
        assertEquals(1, creationTemplates(id + "/next").size());

        CfnStackWaits.deleteStack(cfn, stackName);
        assertEquals(List.of(), creationTemplates(id + "/next"));
    }

    private static String creationTemplate(String prefix, String properties) {
        return "\"AWS::ECR::RepositoryCreationTemplate\", \"Properties\": {\"Prefix\": \"" + prefix + "\", "
                + properties + "}";
    }

    private List<RepositoryCreationTemplate> creationTemplates(String prefix) {
        return ecr.describeRepositoryCreationTemplates(request -> request.prefixes(prefix))
                .repositoryCreationTemplates();
    }

    @Test
    void aPullThroughCacheRuleIsMadeReplacedAndRemovedWithTheStack() {
        Stack stack = CfnStackWaits.createStack(cfn, stackName, template(cacheRule(id, "quay.io"), ""),
                "CREATE_COMPLETE");
        assertEquals(id, CfnStackWaits.output(stack, "Ref"));
        assertEquals("quay.io", cacheRule(id).upstreamRegistryUrl());

        CfnStackWaits.updateStack(cfn, stackName, template(cacheRule(id, "registry.k8s.io"), ""),
                "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stackName, CFN_AUTH), containsString("custom-named resource"));
        assertEquals("quay.io", cacheRule(id).upstreamRegistryUrl());

        CfnStackWaits.updateStack(cfn, stackName, template(cacheRule(id + "/k8s", "registry.k8s.io"), ""),
                "UPDATE_COMPLETE");
        assertEquals("registry.k8s.io", cacheRule(id + "/k8s").upstreamRegistryUrl());
        assertThrows(PullThroughCacheRuleNotFoundException.class, () -> cacheRule(id));

        CfnStackWaits.deleteStack(cfn, stackName);
        assertThrows(PullThroughCacheRuleNotFoundException.class, () -> cacheRule(id + "/k8s"));
    }

    private static String cacheRule(String prefix, String upstream) {
        return """
                "AWS::ECR::PullThroughCacheRule", "Properties": {"EcrRepositoryPrefix": "%s",
                    "UpstreamRegistryUrl": "%s"}""".formatted(prefix, upstream);
    }

    private PullThroughCacheRule cacheRule(String prefix) {
        return ecr.describePullThroughCacheRules(request -> request.ecrRepositoryPrefixes(prefix))
                .pullThroughCacheRules().getFirst();
    }

    private static String template(String typeAndProperties, String more) {
        return "{\"Resources\": {\"It\": {\"Type\": " + typeAndProperties + "}" + more
                + "}, \"Outputs\": {\"Ref\": {\"Value\": {\"Ref\": \"It\"}}}}";
    }
}
