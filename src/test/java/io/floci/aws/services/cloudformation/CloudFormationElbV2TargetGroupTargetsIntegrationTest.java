package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetDescription;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetGroupNotFoundException;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetHealthStateEnum;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code Targets} on {@code AWS::ElasticLoadBalancingV2::TargetGroup}, read back through the AWS SDK's
 * DescribeTargetHealth: the stack registers the declared targets, an update registers the ones the
 * template gains and deregisters the ones it drops on the same group, a failed update puts them back,
 * whether it failed on the group or on a later resource, and a target registered outside the stack
 * stays registered. {@code TargetControlPort} is set, changed and put back in the same way.
 */
@QuarkusTest
class CloudFormationElbV2TargetGroupTargetsIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-tg-targets");

    @Test
    void ipTargetsFollowTheTemplateThroughChangeRollbackRefusalAndRemoval() {
        String arn = createGroup("ip", target("10.0.0.10"));
        assertEquals(Set.of("10.0.0.10:80"), registrations(arn));
        elb().registerTargets(request -> request.targetGroupArn(arn).targets(target -> target.id("10.0.0.99")));

        Stack changed = stack.update(template("ip", false, target("10.0.0.11"), target("10.0.0.12")),
                "UPDATE_COMPLETE");
        assertEquals(arn, output(changed, "TgArn"));
        Set<String> changedTargets = Set.of("10.0.0.11:80", "10.0.0.12:80", "10.0.0.99:80");
        assertEquals(changedTargets, registrations(arn));

        stack.update(template("ip", true, target("10.0.0.10")), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(changedTargets, registrations(arn));

        // RegisterTargets refuses a port out of range, so this update fails on the group itself.
        stack.update(template("ip", false, target("10.0.0.11"), target("10.0.0.13", 70000)),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(changedTargets, registrations(arn));

        stack.update(template("ip", false), "UPDATE_COMPLETE");
        assertEquals(Set.of("10.0.0.99:80"), registrations(arn));
    }

    /** An instance registered on two ports is two targets, and an update drops only the one it leaves out. */
    @Test
    void anInstanceTargetIsItsIdAndPort() {
        Ec2Client ec2 = stack.client(Ec2Client.builder());
        List<String> instances = ec2.runInstances(request -> request.imageId("ami-12345678").instanceType("t3.micro")
                .minCount(2).maxCount(2)).instances().stream().map(Instance::instanceId).toList();
        String first = instances.getFirst();
        String second = instances.getLast();
        String arn = createGroup("instance", target(first), target(first, 8080), target(second));
        assertEquals(Set.of(first + ":80", first + ":8080", second + ":80"), registrations(arn));

        stack.update(template("instance", false, target(first, 8080)), "UPDATE_COMPLETE");
        assertEquals(Set.of(first + ":8080"), registrations(arn));
        assertEquals(Set.of(first + ":80", second + ":80"), draining(arn));
        ec2.terminateInstances(request -> request.instanceIds(instances));
    }

    /** A Lambda target names no port, so the function is the whole target. */
    @Test
    void aLambdaTargetGroupSwitchesToTheDeclaredFunction() {
        String arn = createGroup("lambda", target(functionArn("first")));
        assertEquals(Set.of(functionArn("first")), registrations(arn));

        stack.update(template("lambda", false, target(functionArn("second"))), "UPDATE_COMPLETE");
        assertEquals(Set.of(functionArn("second")), registrations(arn));
    }

    /** The zone {@code all} is for an address outside the group's VPC, and AWS::NoValue takes the targets away. */
    @Test
    void aTargetWithAZoneFollowsTheParameterUntilTheStackIsDeleted() {
        Stack created = stack.create(zonedTemplate(8080, true, false));
        String arn = output(created, "TgArn");
        assertTrue(arn.endsWith(output(created, "FullName")), arn);
        assertEquals(Set.of("10.97.0.8:8080 all"), zonedRegistrations(arn));
        elb().registerTargets(request -> request.targetGroupArn(arn)
                .targets(target -> target.id("10.97.0.8").port(9000).availabilityZone("all")));

        Stack changed = stack.update(zonedTemplate(8090, true, false), "Address", "10.97.0.9", "UPDATE_COMPLETE");
        assertEquals(arn, output(changed, "TgArn"));
        assertEquals(Set.of("10.97.0.8:9000 all", "10.97.0.9:8090 all"), zonedRegistrations(arn));

        stack.update(zonedTemplate(8100, true, true), "Address", "10.97.0.10", "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(Set.of("10.97.0.8:9000 all", "10.97.0.9:8090 all"), zonedRegistrations(arn));

        stack.update(zonedTemplate(8090, false, false), "UPDATE_COMPLETE");
        assertEquals(Set.of("10.97.0.8:9000 all"), zonedRegistrations(arn));

        CfnStackWaits.deleteStack(stack.name());
        assertThrows(TargetGroupNotFoundException.class, () -> controlPort(arn));
    }

    @Test
    void theControlPortIsTheLastOneTheTemplateNamed() {
        String arn = output(stack.create(withSetting("\"TargetControlPort\": 8081", false)), "TgArn");
        assertEquals(8081, controlPort(arn));

        stack.update(withSetting("\"TargetControlPort\": 9000", false), "UPDATE_COMPLETE");
        assertEquals(9000, controlPort(arn));

        stack.update(template("ip", false), "UPDATE_COMPLETE");
        assertEquals(9000, controlPort(arn));

        stack.update(withSetting("\"TargetControlPort\": 9500", true), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(9000, controlPort(arn));
    }

    @Test
    void aTargetGroupThatDeclaresNoControlPortReportsNone() {
        assertNull(controlPort(createGroup("ip")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"Targets\": [{\"Id\": \"10.0.0.10\", \"Port\": 0}]", "\"TargetControlPort\": 70000"})
    void aRefusedSettingLeavesNoTargetGroup(String setting) {
        stack.create(withSetting("\"Name\": \"" + stack.name() + "\", " + setting, false), "ROLLBACK_COMPLETE");

        assertThrows(TargetGroupNotFoundException.class,
                () -> elb().describeTargetGroups(request -> request.names(stack.name())));
    }

    private static String withSetting(String setting, boolean laterFails) {
        return template("ip", laterFails).replace("\"TargetType\"", setting + ", \"TargetType\"");
    }

    private Integer controlPort(String arn) {
        return elb().describeTargetGroups(request -> request.targetGroupArns(arn)).targetGroups().getFirst()
                .targetControlPort();
    }

    /** One target on {@code port}, at the address the parameter names, in no zone of its own. */
    private static String zonedTemplate(int port, boolean declared, boolean laterFails) {
        return withSetting("""
                "Targets": {"Fn::If": ["Declared",
                  [{"Id": {"Ref": "Address"}, "Port": %d, "AvailabilityZone": "all"}], {"Ref": "AWS::NoValue"}]}"""
                .formatted(port), laterFails).replace("{\"Resources\"", """
                {"Parameters": {"Address": {"Type": "String", "Default": "10.97.0.8"}},
                 "Conditions": {"Declared": {"Fn::Equals": ["%s", "true"]}},
                 "Resources\"""".formatted(declared)).replace("\"Outputs\": {", """
                "Outputs": {"FullName": {"Value": {"Fn::GetAtt": ["Tg", "TargetGroupFullName"]}}, """);
    }

    private Set<String> zonedRegistrations(String arn) {
        return elb().describeTargetHealth(request -> request.targetGroupArn(arn)).targetHealthDescriptions().stream()
                .filter(description -> description.targetHealth().state() != TargetHealthStateEnum.DRAINING)
                .map(description -> description.target().id() + ":" + description.target().port() + " "
                        + description.target().availabilityZone())
                .collect(Collectors.toSet());
    }

    private ElasticLoadBalancingV2Client elb() {
        return stack.client(ElasticLoadBalancingV2Client.builder());
    }

    /** Creates the stack with a target group of {@code type} declaring {@code targets}, and returns its ARN. */
    private String createGroup(String type, String... targets) {
        return output(stack.create(template(type, false, targets)), "TgArn");
    }

    /** The group's registrations, each its Id and, when it has one, its port. */
    private Set<String> registrations(String arn) {
        return targets(arn, false);
    }

    /** The targets the stack deregistered from the group that are still draining. */
    private Set<String> draining(String arn) {
        return targets(arn, true);
    }

    private Set<String> targets(String arn, boolean draining) {
        return elb().describeTargetHealth(request -> request.targetGroupArn(arn)).targetHealthDescriptions().stream()
                .filter(description -> (description.targetHealth().state() == TargetHealthStateEnum.DRAINING)
                        == draining)
                .map(description -> {
                    TargetDescription target = description.target();
                    return target.port() == null ? target.id() : target.id() + ":" + target.port();
                })
                .collect(Collectors.toSet());
    }

    /**
     * A target group of {@code type}, on port 80 unless it is a Lambda group, declaring {@code targets},
     * or no {@code Targets} when there are none; with a resource that fails after it when
     * {@code laterFails}.
     */
    private static String template(String type, boolean laterFails, String... targets) {
        String network = "lambda".equals(type) ? ""
                : ", \"Protocol\": \"HTTP\", \"Port\": 80, \"VpcId\": \"vpc-0a1b2c3d4e5f60718\"";
        String declared = targets.length == 0 ? "" : ", \"Targets\": [" + String.join(", ", targets) + "]";
        return """
                {"Resources": {
                  "Tg": {"Type": "AWS::ElasticLoadBalancingV2::TargetGroup",
                    "Properties": {"TargetType": "%s"%s%s}}%s
                }, "Outputs": {"TgArn": {"Value": {"Ref": "Tg"}}}}
                """.formatted(type, network, declared, laterFails ? CfnStackWaits.failingResourceAfter("Tg") : "");
    }

    /** A declared target that names only its Id, so it takes the group's port. */
    private static String target(String id) {
        return "{\"Id\": \"" + id + "\"}";
    }

    /** A declared target with a port of its own. */
    private static String target(String id, int port) {
        return "{\"Id\": \"" + id + "\", \"Port\": " + port + "}";
    }

    private static String functionArn(String name) {
        return "arn:aws:lambda:us-east-1:000000000000:function:" + name;
    }
}
