package io.floci.aws.services.eks;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.eks.EksClient;

import java.util.stream.Collectors;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.floci.aws.testing.RoleSecretFixture.ACCOUNT;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** With IAM enforcement on, whoever runs a stack needs iam:PassRole for the roles its EKS resources are given. */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class EksRolePassCfnIntegrationTest {

    private static final String OWN = statement("Allow", "cloudformation:*", "*") + ","
            + statement("Allow", "eks:*", "*");
    private static final String FIRST = "arn:aws:iam::" + ACCOUNT + ":role/first";
    private static final String SECOND = "arn:aws:iam::" + ACCOUNT + ":role/second";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String name = uniqueName("eks-pass-");
    private EksClient eks;
    private CloudFormationClient root;
    private CloudFormationClient caller;
    private String user;

    @BeforeEach
    void setUp() {
        eks = AwsTestClients.create(EksClient.builder(), ACCOUNT, Region.US_EAST_1);
        root = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
        user = uniqueName("eks-pass-");
        EnforcementFixtures.UserCredentials credentials =
                EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(ACCOUNT, "iam"), user);
        caller = AwsTestClients.create(CloudFormationClient.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), Region.US_EAST_1);
    }

    @AfterEach
    void tearDown() {
        CfnStackWaits.deleteStack(root, name);
        if (eks.listClusters().clusters().contains(name)) {
            eks.deleteCluster(request -> request.name(name));
        }
        eks.close();
        root.close();
        caller.close();
    }

    @Test
    void aClusterNeedsItsRoleAndTheRoleOfAutoModesNodes() {
        // Catches: a cluster given a role by a stack whose caller may not pass it.
        String plain = resource("AWS::EKS::Cluster", "\"Name\": \"" + name + "\", \"RoleArn\": \"" + FIRST + "\"");
        assertRefused(plain, FIRST, pass(FIRST, "ec2"), pass(SECOND, "eks"));
        String auto = resource("AWS::EKS::Cluster", "\"Name\": \"" + name + "\", \"RoleArn\": \"" + FIRST + "\","
                + " \"AccessConfig\": {\"AuthenticationMode\": \"API\"},"
                + " \"ComputeConfig\": {\"Enabled\": true, \"NodePools\": [\"system\"], \"NodeRoleArn\": \"" + SECOND
                + "\"}, \"StorageConfig\": {\"BlockStorage\": {\"Enabled\": true}}, \"KubernetesNetworkConfig\":"
                + " {\"ElasticLoadBalancing\": {\"Enabled\": true}}");
        assertRefused(auto, SECOND, pass(FIRST, "eks") + "," + pass(SECOND, "eks"));
        assertFalse(eks.listClusters().clusters().contains(name));

        allow(pass(FIRST, "eks"));
        CfnStackWaits.createStack(caller, name, plain, "CREATE_COMPLETE");
        assertTrue(eks.listClusters().clusters().contains(name));
    }

    @Test
    void aNodeGroupNeedsItsRole() {
        // Catches: a node group given a role by a stack whose caller may not pass it.
        eks.createCluster(request -> request.name(name).roleArn(FIRST));
        String group = resource("AWS::EKS::Nodegroup", "\"ClusterName\": \"" + name + "\", \"NodegroupName\": \"ng\","
                + " \"Subnets\": [\"subnet-1\"], \"NodeRole\": \"" + FIRST + "\"");
        assertRefused(group, FIRST, pass(FIRST, "ec2"), pass(SECOND, "eks"));
        assertTrue(eks.listNodegroups(request -> request.clusterName(name)).nodegroups().isEmpty());

        allow(pass(FIRST, "eks"));
        CfnStackWaits.createStack(caller, name, group, "CREATE_COMPLETE");
        assertTrue(eks.listNodegroups(request -> request.clusterName(name)).nodegroups().contains("ng"));
        eks.deleteNodegroup(request -> request.clusterName(name).nodegroupName("ng"));
    }

    @Test
    void anAddonNeedsTheRolesOfItsServiceAccounts() {
        // Catches: an add-on's pods given a role by a stack whose caller may not pass it.
        String role = memberRole();
        String addon = "\"ClusterName\": \"" + name + "\", \"AddonName\": \"coredns\", ";
        String irsa = resource("AWS::EKS::Addon", addon + "\"ServiceAccountRoleArn\": \"" + role + "\"");
        assertRefused(irsa, role, pass(role, "ec2"));
        String podIdentity = resource("AWS::EKS::Addon", addon
                + "\"PodIdentityAssociations\": [{\"ServiceAccount\": \"dns\", \"RoleArn\": \"" + role + "\"}]");
        assertRefused(podIdentity, role, pass(role, "ec2"));

        allow(pass(role, "eks"));
        CfnStackWaits.createStack(caller, name, podIdentity, "CREATE_COMPLETE");
        assertTrue(eks.listAddons(request -> request.clusterName(name)).addons().contains("coredns"));
    }

    @Test
    void aPodIdentityAssociationNeedsItsRole() {
        // Catches: pods given a role by a stack whose caller may not pass it.
        String role = memberRole();
        String association = resource("AWS::EKS::PodIdentityAssociation", "\"ClusterName\": \"" + name + "\","
                + " \"Namespace\": \"apps\", \"ServiceAccount\": \"web\", \"RoleArn\": \"" + role + "\"");
        assertRefused(association, role, pass(role, "eks"));
        assertTrue(eks.listPodIdentityAssociations(request -> request.clusterName(name)).associations().isEmpty());

        allow(pass(role, "pods.eks"));
        CfnStackWaits.createStack(caller, name, association, "CREATE_COMPLETE");
        assertFalse(eks.listPodIdentityAssociations(request -> request.clusterName(name)).associations().isEmpty());
    }

    @Test
    void aFargateProfileNeedsItsRole() {
        // Catches: a profile's pods given a role by a stack whose caller may not pass it.
        String role = memberRole();
        String profile = resource("AWS::EKS::FargateProfile", "\"ClusterName\": \"" + name + "\","
                + " \"FargateProfileName\": \"p\", \"Selectors\": [{\"Namespace\": \"apps\"}],"
                + " \"PodExecutionRoleArn\": \"" + role + "\"");
        assertRefused(profile, role, pass(role, "ec2"));

        allow(pass(role, "eks"));
        CfnStackWaits.createStack(caller, name, profile, "CREATE_COMPLETE");
        assertTrue(eks.listFargateProfiles(request -> request.clusterName(name)).fargateProfileNames().contains("p"));
    }

    /** A role that exists, as EKS looks up the ones of its members, and the cluster of the member. */
    private String memberRole() {
        String role = EnforcementFixtures.createLambdaRole(cleanup, RestAssured.port, ACCOUNT);
        eks.createCluster(request -> request.name(name).roleArn(role));
        return role;
    }

    /** No grant, and each of {@code grants} alone, leaves {@code template}'s stack without the pass of {@code role}. */
    private void assertRefused(String template, String role, String... grants) {
        for (int i = 0; i <= grants.length; i++) {
            allow(i == 0 ? null : grants[i - 1]);
            CfnStackWaits.createStack(caller, name, template, "ROLLBACK_COMPLETE");
            assertTrue(reasons().contains("iam:PassRole on resource: " + role), reasons());
            CfnStackWaits.deleteStack(root, name);
        }
    }

    private void allow(String statement) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), user, "stacks",
                policyOf(statement == null ? OWN : OWN + "," + statement));
    }

    private static String pass(String role, String service) {
        return """
                {"Effect": "Allow", "Action": "iam:PassRole", "Resource": "%s",
                 "Condition": {"StringEquals": {"iam:PassedToService": "%s.amazonaws.com"}}}
                """.formatted(role, service);
    }

    private static String resource(String type, String properties) {
        return "{\"Resources\": {\"Member\": {\"Type\": \"" + type + "\", \"Properties\": {" + properties + "}}}}";
    }

    private String reasons() {
        return root.describeStackEvents(request -> request.stackName(name)).stackEvents().stream()
                .map(event -> String.valueOf(event.resourceStatusReason())).collect(Collectors.joining("\n"));
    }
}
