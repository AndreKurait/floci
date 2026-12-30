package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ipam;
import software.amazon.awssdk.services.ec2.model.IpamPool;
import software.amazon.awssdk.services.ec2.model.IpamPoolAllocation;
import software.amazon.awssdk.services.ec2.model.IpamPoolCidr;
import software.amazon.awssdk.services.ec2.model.Tag;

import java.util.List;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** A stack's IPAM, its pools, and what it provisions to and allocates from one of them, as EC2 reports them. */
@QuarkusTest
class Ec2IpamCfnIntegrationTest {

    private static final String IN_THE_POOL = """
            , "Block": {"Type": "AWS::EC2::IPAMPoolCidr", "Properties": {
                "IpamPoolId": {"Ref": "Team"}, "NetmaskLength": 20}},
              "Lab": {"Type": "AWS::EC2::IPAMAllocation", "Properties": {
                "IpamPoolId": {"Fn::GetAtt": ["Team", "IpamPoolId"]}, "Cidr": "10.0.%d.0/24"}, "DependsOn": "Block"}""";
    private static final String THEIR_OUTPUTS = """
            , "Block": {"Value": {"Ref": "Block"}}, "Lab": {"Value": {"Ref": "Lab"}},
              "BlockId": {"Value": {"Fn::GetAtt": ["Block", "IpamPoolCidrId"]}},
              "LabId": {"Value": {"Fn::GetAtt": ["Lab", "IpamPoolAllocationId"]}}""";

    /** Two CIDRs of the pool Top. */
    private static final String BOTH = "10.0.0.0/16\"}, {\"Cidr\": \"10.1.0.0/16";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-ec2-ipam");

    @Test
    void allFourFollowTheStack() {
        Ec2Client ec2 = stack.client(Ec2Client.builder());
        Stack created = stack.create(template("before", "10.0.0.0/16", inThePool(1), THEIR_OUTPUTS));
        assertHeld(ec2, created, "before", "10.0.0.0/16", "10.0.1.0/24");

        stack.update(template("after", "10.0.0.0/16", inThePool(2) + CfnStackWaits.failingResourceAfter("Lab"),
                THEIR_OUTPUTS), "UPDATE_ROLLBACK_COMPLETE");
        assertHeld(ec2, created, "before", "10.0.0.0/16", "10.0.1.0/24");

        Stack updated = stack.update(template("after", BOTH, inThePool(2), THEIR_OUTPUTS), "UPDATE_COMPLETE");
        assertHeld(ec2, updated, "after", "10.0.0.0/16, 10.1.0.0/16", "10.0.2.0/24");
        assertEquals(output(created, "Block"), output(updated, "Block"));
        assertNotEquals(output(created, "Lab"), output(updated, "Lab"));

        stack.update(template("after", BOTH, "", ""), "UPDATE_COMPLETE");
        String team = output(created, "Team");
        assertEquals(List.of("deprovisioned"), cidrs(ec2, team).stream().map(IpamPoolCidr::stateAsString).toList());
        assertEquals(List.of(), allocations(ec2, team));

        // A pool gives up none of its CIDRs while it has allocations.
        stack.update(template("after", "10.0.0.0/16", "", ""), "UPDATE_COMPLETE");
        assertEquals(List.of("10.0.0.0/16"), provisioned(ec2, output(created, "Top")));

        CfnStackWaits.deleteStack(stack.name());
        assertEquals(List.of(), ec2.describeIpams(request -> request.ipamIds(output(created, "Ipam"))).ipams());
    }

    private static void assertHeld(Ec2Client ec2, Stack current, String stage, String cidrs, String allocated) {
        Ipam ipam = ec2.describeIpams(request -> request.ipamIds(output(current, "Ipam"))).ipams().getFirst();
        assertEquals(List.of(stage, "advanced", "us-east-1", stage), List.of(ipam.description(), ipam.tierAsString(),
                ipam.operatingRegions().getFirst().regionName(), stage(ipam.tags())));
        assertEquals(List.of(ipam.ipamArn(), ipam.privateDefaultScopeId(), String.valueOf(ipam.scopeCount())),
                List.of(output(current, "IpamArn"), output(current, "Scope"), output(current, "ScopeCount")));

        IpamPool top = pool(ec2, output(current, "Top"));
        assertEquals(List.of(stage, stage, ipam.ipamArn()),
                List.of(top.description(), stage(top.tags()), top.ipamArn()));
        assertEquals(cidrs, String.join(", ", provisioned(ec2, top.ipamPoolId())));

        IpamPool team = pool(ec2, output(current, "Team"));
        assertEquals(List.of(top.ipamPoolId(), "2", "create-complete", "private"), List.of(team.sourceIpamPoolId(),
                output(current, "Depth"), output(current, "State"), output(current, "ScopeType")));
        String block = output(current, "BlockId");
        assertEquals(team.ipamPoolId() + "|" + block, output(current, "Block"));
        assertEquals("10.0.0.0/20", cidrs(ec2, team.ipamPoolId()).stream()
                .filter(cidr -> block.equals(cidr.ipamPoolCidrId())).findFirst().orElseThrow().cidr());
        IpamPoolAllocation lab = allocations(ec2, team.ipamPoolId()).getFirst();
        assertEquals(List.of(allocated, output(current, "LabId")), List.of(lab.cidr(), lab.ipamPoolAllocationId()));
        assertEquals(String.join("|", team.ipamPoolId(), lab.ipamPoolAllocationId(), allocated),
                output(current, "Lab"));
    }

    private static String stage(List<Tag> tags) {
        return tags.stream().filter(tag -> "stage".equals(tag.key())).findFirst().orElseThrow().value();
    }

    private static IpamPool pool(Ec2Client ec2, String id) {
        return ec2.describeIpamPools(request -> request.ipamPoolIds(id)).ipamPools().getFirst();
    }

    private static List<IpamPoolCidr> cidrs(Ec2Client ec2, String pool) {
        return ec2.getIpamPoolCidrs(request -> request.ipamPoolId(pool)).ipamPoolCidrs();
    }

    private static List<String> provisioned(Ec2Client ec2, String pool) {
        return cidrs(ec2, pool).stream().filter(cidr -> "provisioned".equals(cidr.stateAsString()))
                .map(IpamPoolCidr::cidr).toList();
    }

    private static List<IpamPoolAllocation> allocations(Ec2Client ec2, String pool) {
        return ec2.getIpamPoolAllocations(request -> request.ipamPoolId(pool)).ipamPoolAllocations();
    }

    private static String inThePool(int block) {
        return IN_THE_POOL.formatted(block);
    }

    private static String template(String stage, String cidrs, String more, String outputs) {
        return """
                {"Resources": {
                   "Ipam": {"Type": "AWS::EC2::IPAM", "Properties": {
                     "Description": "%1$s", "OperatingRegions": [{"RegionName": {"Ref": "AWS::Region"}}],
                     "Tier": "advanced", "Tags": [{"Key": "stage", "Value": "%1$s"}]}},
                   "Top": {"Type": "AWS::EC2::IPAMPool", "Properties": {
                     "IpamScopeId": {"Fn::GetAtt": ["Ipam", "PrivateDefaultScopeId"]}, "AddressFamily": "ipv4",
                     "Description": "%1$s", "ProvisionedCidrs": [{"Cidr": "%2$s"}],
                     "Tags": [{"Key": "stage", "Value": "%1$s"}]}},
                   "Team": {"Type": "AWS::EC2::IPAMPool", "Properties": {
                     "IpamScopeId": {"Fn::GetAtt": ["Ipam", "PrivateDefaultScopeId"]}, "AddressFamily": "ipv4",
                     "SourceIpamPoolId": {"Ref": "Top"}, "Locale": {"Ref": "AWS::Region"}}}%3$s},
                 "Outputs": {
                   "Ipam": {"Value": {"Ref": "Ipam"}}, "Top": {"Value": {"Ref": "Top"}},
                   "Team": {"Value": {"Ref": "Team"}}, "IpamArn": {"Value": {"Fn::GetAtt": ["Ipam", "Arn"]}},
                   "Scope": {"Value": {"Fn::GetAtt": ["Ipam", "PrivateDefaultScopeId"]}},
                   "ScopeCount": {"Value": {"Fn::GetAtt": ["Ipam", "ScopeCount"]}},
                   "Depth": {"Value": {"Fn::GetAtt": ["Team", "PoolDepth"]}},
                   "State": {"Value": {"Fn::GetAtt": ["Team", "State"]}},
                   "ScopeType": {"Value": {"Fn::GetAtt": ["Team", "IpamScopeType"]}}%4$s}}"""
                .formatted(stage, cidrs, more, outputs);
    }
}
