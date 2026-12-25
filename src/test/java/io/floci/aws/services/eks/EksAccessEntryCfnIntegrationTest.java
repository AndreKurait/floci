package io.floci.aws.services.eks;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.StackTags;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.eks.EksClient;
import software.amazon.awssdk.services.eks.model.AccessEntry;
import software.amazon.awssdk.services.eks.model.AssociatedAccessPolicy;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static io.floci.aws.testing.CfnStackWaits.failingResourceAfter;
import static io.floci.aws.testing.CfnStackWaits.output;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.floci.aws.testing.RoleSecretFixture.ACCOUNT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A stack's access entries, and the permission whoever runs the stack needs to give a principal access. */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class EksAccessEntryCfnIntegrationTest {

    private static final String POLICY = "arn:aws:eks::aws:cluster-access-policy/";
    private static final String VIEW = POLICY + "AmazonEKSViewPolicy";
    private static final String EDIT = POLICY + "AmazonEKSEditPolicy";
    private static final String ADMIN = POLICY + "AmazonEKSClusterAdminPolicy";
    private static final String OWN = statement("Allow", "cloudformation:*", "*");

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String name = uniqueName("eks-entry-");
    private EksClient eks;
    private CloudFormationClient root;
    private CloudFormationClient caller;
    private String user;
    private String principal;
    private boolean deleted;

    @BeforeEach
    void setUp() {
        eks = AwsTestClients.create(EksClient.builder(), ACCOUNT, Region.US_EAST_1);
        root = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
        user = uniqueName("eks-entry-");
        EnforcementFixtures.UserCredentials credentials =
                EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(ACCOUNT, "iam"), user);
        caller = AwsTestClients.create(CloudFormationClient.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), Region.US_EAST_1);
        principal = EnforcementFixtures.createLambdaRole(cleanup, RestAssured.port, ACCOUNT);
        eks.createCluster(request -> request.name(name).roleArn(principal)
                .accessConfig(config -> config.authenticationMode("API")));
    }

    @AfterEach
    void tearDown() {
        if (!deleted) {
            CfnStackWaits.deleteStack(root, name);
        }
        eks.deleteCluster(request -> request.name(name));
        eks.close();
        root.close();
        caller.close();
    }

    @Test
    void aStackMakesChangesRestoresReplacesAndDeletesAnEntry() {
        // Catches: an access entry of a template reported complete with no such entry on the cluster.
        Stack created = CfnStackWaits.createStack(root, name,
                template(principal, "\"Username\": \"dev\"", VIEW, "v1", ""), "CREATE_COMPLETE");
        String arn = entry().accessEntryArn();
        assertEquals(arn, output(created, "Ref"));
        assertEquals(arn, output(created, "Arn"));
        assertEquals("dev", entry().username());
        assertEquals(Map.of("stage", "v1"), StackTags.others(entry().tags()));
        assertEquals(List.of(VIEW), policies());
        eks.associateAccessPolicy(request -> request.clusterName(name).principalArn(principal).policyArn(ADMIN)
                .accessScope(scope -> scope.type("cluster")));

        CfnStackWaits.updateStack(root, name,
                template(principal, "\"KubernetesGroups\": [\"ops\"]", EDIT, "v2", ""), "UPDATE_COMPLETE");
        AccessEntry updated = entry();
        assertEquals(arn, updated.accessEntryArn());
        assertNotEquals("dev", updated.username());
        assertEquals(List.of("ops"), updated.kubernetesGroups());
        assertEquals(Map.of("stage", "v2"), StackTags.others(updated.tags()));
        assertEquals(List.of(ADMIN, EDIT), policies());

        CfnStackWaits.updateStack(root, name,
                template(principal, "\"Username\": \"x\"", VIEW, "v3", failingResourceAfter("Entry")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(updated.username(), entry().username());
        assertEquals(List.of("ops"), entry().kubernetesGroups());
        assertEquals(Map.of("stage", "v2"), StackTags.others(entry().tags()));
        assertEquals(List.of(ADMIN, EDIT), policies());

        String second = EnforcementFixtures.createLambdaRole(cleanup, RestAssured.port, ACCOUNT);
        CfnStackWaits.updateStack(root, name, template(second, "\"Username\": \"dev\"", VIEW, "v2", ""),
                "UPDATE_COMPLETE");
        assertEquals(List.of(second), entries());

        CfnStackWaits.deleteStack(root, name);
        deleted = true;
        assertEquals(List.of(), entries());
    }

    @Test
    void theStacksCallerNeedsThePermissionOfEachRequest() {
        // Catches: cloudformation:CreateStack enough to give any principal, the caller included, a cluster.
        String template = template(principal, "\"Username\": \"dev\"", VIEW, "v1", "");
        assertRefused(template, "eks:CreateAccessEntry", null);
        String entry = eksStatement("eks:CreateAccessEntry") + "," + eksStatement("eks:TagResource") + ","
                + eksStatement("eks:DeleteAccessEntry");
        assertRefused(template, "eks:AssociateAccessPolicy", entry);
        String view = entry + ",{\"Effect\": \"Allow\", \"Action\": [\"eks:AssociateAccessPolicy\","
                + " \"eks:DisassociateAccessPolicy\"], \"Resource\": \"*\", \"Condition\": {\"StringEquals\":"
                + " {\"eks:policyArn\": \"" + VIEW + "\"}}}";
        assertRefused(template(principal, "\"Username\": \"dev\"", ADMIN, "v1", ""), "eks:AssociateAccessPolicy",
                view);

        String update = view + "," + eksStatement("eks:UpdateAccessEntry")
                + ",{\"Effect\": \"Deny\", \"Action\": \"eks:UpdateAccessEntry\", \"Resource\": \"*\", \"Condition\":"
                + " {\"ForAnyValue:StringEquals\": {\"eks:kubernetesGroups\": \"admins\"}}}";
        allow(update);
        CfnStackWaits.createStack(caller, name, template, "CREATE_COMPLETE");
        CfnStackWaits.updateStack(caller, name,
                template(principal, "\"KubernetesGroups\": [\"admins\"]", VIEW, "v1", ""), "UPDATE_ROLLBACK_COMPLETE");
        assertTrue(reasons().contains("eks:UpdateAccessEntry"), reasons());
        assertEquals("dev", entry().username());
        CfnStackWaits.updateStack(caller, name,
                template(principal, "\"KubernetesGroups\": [\"ops\"]", VIEW, "v1", ""), "UPDATE_COMPLETE");
        assertEquals(List.of("ops"), entry().kubernetesGroups());

        String edit = template(principal, "\"KubernetesGroups\": [\"ops\"]", EDIT, "v1", "");
        allow(entry + "," + eksStatement("eks:UpdateAccessEntry"));
        CfnStackWaits.updateStack(caller, name, edit, "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of(VIEW), policies());
        allow(eksStatement("eks:AssociateAccessPolicy") + "," + eksStatement("eks:DisassociateAccessPolicy"));
        CfnStackWaits.updateStack(caller, name, edit, "UPDATE_COMPLETE");
        assertEquals(List.of(EDIT), policies());
    }

    @Test
    void anUpdateLeavesWhatTheTemplateDidNotChange() {
        // Catches: whoever may change an entry's tags or policies giving back what was taken away outside the stack.
        String identity = "\"Username\": \"dev\"";
        CfnStackWaits.createStack(root, name, template(principal, identity, VIEW, "v1", ""), "CREATE_COMPLETE");
        eks.updateAccessEntry(request -> request.clusterName(name).principalArn(principal).username("outside"));
        eks.disassociateAccessPolicy(request -> request.clusterName(name).principalArn(principal).policyArn(VIEW));

        allow(eksStatement("eks:TagResource") + "," + eksStatement("eks:UntagResource"));
        CfnStackWaits.updateStack(caller, name, template(principal, identity, VIEW, "v2", ""), "UPDATE_COMPLETE");
        assertEquals(Map.of("stage", "v2"), StackTags.others(entry().tags()));
        assertEquals("outside", entry().username());
        assertEquals(List.of(), policies());

        eks.tagResource(request -> request.resourceArn(entry().accessEntryArn()).tags(Map.of("stage", "outside")));
        allow(eksStatement("eks:AssociateAccessPolicy") + "," + eksStatement("eks:DisassociateAccessPolicy"));
        CfnStackWaits.updateStack(caller, name, template(principal, identity, EDIT, "v2", ""), "UPDATE_COMPLETE");
        assertEquals(List.of(EDIT), policies());
        assertEquals("outside", entry().username());
        assertEquals(Map.of("stage", "outside"), StackTags.others(entry().tags()));
    }

    private void assertRefused(String template, String action, String granted) {
        allow(granted);
        CfnStackWaits.createStack(caller, name, template, "ROLLBACK_COMPLETE");
        assertTrue(reasons().contains(action), reasons());
        assertEquals(List.of(), entries());
        CfnStackWaits.deleteStack(root, name);
    }

    private void allow(String statements) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), user, "stacks",
                policyOf(statements == null ? OWN : OWN + "," + statements));
    }

    private static String eksStatement(String action) {
        return statement("Allow", action, "*");
    }

    private AccessEntry entry() {
        return eks.describeAccessEntry(request -> request.clusterName(name).principalArn(principal)).accessEntry();
    }

    private List<String> entries() {
        return eks.listAccessEntries(request -> request.clusterName(name)).accessEntries();
    }

    private List<String> policies() {
        return eks.listAssociatedAccessPolicies(request -> request.clusterName(name).principalArn(principal))
                .associatedAccessPolicies().stream().map(AssociatedAccessPolicy::policyArn).sorted().toList();
    }

    private String template(String principalArn, String identity, String policy, String stage, String later) {
        return """
                {"Resources": {"Entry": {"Type": "AWS::EKS::AccessEntry", "Properties": {
                   "ClusterName": "%s", "PrincipalArn": "%s", %s,
                   "AccessPolicies": [{"PolicyArn": "%s", "AccessScope": {"Type": "cluster"}}],
                   "Tags": [{"Key": "stage", "Value": "%s"}]}}%s},
                 "Outputs": {"Ref": {"Value": {"Ref": "Entry"}},
                             "Arn": {"Value": {"Fn::GetAtt": ["Entry", "AccessEntryArn"]}}}}
                """.formatted(name, principalArn, identity, policy, stage, later);
    }

    private String reasons() {
        return root.describeStackEvents(request -> request.stackName(name)).stackEvents().stream()
                .map(event -> String.valueOf(event.resourceStatusReason())).collect(Collectors.joining("\n"));
    }
}
