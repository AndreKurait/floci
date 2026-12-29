package io.floci.aws.services.cloudformation;

import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EcrRegistryMocks;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ecr.EcrClient;
import software.amazon.awssdk.services.kms.KmsClient;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * ECR grants, and retires its grants on, the AWS KMS key of a stack's repository as who the stack acts as: its service
 * role, or the caller of the operation without one.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationEcrKeyIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String ECR = allow("ecr:*");

    @InjectMock
    EcrRegistryManager registry;

    @BeforeEach
    void nobodyPushedAnImage() {
        EcrRegistryMocks.namesRepositories(registry);
    }

    // Catches: a stack that creates a repository under a key neither its role nor its caller may use, or deletes one
    // whose grants its role may not retire.
    @Test
    void aStacksRepositoryUnderAKeyNeedsTheRightToUseTheKey() {
        String key = EnforcementFixtures.createKmsKeyNamed(port(), auth(account, "kms"), "alias/repo-" + suffix);
        String name = "keyed-" + suffix;
        String template = """
                {"Resources": {"Repository": {"Type": "AWS::ECR::Repository", "Properties": {"RepositoryName": "%s",
                  "EncryptionConfiguration": {"EncryptionType": "KMS", "KmsKey": "%s"}}}}}""".formatted(name, key);
        String describes = statement("Allow", "kms:DescribeKey", key);
        String grants = statement("Allow", "kms:CreateGrant", key);

        refused(caller(STACKS_ONLY, ECR), template, "kms:DescribeKey on resource: " + key);
        refused(caller(STACKS_ONLY, ECR, describes), template, "kms:CreateGrant on resource: " + key);

        createAs(root, template, serviceRole("creates", String.join(",", ECR, describes, grants)));
        assertEquals("CREATE_COMPLETE", terminal());
        assertEquals(List.of(key), keys());
        CfnRequests.cfn("DeleteStack", stack).headers(root).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "DELETE_FAILED", root.get("Authorization"));
        assertThat(stackEvents(), containsString("kms:RetireGrant on resource: " + key));
        assertEquals(List.of(key), keys());
        assertEquals(2, grants(key));
    }

    // Catches: a role with every right the repository needs that still cannot create and delete it.
    @Test
    void aRoleThatMayUseTheKeyCreatesAndDeletesTheRepository() {
        String key = EnforcementFixtures.createKmsKeyNamed(port(), auth(account, "kms"), "alias/repo-" + suffix);
        String template = """
                {"Resources": {"Repository": {"Type": "AWS::ECR::Repository", "Properties": {
                  "EncryptionConfiguration": {"EncryptionType": "KMS", "KmsKey": "%s"}}}}}""".formatted(key);
        createAs(root, template, serviceRole("both", String.join(",", ECR,
                statement("Allow", "kms:DescribeKey", key), statement("Allow", "kms:CreateGrant", key),
                statement("Allow", "kms:RetireGrant", key))));
        assertEquals("CREATE_COMPLETE", terminal());
        assertEquals(2, grants(key));
        deleteStack(root);
        assertEquals(List.of(), keys());
        assertEquals(0, grants(key));
    }

    private void refused(Map<String, String> caller, String template, String reason) {
        createAs(caller, template, null);
        assertEquals("ROLLBACK_COMPLETE", terminal());
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")), containsString(reason));
        deleteStack(root);
    }

    private List<String> keys() {
        try (EcrClient ecr = AwsTestClients.create(EcrClient.builder(), account, Region.US_EAST_1)) {
            return ecr.describeRepositories().repositories().stream()
                    .map(repository -> repository.encryptionConfiguration().kmsKey()).toList();
        }
    }

    private int grants(String key) {
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), account, Region.US_EAST_1)) {
            return kms.listGrants(request -> request.keyId(key)).grants().size();
        }
    }
}
