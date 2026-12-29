package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.ec2.model.AsnAssociation;
import io.floci.aws.services.ec2.model.Ipam;
import io.floci.aws.services.ec2.model.IpamPool;
import io.floci.aws.services.ec2.model.IpamPoolAllocation;
import io.floci.aws.services.ec2.model.IpamPoolCidr;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ram.RamService;
import io.floci.aws.testing.Ec2ServiceFixtures;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.core.storage.InMemoryStorage;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class Ec2IpamServiceTest {

    private static final String REGION = "us-east-1";

    private Ec2Service ec2;
    private Ec2IpamService service;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.defaultAccountId()).thenReturn("000000000000");
        ec2 = Ec2ServiceFixtures.mockModeService();
        service = new Ec2IpamService(config,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                ec2);
    }

    // --- organization admin delegation (the Organization-stage blocker, LZA
    // Custom::EnableIpamOrganizationAdminAccount) ---

    @Test
    void enableIpamOrganizationAdminAccountRecordsTheDelegatedAdmin() {
        assertTrue(service.enableIpamOrganizationAdminAccount("111111111111"));
        assertEquals("111111111111", service.getIpamOrganizationAdminAccount().orElseThrow());
        // enabling the same account again is idempotent, mirroring AWS
        assertTrue(service.enableIpamOrganizationAdminAccount("111111111111"));
    }

    @Test
    void enablingADifferentAccountWhileOneIsDelegatedThrows() {
        service.enableIpamOrganizationAdminAccount("111111111111");
        assertThrows(AwsException.class,
                () -> service.enableIpamOrganizationAdminAccount("222222222222"));
    }

    @Test
    void disableClearsTheDelegatedAdminAndRejectsMismatches() {
        service.enableIpamOrganizationAdminAccount("111111111111");
        assertThrows(AwsException.class,
                () -> service.disableIpamOrganizationAdminAccount("222222222222"));
        assertTrue(service.disableIpamOrganizationAdminAccount("111111111111"));
        assertTrue(service.getIpamOrganizationAdminAccount().isEmpty());
    }

    @Test
    @SuppressWarnings("unchecked")
    void theDelegatedAdminIsVisibleFromEveryAccountButOnlyManagementCanEnableOrConflict() {
        AtomicReference<String> caller = new AtomicReference<>("222222222222");
        RequestContext requestContext = mock(RequestContext.class);
        when(requestContext.getAccountId()).thenAnswer(invocation -> caller.get());
        Instance<RequestContext> contextInstance = mock(Instance.class);
        when(contextInstance.get()).thenReturn(requestContext);

        AccountAwareStorageBackend<String> settings = new AccountAwareStorageBackend<>(
                new InMemoryStorage<>(), contextInstance, "000000000000");
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.defaultAccountId()).thenReturn("222222222222");
        Ec2IpamService orgService = new Ec2IpamService(config, new InMemoryStorage<>(),
                new InMemoryStorage<>(), settings, new InMemoryStorage<>(), mock(Ec2Service.class), contextInstance);

        orgService.enableIpamOrganizationAdminAccount("333333333333");

        caller.set("111111111111");
        assertEquals("333333333333", orgService.getIpamOrganizationAdminAccount().orElseThrow(),
                "the delegated admin is an organization-wide setting, readable from any account");
        AwsException conflict = assertThrows(AwsException.class,
                () -> orgService.enableIpamOrganizationAdminAccount("444444444444"),
                "a non-management member account must not be able to change the org-wide delegation");
        assertEquals("UnauthorizedOperation", conflict.getErrorCode());

        caller.set("222222222222");
        AwsException error = assertThrows(AwsException.class,
                () -> orgService.enableIpamOrganizationAdminAccount("444444444444"));
        assertEquals("InvalidParameterValue", error.getErrorCode());
    }

    @Test
    @SuppressWarnings("unchecked")
    void onlyManagementAccountCanDisableTheDelegatedAdmin() {
        AtomicReference<String> caller = new AtomicReference<>("222222222222");
        RequestContext requestContext = mock(RequestContext.class);
        when(requestContext.getAccountId()).thenAnswer(invocation -> caller.get());
        Instance<RequestContext> contextInstance = mock(Instance.class);
        when(contextInstance.get()).thenReturn(requestContext);

        AccountAwareStorageBackend<String> settings = new AccountAwareStorageBackend<>(
                new InMemoryStorage<>(), contextInstance, "000000000000");
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.defaultAccountId()).thenReturn("222222222222");
        Ec2IpamService orgService = new Ec2IpamService(config, new InMemoryStorage<>(),
                new InMemoryStorage<>(), settings, new InMemoryStorage<>(), mock(Ec2Service.class), contextInstance);

        orgService.enableIpamOrganizationAdminAccount("333333333333");

        caller.set("111111111111");
        AwsException error = assertThrows(AwsException.class,
                () -> orgService.disableIpamOrganizationAdminAccount("333333333333"),
                "a non-management member account must not be able to remove the org-wide delegation");
        assertEquals("UnauthorizedOperation", error.getErrorCode());
        assertEquals("333333333333", orgService.getIpamOrganizationAdminAccount().orElseThrow());

        caller.set("222222222222");
        assertTrue(orgService.disableIpamOrganizationAdminAccount("333333333333"));
    }

    // --- IPAM + scopes ---

    @Test
    void createIpamCreatesDefaultScopesAndIsDescribable() {
        Ipam ipam = service.createIpam(REGION, "test ipam", List.of(REGION));
        assertTrue(ipam.getIpamId().startsWith("ipam-"));
        assertTrue(ipam.getPrivateDefaultScopeId().startsWith("ipam-scope-"));
        assertTrue(ipam.getPublicDefaultScopeId().startsWith("ipam-scope-"));
        assertNotNull(ipam.getIpamArn());

        List<Ipam> described = service.describeIpams(REGION, List.of());
        assertEquals(1, described.size());
        assertEquals(ipam.getIpamId(), described.get(0).getIpamId());
    }

    @Test
    void createIpamPreservesFullFieldsAndClientTokenIsIdempotent() {
        Ipam first = service.createIpam(REGION, "full", List.of(REGION, "us-west-2"),
                "000000000000", true, "resource-owner", "advanced", "token-1",
                List.of(new Tag("Name", "full")));
        Ipam second = service.createIpam(REGION, "different", List.of(REGION),
                "000000000000", false, "ipam-owner", "free", "token-1", List.of());
        assertEquals(first.getIpamId(), second.getIpamId());
        assertEquals(true, first.getEnablePrivateGua());
        assertEquals("resource-owner", first.getMeteredAccount());
        assertEquals("advanced", first.getTier());
        assertEquals("full", ec2.resourceTags(REGION, first.getIpamId()).getFirst().getValue());
    }

    @Test
    void theTagsOfAnIpamLastUntilItIsDeleted() {
        Ipam ipam = service.createIpam(REGION, null, List.of(REGION), null, null, null, null, null,
                List.of(new Tag("team", "red")));
        ec2.createTags(REGION, List.of(ipam.getIpamId()), List.of(new Tag("env", "dev")));
        assertEquals(2, ec2.resourceTags(REGION, ipam.getIpamId()).size());

        service.deleteIpam(REGION, ipam.getIpamId(), true);

        assertEquals(List.of(), ec2.resourceTags(REGION, ipam.getIpamId()));
    }

    /** The ARNs of an IPAM and its pools name no Region, and a request from any Region finds them. */
    @Test
    void theTagsOfAPoolAreReadFromAnotherRegionToo() {
        IpamPool pool = poolWith("10.0.0.0/16");
        ec2.createTags(REGION, List.of(pool.getIpamPoolId()), List.of(new Tag("team", "red")));
        ec2.createTags(REGION, List.of(pool.getIpamId()), List.of(new Tag("team", "blue")));
        Ec2StoredResourceArns stored = new Ec2StoredResourceArns(ec2, new RegionResolver("eu-west-1", "000000000000"));

        assertEquals(Map.of("team", "red"), stored.storedTags(pool.getIpamPoolArn()));
        assertEquals(Map.of("team", "blue"), stored.storedTags(service.requireIpam(REGION, pool.getIpamId())
                .getIpamArn()));
    }

    @Test
    void theTagsAnEarlierVersionKeptOnTheIpamMoveToTheOtherTags() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.defaultAccountId()).thenReturn("000000000000");
        Ipam saved = new Ipam();
        saved.setIpamId("ipam-0123456789abcdef0");
        saved.setOwnerId("000000000000");
        saved.setRegion(REGION);
        saved.setTags(new ArrayList<>(List.of(new Tag("team", "red"), new Tag("owner", "network"))));
        ec2.createTags(REGION, List.of(saved.getIpamId()), List.of(new Tag("owner", "platform")));
        InMemoryStorage<String, Ipam> ipams = new InMemoryStorage<>();
        ipams.put(REGION + "|" + saved.getIpamId(), saved);

        new Ec2IpamService(config, ipams, new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                ec2);

        assertEquals(Map.of("team", "red", "owner", "platform"), ec2.resourceTags(REGION, saved.getIpamId()).stream()
                .collect(Collectors.toMap(Tag::getKey, Tag::getValue)));
        assertEquals(List.of(), ipams.get(REGION + "|" + saved.getIpamId()).orElseThrow().getTags());
    }

    @Test
    void anIpamWithPoolsIsOnlyDeletedInCascade() {
        IpamPool pool = poolWith("10.0.0.0/16");
        requireInUse(pool.getIpamScopeId(), "The scope is either default scope or there are one or more pools attached "
                + "to the scope.", () -> service.deleteIpam(REGION, pool.getIpamId(), false));
        assertEquals(1, service.describeIpamPools(REGION, List.of(pool.getIpamPoolId()), List.of()).size());

        service.deleteIpam(REGION, pool.getIpamId(), true);

        assertEquals(List.of(), service.describeIpams(REGION, List.of(pool.getIpamId())));
    }

    @Test
    void anIpamStaysWithAPoolInItsPublicScope() {
        Ipam ipam = service.createIpam(REGION, null, List.of(REGION));
        IpamPool within = service.createIpamPool(REGION, ipam.getPrivateDefaultScopeId(), REGION, null, "ipv4", null);
        IpamPool pool = publicPool(ipam);
        requireInUse(pool.getIpamScopeId(), "The scope is either default scope or there are one or more pools attached "
                + "to the scope.", () -> service.deleteIpam(REGION, ipam.getIpamId(), true));
        assertEquals(Set.of(within.getIpamPoolId(), pool.getIpamPoolId()), service.describeIpamPools(REGION, List.of(),
                List.of()).stream().map(IpamPool::getIpamPoolId).collect(Collectors.toSet()));

        service.deleteIpamPool(REGION, pool.getIpamPoolId(), false);
        service.deleteIpam(REGION, ipam.getIpamId(), true);
        assertEquals(List.of(), service.describeIpamPools(REGION, List.of(), List.of()));
    }

    @Test
    void aPoolWithSomethingInItIsOnlyDeletedInCascade() {
        IpamPool top = poolWith("10.0.0.0/8");
        IpamPool child = childOf(top);
        service.provisionIpamPoolCidr(REGION, child.getIpamPoolId(), "10.1.0.0/16");
        IpamPool other = service.createIpamPool(REGION, top.getIpamScopeId(), REGION, null, "ipv4", null);

        requireInUse(child.getIpamPoolId(), "There are one or more pool cidrs provisioned in the pool.",
                () -> service.deleteIpamPool(REGION, child.getIpamPoolId(), false));
        requireInUse(top.getIpamPoolId(), "There are one or more pools that use the pool as a source.",
                () -> service.deleteIpamPool(REGION, top.getIpamPoolId(), false));
        assertEquals(3, service.describeIpamPools(REGION, List.of(), List.of()).size());

        service.deleteIpamPool(REGION, top.getIpamPoolId(), true);
        assertEquals(List.of(other.getIpamPoolId()), service.describeIpamPools(REGION, List.of(), List.of()).stream()
                .map(IpamPool::getIpamPoolId).toList());
        service.deleteIpamPool(REGION, other.getIpamPoolId(), false);
    }

    @Test
    void cascadeDoesNotEmptyAPoolInThePublicScope() {
        IpamPool pool = publicPool(service.createIpam(REGION, null, List.of(REGION)));
        service.provisionIpamPoolCidr(REGION, pool.getIpamPoolId(), "2600:1f18::/52");
        requireInUse(pool.getIpamPoolId(), "There are one or more pool cidrs provisioned in the pool.",
                () -> service.deleteIpamPool(REGION, pool.getIpamPoolId(), true));
        assertEquals(1, service.getIpamPoolCidrs(REGION, pool.getIpamPoolId()).size());
    }

    private IpamPool publicPool(Ipam ipam) {
        return service.createIpamPool(REGION, ipam.getPublicDefaultScopeId(), REGION, null, "ipv6", null);
    }

    private IpamPool childOf(IpamPool pool) {
        return service.createIpamPool(REGION, pool.getIpamScopeId(), REGION, pool.getIpamPoolId(), "ipv4", null);
    }

    private static void requireInUse(String id, String reason, Executable call) {
        AwsException refused = assertThrows(AwsException.class, call);
        assertEquals("DependencyViolation", refused.getErrorCode());
        assertEquals("The specified action is not valid for " + id + ". " + reason, refused.getMessage());
    }

    @Test
    void describeIpamScopesFindsTheDefaultScopesAndRejectsUnknownIds() {
        Ipam ipam = service.createIpam(REGION, null, List.of(REGION));
        assertEquals(2, service.describeIpamScopes(REGION, List.of()).size());
        List<Ec2IpamService.ScopeOfIpam> one =
                service.describeIpamScopes(REGION, List.of(ipam.getPublicDefaultScopeId()));
        assertEquals(1, one.size());
        assertEquals("public", one.get(0).scope().getScopeType());
        assertEquals(ipam.getIpamId(), one.get(0).ipam().getIpamId());
        AwsException e = assertThrows(AwsException.class,
                () -> service.describeIpamScopes(REGION, List.of("ipam-scope-doesnotexist")));
        assertEquals("InvalidIpamScopeId.NotFound", e.getErrorCode());
    }

    @Test
    void deleteIpamRemovesItAndUnknownIdsThrow() {
        Ipam ipam = service.createIpam(REGION, null, List.of(REGION));
        service.deleteIpam(REGION, ipam.getIpamId(), true);
        assertTrue(service.describeIpams(REGION, List.of()).isEmpty());
        assertThrows(AwsException.class, () -> service.deleteIpam(REGION, "ipam-doesnotexist", true));
    }

    @Test
    void associateIpamByoasnStoresAssociation() {
        service.associateIpamByoasn("us-east-1", "65000", "10.0.0.0/16");
        assertTrue(service.hasAsnAssociation("us-east-1", "65000", "10.0.0.0/16"));
    }

    @Test
    void associateIpamByoasnValidatesNullAndBlankInputs() {
        assertThrows(AwsException.class, () -> service.associateIpamByoasn("us-east-1", null, "10.0.0.0/16"));
        assertThrows(AwsException.class, () -> service.associateIpamByoasn("us-east-1", "", "10.0.0.0/16"));
        assertThrows(AwsException.class, () -> service.associateIpamByoasn("us-east-1", "65000", null));
        assertThrows(AwsException.class, () -> service.associateIpamByoasn("us-east-1", "65000", ""));
    }

    @Test
    void associateIpamByoasnPersistsAcrossServiceInstances() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.defaultAccountId()).thenReturn("000000000000");
        InMemoryStorage<String, AsnAssociation> backend = new InMemoryStorage<>();
        Ec2IpamService firstService = new Ec2IpamService(config,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), backend, mock(Ec2Service.class));
        firstService.associateIpamByoasn("us-west-2", "65001", "192.168.0.0/16");
        Ec2IpamService secondService = new Ec2IpamService(config,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), backend, mock(Ec2Service.class));
        assertTrue(secondService.hasAsnAssociation("us-west-2", "65001", "192.168.0.0/16"));
    }

    @Test
    void modifyIpamUpdatesDescriptionAndOperatingRegions() {
        Ipam ipam = service.createIpam(REGION, "initial", List.of(REGION, "us-west-1"));

        Ipam modified = service.modifyIpam(
                REGION,
                ipam.getIpamId(),
                "updated",
                List.of("us-west-2", "us-west-1"),
                List.of(REGION));

        assertEquals("updated", modified.getDescription());
        assertEquals(List.of("us-west-1", "us-west-2"), modified.getOperatingRegions());
        assertEquals(modified.getIpamId(),
                service.describeIpams(REGION, List.of(ipam.getIpamId())).getFirst().getIpamId());
    }

    @Test
    void modifyIpamUnknownIdsThrow() {
        AwsException error = assertThrows(AwsException.class,
                () -> service.modifyIpam(REGION, "ipam-doesnotexist", "updated", List.of(), List.of()));
        assertEquals("InvalidIpamId.NotFound", error.getErrorCode());
    }

    // --- pools + provisioned CIDRs ---

    @Test
    void createPoolProvisionCidrAndReadItBack() {
        Ipam ipam = service.createIpam(REGION, null, List.of(REGION));
        IpamPool pool = service.createIpamPool(REGION, ipam.getPrivateDefaultScopeId(),
                REGION, null, "ipv4", "global pool");
        assertTrue(pool.getIpamPoolId().startsWith("ipam-pool-"));

        service.provisionIpamPoolCidr(REGION, pool.getIpamPoolId(), "10.0.0.0/8");
        List<IpamPoolCidr> cidrs = service.getIpamPoolCidrs(REGION, pool.getIpamPoolId());
        assertEquals(1, cidrs.size());
        assertEquals("10.0.0.0/8", cidrs.get(0).getCidr());
        assertEquals("provisioned", cidrs.get(0).getState());
    }

    @Test
    void provisioningOutsideTheSourcePoolThrows() {
        Ipam ipam = service.createIpam(REGION, null, List.of(REGION));
        IpamPool parent = service.createIpamPool(REGION, ipam.getPrivateDefaultScopeId(),
                REGION, null, "ipv4", "parent");
        service.provisionIpamPoolCidr(REGION, parent.getIpamPoolId(), "10.0.0.0/8");
        IpamPool child = service.createIpamPool(REGION, ipam.getPrivateDefaultScopeId(),
                REGION, parent.getIpamPoolId(), "ipv4", "child");

        service.provisionIpamPoolCidr(REGION, child.getIpamPoolId(), "10.0.0.0/12");
        assertThrows(AwsException.class,
                () -> service.provisionIpamPoolCidr(REGION, child.getIpamPoolId(), "192.168.0.0/16"));
    }

    @Test
    void spaceOfTheSourcePoolIsProvisionedToOneChildOnly() {
        IpamPool parent = poolWith("10.0.0.0/8");
        String scopeId = service.describeIpamPools(REGION, List.of(parent.getIpamPoolId()), List.of())
                .get(0).getIpamScopeId();
        IpamPool first = service.createIpamPool(REGION, scopeId, REGION, parent.getIpamPoolId(), "ipv4", "first");
        IpamPool second = service.createIpamPool(REGION, scopeId, REGION, parent.getIpamPoolId(), "ipv4", "second");
        service.provisionIpamPoolCidr(REGION, first.getIpamPoolId(), "10.0.0.0/16");

        AwsException sameBlock = assertThrows(AwsException.class,
                () -> service.provisionIpamPoolCidr(REGION, second.getIpamPoolId(), "10.0.0.0/16"));
        AwsException insideIt = assertThrows(AwsException.class,
                () -> service.provisionIpamPoolCidr(REGION, second.getIpamPoolId(), "10.0.4.0/24"));

        assertEquals("InvalidParameterValue", sameBlock.getErrorCode());
        assertEquals("InvalidParameterValue", insideIt.getErrorCode());
        assertTrue(service.getIpamPoolCidrs(REGION, second.getIpamPoolId()).isEmpty());
        service.provisionIpamPoolCidr(REGION, second.getIpamPoolId(), "10.1.0.0/16");
        assertEquals("10.0.0.0/24",
                service.allocateIpamPoolCidr(REGION, first.getIpamPoolId(), 24, null, null).getCidr());
        assertEquals("10.1.0.0/24",
                service.allocateIpamPoolCidr(REGION, second.getIpamPoolId(), 24, null, null).getCidr());
    }

    @Test
    void spaceAllocatedFromTheSourcePoolIsNotProvisionedToAChild() {
        IpamPool parent = poolWith("10.0.0.0/8");
        String scopeId = service.describeIpamPools(REGION, List.of(parent.getIpamPoolId()), List.of())
                .get(0).getIpamScopeId();
        IpamPool child = service.createIpamPool(REGION, scopeId, REGION, parent.getIpamPoolId(), "ipv4", "child");
        service.allocateIpamPoolCidr(REGION, parent.getIpamPoolId(), null, "10.0.0.0/24", null);

        AwsException refused = assertThrows(AwsException.class,
                () -> service.provisionIpamPoolCidr(REGION, child.getIpamPoolId(), "10.0.0.0/16"));

        assertEquals("InvalidParameterValue", refused.getErrorCode());
        assertTrue(service.getIpamPoolCidrs(REGION, child.getIpamPoolId()).isEmpty());
    }

    @Test
    void describeIpamPoolsFiltersById() {
        Ipam ipam = service.createIpam(REGION, null, List.of(REGION));
        IpamPool pool = service.createIpamPool(REGION, ipam.getPrivateDefaultScopeId(),
                REGION, null, "ipv4", null);
        assertEquals(1, service.describeIpamPools(REGION, List.of(pool.getIpamPoolId()), List.of()).size());
        assertThrows(AwsException.class,
                () -> service.describeIpamPools(REGION, List.of("ipam-pool-doesnotexist"), List.of()));
    }

    @Test
    void describeIpamPoolsFiltersOnTags() {
        Ipam ipam = service.createIpam(REGION, null, List.of(REGION));
        IpamPool pool = service.createIpamPool(REGION, ipam.getPrivateDefaultScopeId(),
                REGION, null, "ipv4", null, null, null, List.of(new Tag("Env", "prod")));
        assertEquals(1, service.describeIpamPools(REGION, List.of(),
                List.of(Map.entry("tag:Env", List.of("prod")))).size());
        assertEquals(0, service.describeIpamPools(REGION, List.of(),
                List.of(Map.entry("tag:Env", List.of("dev")))).size());
        assertEquals(1, service.describeIpamPools(REGION, List.of(),
                List.of(Map.entry("tag-key", List.of("Env")))).size());
        assertEquals(0, service.describeIpamPools(REGION, List.of(),
                List.of(Map.entry("tag-key", List.of("Team")))).size());
        assertEquals(1, service.describeIpamPools(REGION, List.of(),
                List.of(Map.entry("tag:Env", List.of("pr*")))).size());
        // the filters read EC2's tag store, so a tag added later with CreateTags counts too
        ec2.createTags(REGION, List.of(pool.getIpamPoolId()), List.of(new Tag("Team", "red")));
        assertEquals(1, service.describeIpamPools(REGION, List.of(),
                List.of(Map.entry("tag-key", List.of("Team")))).size());
    }

    @Test
    void createIpamPoolTagsOnlyThePoolItCreates() {
        Ipam ipam = service.createIpam(REGION, null, List.of(REGION));
        IpamPool pool = service.createIpamPool(REGION, ipam.getPrivateDefaultScopeId(),
                REGION, null, "ipv4", null, null, "pool-token", List.of(new Tag("team", "red")));
        assertEquals("red", ec2.resourceTags(REGION, pool.getIpamPoolId()).getFirst().getValue());

        ec2.deleteTags(REGION, List.of(pool.getIpamPoolId()), List.of());
        service.createIpamPool(REGION, ipam.getPrivateDefaultScopeId(),
                REGION, null, "ipv4", null, null, "pool-token", List.of(new Tag("team", "red")));
        assertTrue(ec2.resourceTags(REGION, pool.getIpamPoolId()).isEmpty(),
                "a ClientToken replay returns the pool without tagging it again");
    }

    @Test
    void allocationTagsLastUntilTheAllocationIsReleased() {
        IpamPool pool = poolWith("10.0.0.0/16");
        IpamPoolAllocation allocation = service.allocateIpamPoolCidr(REGION, pool.getIpamPoolId(), 24,
                null, null, null, List.of(new Tag("team", "red")));
        assertEquals("red", ec2.resourceTags(REGION, allocation.getIpamPoolAllocationId()).getFirst().getValue());

        service.releaseIpamPoolAllocation(REGION, pool.getIpamPoolId(), allocation.getIpamPoolAllocationId(),
                allocation.getCidr());
        assertTrue(ec2.resourceTags(REGION, allocation.getIpamPoolAllocationId()).isEmpty());
    }

    @Test
    void deletingAPoolOrItsIpamDropsThePoolAndAllocationTags() {
        Ipam ipam = service.createIpam(REGION, null, List.of(REGION));
        List<String> tagged = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            IpamPool pool = service.createIpamPool(REGION, ipam.getPrivateDefaultScopeId(),
                    REGION, null, "ipv4", null, null, null, List.of(new Tag("team", "red")));
            service.provisionIpamPoolCidr(REGION, pool.getIpamPoolId(), "10." + i + ".0.0/16");
            IpamPoolAllocation allocation = service.allocateIpamPoolCidr(REGION, pool.getIpamPoolId(), 24,
                    null, null, null, List.of(new Tag("team", "red")));
            tagged.add(pool.getIpamPoolId());
            tagged.add(allocation.getIpamPoolAllocationId());
        }

        service.deleteIpamPool(REGION, tagged.getFirst(), true);
        assertTrue(ec2.resourceTags(REGION, tagged.get(0)).isEmpty());
        assertTrue(ec2.resourceTags(REGION, tagged.get(1)).isEmpty());
        assertEquals(1, ec2.resourceTags(REGION, tagged.get(2)).size());

        service.deleteIpam(REGION, ipam.getIpamId(), true);
        assertTrue(ec2.resourceTags(REGION, tagged.get(2)).isEmpty());
        assertTrue(ec2.resourceTags(REGION, tagged.get(3)).isEmpty());
    }

    @Test
    void deletingAnIpamDropsTheTagsOfItsPoolsInOtherRegions() {
        Ipam ipam = service.createIpam(REGION, null, List.of(REGION, "us-west-2"));
        IpamPool pool = service.createIpamPool("us-west-2", ipam.getPrivateDefaultScopeId(),
                "us-west-2", null, "ipv4", null, null, null, List.of(new Tag("team", "red")));
        service.deleteIpam(REGION, ipam.getIpamId(), true);
        assertTrue(ec2.resourceTags("us-west-2", pool.getIpamPoolId()).isEmpty());
    }

    @Test
    void allocationTagsAndTagFiltersUseThePoolsOwnRegion() {
        Ipam ipam = service.createIpam(REGION, null, List.of(REGION, "us-west-2"));
        IpamPool pool = service.createIpamPool("us-west-2", ipam.getPrivateDefaultScopeId(),
                "us-west-2", null, "ipv4", null, null, null, List.of(new Tag("team", "red")));
        String poolId = pool.getIpamPoolId();
        service.provisionIpamPoolCidr("us-west-2", poolId, "10.0.0.0/16");
        IpamPoolAllocation allocation = service.allocateIpamPoolCidr(REGION, poolId, 24,
                null, null, null, List.of(new Tag("team", "red")));
        String allocationId = allocation.getIpamPoolAllocationId();
        assertEquals(1, ec2.resourceTags("us-west-2", allocationId).size());
        service.releaseIpamPoolAllocation(REGION, poolId, allocationId, allocation.getCidr());
        assertTrue(ec2.resourceTags("us-west-2", allocationId).isEmpty());

        assertEquals(1, service.describeIpamPools(REGION, List.of(poolId),
                List.of(Map.entry("tag:team", List.of("red")))).size());
    }

    @Test
    void describeIpamPoolsFiltersOnDepthNetmaskAndUnmodelledNames() {
        Ipam ipam = service.createIpam(REGION, null, List.of(REGION));
        IpamPool top = service.createIpamPool(REGION, ipam.getPrivateDefaultScopeId(),
                REGION, null, "ipv4", null);
        IpamPool child = service.createIpamPool(REGION, ipam.getPrivateDefaultScopeId(),
                REGION, top.getIpamPoolId(), "ipv4", null);
        child.setAllocationMinNetmaskLength(24);
        String scope = ipam.getPrivateDefaultScopeId();
        List<Map.Entry<String, List<String>>> inScope = List.of(Map.entry("ipam-scope-id", List.of(scope)));
        BiFunction<String, String, Integer> count = (name, value) ->
                service.describeIpamPools(REGION, List.of(), List.of(inScope.get(0),
                        Map.entry(name, List.of(value)))).size();
        assertEquals(1, count.apply("pool-depth", "1"));
        assertEquals(1, count.apply("pool-depth", "2"));
        assertEquals(0, count.apply("pool-depth", "3"));
        assertEquals(1, count.apply("allocation-min-netmask-length", "24"));
        assertEquals(0, count.apply("publicly-advertisable", "true"));
        assertEquals(0, count.apply("aws-service", "ec2"));
        assertThrows(AwsException.class, () -> count.apply("no-such-filter", "x"));
    }

    @Test
    void omittingIpamPoolIdIsAMissingParameterNotANotFound() {
        for (Executable call : List.<Executable>of(
                () -> service.deleteIpamPool(REGION, null, true),
                () -> service.modifyIpamPool(REGION, "", "d", null, null, null, null, false),
                () -> service.provisionIpamPoolCidr(REGION, null, "10.0.0.0/8"),
                () -> service.getIpamPoolCidrs(REGION, ""),
                () -> service.allocateIpamPoolCidr(REGION, null, 24, null, null),
                () -> service.releaseIpamPoolAllocation(REGION, "", "alloc", "10.0.0.0/24"),
                () -> service.getIpamPoolAllocations(REGION, null))) {
            AwsException error = assertThrows(AwsException.class, call);
            assertEquals("MissingParameter", error.getErrorCode());
        }
    }

    @Test
    void createIpamPoolRejectsMissingAndUnknownScopes() {
        AwsException missing = assertThrows(AwsException.class,
                () -> service.createIpamPool(REGION, null, REGION, null, "ipv4", null));
        assertEquals("MissingParameter", missing.getErrorCode());

        AwsException unknown = assertThrows(AwsException.class,
                () -> service.createIpamPool(REGION, "ipam-scope-doesnotexist", REGION, null, "ipv4", null));
        assertEquals("InvalidIpamScopeId.NotFound", unknown.getErrorCode());
    }

    @Test
    void createIpamPoolRejectsABlankSourcePoolIdAsTheSourceParameter() {
        Ipam ipam = service.createIpam(REGION, null, List.of(REGION));
        AwsException error = assertThrows(AwsException.class,
                () -> service.createIpamPool(REGION, ipam.getPrivateDefaultScopeId(),
                        REGION, "", "ipv4", null));
        assertEquals("MissingParameter", error.getErrorCode());
        assertTrue(error.getMessage().contains("SourceIpamPoolId"),
                "a blank SourceIpamPoolId must not be reported as a missing IpamPoolId");
    }

    // --- allocations (what LZA's get-ipam-subnet-cidr Lambda needs) ---

    private IpamPool poolWith(String... provisionedCidrs) {
        Ipam ipam = service.createIpam(REGION, null, List.of(REGION));
        IpamPool pool = service.createIpamPool(REGION, ipam.getPrivateDefaultScopeId(),
                REGION, null, "ipv4", null);
        for (String cidr : provisionedCidrs) {
            service.provisionIpamPoolCidr(REGION, pool.getIpamPoolId(), cidr);
        }
        return pool;
    }

    @Test
    void allocateByNetmaskHandsOutSequentialFreeBlocks() {
        IpamPool pool = poolWith("10.0.0.0/16");
        IpamPoolAllocation first =
                service.allocateIpamPoolCidr(REGION, pool.getIpamPoolId(), 24, null, null);
        IpamPoolAllocation second =
                service.allocateIpamPoolCidr(REGION, pool.getIpamPoolId(), 24, null, null);
        assertEquals("10.0.0.0/24", first.getCidr());
        assertEquals("10.0.1.0/24", second.getCidr());
        assertTrue(first.getIpamPoolAllocationId().startsWith("ipam-pool-alloc-"));
    }

    @Test
    void allocateSkipsSpaceProvisionedToChildPools() {
        IpamPool parent = poolWith("10.0.0.0/16");
        IpamPool child = service.createIpamPool(REGION,
                service.describeIpamPools(REGION, List.of(parent.getIpamPoolId()), List.of())
                        .get(0).getIpamScopeId(),
                REGION, parent.getIpamPoolId(), "ipv4", "child");
        service.provisionIpamPoolCidr(REGION, child.getIpamPoolId(), "10.0.0.0/24");

        IpamPoolAllocation alloc =
                service.allocateIpamPoolCidr(REGION, parent.getIpamPoolId(), 24, null, null);
        assertEquals("10.0.1.0/24", alloc.getCidr());
    }

    @Test
    void allocateSpecificCidrAndRejectOverlap() {
        IpamPool pool = poolWith("10.0.0.0/16");
        IpamPoolAllocation alloc =
                service.allocateIpamPoolCidr(REGION, pool.getIpamPoolId(), null, "10.0.5.0/24", null);
        assertEquals("10.0.5.0/24", alloc.getCidr());
        assertThrows(AwsException.class,
                () -> service.allocateIpamPoolCidr(REGION, pool.getIpamPoolId(), null, "10.0.5.128/25", null));
    }

    @Test
    void allocationExhaustionThrows() {
        IpamPool pool = poolWith("10.0.0.0/24");
        service.allocateIpamPoolCidr(REGION, pool.getIpamPoolId(), 24, null, null);
        assertThrows(AwsException.class,
                () -> service.allocateIpamPoolCidr(REGION, pool.getIpamPoolId(), 24, null, null));
    }

    @Test
    void releaseFreesTheAllocationForReuse() {
        IpamPool pool = poolWith("10.0.0.0/24");
        IpamPoolAllocation alloc =
                service.allocateIpamPoolCidr(REGION, pool.getIpamPoolId(), 24, null, null);
        service.releaseIpamPoolAllocation(REGION, pool.getIpamPoolId(),
                alloc.getIpamPoolAllocationId(), alloc.getCidr());
        IpamPoolAllocation again =
                service.allocateIpamPoolCidr(REGION, pool.getIpamPoolId(), 24, null, null);
        assertEquals("10.0.0.0/24", again.getCidr());
    }

    @Test
    void allocatingWithoutALengthUsesThePoolsDefault() {
        IpamPool pool = poolWith("10.0.0.0/16");
        service.modifyIpamPool(REGION, pool.getIpamPoolId(), null, null, null, null, 20, false);
        assertEquals("10.0.0.0/20",
                service.allocateIpamPoolCidr(REGION, pool.getIpamPoolId(), null, null, null).getCidr());
        assertEquals("10.0.16.0/24",
                service.allocateIpamPoolCidr(REGION, pool.getIpamPoolId(), 24, null, null).getCidr());
    }

    @Test
    void aPoolTakesACidrOfItsSourceByLengthAndGivesItBack() {
        IpamPool source = poolWith("10.0.0.0/16");
        IpamPool child = service.createIpamPool(REGION, source.getIpamScopeId(), null, source.getIpamPoolId(), "ipv4",
                null);
        service.allocateIpamPoolCidr(REGION, source.getIpamPoolId(), 24, null, null);
        IpamPoolCidr taken = service.provisionIpamPoolCidr(REGION, child.getIpamPoolId(), null, 24, null);
        assertEquals("10.0.1.0/24", taken.getCidr());
        assertTrue(taken.getIpamPoolCidrId().startsWith("ipam-pool-cidr-"));

        assertEquals("deprovisioned", service.deprovisionIpamPoolCidr(REGION, child.getIpamPoolId(), "10.0.1.0/24")
                .getState());

        assertEquals(List.of(), service.getIpamPoolCidrs(REGION, child.getIpamPoolId()));
        assertEquals("10.0.1.0/24",
                service.allocateIpamPoolCidr(REGION, source.getIpamPoolId(), 24, null, null).getCidr());
        AwsException topLevel = assertThrows(AwsException.class,
                () -> service.provisionIpamPoolCidr(REGION, source.getIpamPoolId(), null, 24, null));
        assertEquals("InvalidParameterValue", topLevel.getErrorCode());
    }

    @Test
    void anIpv6PoolHasItsCidrsAndAllocationsAsAnIpv4PoolHas() {
        Ipam ipam = service.createIpam(REGION, null, List.of(REGION));
        IpamPool top = service.createIpamPool(REGION, ipam.getPrivateDefaultScopeId(), null, null, "ipv6", null);
        for (String refused : List.of("10.0.0.0/8", "2001:db8::/129", "2001:db8::")) {
            assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                    () -> service.provisionIpamPoolCidr(REGION, top.getIpamPoolId(), refused)).getErrorCode());
        }
        service.provisionIpamPoolCidr(REGION, top.getIpamPoolId(), "2001:db8::/40");
        assertThrows(AwsException.class,
                () -> service.provisionIpamPoolCidr(REGION, top.getIpamPoolId(), "2001:db8:1::/48"));
        IpamPool child = service.createIpamPool(REGION, ipam.getPrivateDefaultScopeId(), REGION, top.getIpamPoolId(),
                "ipv6", null);
        assertEquals("2001:db8::/48",
                service.provisionIpamPoolCidr(REGION, child.getIpamPoolId(), null, 48, null).getCidr());
        assertEquals("2001:db8::/56",
                service.allocateIpamPoolCidr(REGION, child.getIpamPoolId(), 56, null, null).getCidr());
        assertEquals("2001:db8:0:100::/56",
                service.allocateIpamPoolCidr(REGION, child.getIpamPoolId(), 56, null, null).getCidr());
        assertThrows(AwsException.class,
                () -> service.allocateIpamPoolCidr(REGION, child.getIpamPoolId(), null, "2001:db8:0:1f0::/60", null));
        assertEquals("2001:db8:1::/48",
                service.allocateIpamPoolCidr(REGION, top.getIpamPoolId(), 48, null, null).getCidr());
    }

    @Test
    void anIpv6PoolOfAmazonsAddressesGetsAContiguousCidrByLength() {
        Ipam ipam = service.createIpam(REGION, null, List.of(REGION));
        IpamPool pool = amazonPool(ipam, REGION);
        for (int length : List.of(39, 53)) {
            assertEquals("InvalidParameterValue", assertThrows(AwsException.class, () -> service.provisionIpamPoolCidr(
                    REGION, pool.getIpamPoolId(), null, length, null)).getErrorCode());
        }
        String first = service.provisionIpamPoolCidr(REGION, pool.getIpamPoolId(), null, 40, null).getCidr();
        String second = service.provisionIpamPoolCidr(REGION, amazonPool(ipam, REGION).getIpamPoolId(), null, 52, null)
                .getCidr();
        assertTrue(first.endsWith("::/40"), first);
        assertFalse(IpamCidrs.overlaps(first, second));
        String nowhere = amazonPool(ipam, null).getIpamPoolId();
        assertThrows(AwsException.class, () -> service.provisionIpamPoolCidr(REGION, nowhere, null, 52, null));
    }

    private IpamPool amazonPool(Ipam ipam, String locale) {
        return service.createIpamPool(REGION, ipam.getPublicDefaultScopeId(), locale, null, "ipv6", null, null,
                new Ec2IpamService.PoolSettings(null, null, null, null, null, null, "amazon", null, null), null,
                List.of());
    }

    @Test
    void aPoolsNetmaskBoundsHoldForWhatIsAllocatedFromIt() {
        IpamPool pool = poolWith("10.0.0.0/16");
        service.modifyIpamPool(REGION, pool.getIpamPoolId(), null, null, 20, 24, null, false);
        for (int length : List.of(19, 25)) {
            assertEquals("InvalidParameterValue", assertThrows(AwsException.class, () -> service.allocateIpamPoolCidr(
                    REGION, pool.getIpamPoolId(), length, null, null)).getErrorCode());
        }
        assertThrows(AwsException.class, () -> service.allocateIpamPoolCidr(REGION, pool.getIpamPoolId(), null,
                "10.0.0.0/25", null));
        assertEquals("10.0.0.0/20", service.allocateIpamPoolCidr(REGION, pool.getIpamPoolId(), 20, null, null).getCidr());
        assertEquals("10.0.16.0/24",
                service.allocateIpamPoolCidr(REGION, pool.getIpamPoolId(), null, "10.0.16.0/24", null).getCidr());
    }

    @Test
    void aCidrStaysWhileThePoolHasAllocations() {
        IpamPool pool = poolWith("10.0.0.0/16", "10.1.0.0/16");
        IpamPoolAllocation allocation = service.allocateIpamPoolCidr(REGION, pool.getIpamPoolId(), 24, null, null);
        for (String cidr : List.of("10.0.0.0/16", "10.1.0.0/16")) {
            AwsException refused = assertThrows(AwsException.class,
                    () -> service.deprovisionIpamPoolCidr(REGION, pool.getIpamPoolId(), cidr));
            assertEquals("DependencyViolation", refused.getErrorCode());
        }
        assertEquals("DependencyViolation", assertThrows(AwsException.class,
                () -> service.deleteIpamPool(REGION, pool.getIpamPoolId(), false)).getErrorCode());
        assertEquals(2, service.getIpamPoolCidrs(REGION, pool.getIpamPoolId()).size());

        service.releaseIpamPoolAllocation(REGION, pool.getIpamPoolId(), allocation.getIpamPoolAllocationId(),
                allocation.getCidr());
        service.deprovisionIpamPoolCidr(REGION, pool.getIpamPoolId(), "10.0.0.0/16");
        assertThrows(AwsException.class,
                () -> service.deprovisionIpamPoolCidr(REGION, pool.getIpamPoolId(), "10.0.0.0/16"));
        assertThrows(AwsException.class, () -> service.deleteIpamPool(REGION, pool.getIpamPoolId(), false));
        service.deprovisionIpamPoolCidr(REGION, pool.getIpamPoolId(), "10.1.0.0/16");
        service.deleteIpamPool(REGION, pool.getIpamPoolId(), false);
    }

    @Test
    void aPoolHasNoOverlappingCidrs() {
        IpamPool pool = poolWith("10.0.0.0/16");
        AwsException refused = assertThrows(AwsException.class,
                () -> service.provisionIpamPoolCidr(REGION, pool.getIpamPoolId(), "10.0.128.0/17"));
        assertEquals("InvalidParameterValue", refused.getErrorCode());
        assertEquals(1, service.getIpamPoolCidrs(REGION, pool.getIpamPoolId()).size());
    }

    @Test
    void getIpamPoolAllocationsListsLiveAllocations() {
        IpamPool pool = poolWith("10.0.0.0/16");
        service.allocateIpamPoolCidr(REGION, pool.getIpamPoolId(), 24, null, "subnet-a");
        service.allocateIpamPoolCidr(REGION, pool.getIpamPoolId(), 24, null, "subnet-b");
        assertEquals(2, service.getIpamPoolAllocations(REGION, pool.getIpamPoolId()).size());
    }

    // --- ClientToken idempotency (LZA's get-ipam-subnet-cidr custom resource retries
    // AllocateIpamPoolCidr; a replay must not burn a second CIDR out of the pool) ---

    @Test
    void replayingAnAllocationClientTokenReturnsTheOriginalAllocation() {
        IpamPool pool = poolWith("10.0.0.0/16");
        IpamPoolAllocation first = service.allocateIpamPoolCidr(
                REGION, pool.getIpamPoolId(), 24, null, "subnet-a", "alloc-token", List.of());
        IpamPoolAllocation replay = service.allocateIpamPoolCidr(
                REGION, pool.getIpamPoolId(), 24, null, "subnet-a", "alloc-token", List.of());

        assertEquals(first.getIpamPoolAllocationId(), replay.getIpamPoolAllocationId());
        assertEquals(first.getCidr(), replay.getCidr());
        assertEquals(1, service.getIpamPoolAllocations(REGION, pool.getIpamPoolId()).size(),
                "a replayed ClientToken must not consume a second CIDR");
    }

    @Test
    void distinctAllocationClientTokensStillConsumeDistinctCidrs() {
        IpamPool pool = poolWith("10.0.0.0/16");
        IpamPoolAllocation first = service.allocateIpamPoolCidr(
                REGION, pool.getIpamPoolId(), 24, null, null, "token-a", List.of());
        IpamPoolAllocation second = service.allocateIpamPoolCidr(
                REGION, pool.getIpamPoolId(), 24, null, null, "token-b", List.of());
        assertEquals("10.0.0.0/24", first.getCidr());
        assertEquals("10.0.1.0/24", second.getCidr());
    }

    @Test
    void replayingAProvisionClientTokenReturnsTheOriginalCidr() {
        Ipam ipam = service.createIpam(REGION, null, List.of(REGION));
        IpamPool pool = service.createIpamPool(REGION, ipam.getPrivateDefaultScopeId(),
                REGION, null, "ipv4", null);
        service.provisionIpamPoolCidr(REGION, pool.getIpamPoolId(), "10.0.0.0/8", "provision-token");
        service.provisionIpamPoolCidr(REGION, pool.getIpamPoolId(), "10.0.0.0/8", "provision-token");

        assertEquals(1, service.getIpamPoolCidrs(REGION, pool.getIpamPoolId()).size(),
                "a replayed ClientToken must not provision the CIDR twice");
    }

    @Test
    void replayingAPoolCreateClientTokenReturnsTheOriginalPool() {
        Ipam ipam = service.createIpam(REGION, null, List.of(REGION));
        IpamPool first = service.createIpamPool(REGION, ipam.getPrivateDefaultScopeId(),
                REGION, null, "ipv4", "first", "000000000000", "pool-token", List.of());
        IpamPool replay = service.createIpamPool(REGION, ipam.getPrivateDefaultScopeId(),
                REGION, null, "ipv4", "second", "000000000000", "pool-token", List.of());

        assertEquals(first.getIpamPoolId(), replay.getIpamPoolId());
        assertEquals(1, service.describeIpamPools(REGION, List.of(), List.of()).size());
    }

    @Test
    void allocatingFromAnUnknownPoolThrows() {
        assertThrows(AwsException.class,
                () -> service.allocateIpamPoolCidr(REGION, "ipam-pool-doesnotexist", 24, null, null));
    }

    @Test
    @SuppressWarnings("unchecked")
    void allocationResolvesSharedPoolAndWritesBackToOwnerAccount() {
        String ownerAccount = "111111111111";
        String workloadAccount = "222222222222";
        AtomicReference<String> caller = new AtomicReference<>(ownerAccount);
        RequestContext requestContext = mock(RequestContext.class);
        when(requestContext.getAccountId()).thenAnswer(invocation -> caller.get());
        Instance<RequestContext> contextInstance = mock(Instance.class);
        when(contextInstance.get()).thenReturn(requestContext);

        AccountAwareStorageBackend<Ipam> ipams = new AccountAwareStorageBackend<>(
                new InMemoryStorage<>(), contextInstance, "000000000000");
        AccountAwareStorageBackend<IpamPool> pools = new AccountAwareStorageBackend<>(
                new InMemoryStorage<>(), contextInstance, "000000000000");
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.defaultAccountId()).thenReturn(workloadAccount);
        Ec2IpamService accountAwareService = new Ec2IpamService(
                config, ipams, pools, new InMemoryStorage<>(), new InMemoryStorage<>(), mock(Ec2Service.class),
                contextInstance);

        Ipam ipam = accountAwareService.createIpam(REGION, null, List.of(REGION), ownerAccount);
        IpamPool pool = accountAwareService.createIpamPool(REGION, ipam.getPrivateDefaultScopeId(),
                REGION, null, "ipv4", "shared pool", ownerAccount);
        accountAwareService.provisionIpamPoolCidr(REGION, pool.getIpamPoolId(), "10.0.0.0/16");

        accountAwareService.ramServices = sharingEverything();
        caller.set(workloadAccount);
        IpamPoolAllocation allocation = accountAwareService.allocateIpamPoolCidr(
                REGION, pool.getIpamPoolId(), 24, null, "shared-services subnet");

        assertEquals("10.0.0.0/24", allocation.getCidr());
        String poolKey = REGION + "|" + pool.getIpamPoolId();
        assertEquals(1, pools.getForAccount(ownerAccount, poolKey).orElseThrow()
                .getAllocations().size());
        assertTrue(pools.getForAccount(workloadAccount, poolKey).isEmpty(),
                "cross-account allocation must not fork the pool into the caller account");
    }

    @SuppressWarnings("unchecked")
    private static Instance<RamService> sharingEverything() {
        RamService ram = mock(RamService.class);
        when(ram.canUseResource(any(), any(), any(), any())).thenReturn(true);
        Instance<RamService> instance = mock(Instance.class);
        when(instance.isResolvable()).thenReturn(true);
        when(instance.get()).thenReturn(ram);
        return instance;
    }

    /**
     * A RAM-shared pool lets a workload account allocate from it, but Modify/Delete/Provision of
     * the pool itself stay owner-only in AWS. The fixture puts the pool in {@code ownerAccount}
     * and leaves the caller set to {@code workloadAccount}.
     */
    @SuppressWarnings("unchecked")
    private record SharedPoolFixture(Ec2IpamService service, AccountAwareStorageBackend<IpamPool> pools,
                                     AccountAwareStorageBackend<Ipam> ipams, AtomicReference<String> caller,
                                     Ipam ipam, IpamPool pool, Ec2Service ec2,
                                     AccountAwareStorageBackend<List<Tag>> tags) {}

    @SuppressWarnings("unchecked")
    private SharedPoolFixture sharedPoolOwnedByAnotherAccount() {
        String ownerAccount = "111111111111";
        String workloadAccount = "222222222222";
        AtomicReference<String> caller = new AtomicReference<>(ownerAccount);
        RequestContext requestContext = mock(RequestContext.class);
        when(requestContext.getAccountId()).thenAnswer(invocation -> caller.get());
        Instance<RequestContext> contextInstance = mock(Instance.class);
        when(contextInstance.get()).thenReturn(requestContext);

        AccountAwareStorageBackend<Ipam> ipams = new AccountAwareStorageBackend<>(
                new InMemoryStorage<>(), contextInstance, "000000000000");
        AccountAwareStorageBackend<IpamPool> pools = new AccountAwareStorageBackend<>(
                new InMemoryStorage<>(), contextInstance, "000000000000");
        AccountAwareStorageBackend<List<Tag>> tags = new AccountAwareStorageBackend<>(
                new InMemoryStorage<>(), contextInstance, "000000000000");
        Ec2Service ec2 = Ec2ServiceFixtures.mockModeService(
                new InMemoryStorageFactory(Ec2ServiceFixtures.ACCOUNT).withStore("ec2-tags.json", tags));
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.defaultAccountId()).thenReturn(workloadAccount);
        Ec2IpamService service = new Ec2IpamService(
                config, ipams, pools, new InMemoryStorage<>(), new InMemoryStorage<>(), ec2, contextInstance);

        Ipam ipam = service.createIpam(REGION, null, List.of(REGION), ownerAccount);
        IpamPool pool = service.createIpamPool(REGION, ipam.getPrivateDefaultScopeId(),
                REGION, null, "ipv4", "shared pool", ownerAccount);
        service.provisionIpamPoolCidr(REGION, pool.getIpamPoolId(), "10.0.0.0/16");

        service.ramServices = sharingEverything();
        caller.set(workloadAccount);
        return new SharedPoolFixture(service, pools, ipams, caller, ipam, pool, ec2, tags);
    }

    @Test
    void anotherAccountsAllocationTagsLeaveNoEntryInEitherAccount() {
        SharedPoolFixture fixture = sharedPoolOwnedByAnotherAccount();
        String poolId = fixture.pool().getIpamPoolId();
        List<String> ids = new ArrayList<>(List.of(poolId));
        List<String> cidrs = new ArrayList<>(List.of("10.0.0.0/16"));
        for (int i = 0; i < 2; i++) {
            IpamPoolAllocation allocation = fixture.service().allocateIpamPoolCidr(REGION, poolId, 24,
                    null, null, null, List.of(new Tag("team", "workload")));
            assertEquals("222222222222", allocation.getResourceOwner());
            ids.add(allocation.getIpamPoolAllocationId());
            cidrs.add(allocation.getCidr());
        }
        fixture.caller().set("111111111111");
        fixture.ec2().createTags(REGION, ids, List.of(new Tag("team", "owner")));
        Function<String, Integer> entries = id ->
                fixture.tags().scanAllAccountEntries(key -> key.endsWith(id)).size();
        assertEquals(2, entries.apply(ids.get(1)));

        fixture.service().releaseIpamPoolAllocation(REGION, poolId, ids.get(1), cidrs.get(1));
        assertEquals(0, entries.apply(ids.get(1)));
        assertEquals(2, entries.apply(ids.get(2)));

        fixture.service().deleteIpamPool(REGION, poolId, true);
        for (String id : ids) {
            assertEquals(0, entries.apply(id), id);
        }
    }

    @Test
    void anAllocationStoredWithoutAResourceOwnerFallsBackToThePoolOwnersAccount() {
        SharedPoolFixture fixture = sharedPoolOwnedByAnotherAccount();
        String poolId = fixture.pool().getIpamPoolId();
        fixture.caller().set("111111111111");
        String allocationId = fixture.service().allocateIpamPoolCidr(REGION, poolId, 24,
                null, null, null, List.of(new Tag("team", "owner"))).getIpamPoolAllocationId();
        fixture.pools().getForAccount("111111111111", REGION + "|" + poolId).orElseThrow()
                .getAllocations().getFirst().setResourceOwner(null);

        fixture.caller().set("222222222222");
        fixture.service().releaseIpamPoolAllocation(REGION, poolId, allocationId, "10.0.0.0/24");

        assertTrue(fixture.tags().scanAllAccountEntries(key -> key.endsWith(allocationId)).isEmpty());
    }

    @Test
    void describingASharedPoolFiltersOnTheOwnersScopeAndIpam() {
        SharedPoolFixture fixture = sharedPoolOwnedByAnotherAccount();
        List<String> id = List.of(fixture.pool().getIpamPoolId());
        String scopeArn = fixture.ipam().getScopes().stream()
                .filter(s -> s.getIpamScopeId().equals(fixture.pool().getIpamScopeId()))
                .findFirst().orElseThrow().getIpamScopeArn();
        BiFunction<String, String, Integer> count = (name, value) -> fixture.service()
                .describeIpamPools(REGION, id, List.of(Map.entry(name, List.of(value)))).size();
        assertEquals(1, count.apply("ipam-scope-type", "private"));
        assertEquals(1, count.apply("ipam-scope-arn", scopeArn));
        assertEquals(1, count.apply("ipam-arn", fixture.ipam().getIpamArn()));
        assertEquals(1, count.apply("ipam-region", REGION));
    }

    @Test
    @SuppressWarnings("unchecked")
    void poolFieldFiltersDoNotScanTheIpamStore() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.defaultAccountId()).thenReturn("000000000000");
        InMemoryStorage<String, Ipam> ipams = spy(new InMemoryStorage<>());
        Ec2IpamService spied = new Ec2IpamService(config,
                ipams, new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), mock(Ec2Service.class));
        Ipam ipam = spied.createIpam(REGION, null, List.of(REGION));
        spied.createIpamPool(REGION, ipam.getPrivateDefaultScopeId(), REGION, null, "ipv4", "d");
        clearInvocations(ipams);
        assertEquals(1, spied.describeIpamPools(REGION, List.of(), List.of(
                Map.entry("locale", List.of(REGION)), Map.entry("description", List.of("d")),
                Map.entry("address-family", List.of("ipv4")))).size());
        verify(ipams, never()).scan(any());
    }

    @Test
    void poolDepthFilterSurvivesADeletedParent() {
        Ipam ipam = service.createIpam(REGION, null, List.of(REGION));
        String scope = ipam.getPrivateDefaultScopeId();
        IpamPool top = service.createIpamPool(REGION, scope, REGION, null, "ipv4", null);
        IpamPool mid = service.createIpamPool(REGION, scope, REGION, top.getIpamPoolId(), "ipv4", null);
        IpamPool leaf = service.createIpamPool(REGION, scope, REGION, mid.getIpamPoolId(), "ipv4", null);
        // An earlier version deleted a pool and left the ones it was the source of.
        mid.setSourceIpamPoolId("ipam-pool-0123456789abcdef0");
        service.deleteIpamPool(REGION, top.getIpamPoolId(), true);
        // depth counts the ancestors still present: mid is now top-level, leaf sits under it
        List<IpamPool> depth1 = service.describeIpamPools(REGION, List.of(),
                List.of(Map.entry("pool-depth", List.of("1"))));
        assertEquals(List.of(mid.getIpamPoolId()), depth1.stream().map(IpamPool::getIpamPoolId).toList());
        List<IpamPool> depth2 = service.describeIpamPools(REGION, List.of(),
                List.of(Map.entry("pool-depth", List.of("2"))));
        assertEquals(List.of(leaf.getIpamPoolId()), depth2.stream().map(IpamPool::getIpamPoolId).toList());
    }

    @Test
    void modifyingAnotherAccountsPoolIsRejected() {
        SharedPoolFixture fixture = sharedPoolOwnedByAnotherAccount();
        AwsException error = assertThrows(AwsException.class,
                () -> fixture.service().modifyIpamPool(REGION, fixture.pool().getIpamPoolId(),
                        "hijacked", null, null, null, null, false));
        assertEquals("InvalidIpamPoolId.NotFound", error.getErrorCode());
        assertEquals("shared pool",
                fixture.pools().getForAccount("111111111111", REGION + "|" + fixture.pool().getIpamPoolId())
                        .orElseThrow().getDescription());
    }

    @Test
    void deletingAnotherAccountsPoolIsRejected() {
        SharedPoolFixture fixture = sharedPoolOwnedByAnotherAccount();
        AwsException error = assertThrows(AwsException.class,
                () -> fixture.service().deleteIpamPool(REGION, fixture.pool().getIpamPoolId(), true));
        assertEquals("InvalidIpamPoolId.NotFound", error.getErrorCode());
        assertTrue(fixture.pools()
                .getForAccount("111111111111", REGION + "|" + fixture.pool().getIpamPoolId()).isPresent());
    }

    @Test
    void provisioningIntoAnotherAccountsPoolIsRejected() {
        SharedPoolFixture fixture = sharedPoolOwnedByAnotherAccount();
        AwsException error = assertThrows(AwsException.class,
                () -> fixture.service().provisionIpamPoolCidr(
                        REGION, fixture.pool().getIpamPoolId(), "192.168.0.0/16"));
        assertEquals("InvalidIpamPoolId.NotFound", error.getErrorCode());
        assertEquals(1, fixture.pools()
                .getForAccount("111111111111", REGION + "|" + fixture.pool().getIpamPoolId())
                .orElseThrow().getProvisionedCidrs().size());
    }

    @Test
    void anotherAccountsPoolThatIsNotSharedIsNotFound() {
        SharedPoolFixture fixture = sharedPoolOwnedByAnotherAccount();
        String pool = fixture.pool().getIpamPoolId();
        String allocation = fixture.service().allocateIpamPoolCidr(REGION, pool, 24, null, null)
                .getIpamPoolAllocationId();
        fixture.service().ramServices = null;
        List<Executable> uses = List.of(
                () -> fixture.service().allocateIpamPoolCidr(REGION, pool, 24, null, null),
                () -> fixture.service().releaseIpamPoolAllocation(REGION, pool, allocation, "10.0.0.0/24"),
                () -> fixture.service().getIpamPoolCidrs(REGION, pool),
                () -> fixture.service().getIpamPoolAllocations(REGION, pool),
                () -> fixture.service().describeIpamPools(REGION, List.of(pool), List.of()));
        for (Executable use : uses) {
            assertEquals("InvalidIpamPoolId.NotFound", assertThrows(AwsException.class, use).getErrorCode());
        }
        assertEquals(1, fixture.pools().getForAccount("111111111111", REGION + "|" + pool).orElseThrow()
                .getAllocations().size());
    }

    @Test
    void aPoolIsNotMadeWithinAnotherAccountsPoolThoughItIsShared() {
        SharedPoolFixture fixture = sharedPoolOwnedByAnotherAccount();
        String scope = fixture.service().createIpam(REGION, null, List.of(REGION), "222222222222")
                .getPrivateDefaultScopeId();
        assertEquals("InvalidIpamPoolId.NotFound", assertThrows(AwsException.class, () -> fixture.service()
                .createIpamPool(REGION, scope, REGION, fixture.pool().getIpamPoolId(), "ipv4", null, "222222222222"))
                .getErrorCode());
    }

    @Test
    void allocatingFromAnotherAccountsSharedPoolIsStillAllowed() {
        SharedPoolFixture fixture = sharedPoolOwnedByAnotherAccount();
        IpamPoolAllocation allocation = fixture.service().allocateIpamPoolCidr(
                REGION, fixture.pool().getIpamPoolId(), 24, null, "workload subnet");
        assertEquals("10.0.0.0/24", allocation.getCidr());
    }

    @Test
    void deletingAnotherAccountsIpamIsRejectedAndLeavesItIntact() {
        SharedPoolFixture fixture = sharedPoolOwnedByAnotherAccount();
        AwsException error = assertThrows(AwsException.class,
                () -> fixture.service().deleteIpam(REGION, fixture.ipam().getIpamId(), true));
        assertEquals("InvalidIpamId.NotFound", error.getErrorCode());
        assertTrue(fixture.ipams()
                .getForAccount("111111111111", REGION + "|" + fixture.ipam().getIpamId()).isPresent());
    }

    @Test
    void modifyingAnotherAccountsIpamIsRejectedAndForksNoCopy() {
        SharedPoolFixture fixture = sharedPoolOwnedByAnotherAccount();
        AwsException error = assertThrows(AwsException.class,
                () -> fixture.service().modifyIpam(REGION, fixture.ipam().getIpamId(),
                        "hijacked", List.of(), List.of()));
        assertEquals("InvalidIpamId.NotFound", error.getErrorCode());
        assertTrue(fixture.ipams()
                        .getForAccount("222222222222", REGION + "|" + fixture.ipam().getIpamId()).isEmpty(),
                "a rejected cross-account modify must not fork the IPAM into the caller account");
    }

    // --- modelled enums (Tier, MeteredAccount, AddressFamily) ---

    @Test
    void createIpamRejectsAnUnmodelledTier() {
        AwsException error = assertThrows(AwsException.class,
                () -> service.createIpam(REGION, "bad tier", List.of(REGION), "000000000000",
                        false, "ipam-owner", "platinum", null, List.of()));
        assertEquals("InvalidParameterValue", error.getErrorCode());
        assertTrue(service.describeIpams(REGION, List.of()).isEmpty(),
                "a rejected CreateIpam must not have stored an IPAM");
    }

    @Test
    void createIpamRejectsAnUnmodelledMeteredAccount() {
        AwsException error = assertThrows(AwsException.class,
                () -> service.createIpam(REGION, "bad metered account", List.of(REGION), "000000000000",
                        false, "someone-else", "free", null, List.of()));
        assertEquals("InvalidParameterValue", error.getErrorCode());
    }

    @Test
    void createIpamAcceptsBothModelledTiers() {
        assertEquals("free", service.createIpam(REGION, "free tier", List.of(REGION), "000000000000",
                false, "ipam-owner", "free", null, List.of()).getTier());
        assertEquals("advanced", service.createIpam(REGION, "advanced tier", List.of(REGION), "000000000000",
                false, "resource-owner", "advanced", null, List.of()).getTier());
    }

    @Test
    void modifyIpamRejectsAnUnmodelledTierAndLeavesTheStoredOneIntact() {
        Ipam ipam = service.createIpam(REGION, "initial", List.of(REGION));
        AwsException error = assertThrows(AwsException.class,
                () -> service.modifyIpam(REGION, ipam.getIpamId(), null, List.of(), List.of(),
                        null, null, "platinum"));
        assertEquals("InvalidParameterValue", error.getErrorCode());
        assertEquals("free", service.describeIpams(REGION, List.of(ipam.getIpamId())).getFirst().getTier());
    }

    @Test
    void createIpamPoolRejectsAnUnmodelledAddressFamily() {
        Ipam ipam = service.createIpam(REGION, null, List.of(REGION));
        AwsException error = assertThrows(AwsException.class,
                () -> service.createIpamPool(REGION, ipam.getPrivateDefaultScopeId(), REGION,
                        null, "ipv5", "bad address family"));
        assertEquals("InvalidParameterValue", error.getErrorCode());
        assertTrue(service.describeIpamPools(REGION, List.of(), List.of()).isEmpty(),
                "a rejected CreateIpamPool must not have stored a pool");
    }

    @Test
    void createIpamPoolAcceptsBothModelledAddressFamilies() {
        Ipam ipam = service.createIpam(REGION, null, List.of(REGION));
        assertEquals("ipv4", service.createIpamPool(REGION, ipam.getPrivateDefaultScopeId(), REGION,
                null, "ipv4", "v4 pool").getAddressFamily());
        assertEquals("ipv6", service.createIpamPool(REGION, ipam.getPrivateDefaultScopeId(), REGION,
                null, "ipv6", "v6 pool").getAddressFamily());
    }
}
