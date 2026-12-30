package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2IpamService;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Ipam;
import io.floci.aws.services.ec2.model.IpamPool;
import io.floci.aws.services.ec2.model.IpamPoolAllocation;
import io.floci.aws.services.ec2.model.IpamPoolCidr;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.testing.Ec2ServiceFixtures;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

import static io.floci.aws.testing.AwsRefusals.assertRefused;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

/** IPAMs of a stack, their pools, and what is provisioned to and allocated from a pool, over the real services. */
class Ec2IpamCfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final String IPAM = "AWS::EC2::IPAM";
    private static final String POOL = "AWS::EC2::IPAMPool";
    private static final String POOL_CIDR = "AWS::EC2::IPAMPoolCidr";
    private static final String ALLOCATION = "AWS::EC2::IPAMAllocation";
    private static final String TAGS = "\"Tags\": [{\"Key\": \"team\", \"Value\": \"a\"}]";
    private static final String OTHER_TAGS = "\"Tags\": [{\"Key\": \"stage\", \"Value\": \"b\"}]";
    private static final String NOT_FREE = "The CIDR is not available in the parent pool.";

    private final Ec2Service ec2 = spy(Ec2ServiceFixtures.mockModeService());
    private final Ec2IpamService ipams = Ec2ServiceFixtures.ipams(ec2);
    private final Ec2IpamCfnProvisioner provisioner = new Ec2IpamCfnProvisioner(ipams, ec2);
    private String scope;
    private String parent;

    /** An IPAM with one pool, 10.0.0.0/16, that no stack made. */
    @BeforeEach
    void setUp() {
        scope = ipams.createIpam(REGION, null, List.of(REGION)).getPrivateDefaultScopeId();
        parent = ipams.createIpamPool(REGION, scope, REGION, null, "ipv4", null).getIpamPoolId();
        ipams.provisionIpamPoolCidr(REGION, parent, "10.0.0.0/16");
    }

    @Test
    void anIpamHasWhatTheTemplateSays() {
        StackResource made = provisioned(IPAM, """
                {"Description": "all", "OperatingRegions": [{"RegionName": "us-east-1"}, {"RegionName": "eu-west-1"}],
                 "Tier": "advanced", "EnablePrivateGua": "true", "MeteredAccount": "resource-owner", %s}"""
                .formatted(TAGS));

        String id = made.getPhysicalId();
        Ipam ipam = ipams.describeIpams(REGION, List.of(id)).getFirst();
        assertEquals("all; true; resource-owner; advanced; [us-east-1, eu-west-1]", settings(made));
        assertEquals(Map.of("IpamId", id, "Arn", "arn:aws:ec2::000000000000:ipam/" + id,
                "PublicDefaultScopeId", ipam.getPublicDefaultScopeId(),
                "PrivateDefaultScopeId", ipam.getPrivateDefaultScopeId(), "ScopeCount", "2"),
                ProvisionContexts.publicAttributes(made));
        assertEquals(Map.of("team", "a"), tags(made));

        provisioner.delete(made, REGION);
        provisioner.delete(made, REGION);
        assertEquals(List.of(), ipams.describeIpams(REGION, List.of(id)));
    }

    @Test
    void anIpamWithoutRegionsOperatesInTheStacksRegion() {
        assertEquals("null; false; ipam-owner; free; [us-east-1]", settings(provisioned(IPAM, "{}")));
    }

    @Test
    void aPoolHasWhatTheTemplateSays() {
        StackResource made = provisioned(POOL, pool("""
                "SourceIpamPoolId": "%s", "Locale": "us-east-1", "Description": "teams", "AutoImport": true,
                "AllocationMinNetmaskLength": "20", "AllocationMaxNetmaskLength": 28,
                "AllocationDefaultNetmaskLength": 24, "AllocationResourceTags": [{"Key": "env", "Value": "test"}],
                "ProvisionedCidrs": [{"Cidr": "10.0.0.0/20"}, {"Cidr": "10.0.16.0/20"}]""".formatted(parent)));

        String id = made.getPhysicalId();
        IpamPool pool = ipams.describeIpamPools(REGION, List.of(id), List.of()).getFirst();
        assertEquals("teams; true; 20; 28; 24; {env=test}", settings(made));
        assertEquals(List.of(scope, parent, "us-east-1", "ipv4"),
                List.of(pool.getIpamScopeId(), pool.getSourceIpamPoolId(), pool.getLocale(), pool.getAddressFamily()));
        assertEquals(List.of("10.0.0.0/20", "10.0.16.0/20"), cidrs(id));
        assertEquals(Map.of("IpamPoolId", id, "Arn", "arn:aws:ec2::000000000000:ipam-pool/" + id,
                "IpamScopeArn", "arn:aws:ec2::000000000000:ipam-scope/" + scope, "IpamScopeType", "private",
                "IpamArn", "arn:aws:ec2::000000000000:ipam/" + pool.getIpamId(), "PoolDepth", "2",
                "State", "create-complete"), ProvisionContexts.publicAttributes(made));
        assertEquals(Map.of("team", "a"), tags(made));

        provisioner.delete(made, REGION);
        provisioner.delete(made, REGION);
        assertEquals(List.of(parent), standing(POOL));
    }

    @Test
    void aCidrAndAnAllocationHaveWhatTheTemplateSays() {
        String child = provisioned(POOL, pool("\"SourceIpamPoolId\": \"" + parent + "\"")).getPhysicalId();
        StackResource cidr = provisioned(POOL_CIDR, given(child, "\"NetmaskLength\": \"20\""));
        StackResource allocation = provisioned(ALLOCATION, given(child,
                "\"Cidr\": \"10.0.1.0/24\", \"Description\": \"lab\""));

        IpamPoolCidr held = ipams.getIpamPoolCidrs(REGION, child, List.of()).getFirst();
        assertEquals("10.0.0.0/20", held.getCidr());
        assertEquals(child + "|" + held.getIpamPoolCidrId(), cidr.getPhysicalId());
        assertEquals(Map.of("IpamPoolCidrId", held.getIpamPoolCidrId(), "State", "provisioned"),
                ProvisionContexts.publicAttributes(cidr));
        IpamPoolAllocation made = ipams.getIpamPoolAllocations(REGION, child).getFirst();
        assertEquals(List.of("10.0.1.0/24", "lab"), List.of(made.getCidr(), made.getDescription()));
        assertEquals(child + "|" + made.getIpamPoolAllocationId() + "|10.0.1.0/24", allocation.getPhysicalId());
        assertEquals(Map.of("IpamPoolAllocationId", made.getIpamPoolAllocationId()),
                ProvisionContexts.publicAttributes(allocation));

        assertRefused("NotStabilized", "The pool has allocations.", () -> provisioner.delete(cidr, REGION));
        for (StackResource resource : List.of(allocation, allocation, cidr, cidr)) {
            provisioner.delete(resource, REGION);
        }
        assertEquals(List.of(), ipams.getIpamPoolAllocations(REGION, child));
        assertEquals(List.of(), cidrs(child));
        assertEquals("deprovisioned", ipams.getIpamPoolCidrs(REGION, child, List.of()).getFirst().getState());
    }

    /** What the template leaves keeps what somebody else gave it, here the description. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {"Tier": "free"} | {"Tier": "advanced"} | by hand; false; ipam-owner; free; [us-east-1] | \
            by hand; false; ipam-owner; advanced; [us-east-1]
            {"Tier": "advanced", "EnablePrivateGua": true, "MeteredAccount": "resource-owner"} | {} | \
            by hand; true; resource-owner; advanced; [us-east-1] | by hand; false; ipam-owner; advanced; [us-east-1]
            {"Description": "one"} | {} | by hand; false; ipam-owner; free; [us-east-1] | \
            ; false; ipam-owner; free; [us-east-1]
            {"OperatingRegions": [{"RegionName": "us-east-1"}, {"RegionName": "eu-west-1"}]} | \
            {"OperatingRegions": [{"RegionName": "us-west-2"}, {"RegionName": "us-east-1"}]} | \
            by hand; false; ipam-owner; free; [us-east-1, eu-west-1] | \
            by hand; false; ipam-owner; free; [us-east-1, us-west-2]
            """)
    void anIpamsSettingsAreWrittenInPlaceAndARollbackPutsThemBack(String properties, String changed, String before,
                                                                  String after) {
        StackResource made = provisioned(IPAM, properties);
        ipams.modifyIpam(REGION, made.getPhysicalId(), "by hand", null, null);

        assertSettings(made, properties, changed, before, after);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            "AutoImport": true, "AllocationDefaultNetmaskLength": 24 | "Description": "two" | \
            null; true; null; null; 24; {hand=made} | two; false; null; null; null; {hand=made}
            "AllocationResourceTags": [{"Key": "env", "Value": "a"}, {"Key": "old", "Value": "c"}] | \
            "AllocationMinNetmaskLength": 20, "AllocationResourceTags": [{"Key": "env", "Value": "b"}] | \
            null; false; null; null; null; {env=a, hand=made, old=c} | null; false; 20; null; null; {env=b, hand=made}
            "Description": "one", "AllocationMinNetmaskLength": 20, "AllocationMaxNetmaskLength": 28 | \
            "Locale": "None" | one; false; 20; 28; null; {hand=made} | ; false; 20; 28; null; {hand=made}
            """)
    void aPoolsSettingsAreWrittenInPlaceAndARollbackPutsThemBack(String properties, String changed, String before,
                                                                 String after) {
        String same = changed.contains("Locale") ? changed + ", " : "";
        StackResource made = provisioned(POOL, pool(same + properties));
        ipams.modifyIpamPool(REGION, made.getPhysicalId(), null, new Ec2IpamService.AllocationRules(null, null, null,
                null, List.of(new Tag("hand", "made"))), false, List.of());

        assertSettings(made, pool(same + properties), pool(changed), before, after);
    }

    private void assertSettings(StackResource made, String properties, String changed, String before, String after) {
        StackResource updated = updated(made, properties, changed);
        assertEquals(made.getPhysicalId(), updated.getPhysicalId());
        assertEquals(after, settings(updated));

        provisioner.rollbackUpdate(updated);
        assertEquals(before, settings(updated));
        assertEquals(made.getAttributes(), updated.getAttributes());
    }

    /** The pool has a CIDR of somebody else too, which stays. */
    @Test
    void aPoolsCidrsFollowTheTemplateAndARollbackPutsThemBack() {
        String before = pool("\"ProvisionedCidrs\": [{\"Cidr\": \"10.1.0.0/16\"}, {\"Cidr\": \"10.2.0.0/16\"}]");
        String after = pool("\"ProvisionedCidrs\": [{\"Cidr\": \"10.3.0.0/16\"}, {\"Cidr\": \"10.2.0.0/16\"}]");
        StackResource made = provisioned(POOL, before);
        ipams.provisionIpamPoolCidr(REGION, made.getPhysicalId(), "10.9.0.0/16");

        StackResource updated = updated(made, before, after);
        assertEquals(List.of("10.2.0.0/16", "10.9.0.0/16", "10.3.0.0/16"), cidrs(made.getPhysicalId()));

        provisioner.rollbackUpdate(updated);
        assertEquals(List.of("10.2.0.0/16", "10.9.0.0/16", "10.1.0.0/16"), cidrs(made.getPhysicalId()));

        updated(made, before, pool("\"ProvisionedCidrs\": [{\"Cidr\": \"10.9.0.0/16\"}]"));
        assertEquals(List.of("10.9.0.0/16"), cidrs(made.getPhysicalId()));
    }

    /** EC2 takes both requests and only the state of the CIDR says that it could not do what they ask. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {"Cidr": "10.0.0.0/20"}, {"Cidr": "192.168.0.0/20"} | The CIDR is not available in the parent pool.
            {"Cidr": "10.0.16.0/20"} | The pool has allocations.
            """)
    void anUpdateWhoseCidrsFailPutsEverythingBack(String cidrs, String reason) {
        String before = child("one", "{\"Cidr\": \"10.0.0.0/20\"}");
        StackResource made = provisioned(POOL, before);
        ipams.allocateIpamPoolCidr(REGION, made.getPhysicalId(), 24, null, null);

        StackResource failed = updated(made, before, child("two", cidrs));

        assertEquals("CREATE_FAILED", failed.getStatus());
        assertEquals(reason, failed.getStatusReason());
        assertEquals("one; false; null; null; null; {}", settings(made));
        assertEquals(List.of("10.0.0.0/20"), cidrs(made.getPhysicalId()));
    }

    @Test
    void aPoolWhoseCidrIsNotFreeIsDeletedAgain() {
        assertRefused("NotStabilized", NOT_FREE, () -> provisioned(POOL,
                child("one", "{\"Cidr\": \"10.0.0.0/20\"}, {\"Cidr\": \"192.168.0.0/20\"}")));
        assertRefused("NotStabilized", NOT_FREE,
                () -> provisioned(POOL_CIDR, given(provisioned(POOL, child("two", "")).getPhysicalId(),
                        "\"Cidr\": \"192.168.0.0/20\"")));

        assertEquals(2, standing(POOL).size());
    }

    @ParameterizedTest
    @ValueSource(strings = {IPAM, POOL})
    void otherTagsStayAndAnUpdateWhoseTagsFailPutsEverythingBack(String type) {
        String before = IPAM.equals(type) ? "{\"Description\": \"one\", " + TAGS + "}" : child("one", "");
        String after = before.replace(TAGS, OTHER_TAGS).replace("\"one\"", "\"two\"");
        StackResource made = provisioned(type, before);
        ec2.createTags(REGION, List.of(made.getPhysicalId()), List.of(new Tag("hand", "made")));
        String settings = settings(made);

        StackResource updated = updated(made, before, after);
        assertEquals(Map.of("stage", "b", "hand", "made"), tags(updated));
        provisioner.rollbackUpdate(updated);
        assertEquals(Map.of("team", "a", "hand", "made"), tags(updated));
        assertEquals(made.getAttributes(), updated.getAttributes());

        doThrow(new AwsException("RequestLimitExceeded", "later", 503)).doCallRealMethod()
                .when(ec2).createTags(any(), any(), any());
        assertEquals("CREATE_FAILED", updated(made, before, after).getStatus());
        assertEquals(settings, settings(made));
        assertEquals(Map.of("team", "a", "hand", "made"), tags(made));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            AWS::EC2::IPAMPool | "Locale": "us-east-1" | "Locale": "us-west-2"
            AWS::EC2::IPAMPoolCidr | "Cidr": "10.1.0.0/16" | "Cidr": "10.2.0.0/16"
            AWS::EC2::IPAMAllocation | "Cidr": "10.0.0.0/24" | "NetmaskLength": 24
            """)
    void aCreateOnlyChangeReplacesTheResource(String type, String property, String changed) {
        String before = POOL.equals(type) ? pool(property) : given(parent, property);
        String after = POOL.equals(type) ? pool(changed) : given(parent, changed);
        StackResource made = provisioned(type, before);
        List<String> held = standing(type);

        StackResource rolledBack = updated(made, before, after);
        assertNotEquals(made.getPhysicalId(), rolledBack.getPhysicalId());
        assertEquals(held.size() + 1, standing(type).size());
        provisioner.rollbackUpdate(rolledBack);
        assertEquals(held, standing(type));

        StackResource committed = updated(made, before, after);
        provisioner.completeUpdate(committed);
        assertEquals(held.stream().map(id -> id.equals(made.getPhysicalId()) ? committed.getPhysicalId() : id)
                .sorted().toList(), standing(type).stream().sorted().toList());
    }

    /** Its delete would take the CIDR that somebody else provisioned, as EC2 deprovisions a CIDR by its block. */
    @Test
    void aCidrThatThePoolHasAlreadyIsNotTheStacks() {
        String standing = standing(POOL_CIDR).getFirst();

        assertRefused("AlreadyExists", "Resource of type 'AWS::EC2::IPAMPoolCidr' with identifier '" + standing
                + "' already exists.", () -> provisioned(POOL_CIDR, given(parent, "\"Cidr\": \"10.0.0.0/16\"")));

        assertEquals(List.of(standing), standing(POOL_CIDR));
    }

    /** The netmask length written out is a change that replaces, but the block is the one the resource has. */
    @Test
    void anUpdateThatAsksForItsOwnCidrKeepsIt() {
        String before = given(parent, "\"Cidr\": \"10.1.0.0/16\"");
        String after = given(parent, "\"Cidr\": \"10.1.0.0/16\", \"NetmaskLength\": 16");
        StackResource made = provisioned(POOL_CIDR, before);
        List<String> held = standing(POOL_CIDR);

        StackResource updated = updated(made, before, after);
        assertEquals(made.getPhysicalId(), updated.getPhysicalId());
        provisioner.rollbackUpdate(updated);
        provisioner.completeUpdate(updated(made, before, after));

        assertEquals(held, standing(POOL_CIDR));
    }

    @Test
    void whatIsStillUsedIsNotDeleted() {
        StackResource ipam = provisioned(IPAM, "{}");
        String own = ipam.getAttributes().get("PrivateDefaultScopeId");
        String properties = pool("\"ProvisionedCidrs\": [{\"Cidr\": \"10.0.0.0/8\"}]").replace(scope, own);
        StackResource pool = provisioned(POOL, properties);
        String id = pool.getPhysicalId();

        assertRefused("DependencyViolation", "The specified action is not valid for " + own + ". The scope is either "
                        + "default scope or there are one or more pools attached to the scope.",
                () -> provisioner.delete(ipam, REGION));
        String user = ipams.createIpamPool(REGION, own, REGION, id, "ipv4", null).getIpamPoolId();
        assertRefused("DependencyViolation", "The specified action is not valid for " + id
                        + ". There are one or more pools that use the pool as a source.",
                () -> provisioner.delete(pool, REGION));
        ipams.deleteIpamPool(REGION, user, false);
        ipams.allocateIpamPoolCidr(REGION, id, 24, null, null);
        assertRefused("NotStabilized", "The pool has allocations.", () -> provisioner.delete(pool, REGION));

        assertEquals(List.of("10.0.0.0/8"), cidrs(id));
    }

    /** A stack from before the types had a provisioner names nothing. */
    @ParameterizedTest
    @ValueSource(strings = {IPAM, POOL, POOL_CIDR, ALLOCATION})
    void aStubGetsAResourceThatARollbackTakesAway(String type) {
        String properties = switch (type) {
            case IPAM -> "{}";
            case POOL -> pool("\"ProvisionedCidrs\": [{\"Cidr\": \"10.0.0.0/8\"}]");
            default -> given(parent, "\"Cidr\": \"10.0.0.0/" + (POOL_CIDR.equals(type) ? 8 : 24) + "\"");
        };
        List<String> before = standing(type);
        StackResource stub = new StackResource();
        stub.setLogicalId("Made");
        stub.setResourceType(type);
        stub.setPhysicalId("Made-0123abcd");
        stub.getAttributes().put("Arn", "arn:aws:stub:::Made");

        StackResource updated = updated(stub, properties, properties);
        assertEquals(before.size() + 1, standing(type).size());
        provisioner.rollbackUpdate(updated);

        assertEquals(before, standing(type));
        assertEquals("Made-0123abcd", updated.getPhysicalId());
        provisioner.delete(updated, REGION);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            AWS::EC2::IPAM | {"DefaultResourceDiscoveryOrganizationalUnitExclusions": \
            [{"OrganizationsEntityPath": "o-1/r-1/ou-1/*"}]} | ValidationError | AWS::EC2::IPAM property \
            DefaultResourceDiscoveryOrganizationalUnitExclusions is not supported by Floci
            AWS::EC2::IPAMPool | {"IpamScopeId": "SCOPE"} | InvalidRequest | \
            Model validation failed (#: required key [AddressFamily] not found)
            AWS::EC2::IPAMPool | {"IpamScopeId": "SCOPE", "AddressFamily": "ipv4", "AwsService": "ec2"} | \
            ValidationError | AWS::EC2::IPAMPool property AwsService is not supported by Floci
            AWS::EC2::IPAMPool | {"IpamScopeId": "SCOPE", "AddressFamily": "ipv4", "AllocationMinNetmaskLength": 24, \
            "AllocationDefaultNetmaskLength": 20} | InvalidParameterValue | \
            The default netmask length cannot be smaller than the min.
            AWS::EC2::IPAMPoolCidr | {"Cidr": "10.1.0.0/16"} | InvalidRequest | \
            Model validation failed (#: required key [IpamPoolId] not found)
            AWS::EC2::IPAMPoolCidr | {"IpamPoolId": "ipam-pool-0"} | InvalidIpamPoolId.NotFound | \
            IPAM pool ipam-pool-0 does not exist.
            """)
    void aTemplateThatIsNotTakenMakesNothing(String type, String properties, String code, String message) {
        List<String> before = standing(type);

        assertRefused(code, message, () -> provisioned(type, properties.replace("SCOPE", scope)));

        assertEquals(before, standing(type));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            AWS::EC2::IPAM           | Arn                                   | "mine"
            AWS::EC2::IPAM           | DefaultResourceDiscoveryAssociationId | "mine"
            AWS::EC2::IPAM           | DefaultResourceDiscoveryId            | "mine"
            AWS::EC2::IPAM           | IpamId                                | "mine"
            AWS::EC2::IPAM           | PrivateDefaultScopeId                 | "mine"
            AWS::EC2::IPAM           | PublicDefaultScopeId                  | "mine"
            AWS::EC2::IPAM           | ResourceDiscoveryAssociationCount     | 1
            AWS::EC2::IPAM           | ScopeCount                            | 2
            AWS::EC2::IPAMPool       | Arn                                   | "mine"
            AWS::EC2::IPAMPool       | IpamArn                               | "mine"
            AWS::EC2::IPAMPool       | IpamPoolId                            | "mine"
            AWS::EC2::IPAMPool       | IpamScopeArn                          | "mine"
            AWS::EC2::IPAMPool       | IpamScopeType                         | "private"
            AWS::EC2::IPAMPool       | PoolDepth                             | 1
            AWS::EC2::IPAMPool       | State                                 | "create-complete"
            AWS::EC2::IPAMPool       | StateMessage                          | "mine"
            AWS::EC2::IPAMPoolCidr   | IpamPoolCidrId                        | "mine"
            AWS::EC2::IPAMPoolCidr   | State                                 | "provisioned"
            AWS::EC2::IPAMAllocation | IpamPoolAllocationId                  | "mine"
            """)
    void aTemplateThatSetsAReadOnlyPropertyMakesNothing(String type, String property, String value) {
        String properties = switch (type) {
            case IPAM -> "{}";
            case POOL -> pool("\"Description\": \"teams\"");
            default -> given(parent, "\"Cidr\": \"10.0.0.0/" + (POOL_CIDR.equals(type) ? 8 : 24) + "\"");
        };
        List<String> before = standing(type);

        ProvisionContexts.assertReadOnlyRefused(provisioner, type, properties, property, value);

        assertEquals(before, standing(type));
    }

    private String pool(String more) {
        return "{\"IpamScopeId\": \"" + scope + "\", \"AddressFamily\": \"ipv4\", " + more + ", " + TAGS + "}";
    }

    private String child(String description, String cidrs) {
        return pool("\"SourceIpamPoolId\": \"" + parent + "\", \"Description\": \"" + description
                + "\", \"ProvisionedCidrs\": [" + cidrs + "]");
    }

    private static String given(String pool, String more) {
        return "{\"IpamPoolId\": \"" + pool + "\", " + more + "}";
    }

    /** What an update of an IPAM or a pool writes besides the tags and the CIDRs. */
    private String settings(StackResource resource) {
        List<String> id = List.of(resource.getPhysicalId());
        List<?> settings;
        if (IPAM.equals(resource.getResourceType())) {
            Ipam ipam = ipams.describeIpams(REGION, id).getFirst();
            settings = Arrays.asList(ipam.getDescription(), ipam.getEnablePrivateGua(), ipam.getMeteredAccount(),
                    ipam.getTier(), ipam.getOperatingRegions());
        } else {
            IpamPool pool = ipams.describeIpamPools(REGION, id, List.of()).getFirst();
            settings = Arrays.asList(pool.getDescription(), pool.isAutoImport(), pool.getAllocationMinNetmaskLength(),
                    pool.getAllocationMaxNetmaskLength(), pool.getAllocationDefaultNetmaskLength(),
                    pool.getAllocationResourceTags().stream().collect(Collectors.toMap(Tag::getKey, Tag::getValue,
                            (one, other) -> one, TreeMap::new)));
        }
        return settings.stream().map(String::valueOf).collect(Collectors.joining("; "));
    }

    private List<String> cidrs(String pool) {
        return held(pool).stream().map(IpamPoolCidr::getCidr).toList();
    }

    private List<IpamPoolCidr> held(String pool) {
        return ipams.getIpamPoolCidrs(REGION, pool, List.of()).stream()
                .filter(cidr -> List.of("provisioned", "failed-deprovision").contains(cidr.getState())).toList();
    }

    private List<String> standing(String type) {
        return switch (type) {
            case IPAM -> ipams.describeIpams(REGION, List.of()).stream().map(Ipam::getIpamId).sorted().toList();
            case POOL -> ipams.describeIpamPools(REGION, List.of(), List.of()).stream()
                    .map(IpamPool::getIpamPoolId).sorted().toList();
            case POOL_CIDR -> held(parent).stream().map(cidr -> parent + "|" + cidr.getIpamPoolCidrId()).toList();
            default -> ipams.getIpamPoolAllocations(REGION, parent).stream().map(made -> String.join("|", parent,
                    made.getIpamPoolAllocationId(), made.getCidr())).toList();
        };
    }

    private Map<String, String> tags(StackResource resource) {
        return new TreeMap<>(Ec2Tags.current(ec2, REGION, resource.getPhysicalId()));
    }

    private StackResource provisioned(String type, String properties) {
        return ProvisionContexts.provisionCreate(provisioner, type, properties);
    }

    private StackResource updated(StackResource current, String before, String properties) {
        return ProvisionContexts.provisionUpdate(provisioner, current, before, properties);
    }
}
