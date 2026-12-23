package io.floci.aws.services.eks;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.eks.EksClient;
import software.amazon.awssdk.services.eks.model.ConfigStatus;
import software.amazon.awssdk.services.eks.model.IdentityProviderConfig;
import software.amazon.awssdk.services.eks.model.InvalidParameterException;
import software.amazon.awssdk.services.eks.model.InvalidRequestException;
import software.amazon.awssdk.services.eks.model.NotFoundException;
import software.amazon.awssdk.services.eks.model.OidcIdentityProviderConfig;
import software.amazon.awssdk.services.eks.model.OidcIdentityProviderConfigRequest;
import software.amazon.awssdk.services.eks.model.ResourceInUseException;
import software.amazon.awssdk.services.eks.model.ResourceNotFoundException;
import software.amazon.awssdk.services.eks.model.Update;
import software.amazon.awssdk.services.eks.model.UpdateStatus;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A cluster's OIDC identity providers through the AWS SDK's EKS client. */
@QuarkusTest
class EksIdentityProvidersSdkIntegrationTest {

    private static final String ACCOUNT = "000000000000";

    @TestHTTPResource("/")
    URI endpoint;

    private final String name = "idp-sdk-" + UUID.randomUUID().toString().substring(0, 8);
    private EksClient eks;

    @BeforeEach
    void setUp() {
        eks = AwsTestClients.create(EksClient.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
    }

    @AfterEach
    void tearDown() {
        if (eks.listClusters().clusters().contains(name)) {
            eks.deleteCluster(request -> request.name(name));
        }
        eks.close();
    }

    @Test
    void aProviderIsKeptTaggedListedAndTakenAway() {
        // Catches: a provider that isn't stored as given, one shown in DescribeCluster, tags kept elsewhere than on
        // the provider, and a repeated request that makes or takes away a second one.
        cluster("1.33");
        Update made = associate("corp", "https://login.example.com/corp", oidc -> oidc.groupsClaim("groups")
                .groupsPrefix("corp:").requiredClaims(Map.of("hd", "example.com")));
        assertEquals("AssociateIdentityProviderConfig", made.typeAsString());
        assertEquals(UpdateStatus.SUCCESSFUL, made.status());
        assertEquals("IdentityProviderConfig=[{\"type\":\"oidc\",\"name\":\"corp\"}]",
                made.params().getFirst().typeAsString() + "=" + made.params().getFirst().value());
        assertEquals(made.id(), associate("corp", "https://login.example.com/corp", oidc -> oidc.groupsClaim("groups")
                .groupsPrefix("corp:").requiredClaims(Map.of("hd", "example.com"))).id());

        OidcIdentityProviderConfig kept = describe("corp");
        assertTrue(kept.identityProviderConfigArn().startsWith("arn:aws:eks:us-east-1:" + ACCOUNT
                + ":identityproviderconfig/" + name + "/oidc/corp/"), kept.identityProviderConfigArn());
        assertEquals(List.of(name, "https://login.example.com/corp", "kube", "groups", "corp:"),
                List.of(kept.clusterName(), kept.issuerUrl(), kept.clientId(), kept.groupsClaim(),
                        kept.groupsPrefix()));
        assertEquals(Map.of("hd", "example.com"), kept.requiredClaims());
        assertEquals(ConfigStatus.ACTIVE, kept.status());
        assertNull(kept.usernameClaim());
        given().get("/clusters/" + name).then().statusCode(200)
                .body("cluster", not(hasKey("identityProviderConfigs")));

        String arn = kept.identityProviderConfigArn();
        eks.tagResource(request -> request.resourceArn(arn).tags(Map.of("owner", "id")));
        assertEquals(Map.of("team", "corp", "owner", "id"), describe("corp").tags());
        eks.untagResource(request -> request.resourceArn(arn).tagKeys("team"));
        assertEquals(Map.of("owner", "id"), eks.listTagsForResource(request -> request.resourceArn(arn)).tags());
        assertThrows(NotFoundException.class,
                () -> eks.listTagsForResource(request -> request.resourceArn(arn + "0")));

        associate("other", "https://other.example.com", oidc -> { });
        assertEquals(List.of("corp", "other"), eks.listIdentityProviderConfigsPaginator(
                request -> request.clusterName(name).maxResults(1)).identityProviderConfigs().stream()
                .map(IdentityProviderConfig::name).toList());
        Update gone = eks.disassociateIdentityProviderConfig(request -> request.clusterName(name)
                .identityProviderConfig(named("corp")).clientRequestToken("gone")).update();
        assertEquals("DisassociateIdentityProviderConfig", gone.typeAsString());
        assertEquals(gone.id(), eks.disassociateIdentityProviderConfig(request -> request.clusterName(name)
                .identityProviderConfig(named("corp")).clientRequestToken("gone")).update().id());
        assertThrows(ResourceNotFoundException.class, () -> describe("corp"));
        assertThrows(ResourceNotFoundException.class, () -> eks.disassociateIdentityProviderConfig(
                request -> request.clusterName(name).identityProviderConfig(named("corp"))));
        assertEquals(gone, eks.describeUpdate(request -> request.name(name).updateId(gone.id())).update());
    }

    @Test
    void aProviderAClusterDoesNotTakeIsRefused() {
        // Catches: a provider EKS refuses, by its own values or by those the cluster has.
        cluster("1.31");
        for (String issuer : List.of("http://login.example.com", "https://login.example.com?tenant=a", "login")) {
            assertThrows(InvalidParameterException.class, () -> associate("bad", issuer, oidc -> { }), issuer);
        }
        assertThrows(InvalidParameterException.class,
                () -> associate("bad", "https://login.example.com", oidc -> oidc.groupsPrefix("system:")));
        assertThrows(InvalidParameterException.class,
                () -> associate("bad", "https://login.example.com", oidc -> oidc.clientId(null)));
        assertThrows(InvalidParameterException.class, () -> eks.describeIdentityProviderConfig(request -> request
                .clusterName(name).identityProviderConfig(config -> config.type("saml").name("bad"))));
        assertEquals(List.of(), eks.listUpdates(request -> request.name(name)).updateIds());

        associate("one", "https://login.example.com", oidc -> { });
        assertThrows(ResourceInUseException.class,
                () -> associate("one", "https://second.example.com", oidc -> { }));
        assertThrows(ResourceInUseException.class,
                () -> associate("two", "https://login.example.com", oidc -> { }));
        // A cluster takes a second one from Kubernetes 1.32 on.
        assertThrows(InvalidRequestException.class,
                () -> associate("two", "https://second.example.com", oidc -> { }));
        eks.updateClusterVersion(request -> request.name(name).version("1.32"));
        associate("two", "https://second.example.com", oidc -> { });
        assertEquals("https://second.example.com", describe("two").issuerUrl());
    }

    private void cluster(String version) {
        eks.createCluster(request -> request.name(name).version(version)
                .roleArn("arn:aws:iam::" + ACCOUNT + ":role/eks-role"));
    }

    private Update associate(String provider, String issuer,
                             Consumer<OidcIdentityProviderConfigRequest.Builder> more) {
        OidcIdentityProviderConfigRequest.Builder oidc = OidcIdentityProviderConfigRequest.builder()
                .identityProviderConfigName(provider).issuerUrl(issuer).clientId("kube");
        more.accept(oidc);
        return eks.associateIdentityProviderConfig(request -> request.clusterName(name).oidc(oidc.build())
                .tags(Map.of("team", provider)).clientRequestToken(provider + issuer)).update();
    }

    private OidcIdentityProviderConfig describe(String provider) {
        return eks.describeIdentityProviderConfig(request -> request.clusterName(name)
                .identityProviderConfig(named(provider))).identityProviderConfig().oidc();
    }

    private static IdentityProviderConfig named(String provider) {
        return IdentityProviderConfig.builder().type("oidc").name(provider).build();
    }
}
