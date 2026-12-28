package io.floci.aws.services.eks;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.StackTags;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.eks.EksClient;
import software.amazon.awssdk.services.eks.model.Addon;
import software.amazon.awssdk.services.eks.model.FargateProfile;
import software.amazon.awssdk.services.eks.model.IdentityProviderConfig;
import software.amazon.awssdk.services.eks.model.OidcIdentityProviderConfig;
import software.amazon.awssdk.services.eks.model.PodIdentityAssociation;
import software.amazon.awssdk.services.eks.model.PodIdentityAssociationSummary;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.failingResourceAfter;
import static io.floci.aws.testing.CfnStackWaits.output;
import static io.floci.aws.testing.EksRequests.eks;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.floci.aws.testing.RoleSecretFixture.ACCOUNT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The members of a cluster a stack makes: each is created, changed, restored by a rollback, replaced and deleted as
 * EKS's own operations show it.
 */
@QuarkusTest
class EksMembersCfnIntegrationTest {

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String name = uniqueName("eks-members-");
    private EksClient eks;
    private CloudFormationClient cloudFormation;
    private String role;
    private boolean deleted;

    @BeforeEach
    void setUp() {
        eks = AwsTestClients.create(EksClient.builder(), ACCOUNT, Region.US_EAST_1);
        cloudFormation = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
        role = EnforcementFixtures.createLambdaRole(cleanup, RestAssured.port, ACCOUNT);
        // The last version whose clusters take a single identity provider.
        eks.createCluster(request -> request.name(name).roleArn(role).version("1.31"));
    }

    @AfterEach
    void tearDown() {
        if (!deleted) {
            CfnStackWaits.deleteStack(cloudFormation, name);
        }
        eks.deleteCluster(request -> request.name(name));
        eks.close();
        cloudFormation.close();
    }

    @Test
    void anAddon() {
        // Catches: an add-on of a template reported complete with no such add-on on the cluster.
        Stack created = create(addon("coredns", "one", "v1", ""), "Arn");
        Addon addon = addon("coredns");
        assertEquals(name + "|coredns", output(created, "Ref"));
        assertEquals(addon.addonArn(), output(created, "Arn"));
        assertEquals("{\"set\": \"one\"}", addon.configurationValues());
        assertEquals(role, addon.serviceAccountRoleArn());
        assertEquals("tools", addon.namespaceConfig().namespace());
        assertEquals(List.of("tools/one"), associations());

        update(addon("coredns", "two", "v2", ""), "UPDATE_COMPLETE");
        assertEquals(addon.addonArn(), addon("coredns").addonArn());
        assertSecond();

        update(addon("coredns", "three", "v3", failingResourceAfter("Member")), "UPDATE_ROLLBACK_COMPLETE");
        assertSecond();

        // Both add-ons exist until the update is over, and a service account has one association.
        update(addon("kube-proxy", "three", "v2", ""), "UPDATE_COMPLETE");
        assertEquals(List.of("kube-proxy"), addons());
        assertEquals(List.of("tools/three"), associations());
        deleteStack();
        assertEquals(List.of(), addons());
        assertEquals(List.of(), associations());
    }

    private void assertSecond() {
        assertEquals("{\"set\": \"two\"}", addon("coredns").configurationValues());
        assertEquals(Map.of("stage", "v2"), beside(addon("coredns").tags()));
        assertEquals(List.of("tools/two"), associations());
    }

    @Test
    void aPodIdentityAssociation() {
        // Catches: pods of a stack's workload without the role its template gives them.
        Stack created = create(association("web", "", "v1", ""), "AssociationArn");
        PodIdentityAssociation first = association();
        assertEquals(first.associationId(), output(created, "Ref"));
        assertEquals(first.associationArn(), output(created, "Arn"));
        assertEquals(role, first.roleArn());
        assertTrue(first.disableSessionTags());

        String second = EnforcementFixtures.createLambdaRole(cleanup, RestAssured.port, ACCOUNT);
        String target = "\"TargetRoleArn\": \"" + second + "\", ";
        update(association("web", target, "v2", failingResourceAfter("Member")), "UPDATE_ROLLBACK_COMPLETE");
        assertNull(association().targetRoleArn());
        assertEquals(Map.of("stage", "v1"), beside(association().tags()));

        update(association("web", target, "v2", ""), "UPDATE_COMPLETE");
        assertEquals(first.associationId(), association().associationId());
        assertEquals(second, association().targetRoleArn());
        assertEquals(Map.of("stage", "v2"), beside(association().tags()));

        String identity = """
                "WorkloadIdentityConfig": {"Enabled": true,
                  "TemplateArn": "arn:aws:iam::%s:workload-identity-template/web",
                  "ProviderArn": "arn:aws:iam::%s:workload-identity-provider/spiffe"},
                """.formatted(ACCOUNT, ACCOUNT);
        update(association("web", identity, "v2", failingResourceAfter("Member")), "UPDATE_ROLLBACK_COMPLETE");
        assertNull(workloadIdentity());
        assertEquals(second, association().targetRoleArn());
        update(association("web", identity, "v2", ""), "UPDATE_COMPLETE");
        assertEquals(true, workloadIdentity());
        assertNull(association().targetRoleArn());

        update(association("api", target, "v2", ""), "UPDATE_COMPLETE");
        assertEquals(List.of("apps/api"), associations());
        deleteStack();
        assertEquals(List.of(), associations());
    }

    @Test
    void aFargateProfile() {
        // Catches: a replaced profile left on the cluster, or one the rollback should keep gone.
        Stack created = create(profile("", "apps", "v1", ""), "Arn");
        FargateProfile first = profile();
        assertEquals(name + "/" + first.fargateProfileName(), output(created, "Ref"));
        assertEquals(first.fargateProfileArn(), output(created, "Arn"));
        assertEquals("apps", first.selectors().getFirst().namespace());
        assertEquals(Map.of("tier", "web"), first.selectors().getFirst().labels());
        assertEquals(role, first.podExecutionRoleArn());

        update(profile("", "apps", "v2", ""), "UPDATE_COMPLETE");
        assertEquals(first.fargateProfileArn(), profile().fargateProfileArn());
        assertEquals(Map.of("stage", "v2"), beside(profile().tags()));

        update(profile("", "jobs", "v3", failingResourceAfter("Member")), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(first.fargateProfileArn(), profile().fargateProfileArn());
        assertEquals(Map.of("stage", "v2"), beside(profile().tags()));

        update(profile("", "jobs", "v2", ""), "UPDATE_COMPLETE");
        assertNotEquals(first.fargateProfileName(), profile().fargateProfileName());
        assertEquals("jobs", profile().selectors().getFirst().namespace());

        update(profile("\"FargateProfileName\": \"named\", ", "jobs", "v2", ""), "UPDATE_COMPLETE");
        update(profile("\"FargateProfileName\": \"named\", ", "apps", "v2", ""), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("jobs", profile().selectors().getFirst().namespace());
        deleteStack();
        assertEquals(List.of(), profiles());
    }

    @Test
    void anIdentityProviderOfAClusterThatTakesOne() {
        // Catches: a replacement refused because the cluster still has the provider it replaces, or a rollback that
        // leaves the cluster without one.
        Stack created = create(provider("first", "a", "v1", ""), "IdentityProviderConfigArn");
        OidcIdentityProviderConfig first = provider("first");
        assertEquals(name + "/oidc/first", output(created, "Ref"));
        assertEquals(first.identityProviderConfigArn(), output(created, "Arn"));
        assertEquals("https://a.example.com", first.issuerUrl());
        assertEquals(Map.of("team", "core"), first.requiredClaims());

        update(provider("second", "b", "v2", failingResourceAfter("Member")), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of("first"), providers());
        assertEquals(first, provider("first"));

        update(provider("first", "b", "v2", failingResourceAfter("Member")), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(first, provider("first"));

        update(provider("second", "http://not-an-issuer", "v2", ""), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(first, provider("first"));

        update(provider("first", "a", "v2", ""), "UPDATE_COMPLETE");
        assertEquals(first.identityProviderConfigArn(), provider("first").identityProviderConfigArn());
        assertEquals(Map.of("stage", "v2"), beside(provider("first").tags()));

        update(provider("second", "b", "v2", ""), "UPDATE_COMPLETE");
        assertEquals(List.of("second"), providers());
        deleteStack();
        assertEquals(List.of(), providers());
    }

    private Map<String, String> beside(Map<String, String> tags) {
        return StackTags.besideOwn(name, "Member", tags);
    }

    private Stack create(String member, String arnAttribute) {
        String outputs = """
                "Outputs": {"Ref": {"Value": {"Ref": "Member"}},
                            "Arn": {"Value": {"Fn::GetAtt": ["Member", "%s"]}}}
                """.formatted(arnAttribute);
        return CfnStackWaits.createStack(cloudFormation, name,
                "{\"Resources\": {" + member + "}, " + outputs + "}", "CREATE_COMPLETE");
    }

    private void update(String member, String status) {
        CfnStackWaits.updateStack(cloudFormation, name, "{\"Resources\": {" + member + "}}", status);
    }

    private void deleteStack() {
        CfnStackWaits.deleteStack(cloudFormation, name);
        deleted = true;
    }

    private String member(String type, String properties, String stage, String later) {
        return """
                "Member": {"Type": "AWS::EKS::%s", "Properties": {"ClusterName": "%s", %s,
                           "Tags": [{"Key": "stage", "Value": "%s"}]}}%s
                """.formatted(type, name, properties, stage, later);
    }

    /** {@code settings} is in the configuration and names the service account of the add-on's one association. */
    private String addon(String addonName, String settings, String stage, String later) {
        return member("Addon", """
                "AddonName": "%s", "ServiceAccountRoleArn": "%s", "ConfigurationValues": "{\\"set\\": \\"%s\\"}",
                "NamespaceConfig": {"Namespace": "tools"},
                "PodIdentityAssociations": [{"ServiceAccount": "%s", "RoleArn": "%s"}]
                """.formatted(addonName, role, settings, settings, role), stage, later);
    }

    private String association(String serviceAccount, String target, String stage, String later) {
        return member("PodIdentityAssociation", target + """
                "Namespace": "apps", "ServiceAccount": "%s", "RoleArn": "%s", "DisableSessionTags": true
                """.formatted(serviceAccount, role), stage, later);
    }

    private String profile(String named, String namespace, String stage, String later) {
        return member("FargateProfile", named + """
                "PodExecutionRoleArn": "%s", "Subnets": ["subnet-1"],
                "Selectors": [{"Namespace": "%s", "Labels": [{"Key": "tier", "Value": "web"}]}]
                """.formatted(role, namespace), stage, later);
    }

    private String provider(String named, String issuer, String stage, String later) {
        return member("IdentityProviderConfig", """
                "Type": "oidc", "IdentityProviderConfigName": "%s",
                "Oidc": {"ClientId": "kubernetes", "IssuerUrl": "%s",
                         "RequiredClaims": [{"Key": "team", "Value": "core"}]}
                """.formatted(named, issuer.contains(":") ? issuer : "https://" + issuer + ".example.com"), stage,
                later);
    }

    private Addon addon(String addonName) {
        return eks.describeAddon(request -> request.clusterName(name).addonName(addonName)).addon();
    }

    private List<String> addons() {
        return eks.listAddons(request -> request.clusterName(name)).addons();
    }

    /** The cluster's associations, each as {@code namespace/serviceAccount}. */
    private List<String> associations() {
        return eks.listPodIdentityAssociations(request -> request.clusterName(name)).associations().stream()
                .map(held -> held.namespace() + "/" + held.serviceAccount()).toList();
    }

    private PodIdentityAssociation association() {
        PodIdentityAssociationSummary only = eks.listPodIdentityAssociations(request -> request.clusterName(name))
                .associations().getFirst();
        return eks.describePodIdentityAssociation(request -> request.clusterName(name)
                .associationId(only.associationId())).association();
    }

    /** Whether the association has workload identity, which the SDK in use does not know; null when it was never set. */
    private Boolean workloadIdentity() {
        return eks(ACCOUNT, "us-east-1")
                .get("/clusters/" + name + "/pod-identity-associations/" + association().associationId())
                .then().statusCode(200).extract().path("association.workloadIdentityConfig.enabled");
    }

    private List<String> profiles() {
        return eks.listFargateProfiles(request -> request.clusterName(name)).fargateProfileNames();
    }

    private FargateProfile profile() {
        return eks.describeFargateProfile(request -> request.clusterName(name)
                .fargateProfileName(profiles().getFirst())).fargateProfile();
    }

    private List<String> providers() {
        return eks.listIdentityProviderConfigs(request -> request.clusterName(name)).identityProviderConfigs()
                .stream().map(IdentityProviderConfig::name).toList();
    }

    private OidcIdentityProviderConfig provider(String providerName) {
        return eks.describeIdentityProviderConfig(request -> request.clusterName(name)
                .identityProviderConfig(config -> config.type("oidc").name(providerName)))
                .identityProviderConfig().oidc();
    }
}
