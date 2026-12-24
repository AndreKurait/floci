package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.VpcPeeringConnection;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A stack peers with a VPC of another account only as a role there that it may assume and that may accept. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationVpcPeeringEnforcementIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String PEER = "868699999901";
    private static final String OUTSIDER = "868699999902";
    private static final String ACCEPT = "ec2:AcceptVpcPeeringConnection";
    private static final String MODIFY = "ec2:ModifyVpcPeeringConnectionOptions";
    /** What the requester's side needs: changing the peer's options is for the peer's role alone. */
    private static final String PEERS = allow("ec2:CreateVpcPeeringConnection", "ec2:DeleteVpcPeeringConnection");

    private Ec2Client requester;
    private Ec2Client accepter;
    private String vpc;
    private String peerVpc;

    @BeforeEach
    void vpcs() {
        requester = AwsTestClients.create(Ec2Client.builder(), account, Region.US_EAST_1, baseUri);
        accepter = AwsTestClients.create(Ec2Client.builder(), PEER, Region.US_EAST_1, baseUri);
        vpc = requester.createVpc(request -> request.cidrBlock("10.1.0.0/16")).vpc().vpcId();
        peerVpc = accepter.createVpc(request -> request.cidrBlock("10.2.0.0/16")).vpc().vpcId();
    }

    @AfterEach
    void close() {
        requester.close();
        accepter.close();
    }

    @Test
    void theRoleOfThePeerAccountAcceptsAndIsAskedForEachChange() {
        String role = role(PEER, "accept", account, restrictive());
        Map<String, String> caller = caller(STACKS_ONLY, PEERS, statement("Allow", "sts:AssumeRole", role));

        deploy("CreateStack", caller, peering(role, ""), "CREATE_COMPLETE");
        VpcPeeringConnection made = accepter.describeVpcPeeringConnections().vpcPeeringConnections().stream()
                .filter(connection -> peerVpc.equals(connection.accepterVpcInfo().vpcId())).findFirst().orElseThrow();
        assertEquals("active", made.status().codeAsString());
        assertEquals(PEER, made.accepterVpcInfo().ownerId());

        String resolving = ",\"PeerVpcPeeringConnectionOptions\":{\"AllowDnsResolutionFromRemoteVpc\":true}";
        deploy("UpdateStack", caller, peering(role, resolving), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + MODIFY));
        assertFalse(peerResolves());

        String modifying = role(PEER, "modify", account, allow(MODIFY));
        deploy("UpdateStack", caller, peering(modifying, resolving), "UPDATE_ROLLBACK_COMPLETE");
        assertFalse(peerResolves());

        deploy("UpdateStack", caller(STACKS_ONLY, PEERS, statement("Allow", "sts:AssumeRole", modifying)),
                peering(modifying, resolving), "UPDATE_COMPLETE");
        assertTrue(peerResolves());
    }

    @Test
    void theRequestersOwnOptionsAreForTheCallerToChange() {
        String role = role(PEER, "accept", account, allow(ACCEPT));
        String assume = statement("Allow", "sts:AssumeRole", role);
        String resolving = ",\"VpcPeeringConnectionOptions\":{\"AllowDnsResolutionFromRemoteVpc\":true}";
        deploy("CreateStack", caller(STACKS_ONLY, PEERS, assume), peering(role, ""), "CREATE_COMPLETE");

        deploy("UpdateStack", caller(STACKS_ONLY, PEERS, assume), peering(role, resolving),
                "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + MODIFY));

        deploy("UpdateStack", caller(STACKS_ONLY, PEERS, assume, allow(MODIFY)), peering(role, resolving),
                "UPDATE_COMPLETE");
    }

    /** Of two VPCs in one account, "the peering request is accepted without a peering role". */
    @Test
    void withinOneAccountWhoRunsTheStackAcceptsAndChangesBothSides() {
        String peer = requester.createVpc(request -> request.cidrBlock("10.3.0.0/16")).vpc().vpcId();
        String peers = "\"VpcId\":\"" + vpc + "\",\"PeerVpcId\":\"" + peer + "\"";
        String options = peers + ",\"PeerVpcPeeringConnectionOptions\":{\"AllowDnsResolutionFromRemoteVpc\":true}";
        String type = "AWS::EC2::VPCPeeringConnection";
        assertCreateRefused(caller(STACKS_ONLY, PEERS), resource(type, peers), ACCEPT, "/pcx-");
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, PEERS, allow(ACCEPT)), resource(type, options), MODIFY, "/pcx-");
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, PEERS, allow(ACCEPT)), resource(type, peers), "CREATE_COMPLETE");

        deploy("UpdateStack", caller(STACKS_ONLY, PEERS, allow(ACCEPT, "sts:AssumeRole")), resource(type, options),
                "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + MODIFY));
        deploy("UpdateStack", caller(STACKS_ONLY, allow(MODIFY)), resource(type, options), "UPDATE_COMPLETE");
    }

    @Test
    void aCallerWhoMayNotAssumeTheRolePeersNothing() {
        String role = role(PEER, "accept", account, allow(ACCEPT));

        assertCreateRefused(caller(STACKS_ONLY, allow("ec2:*")), peering(role, ""), "sts:AssumeRole", role);

        assertNothingPeered();
    }

    @Test
    void aRoleThatTrustsAnotherAccountIsNotAssumed() {
        String role = role(PEER, "accept", OUTSIDER, allow(ACCEPT));

        assertCreateRefused(caller(STACKS_ONLY, PEERS, allow("sts:AssumeRole")), peering(role, ""), "sts:AssumeRole",
                role);

        assertNothingPeered();
    }

    @Test
    void aRoleThatMayNotAcceptPeersNothing() {
        String role = role(PEER, "read", account, allow("ec2:Describe*"));

        assertCreateRefused(caller(STACKS_ONLY, PEERS, allow("sts:AssumeRole")), peering(role, ""), ACCEPT, "read");

        assertNothingPeered();
    }

    @Test
    void aRoleDeniedTheAcceptersVpcPeersNothing() {
        String role = role(PEER, "denied", account, allow(ACCEPT) + ",{\"Effect\":\"Deny\",\"Action\":\"" + ACCEPT
                + "\",\"Resource\":\"*\",\"Condition\":{\"StringEquals\":{\"ec2:AccepterVpc\":\""
                + accepterVpcArn() + "\"}}}");

        assertCreateRefused(caller(STACKS_ONLY, PEERS, allow("sts:AssumeRole")), peering(role, ""), ACCEPT,
                "explicit deny");

        assertNothingPeered();
    }

    @Test
    void aRoleOfAnAccountWithoutTheVpcAcceptsNothing() {
        String role = role(OUTSIDER, "accept", account, allow(ACCEPT));

        assertFails(peering(role, ""), "does not exist");
    }

    @Test
    void aVpcOfAnotherAccountNeedsARoleWhateverOwnerTheTemplateNames() {
        assertFails(peering(null, ""), "PeerRoleArn is required");
        deleteStack(root);
        assertFails(peering(null, "").replace("\"PeerOwnerId\":\"" + PEER, "\"PeerOwnerId\":\"" + account),
                "PeerRoleArn is required");
    }

    private void assertFails(String template, String reason) {
        createAs(caller(STACKS_ONLY, allow("sts:AssumeRole", "ec2:*")), template, null);
        assertEquals("ROLLBACK_COMPLETE", terminal());
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")), containsString(reason));
        assertNothingPeered();
    }

    private void assertNothingPeered() {
        assertEquals(List.of(), requester.describeVpcPeeringConnections().vpcPeeringConnections());
    }

    private boolean peerResolves() {
        return requester.describeVpcPeeringConnections().vpcPeeringConnections().getFirst().accepterVpcInfo()
                .peeringOptions().allowDnsResolutionFromRemoteVpc();
    }

    private String peering(String role, String more) {
        return resource("AWS::EC2::VPCPeeringConnection", "\"VpcId\":\"" + vpc + "\",\"PeerVpcId\":\"" + peerVpc
                + "\",\"PeerOwnerId\":\"" + PEER + "\""
                + (role == null ? "" : ",\"PeerRoleArn\":\"" + role + "\"") + more);
    }

    /**
     * "Create a template with a highly restrictive policy"
     * (https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/peer-with-vpc-in-another-account.html).
     */
    private String restrictive() {
        return statement("Allow", "ec2:acceptVpcPeeringConnection", accepterVpcArn())
                + ",{\"Effect\":\"Allow\",\"Action\":\"ec2:acceptVpcPeeringConnection\","
                + "\"Resource\":\"arn:aws:ec2:us-east-1:" + PEER + ":vpc-peering-connection/*\","
                + "\"Condition\":{\"StringEquals\":{\"ec2:AccepterVpc\":\""
                + accepterVpcArn() + "\"}}}";
    }

    private String accepterVpcArn() {
        return "arn:aws:ec2:us-east-1:" + PEER + ":vpc/" + peerVpc;
    }

    /** A role of {@code owner} that the account {@code trusted} may assume. */
    private String role(String owner, String name, String trusted, String statements) {
        return EnforcementFixtures.createRole(cleanup, port(), owner, "/", name + "-" + suffix,
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\"" + trusted
                        + "\"},\"Action\":\"sts:AssumeRole\"}]}", policyOf(statements));
    }
}
