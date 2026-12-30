package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.TestAccounts;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.OnFailure;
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

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The ECR registry types, creation templates and cache rules through a stack in an account of its own. */
@QuarkusTest
class CloudFormationEcrRegistryIntegrationTest {

    private static final String STACK = "cfn-ecr-registry";

    private record Settings(String name, ScanType scanType, ScanFrequency frequency, String destination,
                            boolean deletions) {
    }

    private static final Settings FIRST =
            new Settings("first", ScanType.ENHANCED, ScanFrequency.CONTINUOUS_SCAN, "us-west-2", true);
    private static final Settings SECOND =
            new Settings("second", ScanType.BASIC, ScanFrequency.SCAN_ON_PUSH, "eu-west-1", false);

    private final String account = TestAccounts.randomId();
    private final String authorization =
            "AWS4-HMAC-SHA256 Credential=" + account + "/20260205/us-east-1/cloudformation/aws4_request";
    private CloudFormationClient cfn;
    private EcrClient ecr;

    @BeforeEach
    void clients() {
        cfn = AwsTestClients.create(CloudFormationClient.builder(), account, Region.US_EAST_1);
        ecr = AwsTestClients.create(EcrClient.builder(), account, Region.US_EAST_1);
    }

    @AfterEach
    void close() {
        cfn.deleteStack(request -> request.stackName(STACK));
        ecr.close();
        cfn.close();
    }

    @Test
    void theRegistryHasWhatTheStackSetsUntilItIsDeleted() {
        Stack created = CfnStackWaits.createStack(cfn, STACK, template(FIRST, ""), "CREATE_COMPLETE");
        for (String id : List.of("Scanning", "ScanningId", "Replication", "ReplicationId")) {
            assertEquals(account, output(created, id), id);
        }
        assertEquals(principal("first"), output(created, "Exclusion"));
        assertRegistry(FIRST);

        update(template(SECOND, CfnStackWaits.failingResourceAfter("Exclusion")), "UPDATE_ROLLBACK_COMPLETE");
        assertRegistry(FIRST);
        update(template(SECOND, ""), "UPDATE_COMPLETE");
        assertRegistry(SECOND);
        update(template(FIRST, CfnStackWaits.failingResourceAfter("Exclusion")), "UPDATE_ROLLBACK_COMPLETE");
        assertRegistry(SECOND);

        assertTheDeletedStackLeavesTheDefaults();
    }

    @Test
    void theSettingsStayUnderAnotherLogicalId() {
        CfnStackWaits.createStack(cfn, STACK, template(FIRST, ""), "CREATE_COMPLETE");

        update(renamed(template(SECOND, CfnStackWaits.failingResourceAfter("Exclusion"))), "UPDATE_ROLLBACK_COMPLETE");
        assertRegistry(FIRST);
        update(renamed(template(SECOND, "")), "UPDATE_COMPLETE");
        assertRegistry(SECOND);

        assertTheDeletedStackLeavesTheDefaults();
    }

    /** The rollback of a create puts back what the registry had. A create that failed and was kept is reset. */
    @ParameterizedTest
    @CsvSource({"DELETE, , ENHANCED", "DO_NOTHING, RollbackStack, ENHANCED", "DO_NOTHING, DeleteStack, BASIC"})
    void aFailedCreateLeavesWhatTheRegistryHadUnlessItIsDeletedLater(OnFailure onFailure, String request,
                                                                     ScanType left) {
        ecr.putRegistryScanningConfiguration(put -> put.scanType(ScanType.ENHANCED));
        String id = cfn.createStack(create -> create.stackName(STACK).onFailure(onFailure)
                .templateBody(template(SECOND, CfnStackWaits.failingResourceAfter("Exclusion")))).stackId();
        if (request != null) {
            CfnStackWaits.awaitStatus(cfn, id, "CREATE_FAILED");
            assertRegistry(SECOND);
            if ("RollbackStack".equals(request)) {
                cfn.rollbackStack(rollback -> rollback.stackName(id));
            } else {
                cfn.deleteStack(delete -> delete.stackName(id));
            }
        }
        CfnStackWaits.awaitStatus(cfn, id, "DELETE_COMPLETE");

        assertEquals(RegistryScanningConfiguration.builder().scanType(left).rules(List.of()).build(), scanning());
        assertEquals(List.of(), replication());
        assertEquals(List.of(), principals());
    }

    /** {@code template} with another logical ID for the scanning configuration. */
    private static String renamed(String template) {
        return template.replace("\"Scanning", "\"Renamed");
    }

    private void assertTheDeletedStackLeavesTheDefaults() {
        CfnStackWaits.deleteStack(cfn, STACK);
        assertEquals(RegistryScanningConfiguration.builder().scanType(ScanType.BASIC).rules(List.of()).build(),
                scanning());
        assertEquals(List.of(), replication());
        assertEquals(List.of(), principals());
    }

    private void update(String template, String status) {
        CfnStackWaits.updateStack(cfn, STACK, template, status);
    }

    private void assertRegistry(Settings settings) {
        RegistryScanningConfiguration scanning = scanning();
        assertEquals(settings.scanType(), scanning.scanType());
        assertEquals(settings.frequency(), scanning.rules().getFirst().scanFrequency());
        assertEquals(settings.name() + "*", scanning.rules().getFirst().repositoryFilters().getFirst().filter());
        ReplicationRule rule = replication().getFirst();
        assertEquals(settings.destination(), rule.destinations().getFirst().region());
        assertEquals(account, rule.destinations().getFirst().registryId());
        assertEquals(settings.name(), rule.repositoryFilters().getFirst().filter());
        assertEquals(settings.deletions(), rule.deleteReplication().enabled());
        assertEquals(List.of(principal(settings.name())), principals());
    }

    private RegistryScanningConfiguration scanning() {
        return ecr.getRegistryScanningConfiguration(request -> { }).scanningConfiguration();
    }

    private List<ReplicationRule> replication() {
        return ecr.describeRegistry(request -> { }).replicationConfiguration().rules();
    }

    private List<String> principals() {
        return ecr.listPullTimeUpdateExclusions(request -> { }).pullTimeUpdateExclusions();
    }

    private String principal(String name) {
        return "arn:aws:iam::" + account + ":role/" + name;
    }

    /** {@code more} comes after the exclusion, which comes after the other two. */
    private static String template(Settings settings, String more) {
        return """
                {"Resources": {
                  "Scanning": {"Type": "AWS::ECR::RegistryScanningConfiguration", "Properties": {
                    "ScanType": "%2$s", "Rules": [{"ScanFrequency": "%3$s",
                      "RepositoryFilters": [{"Filter": "%1$s*", "FilterType": "WILDCARD"}]}]}},
                  "Replication": {"Type": "AWS::ECR::ReplicationConfiguration", "Properties": {
                    "ReplicationConfiguration": {"Rules": [{
                      "Destinations": [{"Region": "%4$s", "RegistryId": {"Ref": "AWS::AccountId"}}],
                      "RepositoryFilters": [{"Filter": "%1$s", "FilterType": "PREFIX_MATCH"}],
                      "DeleteReplication": {"Enabled": "%5$s"}}]}}},
                  "Exclusion": {"Type": "AWS::ECR::PullTimeUpdateExclusion",
                    "DependsOn": ["Scanning", "Replication"],
                    "Properties": {"PrincipalArn": {"Fn::Sub": "arn:aws:iam::${AWS::AccountId}:role/%1$s"}}}%6$s},
                 "Outputs": {
                  "Scanning": {"Value": {"Ref": "Scanning"}},
                  "ScanningId": {"Value": {"Fn::GetAtt": "Scanning.RegistryId"}},
                  "Replication": {"Value": {"Ref": "Replication"}},
                  "ReplicationId": {"Value": {"Fn::GetAtt": "Replication.RegistryId"}},
                  "Exclusion": {"Value": {"Ref": "Exclusion"}}}}"""
                .formatted(settings.name(), settings.scanType(), settings.frequency(), settings.destination(),
                        settings.deletions(), more);
    }

    @Test
    void aCreationTemplateIsMadeChangedReplacedAndRemovedWithTheStack() {
        String before = "\"AppliedFor\": [\"REPLICATION\"], \"Description\": \"before\","
                + "\"ImageTagMutability\": \"IMMUTABLE_WITH_EXCLUSION\", \"ImageTagMutabilityExclusionFilters\": ["
                + "{\"ImageTagMutabilityExclusionFilterType\": \"WILDCARD\","
                + " \"ImageTagMutabilityExclusionFilterValue\": \"dev-*\"}],"
                + "\"RepositoryPolicy\": \"{}\", \"LifecyclePolicy\": \"{}\","
                + "\"CustomRoleArn\": \"arn:aws:iam::" + account + ":role/ecr\","
                + "\"EncryptionConfiguration\": {\"EncryptionType\": \"KMS\"},"
                + "\"ResourceTags\": [{\"Key\": \"stage\", \"Value\": \"old\"}]";
        CfnStackWaits.createStack(cfn, STACK, single(creationTemplate("apps", before), ""), "CREATE_COMPLETE");
        RepositoryCreationTemplate made = creationTemplates("apps").getFirst();
        assertEquals("before", made.description());
        assertEquals(ImageTagMutability.IMMUTABLE_WITH_EXCLUSION, made.imageTagMutability());
        assertEquals(List.of(ImageTagMutabilityExclusionFilter.builder().filterType("WILDCARD").filter("dev-*")
                .build()), made.imageTagMutabilityExclusionFilters());
        assertEquals(EncryptionType.KMS, made.encryptionConfiguration().encryptionType());
        assertEquals(principal("ecr"), made.customRoleArn());
        assertEquals("stage", made.resourceTags().getFirst().key());

        String after = "\"AppliedFor\": [\"CREATE_ON_PUSH\"]";
        update(single(creationTemplate("apps", after), CfnStackWaits.failingResourceAfter("It")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(made, creationTemplates("apps").getFirst().toBuilder().updatedAt(made.updatedAt()).build());

        update(single(creationTemplate("apps", after), ""), "UPDATE_COMPLETE");
        RepositoryCreationTemplate updated = creationTemplates("apps").getFirst();
        assertEquals(List.of(RCTAppliedFor.CREATE_ON_PUSH), updated.appliedFor());
        assertNull(updated.description());
        assertNull(updated.customRoleArn());
        assertNull(updated.repositoryPolicy());
        assertNull(updated.lifecyclePolicy());
        assertEquals(ImageTagMutability.MUTABLE, updated.imageTagMutability());
        assertEquals(List.of(), updated.imageTagMutabilityExclusionFilters());
        assertEquals(EncryptionType.AES256, updated.encryptionConfiguration().encryptionType());
        assertEquals(List.of(), updated.resourceTags());

        update(single(creationTemplate("apps/next", after), ""), "UPDATE_COMPLETE");
        assertEquals(List.of(), creationTemplates("apps"));
        assertEquals(1, creationTemplates("apps/next").size());

        CfnStackWaits.deleteStack(cfn, STACK);
        assertEquals(List.of(), creationTemplates("apps/next"));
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
        Stack stack = CfnStackWaits.createStack(cfn, STACK, single(cacheRule("apps", "quay.io"), ""),
                "CREATE_COMPLETE");
        assertEquals("apps", output(stack, "Ref"));
        assertEquals("quay.io", cacheRule("apps").upstreamRegistryUrl());

        update(single(cacheRule("apps", "registry.k8s.io"), ""), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(STACK, authorization), containsString("custom-named resource"));
        assertEquals("quay.io", cacheRule("apps").upstreamRegistryUrl());

        update(single(cacheRule("apps/k8s", "registry.k8s.io"), ""), "UPDATE_COMPLETE");
        assertEquals("registry.k8s.io", cacheRule("apps/k8s").upstreamRegistryUrl());
        assertThrows(PullThroughCacheRuleNotFoundException.class, () -> cacheRule("apps"));

        CfnStackWaits.deleteStack(cfn, STACK);
        assertThrows(PullThroughCacheRuleNotFoundException.class, () -> cacheRule("apps/k8s"));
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

    private static String single(String typeAndProperties, String more) {
        return "{\"Resources\": {\"It\": {\"Type\": " + typeAndProperties + "}" + more
                + "}, \"Outputs\": {\"Ref\": {\"Value\": {\"Ref\": \"It\"}}}}";
    }
}
