package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.ec2.model.IpPermission;
import io.floci.aws.services.ec2.model.PrefixListEntry;
import io.floci.aws.services.ec2.model.PrefixListId;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import io.floci.aws.services.ram.RamService;
import io.floci.aws.testing.Ec2ServiceFixtures;
import io.floci.aws.testing.InMemoryStorageFactory;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.core.type.TypeReference;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * What an owner's change of a shared prefix list does to the firewalls of the accounts whose security groups name it:
 * their policies are written again with the latest ranges, and no other account's policy is touched; and that the
 * owner keeps a list those groups name.
 */
class Ec2RamSharedPrefixListFirewallTest {

    private static final String REGION = "us-east-1";
    private static final String OWNER = "333333333333";
    private static final String CONSUMER = "444444444444";
    private static final String BYSTANDER = "555555555555";
    private static final String VPC = "vpc-0aaaaaaaaaaaaaaa1";
    private static final String CONSUMERS_GROUP = "sg-0ccccccccccccccc1";
    private static final String OWNERS_GROUP = "sg-0ccccccccccccccc2";
    private static final String BYSTANDERS_GROUP = "sg-0ccccccccccccccc3";

    private RequestContext context;
    private Ec2ContainerManager manager;
    private Ec2Service service;
    private AccountAwareStorageBackend<SecurityGroup> groups;
    private String list;

    @BeforeEach
    void setUp() {
        context = new RequestContext();
        context.setAccountId(OWNER);
        Instance<RequestContext> contexts = Ec2ServiceFixtures.requestContexts(context);
        InMemoryStorageFactory storage = new InMemoryStorageFactory(OWNER, contexts);
        groups = storage.create("ec2", "ec2-security-groups.json", new TypeReference<Map<String, SecurityGroup>>() {});
        manager = mock(Ec2ContainerManager.class);
        service = new Ec2Service(enforcingConfig(), manager, mock(Ec2PortForwardManager.class),
                mock(AmiImageResolver.class), mock(Ec2ImageCatalog.class), new Ec2InstanceTypeCatalog(), storage,
                contexts, mock(RamService.class));

        list = service.createManagedPrefixList(REGION, "shared-ranges", "IPv4", 5,
                List.of(new PrefixListEntry("10.0.0.0/8", "corporate"), new PrefixListEntry("192.168.0.0/16", "lab")),
                List.of()).getPrefixListId();
        groups.putForAccount(CONSUMER, key(CONSUMERS_GROUP), group(CONSUMERS_GROUP, list));
        groups.putForAccount(OWNER, key(OWNERS_GROUP), group(OWNERS_GROUP, null));
        groups.putForAccount(BYSTANDER, key(BYSTANDERS_GROUP), group(BYSTANDERS_GROUP, null));
        clearInvocations(manager);
    }

    @Test
    void aChangeOfTheOwnerWritesThePolicyOfEachAccountWhoseGroupNamesTheList() {
        service.modifyManagedPrefixList(REGION, list, 1L, null, null,
                List.of(new PrefixListEntry("172.16.0.0/12", "vpn")), List.of("192.168.0.0/16"));

        ArgumentCaptor<Supplier<SecurityGroupFirewallManager.Rules>> rules = rulesCaptor();
        verify(manager).refreshSecurityGroups(eq(CONSUMER), eq(REGION), rules.capture());
        verify(manager, never()).refreshSecurityGroups(eq(BYSTANDER), anyString(), any());
        SecurityGroupFirewallManager.Rules written = rules.getValue().get();
        assertEquals(List.of(CONSUMERS_GROUP), List.copyOf(written.groups().keySet()));
        assertEquals(Map.of(list, List.of("10.0.0.0/8", "172.16.0.0/12")), written.prefixLists());
    }

    @Test
    void anOwnerWithNoOtherAccountNamingTheListWritesNoOtherPolicy() {
        groups.putForAccount(CONSUMER, key(CONSUMERS_GROUP), group(CONSUMERS_GROUP, null));

        service.modifyManagedPrefixList(REGION, list, 1L, null, null,
                List.of(new PrefixListEntry("172.16.0.0/12", "vpn")), List.of());

        verify(manager, never()).refreshSecurityGroups(eq(CONSUMER), anyString(), any());
        verify(manager, never()).refreshSecurityGroups(eq(BYSTANDER), anyString(), any());
    }

    @Test
    void theListStaysUntilEveryGroupThatNamesItIsGone() {
        AwsException refused = assertThrows(AwsException.class, () -> service.deleteManagedPrefixList(REGION, list));
        assertEquals("DependencyViolation", refused.getErrorCode());

        groups.putForAccount(CONSUMER, key(CONSUMERS_GROUP), group(CONSUMERS_GROUP, null));
        service.deleteManagedPrefixList(REGION, list);
        assertEquals(List.of(), service.describeManagedPrefixLists(REGION, List.of(), Map.of()).stream()
                .filter(each -> list.equals(each.getPrefixListId())).toList());
    }

    @SuppressWarnings("unchecked")
    private static ArgumentCaptor<Supplier<SecurityGroupFirewallManager.Rules>> rulesCaptor() {
        return ArgumentCaptor.forClass((Class<Supplier<SecurityGroupFirewallManager.Rules>>) (Class<?>) Supplier.class);
    }

    /** Security group enforcement on and the guests real, as the policies are written only then. */
    private static EmulatorConfig enforcingConfig() {
        EmulatorConfig config = Ec2ServiceFixtures.mockModeConfig();
        when(config.services().ec2().mock()).thenReturn(false);
        EmulatorConfig.NetworkConfig network = mock(EmulatorConfig.NetworkConfig.class);
        EmulatorConfig.SecurityGroupEnforcementConfig enforcement =
                mock(EmulatorConfig.SecurityGroupEnforcementConfig.class);
        when(config.network()).thenReturn(network);
        when(network.securityGroupEnforcement()).thenReturn(enforcement);
        when(enforcement.enabled()).thenReturn(true);
        return config;
    }

    /** A group in {@code VPC} that lets TCP 443 in from the ranges of {@code listId}, if it names one. */
    private static SecurityGroup group(String groupId, String listId) {
        SecurityGroup group = Ec2ServiceFixtures.securityGroup(groupId, "group-" + groupId, VPC);
        group.setRegion(REGION);
        if (listId != null) {
            IpPermission permission = new IpPermission();
            permission.setIpProtocol("tcp");
            permission.setFromPort(443);
            permission.setToPort(443);
            permission.setPrefixListIds(List.of(new PrefixListId(listId, null)));
            group.setIpPermissions(List.of(permission));
        }
        return group;
    }

    private static String key(String groupId) {
        return REGION + "::" + groupId;
    }
}
