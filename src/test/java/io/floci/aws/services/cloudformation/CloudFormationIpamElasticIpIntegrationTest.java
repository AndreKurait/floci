package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.ChosenResourceId;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.ec2.Ec2IpamService;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Address;
import io.floci.aws.services.ec2.model.IpamPool;
import io.floci.aws.services.ec2.model.IpamPoolAllocation;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Elastic IP addresses of a stack that it names, and those of an IPAM pool. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationIpamElasticIpIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String REGION = "us-east-1";

    @Inject
    Ec2IpamService ipams;

    @Inject
    Ec2Service ec2;

    @Test
    void anAddressIsOfItsPoolUntilTheStackNamesAnother() {
        deploy("CreateStack", root, template("", "one", ""), "CREATE_COMPLETE");
        String pool = inAccount(() -> ipams.describeIpamPools(REGION, List.of(), List.of())).getFirst()
                .getIpamPoolId();
        Address first = address();
        assertEquals(pool, first.getPublicIpv4Pool());
        assertEquals(List.of(first.getPublicIp() + "/32"), allocated(pool));

        deploy("UpdateStack", root, template("", "two", ""), "UPDATE_COMPLETE");
        assertEquals(first.getAllocationId(), address().getAllocationId());

        String last = first.getPublicIp();
        String other = last.substring(0, last.lastIndexOf('.') + 1)
                + (Integer.parseInt(last.substring(last.lastIndexOf('.') + 1)) + 3);
        String named = "\"Address\": \"" + other + "\", ";
        deploy("UpdateStack", root, template(named, "two", CfnStackWaits.failingResourceAfter("Eip")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(first.getAllocationId(), address().getAllocationId());
        assertEquals(List.of(first.getPublicIp() + "/32"), allocated(pool));

        deploy("UpdateStack", root, template(named, "two", ""), "UPDATE_COMPLETE");
        assertEquals(other, address().getPublicIp());
        assertNotEquals(first.getAllocationId(), address().getAllocationId());
        assertEquals(List.of(other + "/32"), allocated(pool));

        deleteStack(root);
        assertEquals(List.of(), inAccount(() -> ipams.describeIpams(REGION, List.of())));
    }

    @Test
    void anAddressIsRecovered() {
        Address lost = inAccount(() -> {
            Address made = ec2.allocateAddress(REGION);
            ec2.releaseAddress(REGION, made.getAllocationId());
            return made;
        });
        deploy("CreateStack", root, resource("AWS::EC2::EIP", "\"Address\": \"" + lost.getPublicIp() + "\""),
                "CREATE_COMPLETE");
        assertEquals(lost.getPublicIp(), address().getPublicIp());
    }

    @Test
    void anAddressIsTakenOnlyFromAPoolItsCallerMayUse() {
        IpamPool pool = inAccount(() -> {
            IpamPool made = ipams.createIpamPool(REGION, ipams.createIpam(REGION, null, List.of(REGION), account)
                    .getPublicDefaultScopeId(), REGION, null, "ipv4", null, account);
            ipams.provisionIpamPoolCidr(REGION, made.getIpamPoolId(), "130.137.246.0/24");
            return made;
        });
        String template = resource("AWS::EC2::EIP", "\"IpamPoolId\": \"" + pool.getIpamPoolId() + "\"");
        String addresses = statement("Allow", "ec2:AllocateAddress",
                "arn:aws:ec2:us-east-1:" + account + ":elastic-ip/*");
        String rest = allow("ec2:ReleaseAddress", "ec2:CreateTags");
        assertCreateRefused(caller(STACKS_ONLY, rest, addresses), template, "ec2:AllocateAddress",
                pool.getIpamPoolArn());
        assertEquals(List.of(), allocated(pool.getIpamPoolId()));
        deleteStack(root);

        createAs(root, resource("AWS::EC2::EIP", "\"Address\": \"130.137.246.9\""), null);
        assertEquals("ROLLBACK_COMPLETE", terminal());
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("Address '130.137.246.9' not found."));
        assertEquals("The id '130.137.246.9' is one of an IPAM pool", assertThrows(AwsException.class,
                () -> ChosenResourceId.during("130.137.246.9", () -> inAccount(() -> ec2.allocateAddress(REGION))))
                .getMessage());
        assertEquals(List.of(), allocated(pool.getIpamPoolId()));
        deleteStack(root);

        deploy("CreateStack", caller(STACKS_ONLY, rest, addresses,
                statement("Allow", "ec2:AllocateAddress", pool.getIpamPoolArn())), template, "CREATE_COMPLETE");
        assertEquals(List.of("130.137.246.0/32"), allocated(pool.getIpamPoolId()));
    }

    private Address address() {
        List<Address> own = inAccount(() -> ec2.describeAddresses(REGION, List.of(), Map.of()));
        assertEquals(1, own.size());
        return own.getFirst();
    }

    private List<String> allocated(String pool) {
        return inAccount(() -> ipams.getIpamPoolAllocations(REGION, pool)).stream().map(IpamPoolAllocation::getCidr)
                .toList();
    }

    private <T> T inAccount(Supplier<T> call) {
        return RequestScopes.callAs(account, REGION, call);
    }

    private static String template(String address, String name, String more) {
        return """
                {"Resources": {
                  "Ipam": {"Type": "AWS::EC2::IPAM"},
                  "Pool": {"Type": "AWS::EC2::IPAMPool", "Properties": {"AddressFamily": "ipv4", "Locale": "us-east-1",
                    "IpamScopeId": {"Fn::GetAtt": ["Ipam", "PublicDefaultScopeId"]},
                    "PublicIpSource": "amazon", "AwsService": "ec2",
                    "AllocationResourceTags": [{"Key": "team", "Value": "red"}]}},
                  "Block": {"Type": "AWS::EC2::IPAMPoolCidr", "Properties": {"IpamPoolId": {"Ref": "Pool"},
                    "NetmaskLength": 30}},
                  "Eip": {"Type": "AWS::EC2::EIP", "DependsOn": "Block", "Properties": {%s
                    "IpamPoolId": {"Ref": "Pool"}, "Tags": [{"Key": "team", "Value": "red"},
                    {"Key": "Name", "Value": "%s"}]}}%s}}""".formatted(address, name, more);
    }
}
