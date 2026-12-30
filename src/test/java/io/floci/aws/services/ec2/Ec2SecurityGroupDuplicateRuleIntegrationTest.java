package io.floci.aws.services.ec2;

import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.IpPermission;
import software.amazon.awssdk.services.ec2.model.SecurityGroup;
import software.amazon.awssdk.services.ec2.model.SecurityGroupRule;

import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class Ec2SecurityGroupDuplicateRuleIntegrationTest extends Ec2SecurityGroupFixture {

    private final CloudFormationClient cfn = account.client(CloudFormationClient.builder());

    @ParameterizedTest
    @CsvSource({"false, ipv4", "true, ipv4", "false, ipv6", "true, ipv6",
            "false, group", "true, group", "false, prefix", "true, prefix"})
    void descriptionsDoNotDistinguishPermissions(boolean egress, String peer) {
        String source = switch (peer) {
            case "ipv4" -> "192.0.2.10/32";
            case "ipv6" -> "2001:db8::10/128";
            case "group" -> peerGroup;
            case "prefix" -> ec2.createManagedPrefixList(request -> request.prefixListName("listed")
                    .addressFamily("IPv4").maxEntries(1).entries(entry -> entry.cidr("192.0.2.0/24")))
                    .prefixList().prefixListId();
            default -> throw new IllegalArgumentException(peer);
        };
        authorize(egress, permission("tcp", 443, 443, source, "original"));
        Set<SecurityGroupRule> before = rules();
        SecurityGroup originalGroup = describedGroup();

        assertDuplicate(() -> authorize(egress, permission("tcp", 443, 443, source, "different description")));

        assertEquals(before, rules());
        assertEquals(originalGroup, describedGroup());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aDuplicateRejectsTheEntireBatch(boolean egress) {
        IpPermission existing = tcp(443, "192.0.2.10/32");
        authorize(egress, existing);
        Set<SecurityGroupRule> before = rules();
        SecurityGroup originalGroup = describedGroup();

        assertDuplicate(() -> authorize(egress, tcp(443, "192.0.2.11/32"), existing));

        assertEquals(before, rules());
        assertEquals(originalGroup, describedGroup());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void repeatedSourcesAndRepeatedPermissionsAreRejectedWithoutWrites(boolean egress) {
        Set<SecurityGroupRule> before = rules();
        SecurityGroup originalGroup = describedGroup();
        IpPermission duplicateSources = tcp(443, "192.0.2.10/32").toBuilder().ipRanges(
                range -> range.cidrIp("192.0.2.10/32"),
                range -> range.cidrIp("192.0.2.10/32").description("another label")).build();

        // A rule named twice in one request is AWS's InvalidParameterValue, not a duplicate of the group's rules
        // (measured in us-east-1).
        assertRepeatedInRequest(() -> authorize(egress, duplicateSources));
        assertEquals(before, rules());
        assertEquals(originalGroup, describedGroup());
        assertRepeatedInRequest(() -> authorize(egress, tcp(443, "192.0.2.10/32"), tcp(443, "192.0.2.10/32")));
        assertEquals(before, rules());
        assertEquals(originalGroup, describedGroup());
    }

    @ParameterizedTest
    @CsvSource({"false, false", "true, false", "false, true", "true, true"})
    void equivalentCidrsHaveOneCanonicalRuleAndCanBeRevokedByTheOriginalInput(boolean egress, boolean ipv6) {
        String supplied = ipv6 ? "2001:db8:0:0::27/64" : "192.0.2.27/24";
        String canonical = ipv6 ? "2001:db8::/64" : "192.0.2.0/24";
        IpPermission original = tcp(443, supplied);
        SecurityGroupRule created = authorize(egress, original).getFirst();
        assertEquals(canonical, ipv6 ? created.cidrIpv6() : created.cidrIpv4());
        SecurityGroupRule stored = rules().stream()
                .filter(rule -> rule.securityGroupRuleId().equals(created.securityGroupRuleId()))
                .findFirst().orElseThrow();
        assertEquals(canonical, ipv6 ? stored.cidrIpv6() : stored.cidrIpv4());
        assertDuplicate(() -> authorize(egress, tcp(443, canonical)));
        assertDuplicate(() -> authorize(egress, original));

        IpPermission described = permission("tcp", 443, 443, supplied, "canonical selector");
        if (egress) {
            ec2.updateSecurityGroupRuleDescriptionsEgress(request -> request.groupId(group).ipPermissions(described));
        } else {
            ec2.updateSecurityGroupRuleDescriptionsIngress(request -> request.groupId(group).ipPermissions(described));
        }
        assertEquals("canonical selector", ec2.describeSecurityGroupRules(request ->
                request.securityGroupRuleIds(created.securityGroupRuleId()))
                .securityGroupRules().getFirst().description());

        if (egress) {
            ec2.revokeSecurityGroupEgress(request -> request.groupId(group).ipPermissions(original));
        } else {
            ec2.revokeSecurityGroupIngress(request -> request.groupId(group).ipPermissions(original));
        }
        assertTrue(rules().stream().noneMatch(rule ->
                rule.securityGroupRuleId().equals(created.securityGroupRuleId())));
        assertNotEquals(created.securityGroupRuleId(), authorize(egress, original)
                .getFirst().securityGroupRuleId());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void protocolNumbersIdentifyTheSamePermissionButOtherPortsAndDirectionsRemainIndependent(boolean egress) {
        IpPermission original = tcp(443, "192.0.2.10/32");
        String id = authorize(egress, original).getFirst().securityGroupRuleId();

        assertDuplicate(() -> authorize(egress, original.toBuilder().ipProtocol("6").build()));

        assertNotEquals(id, authorize(egress, original.toBuilder().fromPort(8443).toPort(8443).build())
                .getFirst().securityGroupRuleId());
        assertNotEquals(id, authorize(egress, original.toBuilder().ipProtocol("udp").build())
                .getFirst().securityGroupRuleId());
        assertNotEquals(id, authorize(!egress, original).getFirst().securityGroupRuleId());
        assertNotEquals(id, ec2.authorizeSecurityGroupIngress(request ->
                request.groupId(peerGroup).ipPermissions(original))
                .securityGroupRules().getFirst().securityGroupRuleId());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void allTrafficIgnoresPortsWhenCheckingDuplicates(boolean egress) {
        IpPermission original = permission("-1", null, null, "192.0.2.10/32");
        authorize(egress, original);
        Set<SecurityGroupRule> before = rules();

        assertDuplicate(() -> authorize(egress, original.toBuilder().fromPort(0).toPort(0).build()));

        assertEquals(before, rules());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void simultaneousAuthorizationsCreateOnlyOneRule(boolean egress) throws Exception {
        CyclicBarrier start = new CyclicBarrier(2);
        Callable<String> operation = () -> {
            start.await(10, TimeUnit.SECONDS);
            try {
                authorize(egress, tcp(443, "192.0.2.10/32"));
                return "created";
            } catch (Ec2Exception duplicate) {
                assertEquals("InvalidPermission.Duplicate", duplicate.awsErrorDetails().errorCode());
                return "duplicate";
            }
        };
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<String> first = executor.submit(operation);
            Future<String> second = executor.submit(operation);
            List<String> results = List.of(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS));
            assertEquals(1, results.stream().filter("created"::equals).count(), results.toString());
            assertEquals(1, results.stream().filter("duplicate"::equals).count(), results.toString());
        }
        assertEquals(1, rules().stream()
                .filter(rule -> rule.isEgress() == egress && "192.0.2.10/32".equals(rule.cidrIpv4())).count());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void declarativeCreationFailsWithoutRemovingThePreexistingManualPermission(boolean egress) {
        SecurityGroupRule original = authorize(egress, tcp(443, "192.0.2.10/32")).getFirst();
        String template = """
                {"Resources":{"Rule":{"Type":"AWS::EC2::SecurityGroup%s","Properties":{
                  "GroupId":"%s","IpProtocol":"tcp","FromPort":443,"ToPort":443,"CidrIp":"192.0.2.10/32"}}}}
                """.formatted(egress ? "Egress" : "Ingress", group);
        CfnStackWaits.createStack(cfn, "duplicate", template, "ROLLBACK_COMPLETE");
        assertTrue(cfn.describeStackEvents(request -> request.stackName("duplicate")).stackEvents().stream()
                .anyMatch(event -> "CREATE_FAILED".equals(event.resourceStatusAsString())
                        && event.resourceStatusReason().contains("already exists")));
        assertTrue(rules().contains(original));

        CfnStackWaits.deleteStack(cfn, "duplicate");
        assertTrue(rules().contains(original));
    }

    private Set<SecurityGroupRule> rules() {
        return Set.copyOf(rules(group));
    }

    private static void assertRepeatedInRequest(Executable operation) {
        assertAwsError("InvalidParameterValue", 400, "The same permission must not appear multiple times", operation);
    }

    private static void assertDuplicate(Executable operation) {
        assertAwsError("InvalidPermission.Duplicate", 400, operation);
    }
}
