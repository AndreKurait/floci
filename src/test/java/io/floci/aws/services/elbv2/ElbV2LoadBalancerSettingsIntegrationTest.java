package io.floci.aws.services.elbv2;

import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.AddressFamily;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.CapacityReservationStateEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.CreateLoadBalancerRequest;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.DescribeCapacityReservationResponse;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.IpAddressType;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancer;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancerTypeEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ModifyCapacityReservationResponse;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.RemoveIpamPoolEnum;

import java.util.List;
import java.util.function.Consumer;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** The capacity reservation, the IPAM pool and the PrivateLink setting of a load balancer. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class ElbV2LoadBalancerSettingsIntegrationTest {

    private static final String ACCOUNT = "555566668231";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private ElasticLoadBalancingV2Client elb;
    private Ec2Client ec2;

    @BeforeEach
    void connect() {
        elb = AwsTestClients.create(ElasticLoadBalancingV2Client.builder(), ACCOUNT, Region.US_EAST_1);
        ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1);
    }

    @Test
    void aReservationIsKeptLoweredTwiceADayAndGivenUp() {
        String arn = balancer(LoadBalancerTypeEnum.APPLICATION, request -> { }).loadBalancerArn();
        assertEquals(List.of(), reservation(arn).capacityReservationState());

        ModifyCapacityReservationResponse reserved = reserve(arn, 300);
        assertEquals(300, reserved.minimumLoadBalancerCapacity().capacityUnits());
        assertEquals(2, reserved.decreaseRequestsRemaining());
        DescribeCapacityReservationResponse kept = reservation(arn);
        assertEquals(reserved.lastModifiedTime(), kept.lastModifiedTime());
        assertEquals(List.of("us-east-1a", "us-east-1b"),
                kept.capacityReservationState().stream().map(zone -> zone.availabilityZone()).toList());
        kept.capacityReservationState().forEach(zone -> {
            assertEquals(CapacityReservationStateEnum.PROVISIONED, zone.state().code());
            assertEquals(150.0, zone.effectiveCapacityUnits());
        });

        assertEquals(1, reserve(arn, 200).decreaseRequestsRemaining());
        assertEquals(0, reserve(arn, 100).decreaseRequestsRemaining());
        reserve(arn, 200);
        assertAwsError("CapacityDecreaseRequestLimitExceeded", 400, () -> reserve(arn, 100));
        assertAwsError("InvalidConfigurationRequest", 400, () -> reserve(arn, 99));
        assertEquals(200, reservation(arn).minimumLoadBalancerCapacity().capacityUnits());

        assertAwsError("ValidationError", 400,
                () -> elb.modifyCapacityReservation(request -> request.loadBalancerArn(arn)));
        assertNull(elb.modifyCapacityReservation(request -> request.loadBalancerArn(arn)
                .resetCapacityReservation(true)).minimumLoadBalancerCapacity());
        assertNull(reservation(arn).minimumLoadBalancerCapacity());
    }

    @Test
    void aPoolIsGivenChangedAndTakenAway() {
        String ipam = ec2.createIpam(request -> request.operatingRegions(region -> region.regionName("us-east-1")))
                .ipam().ipamId();
        cleanup.register(() -> ec2.deleteIpam(request -> request.ipamId(ipam).cascade(true)));
        String first = pool(ipam, true);
        String second = pool(ipam, true);
        String unusable = pool(ipam, false);

        LoadBalancer created = balancer(LoadBalancerTypeEnum.APPLICATION,
                request -> request.ipamPools(pools -> pools.ipv4IpamPoolId(first)));
        String arn = created.loadBalancerArn();
        assertEquals(first, created.ipamPools().ipv4IpamPoolId());
        assertEquals(first, described(arn).ipamPools().ipv4IpamPoolId());
        assertEquals(second, elb.modifyIpPools(request -> request.loadBalancerArn(arn)
                .ipamPools(pools -> pools.ipv4IpamPoolId(second))).ipamPools().ipv4IpamPoolId());

        assertAwsError("InvalidParameterValue", 400, () -> give(arn, unusable));
        assertAwsError("InvalidConfigurationRequest", 400, () -> elb.setIpAddressType(request -> request
                .loadBalancerArn(arn).ipAddressType(IpAddressType.DUALSTACK_WITHOUT_PUBLIC_IPV4)));
        assertEquals(second, described(arn).ipamPools().ipv4IpamPoolId());

        assertNull(elb.modifyIpPools(request -> request.loadBalancerArn(arn)
                .removeIpamPools(RemoveIpamPoolEnum.IPV4)).ipamPools());
        assertNull(described(arn).ipamPools());

        String internal = balancer(LoadBalancerTypeEnum.APPLICATION, request -> request.scheme("internal"))
                .loadBalancerArn();
        String network = balancer(LoadBalancerTypeEnum.NETWORK, request -> { }).loadBalancerArn();
        for (String other : List.of(internal, network)) {
            assertAwsError("InvalidConfigurationRequest", 400, () -> give(other, first));
        }
    }

    @Test
    void theGroupsOfANetworkLoadBalancerApplyToPrivateLinkUnlessTurnedOff() {
        String group = Ec2Service.defaultSecurityGroupId("us-east-1", ACCOUNT);
        String arn = balancer(LoadBalancerTypeEnum.NETWORK, request -> request.securityGroups(group))
                .loadBalancerArn();
        assertEquals("on", described(arn).enforceSecurityGroupInboundRulesOnPrivateLinkTraffic());

        assertEquals("off", elb.setSecurityGroups(request -> request.loadBalancerArn(arn).securityGroups(group)
                        .enforceSecurityGroupInboundRulesOnPrivateLinkTraffic("off"))
                .enforceSecurityGroupInboundRulesOnPrivateLinkTrafficAsString());
        assertEquals("off", elb.setSecurityGroups(request -> request.loadBalancerArn(arn).securityGroups(group))
                .enforceSecurityGroupInboundRulesOnPrivateLinkTrafficAsString());
        assertAwsError("ValidationError", 400, () -> elb.setSecurityGroups(request -> request.loadBalancerArn(arn)
                .securityGroups(group).enforceSecurityGroupInboundRulesOnPrivateLinkTraffic("maybe")));
        assertEquals("off", described(arn).enforceSecurityGroupInboundRulesOnPrivateLinkTraffic());

        assertNull(described(balancer(LoadBalancerTypeEnum.NETWORK, request -> { }).loadBalancerArn())
                .enforceSecurityGroupInboundRulesOnPrivateLinkTraffic());
        assertNull(balancer(LoadBalancerTypeEnum.APPLICATION, request -> { })
                .enforceSecurityGroupInboundRulesOnPrivateLinkTraffic());
    }

    @Test
    void bothRequestsAreCheckedOnTheirLoadBalancer() {
        String arn = balancer(LoadBalancerTypeEnum.APPLICATION, request -> { }).loadBalancerArn();
        String other = balancer(LoadBalancerTypeEnum.APPLICATION, request -> { }).loadBalancerArn();
        String user = uniqueName("settings-");
        String key = EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(ACCOUNT, "iam"), user)
                .accessKeyId();
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), user, "one", policyOf("""
                {"Effect":"Allow","Resource":"%s","Action":[
                "elasticloadbalancing:ModifyCapacityReservation","elasticloadbalancing:ModifyIpPools"]}
                """.formatted(arn)));

        for (List<String> settings : List.of(
                List.of("ModifyCapacityReservation", "MinimumLoadBalancerCapacity.CapacityUnits", "100"),
                List.of("ModifyIpPools", "RemoveIpamPools.member.1", "ipv4"))) {
            assertEquals(200, status(key, arn, settings), settings.getFirst());
            assertEquals(403, status(key, other, settings), settings.getFirst());
        }
        assertNull(reservation(other).minimumLoadBalancerCapacity());
    }

    private static int status(String key, String arn, List<String> settings) {
        return given().header("Authorization", auth(key, "elasticloadbalancing"))
                .formParam("Action", settings.getFirst()).formParam("Version", "2015-12-01")
                .formParam("LoadBalancerArn", arn).formParam(settings.get(1), settings.get(2)).post("/").statusCode();
    }

    private String pool(String ipam, boolean forPublicAddresses) {
        String scope = ec2.describeIpams(request -> request.ipamIds(ipam)).ipams().getFirst()
                .publicDefaultScopeId();
        return ec2.createIpamPool(request -> {
            request.ipamScopeId(scope).addressFamily(AddressFamily.IPV4);
            if (forPublicAddresses) {
                request.locale("us-east-1").publicIpSource("amazon").awsService("ec2");
            }
        }).ipamPool().ipamPoolId();
    }

    private void give(String arn, String pool) {
        elb.modifyIpPools(request -> request.loadBalancerArn(arn).ipamPools(pools -> pools.ipv4IpamPoolId(pool)));
    }

    private ModifyCapacityReservationResponse reserve(String arn, int units) {
        return elb.modifyCapacityReservation(request -> request.loadBalancerArn(arn)
                .minimumLoadBalancerCapacity(capacity -> capacity.capacityUnits(units)));
    }

    private DescribeCapacityReservationResponse reservation(String arn) {
        return elb.describeCapacityReservation(request -> request.loadBalancerArn(arn));
    }

    private LoadBalancer described(String arn) {
        return elb.describeLoadBalancers(request -> request.loadBalancerArns(arn)).loadBalancers().getFirst();
    }

    private LoadBalancer balancer(LoadBalancerTypeEnum type, Consumer<CreateLoadBalancerRequest.Builder> settings) {
        LoadBalancer created = elb.createLoadBalancer(request -> settings.accept(request.name(uniqueName("s-"))
                .type(type).subnets(Ec2Service.defaultSubnetId("us-east-1", "a", ACCOUNT),
                        Ec2Service.defaultSubnetId("us-east-1", "b", ACCOUNT)))).loadBalancers().getFirst();
        cleanup.register(() -> elb.deleteLoadBalancer(request -> request.loadBalancerArn(created.loadBalancerArn())));
        return created;
    }
}
