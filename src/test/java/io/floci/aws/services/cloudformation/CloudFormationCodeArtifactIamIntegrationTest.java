package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.codeartifact.CodeartifactClient;
import software.amazon.awssdk.services.codeartifact.model.PackageGroupDescription;
import software.amazon.awssdk.services.codeartifact.model.PackageGroupOriginRestrictionType;

import java.util.List;
import java.util.stream.Collectors;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.floci.aws.testing.RoleSecretFixture.ACCOUNT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * With IAM enforcement on, a stack takes over a domain's root package group only for who may change it directly and may
 * create a package group, which the create handler of the type lists whatever the pattern is.
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class CloudFormationCodeArtifactIamIntegrationTest {

    private static final List<String> NEEDED = List.of("codeartifact:CreatePackageGroup",
            "codeartifact:UpdatePackageGroup", "codeartifact:UpdatePackageGroupOriginConfiguration",
            "codeartifact:TagResource");

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void takingOverTheRootGroupNeedsThePermissionsOfTheDirectCalls() {
        String iam = auth(ACCOUNT, "iam");
        String user = uniqueName("cfn-");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, RestAssured.port, iam, user);
        String domain = uniqueName("root-");
        try (CodeartifactClient codeArtifact =
                        AwsTestClients.create(CodeartifactClient.builder(), ACCOUNT, Region.US_EAST_1);
                CloudFormationClient owner =
                        AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
                CloudFormationClient caller = AwsTestClients.create(CloudFormationClient.builder(),
                        credentials.accessKeyId(), credentials.secretAccessKey(), Region.US_EAST_1)) {
            codeArtifact.createDomain(r -> r.domain(domain));
            String template = """
                    {"Resources": {"Root": {"Type": "AWS::CodeArtifact::PackageGroup", "Properties": {
                      "DomainName": "%s", "Pattern": "/*", "Description": "stack",
                      "OriginConfiguration": {"Restrictions": {"Publish": {"RestrictionMode": "BLOCK"}}},
                      "Tags": [{"Key": "stage", "Value": "one"}]}}}}""".formatted(domain);
            for (String missing : NEEDED) {
                String allowed = NEEDED.stream().filter(action -> !action.equals(missing))
                        .map(action -> statement("Allow", action, "*")).collect(Collectors.joining(","));
                EnforcementFixtures.putUserPolicy(RestAssured.port, iam, user, "stacks",
                        policyOf(statement("Allow", "cloudformation:*", "*") + "," + allowed));
                String stack = uniqueName("refused-");
                CfnStackWaits.createStack(caller, stack, template, "ROLLBACK_COMPLETE");
                String reasons = owner.describeStackEvents(r -> r.stackName(stack)).stackEvents().stream()
                        .map(StackEvent::resourceStatusReason).filter(reason -> reason != null)
                        .collect(Collectors.joining("\n"));
                assertTrue(reasons.contains(missing), reasons);
                assertRoot(codeArtifact, domain, "Default root package group", "ALLOW");
                CfnStackWaits.deleteStack(owner, stack);
            }

            EnforcementFixtures.putUserPolicy(RestAssured.port, iam, user, "stacks",
                    policyOf(statement("Allow", "cloudformation:*", "*") + "," + NEEDED.stream()
                            .map(action -> statement("Allow", action, "*")).collect(Collectors.joining(","))));
            String stack = uniqueName("allowed-");
            CfnStackWaits.createStack(caller, stack, template, "CREATE_COMPLETE");
            assertRoot(codeArtifact, domain, "stack", "BLOCK");
            CfnStackWaits.deleteStack(owner, stack);
            codeArtifact.deleteDomain(r -> r.domain(domain));
        }
    }

    private static void assertRoot(CodeartifactClient codeArtifact, String domain, String description, String mode) {
        PackageGroupDescription root = codeArtifact.describePackageGroup(r -> r.domain(domain).packageGroup("/*"))
                .packageGroup();
        assertEquals(description, root.description());
        assertEquals(mode, root.originConfiguration().restrictions().get(PackageGroupOriginRestrictionType.PUBLISH)
                .modeAsString());
    }
}
