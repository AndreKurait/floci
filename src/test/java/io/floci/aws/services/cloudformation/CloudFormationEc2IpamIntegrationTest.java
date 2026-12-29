package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.ec2.Ec2IpamService;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Ipam;
import io.floci.aws.services.ec2.model.IpamPool;
import io.floci.aws.services.ec2.model.IpamPoolAllocation;
import io.floci.aws.services.ec2.model.IpamPoolCidr;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An IPAM of a stack with its pools, their CIDRs and an allocation, and who may change them. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationEc2IpamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String REGION = "us-east-1";
    private static final String OLD = """
            "Description": "old", "AllocationDefaultNetmaskLength": 24, "AutoImport": true,
            "AllocationResourceTags": [{"Key": "team", "Value": "red"}], "Tags": [{"Key": "Owner", "Value": "one"}],
            "ProvisionedCidrs": [{"Cidr": "10.0.0.0/16"}, {"Cidr": "10.1.0.0/16"}]""";
    private static final String NEW = """
            "Description": "new", "AllocationDefaultNetmaskLength": 20, "AutoImport": false,
            "AllocationResourceTags": [{"Key": "env", "Value": "dev"}], "Tags": [{"Key": "Owner", "Value": "two"}],
            "ProvisionedCidrs": [{"Cidr": "10.1.0.0/16"}, {"Cidr": "10.2.0.0/16"}]""";
    private static final String OLD_IPAM = "\"Description\": \"old\", \"EnablePrivateGua\": true,"
            + " \"MeteredAccount\": \"resource-owner\","
            + " \"OperatingRegions\": [{\"RegionName\": \"us-east-1\"}, {\"RegionName\": \"us-west-2\"}]";
    private static final String NEW_IPAM = "\"Description\": \"new\","
            + " \"OperatingRegions\": [{\"RegionName\": \"us-east-1\"}, {\"RegionName\": \"eu-west-1\"}]";

    @Inject
    Ec2IpamService ipams;

    @Inject
    Ec2Service ec2;

    @Test
    void anIpamAndItsPoolsChangeInPlace() {
        deploy("CreateStack", root, template(OLD_IPAM, OLD, ""), "CREATE_COMPLETE");
        String ipam = ipam().getIpamId();
        IpamPool made = pool("old");
        String pool = made.getIpamPoolId();
        Map<String, String> cidrIds = cidrIds(pool);
        assertOld(ipam, pool);
        assertEquals(List.of("10.64.0.0/20"), cidrs(child(pool)));
        IpamPoolAllocation allocation = inAccount(() -> ipams.getIpamPoolAllocations(REGION, child(pool))).getFirst();
        assertEquals("10.64.0.0/24", allocation.getCidr());
        String described = cfn("DescribeStacks", root).when().post("/").then().statusCode(200).extract().asString();
        assertThat(described, containsString("<OutputValue>" + child(pool) + "|"
                + allocation.getIpamPoolAllocationId() + "|10.64.0.0/24</OutputValue>"));
        assertThat(described, containsString("<OutputValue>" + pool + "|" + cidrIds.get("10.9.0.0/16")
                + "</OutputValue>"));
        assertThat(described, containsString("<OutputValue>2</OutputValue>"));

        deploy("UpdateStack", root, template(NEW_IPAM, NEW, CfnStackWaits.failingResourceAfter("Pool")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertOld(ipam, pool);
        assertEquals(cidrIds, cidrIds(pool));

        deploy("UpdateStack", root, template(NEW_IPAM, NEW, ""), "UPDATE_COMPLETE");
        Ipam changed = ipam();
        assertEquals(ipam, changed.getIpamId());
        assertEquals("new", changed.getDescription());
        assertEquals(List.of("us-east-1", "eu-west-1"), changed.getOperatingRegions());
        assertEquals("ipam-owner", changed.getMeteredAccount());
        assertEquals(false, changed.getEnablePrivateGua());
        IpamPool changedPool = pool("new");
        assertEquals(pool, changedPool.getIpamPoolId());
        assertEquals(20, changedPool.getAllocationDefaultNetmaskLength());
        assertEquals(List.of("env"), changedPool.getAllocationResourceTags().stream().map(Tag::getKey).toList());
        assertEquals(List.of("10.1.0.0/16", "10.2.0.0/16", "10.9.0.0/16"), cidrs(pool));
        assertEquals(cidrIds.get("10.1.0.0/16"), cidrIds(pool).get("10.1.0.0/16"));
        assertEquals("two", owner(pool));

        deleteStack(root);
        assertEquals(List.of(), inAccount(() -> ipams.describeIpams(REGION, List.of())));
        assertEquals(List.of(), inAccount(() -> ipams.describeIpamPools(REGION, List.of(), List.of())));
    }

    @Test
    void whatIsInUseOutsideTheStackStays() {
        deploy("CreateStack", root, simple("\"ProvisionedCidrs\": [{\"Cidr\": \"10.0.0.0/16\"}]"), "CREATE_COMPLETE");
        String pool = pool(null).getIpamPoolId();
        IpamPoolAllocation allocation = inAccount(() -> ipams.allocateIpamPoolCidr(REGION, pool, 24, null, null));

        cfn("DeleteStack", root).when().post("/").then().statusCode(200);
        assertEquals("DELETE_FAILED", terminal());
        assertEquals(1, inAccount(() -> ipams.getIpamPoolAllocations(REGION, pool)).size());
        assertEquals(List.of("10.0.0.0/16"), cidrs(pool));
        assertEquals(1, inAccount(() -> ipams.describeIpams(REGION, List.of())).size());

        inAccount(() -> {
            ipams.releaseIpamPoolAllocation(REGION, pool, allocation.getIpamPoolAllocationId(), allocation.getCidr());
            return null;
        });
        String within = inAccount(() -> ipams.createIpamPool(REGION, pool(null).getIpamScopeId(), REGION, pool, "ipv4",
                "made outside the stack", account)).getIpamPoolId();
        cfn("DeleteStack", root).when().post("/").then().statusCode(200);
        assertEquals("DELETE_FAILED", terminal());
        assertEquals(List.of("10.0.0.0/16"), cidrs(pool));

        inAccount(() -> ipams.deleteIpamPool(REGION, within, true));
        deleteStack(root);
        assertEquals(List.of(), inAccount(() -> ipams.describeIpams(REGION, List.of())));
    }

    @Test
    void aPoolIsGivenAndLosesCidrsOnlyByWhoMayDoItToThatPool() {
        String first = simple("\"ProvisionedCidrs\": [{\"Cidr\": \"10.0.0.0/16\"}]");
        String create = allow("ec2:CreateIpam", "ec2:CreateIpamPool", "ec2:DeleteIpam", "ec2:DeleteIpamPool");
        assertCreateRefused(caller(STACKS_ONLY, create), first, "ec2:ProvisionIpamPoolCidr", ":ipam-pool/ipam-pool-");
        assertEquals(List.of(), inAccount(() -> ipams.describeIpamPools(REGION, List.of(), List.of())));
        deleteStack(root);

        deploy("CreateStack", caller(STACKS_ONLY, create, allow("ec2:ProvisionIpamPoolCidr")), first,
                "CREATE_COMPLETE");
        String pool = pool(null).getIpamPoolId();
        String arn = "arn:aws:ec2::" + account + ":ipam-pool/" + pool;
        String second = simple("\"ProvisionedCidrs\": [{\"Cidr\": \"10.1.0.0/16\"}]");
        String add = statement("Allow", "ec2:ProvisionIpamPoolCidr", arn);
        assertUpdateRefused(caller(STACKS_ONLY, add, allow("ec2:ModifyIpamPool"),
                statement("Allow", "ec2:DeprovisionIpamPoolCidr", arn + "0")), second, "ec2:DeprovisionIpamPoolCidr");
        String remove = statement("Allow", "ec2:DeprovisionIpamPoolCidr", arn);
        assertUpdateRefused(caller(STACKS_ONLY, remove, allow("ec2:ModifyIpamPool"),
                statement("Allow", "ec2:ProvisionIpamPoolCidr", arn + "0")), second, "ec2:ProvisionIpamPoolCidr");
        assertEquals(List.of("10.0.0.0/16"), cidrs(pool));

        deploy("UpdateStack", caller(STACKS_ONLY, add, remove), second, "UPDATE_COMPLETE");
        assertEquals(List.of("10.1.0.0/16"), cidrs(pool));

        assertUpdateRefused(caller(STACKS_ONLY, add, remove), simple("\"Description\": \"changed\","
                + " \"ProvisionedCidrs\": [{\"Cidr\": \"10.1.0.0/16\"}]"), "ec2:ModifyIpamPool");
    }

    @Test
    void aRollbackGivesAndTakesCidrsOnlyByWhoMayDoItToThatPool() {
        String one = simple("\"ProvisionedCidrs\": [{\"Cidr\": \"10.0.0.0/16\"}]");
        String two = simple("\"ProvisionedCidrs\": [{\"Cidr\": \"10.0.0.0/16\"}, {\"Cidr\": \"10.1.0.0/16\"}]");
        deploy("CreateStack", root, one, "CREATE_COMPLETE");
        String pool = pool(null).getIpamPoolId();
        String arn = "arn:aws:ec2::" + account + ":ipam-pool/" + pool;
        Map<String, String> gives = caller(STACKS_ONLY, statement("Allow", "ec2:ProvisionIpamPoolCidr", arn));
        Map<String, String> takes = caller(STACKS_ONLY, statement("Allow", "ec2:DeprovisionIpamPoolCidr", arn));

        assertUndoRefused(gives, "Pool", two, "ec2:DeprovisionIpamPoolCidr");
        assertEquals(List.of("10.0.0.0/16", "10.1.0.0/16"), cidrs(pool));
        continueRollback(takes, "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of("10.0.0.0/16"), cidrs(pool));

        deploy("UpdateStack", root, two, "UPDATE_COMPLETE");
        assertUndoRefused(takes, "Pool", one, "ec2:ProvisionIpamPoolCidr");
        assertEquals(List.of("10.0.0.0/16"), cidrs(pool));
        continueRollback(gives, "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of("10.0.0.0/16", "10.1.0.0/16"), cidrs(pool));
    }

    private void assertUpdateRefused(Map<String, String> caller, String template, String action) {
        deploy("UpdateStack", caller, template, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + action));
    }

    private void assertOld(String ipam, String pool) {
        Ipam held = ipam();
        assertEquals(ipam, held.getIpamId());
        assertEquals("old", held.getDescription());
        assertEquals(List.of("us-east-1", "us-west-2"), held.getOperatingRegions());
        assertEquals("resource-owner", held.getMeteredAccount());
        assertEquals(true, held.getEnablePrivateGua());
        IpamPool heldPool = pool("old");
        assertEquals(pool, heldPool.getIpamPoolId());
        assertEquals(24, heldPool.getAllocationDefaultNetmaskLength());
        assertTrue(heldPool.isAutoImport());
        assertEquals(List.of("team"), heldPool.getAllocationResourceTags().stream().map(Tag::getKey).toList());
        assertEquals(List.of("10.0.0.0/16", "10.1.0.0/16", "10.9.0.0/16"), cidrs(pool));
        assertEquals("one", owner(pool));
    }

    private Ipam ipam() {
        List<Ipam> all = inAccount(() -> ipams.describeIpams(REGION, List.of()));
        assertEquals(1, all.size());
        return all.getFirst();
    }

    private IpamPool pool(String description) {
        return inAccount(() -> ipams.describeIpamPools(REGION, List.of(), List.of())).stream()
                .filter(pool -> description == null || description.equals(pool.getDescription())).findFirst()
                .orElseThrow();
    }

    /** The pool with a source pool. */
    private String child(String other) {
        return inAccount(() -> ipams.describeIpamPools(REGION, List.of(), List.of())).stream()
                .filter(pool -> pool.getSourceIpamPoolId() != null && !pool.getIpamPoolId().equals(other)).findFirst()
                .orElseThrow().getIpamPoolId();
    }

    private List<String> cidrs(String pool) {
        return cidrIds(pool).keySet().stream().sorted().toList();
    }

    private Map<String, String> cidrIds(String pool) {
        return inAccount(() -> ipams.getIpamPoolCidrs(REGION, pool)).stream()
                .collect(Collectors.toMap(IpamPoolCidr::getCidr, IpamPoolCidr::getIpamPoolCidrId));
    }

    private String owner(String id) {
        return inAccount(() -> ec2.resourceTags(REGION, id)).stream().filter(tag -> "Owner".equals(tag.getKey()))
                .findFirst().orElseThrow().getValue();
    }

    private <T> T inAccount(Supplier<T> call) {
        return RequestScopes.callAs(account, REGION, call);
    }

    private static String simple(String pool) {
        return """
                {"Resources": {
                  "Ipam": {"Type": "AWS::EC2::IPAM"},
                  "Pool": {"Type": "AWS::EC2::IPAMPool", "Properties": {"AddressFamily": "ipv4",
                    "IpamScopeId": {"Fn::GetAtt": ["Ipam", "PrivateDefaultScopeId"]}, %s}}}}""".formatted(pool);
    }

    private static String template(String ipam, String pool, String more) {
        String scope = "\"AddressFamily\": \"ipv4\", \"IpamScopeId\": {\"Fn::GetAtt\": [\"Ipam\","
                + " \"PrivateDefaultScopeId\"]}";
        return """
                {"Resources": {
                  "Ipam": {"Type": "AWS::EC2::IPAM", "Properties": {%s}},
                  "Pool": {"Type": "AWS::EC2::IPAMPool", "Properties": {%s, %s}},
                  "PoolCidr": {"Type": "AWS::EC2::IPAMPoolCidr", "Properties": {"IpamPoolId": {"Ref": "Pool"},
                    "Cidr": "10.9.0.0/16"}},
                  "Source": {"Type": "AWS::EC2::IPAMPool", "Properties": {%s,
                    "ProvisionedCidrs": [{"Cidr": "10.64.0.0/16"}]}},
                  "Child": {"Type": "AWS::EC2::IPAMPool", "Properties": {%s,
                    "SourceIpamPoolId": {"Ref": "Source"}}},
                  "ChildCidr": {"Type": "AWS::EC2::IPAMPoolCidr", "Properties": {"IpamPoolId": {"Ref": "Child"},
                    "NetmaskLength": 20}},
                  "Allocation": {"Type": "AWS::EC2::IPAMAllocation", "DependsOn": "ChildCidr", "Properties": {
                    "IpamPoolId": {"Ref": "Child"}, "NetmaskLength": 24}}%s},
                 "Outputs": {"Allocation": {"Value": {"Ref": "Allocation"}}, "Cidr": {"Value": {"Ref": "PoolCidr"}},
                  "Depth": {"Value": {"Fn::GetAtt": ["Child", "PoolDepth"]}}}}"""
                .formatted(ipam, scope, pool, scope, scope, more);
    }
}
