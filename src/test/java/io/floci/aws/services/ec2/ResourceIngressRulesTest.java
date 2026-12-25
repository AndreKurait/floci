package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.docker.VpcNetworkOwner;
import io.floci.aws.core.common.docker.VpcResource;
import io.floci.aws.core.common.docker.WorkloadGroups;
import io.floci.aws.services.ec2.model.IpPermission;
import io.floci.aws.services.ec2.model.IpRange;
import io.floci.aws.services.ec2.model.PrefixListId;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.UserIdGroupPair;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The inbound rules of a resource's security groups, as EC2 has them, decide which workloads reach it. */
class ResourceIngressRulesTest {

    private static final String OWNER = "111111111111";
    private static final String OTHER = "222222222222";
    private static final String REGION = "us-east-1";
    private static final VpcNetworkOwner VPC = new VpcNetworkOwner(OWNER, REGION, "vpc-1");
    private static final InetAddress PEER = InetAddress.ofLiteral("172.18.0.7");
    private static final InetAddress IN_VPC = InetAddress.ofLiteral("10.0.1.5");

    private final Ec2Service ec2 = mock(Ec2Service.class);
    private final List<WorkloadSecurityGroups> workloads = new ArrayList<>();
    private final ResourceIngressRules rules = new ResourceIngressRules(ec2, workloads());
    private final SecurityGroup group = group("sg-db");
    /** What the workload's container tells of its groups. */
    private Optional<WorkloadGroups> started = Optional.empty();

    @SuppressWarnings("unchecked")
    private Instance<WorkloadSecurityGroups> workloads() {
        Instance<WorkloadSecurityGroups> instance = mock(Instance.class);
        when(instance.stream()).thenAnswer(ignored -> workloads.stream());
        return instance;
    }

    @BeforeEach
    void theResourcesGroup() {
        when(ec2.describeSecurityGroups(REGION, List.of("sg-db"), List.of(), Map.of())).thenReturn(List.of(group));
        when(ec2.policyPrefixLists(any(), eq(REGION), any())).thenReturn(Map.of("pl-1", List.of("10.0.1.0/24")));
    }

    @Test
    void itAsksWhereSecurityGroupsAreEnforced() {
        assertFalse(rules.enforced());
        when(ec2.isSecurityGroupEnforcementEnabled()).thenReturn(true);
        assertTrue(rules.enforced());
    }

    // Catches: a workload known by its address on Docker's side, which no rule names, or by another account's group of
    // the same rule.
    @Test
    void aRuleAdmitsAWorkloadByItsGroupOrItsAddressInTheVpcOnTheResourcesPort() {
        workloads.add((address, vpc) -> "172.18.0.7".equals(address) && VPC.equals(vpc)
                ? Optional.of(new SecurityGroupPolicy.Peer("10.0.1.5", OWNER, "vpc-1", Set.of("sg-app")))
                : Optional.empty());

        assertTrue(admits(443, rule -> rule.setUserIdGroupPairs(List.of(pair("sg-app", null)))));
        assertTrue(admits(443, rule -> rule.setUserIdGroupPairs(List.of(pair("sg-app", OWNER)))));
        assertFalse(admits(443, rule -> rule.setUserIdGroupPairs(List.of(pair("sg-app", OTHER)))));
        assertFalse(admits(443, rule -> rule.setUserIdGroupPairs(List.of(pair("sg-web", null)))));
        assertFalse(admits(9200, rule -> rule.setUserIdGroupPairs(List.of(pair("sg-app", null)))));
        assertTrue(admits(443, rule -> rule.setIpRanges(List.of(new IpRange("10.0.1.5/32")))));
        assertFalse(admits(443, rule -> rule.setIpRanges(List.of(new IpRange("172.18.0.0/16")))));
        assertTrue(admits(443, rule -> rule.setPrefixListIds(List.of(prefixList("pl-1")))));
        group.setIpPermissions(List.of());
        assertEquals(Optional.of("the security groups of db (sg-db) have no inbound rule for tcp port 443 that admits"
                + " it, in sg-app"), refusal(List.of("sg-db"), IN_VPC));
    }

    // Catches: a workload whose groups Floci does not know let in, though no rule names its address.
    @Test
    void aWorkloadWhoseGroupsAreNotKnownIsAdmittedByItsAddressAlone() {
        assertFalse(admits(443, rule -> rule.setUserIdGroupPairs(List.of(pair("sg-app", null)))));
        assertTrue(admits(443, rule -> rule.setIpRanges(List.of(new IpRange("10.0.1.0/24")))));
        assertEquals(Optional.of("the security groups of db (sg-db) have no inbound rule for tcp port 443 that admits"
                + " it, a workload whose security groups Floci does not know"), refusal(List.of("sg-db"), null),
                "nor is its address in the VPC");

        WorkloadSecurityGroups one = (address, vpc) -> Optional.of(
                new SecurityGroupPolicy.Peer("10.0.1.5", OWNER, "vpc-1", Set.of("sg-app")));
        WorkloadSecurityGroups another = (address, vpc) -> Optional.of(
                new SecurityGroupPolicy.Peer("10.0.1.5", OWNER, "vpc-1", Set.of("sg-web")));
        workloads.addAll(List.of(one, another));
        assertFalse(admits(443, rule -> rule.setIpRanges(List.of(new IpRange("0.0.0.0/0")))), "two claim its address");
    }

    // Catches: a workload known by its address in the VPC alone, refused when it dials from another network.
    @Test
    void aWorkloadIsKnownByItsAddressInTheVpcTooWhicheverItDialsFrom() {
        workloads.add((address, vpc) -> "10.0.1.5".equals(address)
                ? Optional.of(new SecurityGroupPolicy.Peer("10.0.1.5", OWNER, "vpc-1", Set.of("sg-app")))
                : Optional.empty());

        assertTrue(admits(443, rule -> rule.setUserIdGroupPairs(List.of(pair("sg-app", null)))));
    }

    // Catches: a job whose groups only its container tells refused though a rule names them, or one that EC2 knows
    // judged by the groups its container was started with, which may have changed since.
    @Test
    void aWorkloadNothingElseKnowsHasTheGroupsItsContainerWasStartedWith() {
        started = Optional.of(WorkloadGroups.of(OTHER, List.of("sg-job", "sg-shared")));

        assertTrue(admits(443, rule -> rule.setUserIdGroupPairs(List.of(pair("sg-job", OTHER)))));
        assertFalse(admits(443, rule -> rule.setUserIdGroupPairs(List.of(pair("sg-job", OWNER)))));
        assertTrue(admits(443, rule -> rule.setIpRanges(List.of(new IpRange("10.0.1.5/32")))));
        assertEquals(Optional.of("the security groups of db (sg-db) have no inbound rule for tcp port 443 that admits"
                + " it, in sg-job, sg-shared"), refusal(List.of("sg-db"), null));

        workloads.add((address, vpc) -> Optional.of(
                new SecurityGroupPolicy.Peer("10.0.1.5", OWNER, "vpc-1", Set.of("sg-app"))));
        assertFalse(admits(443, rule -> rule.setUserIdGroupPairs(List.of(pair("sg-job", OTHER)))));
    }

    @Test
    void aResourceWithoutGroupsHasTheDefaultOneOfItsVpcAndAGroupThatIsGoneAdmitsNobody() {
        assertFalse(refusal(List.of(), IN_VPC).isEmpty(), "the VPC has no default group");
        SecurityGroup byDefault = group("sg-default");
        byDefault.setIpPermissions(List.of(rule(443, rule -> rule.setIpRanges(List.of(new IpRange("10.0.0.0/8"))))));
        when(ec2.defaultSecurityGroupOf(REGION, "vpc-1")).thenReturn(Optional.of(byDefault));
        assertEquals(Optional.empty(), refusal(List.of(), IN_VPC));

        when(ec2.describeSecurityGroups(REGION, List.of("sg-gone"), List.of(), Map.of())).thenThrow(
                new AwsException("InvalidGroup.NotFound", "The security group 'sg-gone' does not exist", 400));
        assertFalse(refusal(List.of("sg-gone"), IN_VPC).isEmpty());
    }

    private boolean admits(int port, Consumer<IpPermission> source) {
        group.setIpPermissions(List.of(rule(port, source)));
        return refusal(List.of("sg-db"), IN_VPC).isEmpty();
    }

    private Optional<String> refusal(List<String> groupIds, InetAddress addressInVpc) {
        return rules.refusal(new VpcResource.Place(VPC, List.of("subnet-1"),
                new VpcResource.Ingress("db", OWNER, groupIds, 443)), VPC, PEER, addressInVpc, () -> started);
    }

    private static IpPermission rule(int port, Consumer<IpPermission> source) {
        IpPermission rule = new IpPermission();
        rule.setIpProtocol("tcp");
        rule.setFromPort(port);
        rule.setToPort(port);
        source.accept(rule);
        return rule;
    }

    private static UserIdGroupPair pair(String groupId, String userId) {
        UserIdGroupPair pair = new UserIdGroupPair();
        pair.setGroupId(groupId);
        pair.setUserId(userId);
        return pair;
    }

    private static PrefixListId prefixList(String id) {
        PrefixListId list = new PrefixListId();
        list.setPrefixListId(id);
        return list;
    }

    private static SecurityGroup group(String groupId) {
        SecurityGroup group = new SecurityGroup();
        group.setGroupId(groupId);
        group.setOwnerId(OWNER);
        group.setVpcId("vpc-1");
        return group;
    }
}
