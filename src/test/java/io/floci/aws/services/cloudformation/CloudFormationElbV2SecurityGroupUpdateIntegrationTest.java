package io.floci.aws.services.cloudformation;

import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.SecurityGroup;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.AvailabilityZone;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancer;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Stack updates that change the security groups of an ELBv2 load balancer. The
 * <a href="https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-elasticloadbalancingv2-loadbalancer.html">
 * resource reference</a> gives {@code SecurityGroups} as updated without interruption, so the balancer keeps its ARN.
 */
@QuarkusTest
class CloudFormationElbV2SecurityGroupUpdateIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String A = Ec2Service.defaultSubnetId("us-east-1", "a", ACCOUNT);
    private static final String B = Ec2Service.defaultSubnetId("us-east-1", "b", ACCOUNT);
    private static final String C = Ec2Service.defaultSubnetId("us-east-1", "c", ACCOUNT);

    private final String stack = "lb-groups-" + Long.toString(System.nanoTime(), 36);
    private CloudFormationClient stacks;
    private ElasticLoadBalancingV2Client balancers;
    private Ec2Client ec2;

    @BeforeEach
    void connect() {
        stacks = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
        balancers = AwsTestClients.create(ElasticLoadBalancingV2Client.builder(), "test", Region.US_EAST_1);
        ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1);
    }

    @AfterEach
    void deleteTheStack() {
        try {
            CfnStackWaits.deleteStack(stacks, stack);
            assertEquals(Set.of(), stackGroups());
        } finally {
            stacks.close();
            balancers.close();
            ec2.close();
        }
    }

    /** The balancer leaves the dropped group before the cleanup deletes it, which EC2 refuses for a group in use. */
    @Test
    void anUpdateGivesTheLoadBalancerTheGroupsOfTheTemplate() {
        String arn = created(template("application", List.of("First"), List.of(A, B), ref("First")));
        assertEquals(Set.of("First"), groups());

        assertEquals(arn, updated(template("application", List.of("First", "Second"), List.of(A, B),
                ref("First") + ", " + ref("Second")), "UPDATE_COMPLETE"));
        assertEquals(Set.of("First", "Second"), groups());

        assertEquals(arn, updated(template("application", List.of("Second"), List.of(A, B), ref("Second")),
                "UPDATE_COMPLETE"));
        assertEquals(Set.of("Second"), groups());
        assertEquals(Set.of("Second"), stackGroups());

        assertEquals(arn, updated(template("application", List.of("Second"), List.of(A, B), ""), "UPDATE_COMPLETE"));
        assertEquals(Set.of("Second"), groups());
    }

    /** An earlier update made the group after the balancer, and the template that named its groups is gone. */
    @Test
    void anUpdateThatRemovesTheLoadBalancerAndItsGroupDeletesTheLoadBalancerFirst() {
        created(template("application", List.of("First"), List.of(A, B), ref("First")));
        updated(template("application", List.of("First", "Second"), List.of(A, B), ref("Second")), "UPDATE_COMPLETE");

        CfnStackWaits.updateStack(stacks, stack, "{\"Resources\": {" + group("First") + "}}", "UPDATE_COMPLETE");

        assertEquals(List.of("Balancer DELETE_IN_PROGRESS", "Balancer DELETE_COMPLETE",
                        "Second DELETE_IN_PROGRESS", "Second DELETE_COMPLETE"),
                stacks.describeStackEvents(request -> request.stackName(stack)).stackEvents().reversed().stream()
                        .map(event -> event.logicalResourceId() + " " + event.resourceStatusAsString())
                        .filter(event -> event.contains(" DELETE_")).toList());
        assertEquals(Set.of("First"), stackGroups());
    }

    @Test
    void aFailedUpdatePutsTheSubnetsAndGroupsBack() {
        created(template("application", List.of("First"), List.of(A, B), ref("First")));

        updated(failing(template("application", List.of("First", "Second"), List.of(A, C), ref("Second"))),
                "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(Set.of("First"), groups());
        assertEquals(Set.of(A, B), subnets());
        assertEquals(Set.of("First"), stackGroups());
    }

    /** SetSecurityGroups takes no empty list, and the rollback has to leave the balancer without groups all the same. */
    @Test
    void aFailedUpdateTakesTheGroupsFromALoadBalancerThatHadNone() {
        created(template("application", List.of(), List.of(A, B), ""));

        updated(failing(template("application", List.of("First"), List.of(A, B), ref("First"))),
                "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(Set.of(), groups());
        assertEquals(Set.of(), stackGroups());
    }

    /** The refused update has moved the balancer to its subnets before, and moves it back. */
    @Test
    void aGroupThatDoesNotExistFailsTheStack() {
        String unknown = "\"sg-0123456789abcdef0\"";
        CfnStackWaits.createStack(stacks, stack, template("application", List.of(), List.of(A, B), unknown),
                "ROLLBACK_COMPLETE");
        assertBalancerFailed("One or more security groups are invalid");
        CfnStackWaits.deleteStack(stacks, stack);

        created(template("application", List.of("First"), List.of(A, B), ref("First")));
        updated(template("application", List.of("First"), List.of(A, C), unknown), "UPDATE_ROLLBACK_COMPLETE");

        assertBalancerFailed("One or more security groups are invalid");
        assertEquals(Set.of("First"), groups());
        assertEquals(Set.of(A, B), subnets());
    }

    /** The subnets are moved first, so the refusal of the groups has to move them back. */
    @Test
    void aNetworkLoadBalancerCreatedWithoutGroupsTakesNone() {
        created(template("network", List.of(), List.of(A), ""));

        updated(template("network", List.of("First"), List.of(A, B), ref("First")), "UPDATE_ROLLBACK_COMPLETE");

        assertBalancerFailed("You cannot set security groups on a Network Load Balancer which was created without any"
                + " security groups.");
        assertEquals(Set.of(), groups());
        assertEquals(Set.of(A), subnets());
    }

    @Test
    void aNetworkLoadBalancerCreatedWithAGroupTakesAnother() {
        String arn = created(template("network", List.of("First"), List.of(A), ref("First")));

        assertEquals(arn, updated(template("network", List.of("Second"), List.of(A, B), ref("Second")),
                "UPDATE_COMPLETE"));

        assertEquals(Set.of("Second"), groups());
        assertEquals(Set.of(A, B), subnets());
        assertEquals(Set.of("Second"), stackGroups());
    }

    /**
     * {@code Fn::GetAtt} gives the groups as a list, which
     * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/cloudformation__ec2__elbv2/check_cfn_elbv2_internal_load_balancer_in_place_update_retained_replacement_then_not_found.py">
     * AWS joins for an output</a>.
     */
    @Test
    void anotherResourceAndAnOutputReadTheGroups() {
        String both = ref("First") + ", " + ref("Second");
        List<String> made = List.of("First", "Second");
        Stack created = CfnStackWaits.createStack(stacks, stack,
                reading(template("application", made, List.of(A, B), both)), "CREATE_COMPLETE");
        assertEquals(balancer().securityGroups(), List.of(CfnStackWaits.output(created, "Groups").split(",")));
        assertEquals(Set.of("First", "Second"), groups(stack + "-2"));

        Stack changed = CfnStackWaits.updateStack(stacks, stack,
                reading(template("application", made, List.of(A, B), ref("Second"))), "UPDATE_COMPLETE");
        assertEquals(balancer().securityGroups(), List.of(CfnStackWaits.output(changed, "Groups")));
        assertEquals(Set.of("Second"), groups(stack + "-2"));

        updated(failing(reading(template("application", made, List.of(A, B), ref("First")))),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(Set.of("Second"), groups());
        assertEquals(Set.of("Second"), groups(stack + "-2"));
    }

    @Test
    void theGroupsOfALoadBalancerWithoutAnyAreAnEmptyList() {
        Stack made = CfnStackWaits.createStack(stacks, stack,
                reading(template("application", List.of(), List.of(A, B), "")), "CREATE_COMPLETE");

        assertEquals("", CfnStackWaits.output(made, "Groups"));
        assertEquals(Set.of(), groups(stack + "-2"));
    }

    private void assertBalancerFailed(String reason) {
        assertTrue(stacks.describeStackEvents(request -> request.stackName(stack)).stackEvents().stream()
                .anyMatch(event -> "Balancer".equals(event.logicalResourceId())
                        && String.valueOf(event.resourceStatusReason()).contains(reason)), reason);
    }

    /** A balancer with {@code groups}, in a stack that also makes the named groups. */
    private String template(String type, List<String> made, List<String> subnets, String groups) {
        return """
                {"Resources": {%s
                "Balancer": {"Type": "AWS::ElasticLoadBalancingV2::LoadBalancer", "Properties": {
                  "Name": "%s", "Type": "%s", "Scheme": "internal", "Subnets": ["%s"]%s}}},
                "Outputs": {"Arn": {"Value": {"Ref": "Balancer"}}}}""".formatted(
                made.stream().map(name -> group(name) + ",").collect(Collectors.joining()), stack, type,
                String.join("\", \"", subnets), groups.isEmpty() ? "" : ", \"SecurityGroups\": [" + groups + "]");
    }

    /** A group of the default VPC. */
    private String group(String name) {
        return """
                "%s": {"Type": "AWS::EC2::SecurityGroup", "Properties": {
                  "GroupName": "%s-%s", "GroupDescription": "%s", "VpcId": "%s"}}""".formatted(name, stack, name,
                name, Ec2Service.defaultVpcId("us-east-1", ACCOUNT));
    }

    private static String ref(String name) {
        return "{\"Ref\": \"" + name + "\"}";
    }

    /** The template with an output of the balancer's groups and a second balancer that has the same. */
    private String reading(String template) {
        return template.replace("}}},\n\"Outputs\": {", """
                }},
                "Reader": {"Type": "AWS::ElasticLoadBalancingV2::LoadBalancer", "Properties": {
                  "Name": "%s-2", "Scheme": "internal", "Subnets": ["%s", "%s"],
                  "SecurityGroups": {"Fn::GetAtt": ["Balancer", "SecurityGroups"]}}}},
                "Outputs": {
                "Groups": {"Value": {"Fn::Join": [",", {"Fn::GetAtt": ["Balancer", "SecurityGroups"]}]}},
                """.formatted(stack, A, B).strip());
    }

    private static String failing(String template) {
        String after = template.contains("\"Reader\"") ? "Reader" : "Balancer";
        return template.replace("}}},\n\"Outputs\"",
                "}}" + CfnStackWaits.failingResourceAfter(after) + "},\n\"Outputs\"");
    }

    private String created(String template) {
        return arn(CfnStackWaits.createStack(stacks, stack, template, "CREATE_COMPLETE"));
    }

    private String updated(String template, String status) {
        return arn(CfnStackWaits.updateStack(stacks, stack, template, status));
    }

    private static String arn(Stack stack) {
        return CfnStackWaits.output(stack, "Arn");
    }

    /** The logical names of the groups the balancer has. */
    private Set<String> groups() {
        return groups(stack);
    }

    private Set<String> groups(String balancer) {
        List<String> ids = balancer(balancer).securityGroups();
        return ids.isEmpty() ? Set.of() : ec2.describeSecurityGroups(request -> request.groupIds(ids))
                .securityGroups().stream().map(this::logicalName).collect(Collectors.toSet());
    }

    /** Those of the groups the stack has. */
    private Set<String> stackGroups() {
        return ec2.describeSecurityGroups().securityGroups().stream()
                .filter(group -> group.groupName().startsWith(stack + "-"))
                .map(this::logicalName).collect(Collectors.toSet());
    }

    private String logicalName(SecurityGroup group) {
        return group.groupName().substring(stack.length() + 1);
    }

    private Set<String> subnets() {
        return balancer().availabilityZones().stream().map(AvailabilityZone::subnetId).collect(Collectors.toSet());
    }

    private LoadBalancer balancer() {
        return balancer(stack);
    }

    private LoadBalancer balancer(String name) {
        return balancers.describeLoadBalancers(request -> request.names(name)).loadBalancers().getFirst();
    }
}
