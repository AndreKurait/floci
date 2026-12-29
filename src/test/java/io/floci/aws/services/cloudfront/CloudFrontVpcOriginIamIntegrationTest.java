package io.floci.aws.services.cloudfront;

import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.services.cloudfront.CloudFrontClient;
import software.amazon.awssdk.services.cloudfront.model.CreateVpcOriginResponse;
import software.amazon.awssdk.services.cloudfront.model.Tag;
import software.amazon.awssdk.services.cloudfront.model.UpdateVpcOriginResponse;
import software.amazon.awssdk.services.cloudfront.model.VpcOriginEndpointConfig;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.AccessKey;

import static io.floci.aws.services.cloudfront.VpcOriginFixture.endpointConfig;
import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Each VPC origin request needs its own action, on the VPC origin it names. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFrontVpcOriginIamIntegrationTest {

    @RegisterExtension
    final TestAccount account = new TestAccount();

    private final CloudFrontClient admin = account.client(CloudFrontClient.builder());
    private String balancerArn;

    @BeforeEach
    void makeBalancer() {
        balancerArn = new VpcOriginFixture(account).withInternetGateway()
                .loadBalancer("vpco-iam").loadBalancerArn();
    }

    @Test
    void aRequestNeedsItsActionOnTheVpcOriginItNames() {
        AccessKey user = account.user(IamTestPolicies.EMPTY_POLICY_DOCUMENT);
        CloudFrontClient caller = account.client(CloudFrontClient.builder(), user);
        CreateVpcOriginResponse named = create(admin, "named");
        CreateVpcOriginResponse other = create(admin, "other");
        String id = named.vpcOrigin().id();
        String otherId = other.vpcOrigin().id();
        VpcOriginEndpointConfig changed = endpointConfig("changed", balancerArn);

        denied(() -> caller.getVpcOrigin(request -> request.id(id)));
        allow(user, "cloudfront:GetVpcOrigin", named.vpcOrigin().arn());
        assertEquals(id, caller.getVpcOrigin(request -> request.id(id)).vpcOrigin().id());
        denied(() -> caller.getVpcOrigin(request -> request.id(otherId)));

        denied(() -> caller.listVpcOrigins(request -> { }));
        allow(user, "cloudfront:ListVpcOrigins", "*");
        assertEquals(2, caller.listVpcOrigins(request -> { }).vpcOriginList().quantity());

        denied(() -> caller.listDistributionsByVpcOriginId(request -> request.vpcOriginId(id)));
        allow(user, "cloudfront:ListDistributionsByVpcOriginId", "*");
        assertEquals(0, caller.listDistributionsByVpcOriginId(request -> request.vpcOriginId(id))
                .distributionIdList().quantity());

        denied(() -> caller.updateVpcOrigin(request -> request.id(id).ifMatch(named.eTag())
                .vpcOriginEndpointConfig(changed)));
        allow(user, "cloudfront:UpdateVpcOrigin", named.vpcOrigin().arn());
        UpdateVpcOriginResponse updated = caller.updateVpcOrigin(request -> request.id(id).ifMatch(named.eTag())
                .vpcOriginEndpointConfig(changed));
        denied(() -> caller.updateVpcOrigin(request -> request.id(otherId).ifMatch(other.eTag())
                .vpcOriginEndpointConfig(endpointConfig("another", balancerArn))));

        denied(() -> caller.deleteVpcOrigin(request -> request.id(id).ifMatch(updated.eTag())));
        allow(user, "cloudfront:DeleteVpcOrigin", named.vpcOrigin().arn());
        denied(() -> caller.deleteVpcOrigin(request -> request.id(otherId).ifMatch(other.eTag())));
        caller.deleteVpcOrigin(request -> request.id(id).ifMatch(updated.eTag()));
        assertEquals("other", admin.getVpcOrigin(request -> request.id(otherId)).vpcOrigin()
                .vpcOriginEndpointConfig().name());
    }

    @Test
    void aVpcOriginWithTagsNeedsTheTagActionToo() {
        AccessKey user = account.user(IamTestPolicies.EMPTY_POLICY_DOCUMENT);
        CloudFrontClient caller = account.client(CloudFrontClient.builder(), user);
        denied(() -> caller.createVpcOrigin(request -> request
                .vpcOriginEndpointConfig(endpointConfig("untagged", balancerArn))));
        allow(user, "cloudfront:CreateVpcOrigin", "*");
        create(caller, "untagged");
        denied(() -> createTagged(caller));
        allow(user, "cloudfront:TagResource", "arn:aws:cloudfront::" + account.id() + ":vpcorigin/*");
        createTagged(caller);
    }

    private void createTagged(CloudFrontClient client) {
        client.createVpcOrigin(request -> request
                .vpcOriginEndpointConfig(endpointConfig("tagged", balancerArn))
                .tags(tags -> tags.items(Tag.builder().key("team").value("orders").build())));
    }

    private CreateVpcOriginResponse create(CloudFrontClient client, String name) {
        return client.createVpcOrigin(request -> request
                .vpcOriginEndpointConfig(endpointConfig(name, balancerArn)));
    }

    private static void denied(Executable call) {
        assertAwsError("AccessDenied", 403, call);
    }

    /** Allows {@code user} the action next to those it has. */
    private void allow(AccessKey user, String action, String resource) {
        account.client(IamClient.builder()).putUserPolicy(request -> request.userName(user.userName())
                .policyName(action.replace(':', '-')).policyDocument(policyOf(statement("Allow", action, resource))));
    }
}
