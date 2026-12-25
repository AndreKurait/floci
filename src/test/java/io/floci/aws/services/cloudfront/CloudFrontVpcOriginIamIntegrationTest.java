package io.floci.aws.services.cloudfront;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudfront.CloudFrontClient;
import software.amazon.awssdk.services.cloudfront.model.CreateVpcOriginResponse;
import software.amazon.awssdk.services.cloudfront.model.Tag;
import software.amazon.awssdk.services.cloudfront.model.UpdateVpcOriginResponse;
import software.amazon.awssdk.services.cloudfront.model.VpcOriginEndpointConfig;

import java.net.URI;
import java.util.UUID;

import static io.floci.aws.services.cloudfront.VpcOriginFixture.endpointConfig;
import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Each VPC origin request needs its own action, on the VPC origin it names. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFrontVpcOriginIamIntegrationTest {

    private static final String ACCOUNT = "555566668140";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String user = "vpc-origins-" + UUID.randomUUID();
    private String balancerArn;

    @BeforeEach
    void makeBalancer() {
        balancerArn = new VpcOriginFixture(ACCOUNT, endpoint, cleanup).withInternetGateway()
                .loadBalancer("vpco-iam").loadBalancerArn();
    }

    @Test
    void aRequestNeedsItsActionOnTheVpcOriginItNames() {
        try (CloudFrontClient admin = client(ACCOUNT, "test"); CloudFrontClient caller = caller()) {
            CreateVpcOriginResponse named = create(admin, "named");
            CreateVpcOriginResponse other = create(admin, "other");
            String id = named.vpcOrigin().id();
            String otherId = other.vpcOrigin().id();
            VpcOriginEndpointConfig changed = endpointConfig("changed", balancerArn);

            denied(() -> caller.getVpcOrigin(request -> request.id(id)));
            allow("cloudfront:GetVpcOrigin", named.vpcOrigin().arn());
            assertEquals(id, caller.getVpcOrigin(request -> request.id(id)).vpcOrigin().id());
            denied(() -> caller.getVpcOrigin(request -> request.id(otherId)));

            denied(() -> caller.listVpcOrigins(request -> { }));
            allow("cloudfront:ListVpcOrigins", "*");
            assertEquals(2, caller.listVpcOrigins(request -> { }).vpcOriginList().quantity());

            denied(() -> caller.listDistributionsByVpcOriginId(request -> request.vpcOriginId(id)));
            allow("cloudfront:ListDistributionsByVpcOriginId", "*");
            assertEquals(0, caller.listDistributionsByVpcOriginId(request -> request.vpcOriginId(id))
                    .distributionIdList().quantity());

            denied(() -> caller.updateVpcOrigin(request -> request.id(id).ifMatch(named.eTag())
                    .vpcOriginEndpointConfig(changed)));
            allow("cloudfront:UpdateVpcOrigin", named.vpcOrigin().arn());
            UpdateVpcOriginResponse updated = caller.updateVpcOrigin(request -> request.id(id).ifMatch(named.eTag())
                    .vpcOriginEndpointConfig(changed));
            denied(() -> caller.updateVpcOrigin(request -> request.id(otherId).ifMatch(other.eTag())
                    .vpcOriginEndpointConfig(endpointConfig("another", balancerArn))));

            denied(() -> caller.deleteVpcOrigin(request -> request.id(id).ifMatch(updated.eTag())));
            allow("cloudfront:DeleteVpcOrigin", named.vpcOrigin().arn());
            denied(() -> caller.deleteVpcOrigin(request -> request.id(otherId).ifMatch(other.eTag())));
            caller.deleteVpcOrigin(request -> request.id(id).ifMatch(updated.eTag()));
            assertEquals("other", admin.getVpcOrigin(request -> request.id(otherId)).vpcOrigin()
                    .vpcOriginEndpointConfig().name());
        }
    }

    @Test
    void aVpcOriginWithTagsNeedsTheTagActionToo() {
        try (CloudFrontClient caller = caller()) {
            denied(() -> caller.createVpcOrigin(request -> request
                    .vpcOriginEndpointConfig(endpointConfig("untagged", balancerArn))));
            allow("cloudfront:CreateVpcOrigin", "*");
            create(caller, "untagged");
            denied(() -> createTagged(caller));
            allow("cloudfront:TagResource", "arn:aws:cloudfront::" + ACCOUNT + ":vpcorigin/*");
            createTagged(caller);
        }
    }

    private void createTagged(CloudFrontClient client) {
        cleaned(client.createVpcOrigin(request -> request
                .vpcOriginEndpointConfig(endpointConfig("tagged", balancerArn))
                .tags(tags -> tags.items(Tag.builder().key("team").value("orders").build()))));
    }

    private CreateVpcOriginResponse create(CloudFrontClient client, String name) {
        return cleaned(client.createVpcOrigin(request -> request
                .vpcOriginEndpointConfig(endpointConfig(name, balancerArn))));
    }

    private CreateVpcOriginResponse cleaned(CreateVpcOriginResponse created) {
        String id = created.vpcOrigin().id();
        cleanup.register(() -> {
            try (CloudFrontClient admin = client(ACCOUNT, "test")) {
                if (admin.listVpcOrigins(request -> { }).vpcOriginList().items().stream()
                        .anyMatch(origin -> origin.id().equals(id))) {
                    String etag = admin.getVpcOrigin(request -> request.id(id)).eTag();
                    admin.deleteVpcOrigin(request -> request.id(id).ifMatch(etag));
                }
            }
        });
        return created;
    }

    private static void denied(Executable call) {
        assertAwsError("AccessDenied", 403, call);
    }

    private void allow(String action, String resource) {
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), auth(ACCOUNT, "iam"), user, action.replace(':', '-'),
                policyOf(statement("Allow", action, resource)));
    }

    private CloudFrontClient caller() {
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(cleanup, endpoint.getPort(),
                auth(ACCOUNT, "iam"), user);
        return client(credentials.accessKeyId(), credentials.secretAccessKey());
    }

    private CloudFrontClient client(String accessKey, String secretKey) {
        return AwsTestClients.create(CloudFrontClient.builder(), accessKey, secretKey, Region.US_EAST_1, endpoint);
    }
}
