package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.acm.AcmClient;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.ClientVpnAuthenticationType;
import software.amazon.awssdk.services.ec2.model.CreateFlowLogsResponse;
import software.amazon.awssdk.services.ec2.model.CreateNetworkAclResponse;
import software.amazon.awssdk.services.ec2.model.CreateRouteTableResponse;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.FlowLog;
import software.amazon.awssdk.services.ec2.model.FlowLogsResourceType;
import software.amazon.awssdk.services.ec2.model.Image;
import software.amazon.awssdk.services.ec2.model.LaunchTemplate;
import software.amazon.awssdk.services.ec2.model.LaunchTemplateVersion;
import software.amazon.awssdk.services.ec2.model.ManagedPrefixList;
import software.amazon.awssdk.services.ec2.model.NetworkAcl;
import software.amazon.awssdk.services.ec2.model.NetworkInterface;
import software.amazon.awssdk.services.ec2.model.ResourceType;
import software.amazon.awssdk.services.ec2.model.RouteTable;
import software.amazon.awssdk.services.ec2.model.SpotInstanceRequest;
import software.amazon.awssdk.services.ec2.model.TagSpecification;
import software.amazon.awssdk.services.ec2.model.TrafficType;

import java.net.URI;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * A create sent again with its client token is answered with what the first request made, and nothing is made twice.
 *
 * @see <a href="https://docs.aws.amazon.com/ec2/latest/devguide/ec2-api-idempotency.html">EC2 idempotency</a>
 */
@QuarkusTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class Ec2CreationTokensIntegrationTest {

    private static final String ACCOUNT = "255000000001";
    private static final String MISMATCH = "IdempotentParameterMismatch";

    @TestHTTPResource("/")
    URI endpoint;

    private Ec2Client ec2;
    private String vpc;
    private String subnet;

    @BeforeAll
    void network() {
        ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
        vpc = ec2.createVpc(r -> r.cidrBlock("10.41.0.0/16")).vpc().vpcId();
        subnet = ec2.createSubnet(r -> r.vpcId(vpc).cidrBlock("10.41.1.0/24").availabilityZone("us-east-1a"))
                .subnet().subnetId();
    }

    @AfterAll
    void close() {
        ec2.close();
    }

    @Test
    void aNetworkAclIsMadeOnce() {
        String token = token();
        CreateNetworkAclResponse first = ec2.createNetworkAcl(r -> r.vpcId(vpc).clientToken(token)
                .tagSpecifications(named(ResourceType.NETWORK_ACL, "one")));
        String id = first.networkAcl().networkAclId();

        CreateNetworkAclResponse again = ec2.createNetworkAcl(r -> r.vpcId(vpc).clientToken(token)
                .tagSpecifications(named(ResourceType.NETWORK_ACL, "one")));

        assertEquals(id, again.networkAcl().networkAclId());
        assertEquals("one", again.networkAcl().tags().getFirst().value());
        assertEquals(List.of(token, token), List.of(first.clientToken(), again.clientToken()));
        assertAwsError(MISMATCH, 400, "Wrong arguments for request with token " + token,
                () -> ec2.createNetworkAcl(r -> r.vpcId(vpc).clientToken(token)
                        .tagSpecifications(named(ResourceType.NETWORK_ACL, "two"))));
        assertEquals(List.of(id), customAcls());

        ec2.deleteNetworkAcl(r -> r.networkAclId(id));
        String next = ec2.createNetworkAcl(r -> r.vpcId(vpc).clientToken(token)).networkAcl().networkAclId();
        assertNotEquals(id, next, "a token whose resource is gone may be used again");
        ec2.deleteNetworkAcl(r -> r.networkAclId(next));
    }

    private List<String> customAcls() {
        return ec2.describeNetworkAcls(r -> r.filters(is("vpc-id", vpc), is("default", "false"))).networkAcls()
                .stream().map(NetworkAcl::networkAclId).toList();
    }

    @Test
    void aRouteTableIsMadeOnce() {
        String token = token();
        CreateRouteTableResponse first = ec2.createRouteTable(r -> r.vpcId(vpc).clientToken(token)
                .tagSpecifications(named(ResourceType.ROUTE_TABLE, "one")));
        String id = first.routeTable().routeTableId();
        ec2.createTags(r -> r.resources(id).tags(t -> t.key("Name").value("later")));

        CreateRouteTableResponse again = ec2.createRouteTable(r -> r.vpcId(vpc).clientToken(token)
                .tagSpecifications(named(ResourceType.ROUTE_TABLE, "one")));

        assertEquals(id, again.routeTable().routeTableId());
        assertEquals("later", again.routeTable().tags().getFirst().value(), "the table is answered as it is now");
        assertEquals(List.of(token, token), List.of(first.clientToken(), again.clientToken()));
        assertAwsError(MISMATCH, 400, () -> ec2.createRouteTable(r -> r.vpcId(vpc).clientToken(token)));
        assertEquals(List.of(id), ec2.describeRouteTables(r -> r.filters(is("vpc-id", vpc))).routeTables().stream()
                .filter(table -> table.associations().stream().noneMatch(association -> association.main()))
                .map(RouteTable::routeTableId).toList());
    }

    @Test
    void aNetworkInterfaceIsMadeOnce() {
        String token = token();
        NetworkInterface first = ec2.createNetworkInterface(r -> r.subnetId(subnet).description("probe")
                .clientToken(token)).networkInterface();

        NetworkInterface again = ec2.createNetworkInterface(r -> r.subnetId(subnet).description("probe")
                .clientToken(token)).networkInterface();

        assertEquals(first.networkInterfaceId(), again.networkInterfaceId());
        assertEquals(first.privateIpAddress(), again.privateIpAddress());
        assertAwsError(MISMATCH, 400, "Wrong arguments for token: " + token,
                () -> ec2.createNetworkInterface(r -> r.subnetId(subnet).description("changed").clientToken(token)));
        assertEquals(List.of(first.networkInterfaceId()),
                ec2.describeNetworkInterfaces(r -> r.filters(is("subnet-id", subnet))).networkInterfaces().stream()
                        .map(NetworkInterface::networkInterfaceId).toList());
    }

    @Test
    void aLaunchTemplateIsMadeOnce() {
        String token = token();
        String name = "lt-" + token;
        String id = launchTemplate(name, token, "t3.micro").launchTemplateId();

        assertEquals(id, launchTemplate(name, token, "t3.micro").launchTemplateId());
        assertAwsError(MISMATCH, 400, "Client token already used before.",
                () -> launchTemplate(name, token, "t3.small"));
        assertAwsError("InvalidLaunchTemplateName.AlreadyExistsException", 400,
                () -> launchTemplate(name, token(), "t3.micro"));
        assertEquals(List.of("1 t3.micro"), versions(id));
    }

    private LaunchTemplate launchTemplate(String name, String token, String instanceType) {
        return ec2.createLaunchTemplate(r -> r.launchTemplateName(name).clientToken(token)
                .launchTemplateData(data -> data.instanceType(instanceType))).launchTemplate();
    }

    private List<String> versions(String template) {
        return ec2.describeLaunchTemplateVersions(r -> r.launchTemplateId(template)).launchTemplateVersions()
                .stream().map(version -> version.versionNumber() + " "
                        + version.launchTemplateData().instanceTypeAsString()).sorted().toList();
    }

    @Test
    void aLaunchTemplateVersionIsMadeOnce() {
        String id = launchTemplate("lt-" + token(), token(), "t3.micro").launchTemplateId();
        String token = token();
        assertEquals(2, version(id, token, "second").versionNumber());
        assertEquals(2, version(id, token, "second").versionNumber());
        assertEquals(3, version(id, token(), "third").versionNumber());

        LaunchTemplateVersion again = version(id, token, "second");

        assertEquals(2, again.versionNumber());
        assertEquals("second", again.versionDescription());
        assertAwsError(MISMATCH, 400, "Client token already used before", () -> version(id, token, "changed"));
        assertEquals(List.of("1 t3.micro", "2 t3.small", "3 t3.small"), versions(id));
    }

    private LaunchTemplateVersion version(String template, String token, String description) {
        return ec2.createLaunchTemplateVersion(r -> r.launchTemplateId(template).versionDescription(description)
                .launchTemplateData(data -> data.instanceType("t3.small")).clientToken(token)).launchTemplateVersion();
    }

    @Test
    void aRepeatedDefaultVersionChangeIsNotAppliedAgain() {
        String id = launchTemplate("lt-" + token(), token(), "t3.micro").launchTemplateId();
        version(id, token(), "second");
        String token = token();
        assertEquals(2, defaultVersion(id, "2", token));
        assertEquals(1, defaultVersion(id, "1", token()));

        assertEquals(2, defaultVersion(id, "2", token), "the first request's answer");

        assertEquals(1, ec2.describeLaunchTemplates(r -> r.launchTemplateIds(id)).launchTemplates().getFirst()
                .defaultVersionNumber(), "the later change stands");
        assertAwsError(MISMATCH, 400, "The specified client token has already been used before.",
                () -> defaultVersion(id, "1", token));
    }

    private long defaultVersion(String template, String version, String token) {
        return ec2.modifyLaunchTemplate(r -> r.launchTemplateId(template).defaultVersion(version).clientToken(token))
                .launchTemplate().defaultVersionNumber();
    }

    @Test
    void aPrefixListIsMadeOnce() {
        String token = token();
        String id = prefixList(token, 2).prefixListId();

        assertEquals(id, prefixList(token, 2).prefixListId());
        assertAwsError(MISMATCH, 400, "The specified client token was already used in a previous request.",
                () -> prefixList(token, 4));
        assertEquals(List.of(id), ec2.describeManagedPrefixLists(r -> r.filters(is("prefix-list-name", token)))
                .prefixLists().stream().map(ManagedPrefixList::prefixListId).toList());
    }

    private ManagedPrefixList prefixList(String token, int maxEntries) {
        return ec2.createManagedPrefixList(r -> r.prefixListName(token).addressFamily("IPv4").maxEntries(maxEntries)
                .clientToken(token)).prefixList();
    }

    @Test
    void anImageIsCopiedOnce() {
        String source = ec2.registerImage(r -> r.name("source-" + token()).rootDeviceName("/dev/xvda")).imageId();
        String token = token();
        String id = copy(source, "copy-" + token, token);

        assertEquals(id, copy(source, "copy-" + token, token));
        assertAwsError(MISMATCH, 400, "Arguments on this idempotent request are inconsistent with arguments used in "
                + "previous request(s).", () -> copy(source, "other-" + token, token));
        assertEquals(List.of(id), ec2.describeImages(r -> r.owners("self")
                .filters(Filter.builder().name("name").values("copy-" + token, "other-" + token).build()))
                .images().stream().map(Image::imageId).toList());
    }

    private String copy(String source, String name, String token) {
        return ec2.copyImage(r -> r.sourceImageId(source).sourceRegion("us-east-1").name(name).clientToken(token))
                .imageId();
    }

    @Test
    void aFlowLogIsMadeOnceAndAnotherRequestWithItsTokenAnswersIt() {
        String token = token();
        String logged = ec2.createVpc(r -> r.cidrBlock("10.42.0.0/16")).vpc().vpcId();
        CreateFlowLogsResponse first = flowLogs(logged, TrafficType.ALL, token);

        CreateFlowLogsResponse again = flowLogs(logged, TrafficType.ALL, token);
        CreateFlowLogsResponse changed = flowLogs(logged, TrafficType.REJECT, token);

        assertEquals(token, first.clientToken());
        assertEquals(first.flowLogIds(), again.flowLogIds());
        assertEquals(first.flowLogIds(), changed.flowLogIds());
        assertEquals(token, changed.clientToken());
        assertEquals(List.of("ALL"), ec2.describeFlowLogs(r -> r.filter(is("resource-id", logged))).flowLogs()
                .stream().map(FlowLog::trafficTypeAsString).toList());

        String long65 = "x".repeat(65);
        assertAwsError("InvalidParameterValue", 400, "1 validation error detected: Value '" + long65
                + "' at 'clientToken' has an invalid format", () -> flowLogs(logged, TrafficType.REJECT, long65));
        assertEquals(1, flowLogs(logged, TrafficType.REJECT, "x".repeat(64)).flowLogIds().size());
    }

    private CreateFlowLogsResponse flowLogs(String resource, TrafficType traffic, String token) {
        return ec2.createFlowLogs(r -> r.resourceType(FlowLogsResourceType.VPC).resourceIds(resource)
                .trafficType(traffic).logDestinationType("cloud-watch-logs").logGroupName("/flow/" + resource)
                .deliverLogsPermissionArn("arn:aws:iam::" + ACCOUNT + ":role/flow").clientToken(token));
    }

    @Test
    void dedicatedHostsAreAllocatedOnce() {
        String token = token();
        List<String> ids = hosts(token, 2);

        assertEquals(ids, hosts(token, 2));
        assertAwsError(MISMATCH, 400, () -> hosts(token, 3));
        assertEquals(2, ec2.describeHosts(r -> r.filter(is("availability-zone", "us-east-1b"))).hosts().size());
        ec2.releaseHosts(r -> r.hostIds(ids));
    }

    private List<String> hosts(String token, int quantity) {
        return ec2.allocateHosts(r -> r.availabilityZone("us-east-1b").instanceType("m5.large").quantity(quantity)
                .clientToken(token)).hostIds();
    }

    @Test
    void aSpotRequestLaunchesOnce() {
        String token = token();
        SpotInstanceRequest first = spot(token, "0.05");
        try {
            SpotInstanceRequest again = spot(token, "0.05");

            assertEquals(first.spotInstanceRequestId(), again.spotInstanceRequestId());
            assertEquals(first.instanceId(), again.instanceId());
            assertAwsError(MISMATCH, 400, () -> spot(token, "0.06"));
            assertEquals(1, ec2.describeSpotInstanceRequests().spotInstanceRequests().size());
        } finally {
            ec2.terminateInstances(r -> r.instanceIds(first.instanceId()));
        }
    }

    private SpotInstanceRequest spot(String token, String price) {
        return ec2.requestSpotInstances(r -> r.spotPrice(price).instanceCount(1).clientToken(token)
                        .launchSpecification(l -> l.imageId("ami-0abcdef1234567890").instanceType("t2.micro")))
                .spotInstanceRequests().getFirst();
    }

    @Test
    void aClientVpnRuleAndRouteAreAddedOnce() {
        String endpointId = clientVpnEndpoint();
        String token = token();
        Consumer<String> authorize = group -> ec2.authorizeClientVpnIngress(r -> r.clientVpnEndpointId(endpointId)
                .targetNetworkCidr("10.41.0.0/16").accessGroupId(group).clientToken(token));
        authorize.accept("Domain Users");
        authorize.accept("Domain Users");
        assertAwsError(MISMATCH, 400, () -> authorize.accept("Domain Admins"));
        assertEquals(1, ec2.describeClientVpnAuthorizationRules(r -> r.clientVpnEndpointId(endpointId))
                .authorizationRules().size());

        ec2.revokeClientVpnIngress(r -> r.clientVpnEndpointId(endpointId).targetNetworkCidr("10.41.0.0/16")
                .accessGroupId("Domain Users"));
        authorize.accept("Domain Admins");
        assertEquals("Domain Admins", ec2.describeClientVpnAuthorizationRules(r -> r.clientVpnEndpointId(endpointId))
                .authorizationRules().getFirst().groupId(), "a token whose rule is gone may be used again");

        Consumer<String> route = description -> ec2.createClientVpnRoute(r -> r.clientVpnEndpointId(endpointId)
                .destinationCidrBlock("192.168.0.0/16").targetVpcSubnetId(subnet).description(description)
                .clientToken(token));
        route.accept("office");
        route.accept("office");
        assertAwsError(MISMATCH, 400, () -> route.accept("home"));
        assertEquals(1, ec2.describeClientVpnRoutes(r -> r.clientVpnEndpointId(endpointId)).routes().stream()
                .filter(held -> "192.168.0.0/16".equals(held.destinationCidr())).count());
    }

    private String clientVpnEndpoint() {
        try (AcmClient acm = AwsTestClients.create(AcmClient.builder(), ACCOUNT, Region.US_EAST_1, endpoint)) {
            String certificate = acm.requestCertificate(r -> r.domainName("vpn.example.com")).certificateArn();
            String id = ec2.createClientVpnEndpoint(r -> r.clientCidrBlock("172.16.0.0/20").vpcId(vpc)
                    .serverCertificateArn(certificate).connectionLogOptions(log -> log.enabled(false))
                    .authenticationOptions(a -> a.type(ClientVpnAuthenticationType.CERTIFICATE_AUTHENTICATION)
                            .mutualAuthentication(m -> m.clientRootCertificateChainArn(certificate))))
                    .clientVpnEndpointId();
            ec2.associateClientVpnTargetNetwork(r -> r.clientVpnEndpointId(id).subnetId(subnet));
            return id;
        }
    }

    private static String token() {
        return UUID.randomUUID().toString();
    }

    private static Filter is(String name, String value) {
        return Filter.builder().name(name).values(value).build();
    }

    private static TagSpecification named(ResourceType type, String name) {
        return TagSpecification.builder().resourceType(type).tags(t -> t.key("Name").value(name)).build();
    }
}
