package io.floci.aws.services.cloudformation;

import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.IpamCleanup;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.AddressFamily;
import software.amazon.awssdk.services.ec2.model.Ipam;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancer;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancerNotFoundException;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.MinimumLoadBalancerCapacity;

import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code MinimumLoadBalancerCapacity}, {@code Ipv4IpamPoolId} and
 * {@code EnforceSecurityGroupInboundRulesOnPrivateLinkTraffic} of an
 * {@code AWS::ElasticLoadBalancingV2::LoadBalancer}.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationElbV2LoadBalancerSettingsIntegrationTest {

    private static final String ACCOUNT = "555566668232";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String stack = uniqueName("lb-settings-");
    private final String application = uniqueName("a-");
    private final String network = uniqueName("n-");
    private CloudFormationClient cfn;
    private ElasticLoadBalancingV2Client elb;
    private Ec2Client ec2;
    private String first;
    private String second;

    @BeforeEach
    void poolsOfPublicAddresses() {
        cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
        elb = AwsTestClients.create(ElasticLoadBalancingV2Client.builder(), ACCOUNT, Region.US_EAST_1);
        ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1);
        Ipam ipam = ec2.createIpam(request -> request.operatingRegions(region -> region.regionName("us-east-1")))
                .ipam();
        cleanup.register(() -> IpamCleanup.delete(ec2, ipam));
        first = pool(ipam);
        second = pool(ipam);
        cleanup.register(() -> CfnStackWaits.deleteStack(cfn, stack));
    }

    @Test
    void theSettingsAreGivenChangedAndPutBack() {
        CfnStackWaits.createStack(cfn, stack, template(first, 200, "off", 6_000, false), "CREATE_COMPLETE");
        assertHas(first, 200, "off", 6_000);

        CfnStackWaits.updateStack(cfn, stack, template(second, 300, "on", 5_500, true), "UPDATE_ROLLBACK_COMPLETE");
        assertHas(first, 200, "off", 6_000);

        CfnStackWaits.updateStack(cfn, stack, template(second, 300, "on", 5_500, false), "UPDATE_COMPLETE");
        assertHas(second, 300, "on", 5_500);
    }

    @Test
    void whatAFailedUpdateGaveIsTakenAwayAgainAndWhatATemplateNoLongerNamesStays() {
        CfnStackWaits.createStack(cfn, stack, template(null, null, null, null, false), "CREATE_COMPLETE");
        assertHas(null, null, "on", null);

        CfnStackWaits.updateStack(cfn, stack, template(first, 100, "off", 5_500, true), "UPDATE_ROLLBACK_COMPLETE");
        assertHas(null, null, "on", null);

        CfnStackWaits.updateStack(cfn, stack, template(first, 100, "off", 5_500, false), "UPDATE_COMPLETE");
        CfnStackWaits.updateStack(cfn, stack, template(null, null, null, null, false), "UPDATE_COMPLETE");
        assertHas(first, 100, "off", 5_500);
    }

    @Test
    void aRefusedReservationLeavesNoLoadBalancer() {
        CfnStackWaits.createStack(cfn, stack, template(null, 99, null, null, false), "ROLLBACK_COMPLETE");
        assertThrows(LoadBalancerNotFoundException.class, () -> described(application));
    }

    @Test
    void thePrivateLinkSettingOfALoadBalancerWithoutSecurityGroupsIsLeftOut() {
        String groups = "\"SecurityGroups\":[\"" + Ec2Service.defaultSecurityGroupId("us-east-1", ACCOUNT) + "\"],";
        String template = template(null, null, "off", null, false);
        assertTrue(template.contains(groups));

        CfnStackWaits.createStack(cfn, stack, template.replace(groups, ""), "CREATE_COMPLETE");

        assertEquals(List.of(), described(network).securityGroups());
    }

    @Test
    void eachSettingIsChangedWithTheRightForItsOwnRequest() {
        CfnStackWaits.createStack(cfn, stack, template(first, 200, "off", 6_000, false), "CREATE_COMPLETE");
        String user = uniqueName("lb-");
        String key = EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(ACCOUNT, "iam"), user)
                .accessKeyId();
        try (CloudFormationClient caller = AwsTestClients.create(CloudFormationClient.builder(), key,
                Region.US_EAST_1)) {
            refusedWithout(caller, user, "ModifyIpPools", template(second, 200, "off", 6_000, false));
            refusedWithout(caller, user, "ModifyCapacityReservation", template(first, 300, "off", 6_000, false));
            refusedWithout(caller, user, "SetSecurityGroups", template(first, 200, "on", 6_000, false));
        }
    }

    private void refusedWithout(CloudFormationClient caller, String user, String action, String template) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), user, "only", policyOf("""
                {"Effect":"Allow","Action":"*","Resource":"*"},
                {"Effect":"Deny","Action":"elasticloadbalancing:%s","Resource":"*"}
                """.formatted(action)));
        CfnStackWaits.updateStack(caller, stack, template, "UPDATE_ROLLBACK_COMPLETE");
        assertHas(first, 200, "off", 6_000);
    }

    private void assertHas(String pool, Integer applicationUnits, String onPrivateLink, Integer networkUnits) {
        LoadBalancer balancer = described(application);
        assertEquals(pool, balancer.ipamPools() == null ? null : balancer.ipamPools().ipv4IpamPoolId());
        assertEquals(applicationUnits, reserved(balancer));
        LoadBalancer other = described(network);
        assertEquals(onPrivateLink, other.enforceSecurityGroupInboundRulesOnPrivateLinkTraffic());
        assertEquals(networkUnits, reserved(other));
    }

    private LoadBalancer described(String name) {
        return elb.describeLoadBalancers(request -> request.names(name)).loadBalancers().getFirst();
    }

    private Integer reserved(LoadBalancer balancer) {
        MinimumLoadBalancerCapacity minimum = elb.describeCapacityReservation(request -> request
                .loadBalancerArn(balancer.loadBalancerArn())).minimumLoadBalancerCapacity();
        return minimum == null ? null : minimum.capacityUnits();
    }

    private String pool(Ipam ipam) {
        return ec2.createIpamPool(request -> request.ipamScopeId(ipam.publicDefaultScopeId())
                .addressFamily(AddressFamily.IPV4).locale("us-east-1").publicIpSource("amazon").awsService("ec2"))
                .ipamPool().ipamPoolId();
    }

    private String template(String pool, Integer applicationUnits, String onPrivateLink, Integer networkUnits,
                            boolean fail) {
        String subnets = "\"Subnets\":[\"" + Ec2Service.defaultSubnetId("us-east-1", "a", ACCOUNT) + "\",\""
                + Ec2Service.defaultSubnetId("us-east-1", "b", ACCOUNT) + "\"]";
        String failure = fail ? """
                ,"Failure":{"Type":"AWS::ElasticLoadBalancingV2::TargetGroup","DependsOn":["Application","Network"],
                "Properties":{"Protocol":"HTTP","Port":0,"TargetType":"ip","VpcId":"%s"}}
                """.formatted(Ec2Service.defaultVpcId("us-east-1", ACCOUNT)) : "";
        return """
                {"Resources":{
                  "Application":{"Type":"AWS::ElasticLoadBalancingV2::LoadBalancer","Properties":{
                    "Name":"%s","Type":"application",%s%s%s}},
                  "Network":{"Type":"AWS::ElasticLoadBalancingV2::LoadBalancer","Properties":{
                    "Name":"%s","Type":"network","SecurityGroups":["%s"],%s%s%s}}%s
                }}
                """.formatted(application, subnets, text("Ipv4IpamPoolId", pool), units(applicationUnits),
                network, Ec2Service.defaultSecurityGroupId("us-east-1", ACCOUNT), subnets,
                text("EnforceSecurityGroupInboundRulesOnPrivateLinkTraffic", onPrivateLink), units(networkUnits),
                failure);
    }

    private static String text(String property, String value) {
        return value == null ? "" : ",\"" + property + "\":\"" + value + "\"";
    }

    private static String units(Integer units) {
        return units == null ? "" : ",\"MinimumLoadBalancerCapacity\":{\"CapacityUnits\":" + units + "}";
    }
}
