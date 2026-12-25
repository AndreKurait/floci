package io.floci.aws.services.cloudfront;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudfront.CloudFrontClient;
import software.amazon.awssdk.services.cloudfront.model.CreateDistributionResponse;
import software.amazon.awssdk.services.cloudfront.model.CreateVpcOriginResponse;
import software.amazon.awssdk.services.cloudfront.model.DeleteVpcOriginResponse;
import software.amazon.awssdk.services.cloudfront.model.DistributionConfig;
import software.amazon.awssdk.services.cloudfront.model.GetVpcOriginResponse;
import software.amazon.awssdk.services.cloudfront.model.Origin;
import software.amazon.awssdk.services.cloudfront.model.OriginProtocolPolicy;
import software.amazon.awssdk.services.cloudfront.model.SslProtocol;
import software.amazon.awssdk.services.cloudfront.model.Tag;
import software.amazon.awssdk.services.cloudfront.model.UpdateVpcOriginResponse;
import software.amazon.awssdk.services.cloudfront.model.VpcOrigin;
import software.amazon.awssdk.services.cloudfront.model.VpcOriginConfig;
import software.amazon.awssdk.services.cloudfront.model.VpcOriginEndpointConfig;
import software.amazon.awssdk.services.cloudfront.model.VpcOriginList;
import software.amazon.awssdk.services.cloudfront.model.VpcOriginSummary;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.IpPermission;
import software.amazon.awssdk.services.ec2.model.UserIdGroupPair;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancer;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancerTypeEnum;
import software.amazon.awssdk.services.iam.IamClient;

import java.net.URI;
import java.util.List;

import static io.floci.aws.services.cloudfront.VpcOriginFixture.endpointConfig;
import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class CloudFrontVpcOriginSdkIntegrationTest {

    private static final String ACCOUNT = "555566668139";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private VpcOriginFixture vpc;

    @BeforeEach
    void makeVpc() {
        vpc = new VpcOriginFixture(ACCOUNT, endpoint, cleanup);
    }

    @Test
    void aVpcOriginIsCreatedReadListedChangedAndDeleted() {
        vpc.withInternetGateway();
        LoadBalancer first = vpc.loadBalancer("vpco-first");
        LoadBalancer second = vpc.loadBalancer("vpco-second", LoadBalancerTypeEnum.NETWORK, vpc.securityGroupId);
        try (CloudFrontClient client = client()) {
            VpcOriginEndpointConfig requested = endpointConfig("orders", first.loadBalancerArn()).toBuilder()
                    .originSslProtocols(ssl -> ssl.quantity(1).items(SslProtocol.TLS_V1_2)).build();
            CreateVpcOriginResponse created = client.createVpcOrigin(request -> request
                    .vpcOriginEndpointConfig(requested)
                    .tags(tags -> tags.items(Tag.builder().key("team").value("orders").build())));
            VpcOrigin origin = created.vpcOrigin();
            assertEquals(202, created.sdkHttpResponse().statusCode());
            assertTrue(created.location().endsWith("/vpc-origin/" + origin.id()));
            assertEquals("arn:aws:cloudfront::" + ACCOUNT + ":vpcorigin/" + origin.id(), origin.arn());
            assertEquals(ACCOUNT, origin.accountId());
            assertEquals("Deployed", origin.status());
            try (IamClient iam = AwsTestClients.create(IamClient.builder(), ACCOUNT, Region.US_EAST_1, endpoint)) {
                assertEquals("/aws-service-role/vpcorigin.cloudfront.amazonaws.com/", iam.getRole(request -> request
                        .roleName("AWSServiceRoleForCloudFrontVPCOrigin")).role().path());
            }
            assertEquals(requested.toBuilder().ipAddressType("ipv4").build(), origin.vpcOriginEndpointConfig());
            assertEquals("orders", client.listTagsForResource(request -> request.resource(origin.arn()))
                    .tags().items().getFirst().value());

            GetVpcOriginResponse read = client.getVpcOrigin(request -> request.id(origin.id()));
            assertEquals(origin, read.vpcOrigin());
            assertEquals(created.eTag(), read.eTag());
            VpcOriginSummary summary = client.listVpcOrigins(request -> { }).vpcOriginList().items().getFirst();
            assertEquals(List.of(origin.id(), "orders", first.loadBalancerArn(), "ipv4"), List.of(summary.id(),
                    summary.name(), summary.originEndpointArn(), summary.ipAddressTypeAsString()));

            assertAwsError("EntityAlreadyExists", 409, () -> client.createVpcOrigin(request -> request
                    .vpcOriginEndpointConfig(endpointConfig("orders", second.loadBalancerArn()))));

            VpcOriginEndpointConfig changed = endpointConfig("orders", second.loadBalancerArn()).toBuilder()
                    .httpPort(8080).originProtocolPolicy(OriginProtocolPolicy.MATCH_VIEWER)
                    .ipAddressType("dualstack").build();
            assertAwsError("InvalidIfMatchVersion", 400, () -> client.updateVpcOrigin(request -> request
                    .id(origin.id()).vpcOriginEndpointConfig(changed)));
            assertAwsError("PreconditionFailed", 412, () -> client.updateVpcOrigin(request -> request
                    .id(origin.id()).ifMatch("E000000000000").vpcOriginEndpointConfig(changed)));
            UpdateVpcOriginResponse updated = client.updateVpcOrigin(request -> request.id(origin.id())
                    .ifMatch(created.eTag()).vpcOriginEndpointConfig(changed));
            assertEquals(202, updated.sdkHttpResponse().statusCode());
            assertEquals(changed, updated.vpcOrigin().vpcOriginEndpointConfig());
            assertEquals(origin.createdTime(), updated.vpcOrigin().createdTime());
            assertNotEquals(created.eTag(), updated.eTag());

            assertAwsError("PreconditionFailed", 412, () -> client.deleteVpcOrigin(request -> request
                    .id(origin.id()).ifMatch(created.eTag())));
            DeleteVpcOriginResponse deleted = client.deleteVpcOrigin(request -> request.id(origin.id())
                    .ifMatch(updated.eTag()));
            assertEquals(202, deleted.sdkHttpResponse().statusCode());
            assertEquals(origin.id(), deleted.vpcOrigin().id());
            assertAwsError("EntityNotFound", 404, () -> client.getVpcOrigin(request -> request.id(origin.id())));
            assertAwsError("EntityNotFound", 404, () -> client.deleteVpcOrigin(request -> request
                    .id(origin.id()).ifMatch(updated.eTag())));
        }
    }

    /** The tags the request is checked for are its {@code Tag} elements, and no others are kept. */
    @Test
    void onlyATagElementIsATag() {
        vpc.withInternetGateway();
        String arn = vpc.loadBalancer("vpco-tags").loadBalancerArn();
        String request = """
                <CreateVpcOriginRequest><VpcOriginEndpointConfig><Name>tags</Name><Arn>%s</Arn>
                <HTTPPort>80</HTTPPort><HTTPSPort>443</HTTPSPort>
                <OriginProtocolPolicy>http-only</OriginProtocolPolicy></VpcOriginEndpointConfig>
                <Tags><Items><Tag><Key>one</Key><Value>1</Value></Tag>
                <Label><Key>two</Key><Value>2</Value></Label></Items></Tags></CreateVpcOriginRequest>"""
                .formatted(arn);
        String id = given().port(endpoint.getPort()).contentType("application/xml")
                .header("Authorization", auth(ACCOUNT, "cloudfront"))
                .body(request).when().post("/2020-05-31/vpc-origin").then().statusCode(202)
                .extract().xmlPath().getString("VpcOrigin.Id");
        try (CloudFrontClient client = client()) {
            GetVpcOriginResponse created = client.getVpcOrigin(read -> read.id(id));
            cleanup.register(() -> {
                try (CloudFrontClient each = client()) {
                    each.deleteVpcOrigin(removed -> removed.id(id).ifMatch(created.eTag()));
                }
            });
            assertEquals(List.of("one"), client.listTagsForResource(read -> read.resource(created.vpcOrigin().arn()))
                    .tags().items().stream().map(Tag::key).toList());
        }
    }

    @Test
    void theListIsReadPageByPage() {
        vpc.withInternetGateway();
        String arn = vpc.loadBalancer("vpco-pages").loadBalancerArn();
        try (CloudFrontClient client = client()) {
            List<String> ids = List.of(create(client, "one", arn).vpcOrigin().id(),
                    create(client, "two", arn).vpcOrigin().id()).stream().sorted().toList();
            VpcOriginList first = client.listVpcOrigins(request -> request.maxItems("1")).vpcOriginList();
            assertTrue(first.isTruncated());
            assertEquals(1, first.quantity());
            assertEquals(ids.getFirst(), first.items().getFirst().id());
            VpcOriginList second = client.listVpcOrigins(request -> request.maxItems("1")
                    .marker(first.nextMarker())).vpcOriginList();
            assertFalse(second.isTruncated());
            assertEquals(ids.getLast(), second.items().getFirst().id());
        }
    }

    @Test
    void onlyAReadyResourceOfAVpcWithAnInternetGatewayCanBeAVpcOrigin() {
        String grouped = vpc.loadBalancer("vpco-grouped").loadBalancerArn();
        String open = vpc.loadBalancer("vpco-open", LoadBalancerTypeEnum.NETWORK).loadBalancerArn();
        try (CloudFrontClient client = client()) {
            refused(client, endpointConfig("no-gateway", grouped));
            assertTrue(vpc.serviceGroups().isEmpty());
            vpc.withInternetGateway();
            refused(client, endpointConfig("no-group", open));
            refused(client, endpointConfig("gone", grouped + "0"));
            refused(client, endpointConfig("other-account", grouped.replace(ACCOUNT, "555566668140")));
            refused(client, endpointConfig("not-an-arn", "vpco-grouped"));
            refused(client, endpointConfig("bucket", "arn:aws:s3:::vpco-grouped"));
            refused(client, endpointConfig("no-instance",
                    "arn:aws:ec2:us-west-2:" + ACCOUNT + ":instance/i-0123456789abcdef0"));
            VpcOriginEndpointConfig valid = endpointConfig("valid", grouped);
            refused(client, valid.toBuilder().httpPort(0).build());
            refused(client, valid.toBuilder().httpsPort(65536).build());
            refused(client, valid.toBuilder().originProtocolPolicy("tls-only").build());
            refused(client, valid.toBuilder().ipAddressType("ipv6").build());
            refused(client, valid.toBuilder().originSslProtocols(ssl -> ssl.quantity(1)
                    .itemsWithStrings("TLSv1.4")).build());
            assertAwsError("InconsistentQuantities", 400, () -> client.createVpcOrigin(request -> request
                    .vpcOriginEndpointConfig(valid.toBuilder().originSslProtocols(ssl -> ssl.quantity(2)
                            .items(SslProtocol.TLS_V1_2)).build())));
            assertTrue(client.listVpcOrigins(request -> { }).vpcOriginList().items().isEmpty());
            assertTrue(vpc.serviceGroups().isEmpty());
        }
    }

    @Test
    void anInstanceCanBeAVpcOriginUntilItIsTerminated() {
        vpc.withInternetGateway();
        try (Ec2Client ec2 = vpc.ec2(); CloudFrontClient client = client()) {
            String subnet = ec2.describeSubnets(request -> request.filters(filter -> filter.name("vpc-id")
                    .values(vpc.vpcId))).subnets().getFirst().subnetId();
            String instance = ec2.runInstances(request -> request.imageId("ami-12345678").minCount(1).maxCount(1)
                    .instanceType("t3.micro").subnetId(subnet).securityGroupIds(vpc.securityGroupId))
                    .instances().getFirst().instanceId();
            cleanup.register(() -> terminate(instance));
            String arn = "arn:aws:ec2:us-west-2:" + ACCOUNT + ":instance/" + instance;
            assertEquals(arn, create(client, "instance", arn).vpcOrigin().vpcOriginEndpointConfig().arn());
            terminate(instance);
            refused(client, endpointConfig("terminated", arn));
        }
    }

    @Test
    void theVpcHasCloudFrontsSecurityGroupWhileItHasAVpcOrigin() {
        vpc.withInternetGateway();
        String arn = vpc.loadBalancer("vpco-groups").loadBalancerArn();
        try (CloudFrontClient client = client(); Ec2Client ec2 = vpc.ec2()) {
            CreateVpcOriginResponse first = create(client, "one", arn);
            String group = vpc.serviceGroups().getFirst().groupId();
            CreateVpcOriginResponse second = create(client, "two", arn);
            assertEquals(1, vpc.serviceGroups().size());
            delete(client, first);
            assertEquals(group, vpc.serviceGroups().getFirst().groupId());

            IpPermission rule = IpPermission.builder().ipProtocol("tcp").fromPort(80).toPort(80)
                    .userIdGroupPairs(UserIdGroupPair.builder().groupId(group).build()).build();
            ec2.authorizeSecurityGroupIngress(request -> request.groupId(vpc.securityGroupId).ipPermissions(rule));
            delete(client, second);
            assertEquals(group, vpc.serviceGroups().getFirst().groupId(), "a rule still names it");
            ec2.revokeSecurityGroupIngress(request -> request.groupId(vpc.securityGroupId).ipPermissions(rule));

            delete(client, create(client, "three", arn));
            assertTrue(vpc.serviceGroups().isEmpty());
        }
    }

    @Test
    void aDistributionHasAVpcOriginAsItsOrigin() {
        vpc.withInternetGateway();
        LoadBalancer balancer = vpc.loadBalancer("vpco-distribution");
        try (CloudFrontClient client = client()) {
            CreateVpcOriginResponse created = create(client, "site", balancer.loadBalancerArn());
            String id = created.vpcOrigin().id();
            assertAwsError("EntityNotFound", 404, () -> client.createDistribution(request -> request
                    .distributionConfig(distribution(balancer.dnsName(), named("vo_0000000000000000000000")))));
            assertAwsError("EntityNotFound", 404, () -> client.createDistribution(request -> request
                    .distributionConfig(distribution(balancer.dnsName(), named(id).toBuilder()
                            .ownerAccountId("555566668140").build()))));
            assertAwsError("InvalidOriginReadTimeout", 400, () -> client.createDistribution(request -> request
                    .distributionConfig(distribution(balancer.dnsName(), named(id).toBuilder()
                            .originReadTimeout(121).build()))));

            CreateDistributionResponse distribution = client.createDistribution(request -> request
                    .distributionConfig(distribution(balancer.dnsName(), named(id))));
            String distributionId = distribution.distribution().id();
            cleanup.register(() -> deleteDistribution(distributionId));
            Origin origin = client.getDistributionConfig(request -> request.id(distributionId))
                    .distributionConfig().origins().items().getFirst();
            assertEquals(named(id).toBuilder().originReadTimeout(30).originKeepaliveTimeout(5).build(),
                    origin.vpcOriginConfig());
            assertNull(origin.s3OriginConfig());
            assertNull(origin.customOriginConfig());
            assertEquals(List.of(distributionId), client.listDistributionsByVpcOriginId(request -> request
                    .vpcOriginId(id)).distributionIdList().items());
            assertAwsError("EntityNotFound", 404, () -> client.listDistributionsByVpcOriginId(request -> request
                    .vpcOriginId("vo_0000000000000000000000")));

            assertAwsError("CannotUpdateEntityWhileInUse", 409, () -> client.updateVpcOrigin(request -> request
                    .id(id).ifMatch(created.eTag())
                    .vpcOriginEndpointConfig(endpointConfig("renamed", balancer.loadBalancerArn()))));
            assertAwsError("CannotDeleteEntityWhileInUse", 409, () -> client.deleteVpcOrigin(request -> request
                    .id(id).ifMatch(created.eTag())));

            given().port(endpoint.getPort()).header("Host", distribution.distribution().domainName())
                    .when().get("/").then().statusCode(502);
        }
    }

    private static VpcOriginConfig named(String id) {
        return VpcOriginConfig.builder().vpcOriginId(id).build();
    }

    private static DistributionConfig distribution(String domainName, VpcOriginConfig vpcOrigin) {
        return DistributionConfig.builder().callerReference("vpc-origin-" + System.nanoTime()).comment("")
                .enabled(true)
                .origins(origins -> origins.quantity(1).items(Origin.builder().id("balancer")
                        .domainName(domainName).vpcOriginConfig(vpcOrigin).build()))
                .defaultCacheBehavior(behavior -> behavior.targetOriginId("balancer")
                        .viewerProtocolPolicy("allow-all"))
                .build();
    }

    private static void refused(CloudFrontClient client, VpcOriginEndpointConfig endpoint) {
        assertAwsError("InvalidArgument", 400, () -> client.createVpcOrigin(request -> request
                .vpcOriginEndpointConfig(endpoint)));
    }

    private CreateVpcOriginResponse create(CloudFrontClient client, String name, String arn) {
        CreateVpcOriginResponse created = client.createVpcOrigin(request -> request
                .vpcOriginEndpointConfig(endpointConfig(name, arn)));
        cleanup.register(() -> {
            try (CloudFrontClient each = client()) {
                if (each.listVpcOrigins(request -> { }).vpcOriginList().items().stream()
                        .anyMatch(origin -> origin.id().equals(created.vpcOrigin().id()))) {
                    delete(each, created);
                }
            }
        });
        return created;
    }

    private static void delete(CloudFrontClient client, CreateVpcOriginResponse created) {
        client.deleteVpcOrigin(request -> request.id(created.vpcOrigin().id()).ifMatch(created.eTag()));
    }

    private void deleteDistribution(String id) {
        try (CloudFrontClient client = client()) {
            String etag = client.updateDistribution(request -> request.id(id)
                    .ifMatch(client.getDistribution(read -> read.id(id)).eTag())
                    .distributionConfig(client.getDistributionConfig(read -> read.id(id)).distributionConfig()
                            .toBuilder().enabled(false).build())).eTag();
            client.deleteDistribution(request -> request.id(id).ifMatch(etag));
        }
    }

    private void terminate(String instance) {
        try (Ec2Client ec2 = vpc.ec2()) {
            ec2.terminateInstances(request -> request.instanceIds(instance));
        }
    }

    private CloudFrontClient client() {
        return AwsTestClients.create(CloudFrontClient.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
    }
}
