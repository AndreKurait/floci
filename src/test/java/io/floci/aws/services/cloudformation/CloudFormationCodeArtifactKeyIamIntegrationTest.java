package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.codeartifact.CodeartifactClient;
import software.amazon.awssdk.services.codeartifact.model.DomainSummary;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * CodeArtifact looks at the customer managed key of a stack's domain, and grants it, as who the stack acts as: its
 * service role, or the caller of the operation without one.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationCodeArtifactKeyIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String CODEARTIFACT = allow("codeartifact:*");

    // Catches: a stack that creates a domain under a key neither its role nor its caller may use.
    @Test
    void aStacksDomainUnderAKeyNeedsTheRightToUseTheKey() {
        String key = EnforcementFixtures.createKmsKeyNamed(port(), auth(account, "kms"), "alias/domain-" + suffix);
        String domain = "keyed-" + suffix;
        String template = """
                {"Resources": {"Domain": {"Type": "AWS::CodeArtifact::Domain", "Properties": {
                  "DomainName": "%s", "EncryptionKey": "%s"}}}}""".formatted(domain, key);
        String describes = statement("Allow", "kms:DescribeKey", key);

        refused(caller(STACKS_ONLY, CODEARTIFACT), template, "kms:DescribeKey on resource: " + key);
        refused(caller(STACKS_ONLY, CODEARTIFACT, describes), template,
                "KMS key does not have permission to create a grant.");

        String role = serviceRole("stack", String.join(",", CODEARTIFACT, describes,
                statement("Allow", "kms:CreateGrant", key)));
        createAs(root, template, role);
        assertEquals("CREATE_COMPLETE", terminal());
        try (CodeartifactClient codeArtifact = AwsTestClients.create(CodeartifactClient.builder(), account,
                Region.US_EAST_1)) {
            assertEquals(List.of(key), codeArtifact.listDomains(request -> { }).domains().stream()
                    .map(DomainSummary::encryptionKey).toList());
        }
    }

    private void refused(Map<String, String> caller, String template, String reason) {
        createAs(caller, template, null);
        assertEquals("ROLLBACK_COMPLETE", terminal());
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")), containsString(reason));
        deleteStack(root);
    }
}
