package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.GroupIdentifier;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceNetworkInterface;
import io.floci.aws.services.ec2.model.InstanceOperator;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.NetworkInterfaceAssociation;
import io.floci.aws.services.ec2.model.NetworkInterfaceAttachment;
import io.floci.aws.services.ec2.model.Placement;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.VolumeAttachment;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What each DescribeInstances filter name reads from an instance. The names are those of the Filter.N list in the
 * <a href="https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_DescribeInstances.html">API reference</a>,
 * which the service keeps as one table; a name with a value is exercised against an instance that has one, and a name
 * without a value must match nothing, so that a filter narrows the result and never returns every instance.
 */
class Ec2InstanceFiltersTest {

    private static final String ACCOUNT = "123456789012";
    private static final String NO_SUCH_VALUE = "no-such-value";
    private static final Set<String> TAG_FILTER_NAMES = Set.of("tag-key", "tag-value");
    /** An instance shows one of these or the preference, never both, so each has its own test below. */
    private static final Set<String> CAPACITY_RESERVATION_TARGET_NAMES = Set.of(
            "capacity-reservation-specification.capacity-reservation-target.capacity-reservation-id",
            "capacity-reservation-specification.capacity-reservation-target"
                    + ".capacity-reservation-resource-group-arn");

    private final StubLookups lookups = new StubLookups();
    private final Instance instance = richInstance();

    /** One row for each name the filters answer: the value the instance built here has under it. */
    static Stream<Map.Entry<String, String>> valuesTheInstanceHas() {
        return valuesByName().entrySet().stream();
    }

    private static Map<String, String> valuesByName() {
        Map<String, String> values = new LinkedHashMap<>();

        values.put("architecture", "x86_64");
        values.put("client-token", "token-0001");
        values.put("dns-name", "ec2-203-0-113-9.compute-1.amazonaws.com");
        values.put("ebs-optimized", "true");
        values.put("ena-support", "false");
        values.put("hypervisor", "nitro");
        values.put("image-id", "ami-0123456789abcdef0");
        values.put("instance-id", "i-0abc123def4567890");
        values.put("instance-lifecycle", "spot");
        values.put("instance-state-code", "16");
        values.put("instance-state-name", "running");
        values.put("instance-type", "m5.large");
        values.put("ip-address", "203.0.113.9");
        values.put("ipv6-address", "2001:db8::1");
        values.put("kernel-id", "aki-0a1b2c3d");
        values.put("key-name", "deploy-key");
        values.put("launch-index", "3");
        values.put("launch-time", "2026-03-04T05:06:07.089Z");
        values.put("monitoring-state", "enabled");
        values.put("owner-id", ACCOUNT);
        values.put("platform", "windows");
        values.put("platform-details", "Windows");
        values.put("private-dns-name", "ip-10-0-1-5.ec2.internal");
        values.put("private-ip-address", "10.0.1.5");
        values.put("ramdisk-id", "ari-0a1b2c3d");
        values.put("reason", "User initiated (2026-03-04 05:06:07 GMT)");
        values.put("reservation-id", "r-0abc123def4567890");
        values.put("root-device-name", "/dev/sda1");
        values.put("root-device-type", "ebs");
        values.put("source-dest-check", "false");
        values.put("spot-instance-request-id", "sir-0123456789abcdef0");
        values.put("state-reason-code", "Client.UserInitiatedShutdown");
        values.put("state-reason-message", "Client.UserInitiatedShutdown: User initiated shutdown");
        values.put("subnet-id", "subnet-0123456789abcdef0");
        values.put("virtualization-type", "hvm");
        values.put("vpc-id", "vpc-0123456789abcdef0");
        values.put("instance.group-id", "sg-0123456789abcdef0");
        values.put("instance.group-name", "web");
        values.put("iam-instance-profile.arn", "arn:aws:iam::123456789012:instance-profile/web");
        values.put("iam-instance-profile.id", "AIPA0123456789EXAMPLE");
        values.put("operator.managed", "true");
        values.put("operator.principal", "eks.amazonaws.com");

        values.put("availability-zone", "us-east-1a");
        values.put("availability-zone-id", "use1-az1");
        values.put("host-id", "h-0123456789abcdef0");
        values.put("affinity", "host");
        values.put("placement-group-name", "cluster-a");
        values.put("placement-partition-number", "2");
        values.put("tenancy", "dedicated");

        values.put("enclave-options.enabled", "false");
        values.put("hibernation-options.configured", "false");
        values.put("maintenance-options.auto-recovery", "default");
        values.put("private-dns-name-options.hostname-type", "ip-name");
        values.put("private-dns-name-options.enable-resource-name-dns-a-record", "false");
        values.put("private-dns-name-options.enable-resource-name-dns-aaaa-record", "false");

        values.put("capacity-reservation-id", "cr-0123456789abcdef0");
        values.put("capacity-reservation-specification.capacity-reservation-preference", "open");

        values.put("metadata-options.http-endpoint", "enabled");
        values.put("metadata-options.http-protocol-ipv6", "enabled");
        values.put("metadata-options.http-put-response-hop-limit", "2");
        values.put("metadata-options.http-tokens", "required");
        values.put("metadata-options.instance-metadata-tags", "enabled");
        values.put("metadata-options.state", "pending");

        values.put("block-device-mapping.attach-time", "2026-03-04T05:06:08.250Z");
        values.put("block-device-mapping.delete-on-termination", "true");
        values.put("block-device-mapping.device-name", "/dev/sdf");
        values.put("block-device-mapping.status", "attached");
        values.put("block-device-mapping.volume-id", "vol-0123456789abcdef0");

        values.put("network-interface.addresses.primary", "true");
        values.put("network-interface.addresses.private-dns-name", "ip-10-0-1-5.ec2.internal");
        values.put("network-interface.addresses.private-ip-address", "10.0.1.5");
        values.put("network-interface.attachment.attach-time", "2026-03-04T05:06:07.100Z");
        values.put("network-interface.attachment.attachment-id", "eni-attach-0123456789abcdef0");
        values.put("network-interface.attachment.delete-on-termination", "false");
        values.put("network-interface.attachment.device-index", "0");
        values.put("network-interface.attachment.instance-id", "i-0abc123def4567890");
        values.put("network-interface.attachment.instance-owner-id", ACCOUNT);
        values.put("network-interface.attachment.status", "attached");
        values.put("network-interface.availability-zone", "us-east-1a");
        values.put("network-interface.deny-all-igw-traffic", "false");
        values.put("network-interface.description", "primary interface");
        values.put("network-interface.group-id", "sg-0fedcba9876543210");
        values.put("network-interface.group-name", "interface-group");
        values.put("network-interface.ipv4-prefixes.ipv4-prefix", "10.0.2.0/28");
        values.put("network-interface.ipv6-address", "2001:db8::2");
        values.put("network-interface.ipv6-addresses.ipv6-address", "2001:db8::2");
        values.put("network-interface.ipv6-addresses.is-primary-ipv6", "true");
        values.put("network-interface.ipv6-native", "false");
        values.put("network-interface.ipv6-prefixes.ipv6-prefix", "2001:db8:0:0:3::/80");
        values.put("network-interface.mac-address", "0a:1b:2c:3d:4e:5f");
        values.put("network-interface.network-interface-id", "eni-0123456789abcdef0");
        values.put("network-interface.operator.managed", "false");
        values.put("network-interface.owner-id", ACCOUNT);
        values.put("network-interface.private-dns-name", "ip-10-0-1-5.ec2.internal");
        values.put("network-interface.private-ip-address", "10.0.1.5");
        values.put("network-interface.public-dns-name", "ec2-203-0-113-9.compute-1.amazonaws.com");
        values.put("network-interface.requester-id", "amazon-elb");
        values.put("network-interface.requester-managed", "true");
        values.put("network-interface.source-dest-check", "false");
        values.put("network-interface.status", "in-use");
        values.put("network-interface.subnet-id", "subnet-0123456789abcdef0");
        values.put("network-interface.tag-key", "Role");
        values.put("network-interface.tag-value", "web");
        values.put("network-interface.vpc-id", "vpc-0123456789abcdef0");

        for (String prefix : List.of("network-interface.association.", "network-interface.addresses.association.")) {
            values.put(prefix + "allocation-id", "eipalloc-0123456789abcdef0");
            values.put(prefix + "association-id", "eipassoc-0123456789abcdef0");
            values.put(prefix + "ip-owner-id", ACCOUNT);
            values.put(prefix + "public-dns-name", "ec2-203-0-113-9.compute-1.amazonaws.com");
            values.put(prefix + "public-ip", "203.0.113.9");
        }
        return values;
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("valuesTheInstanceHas")
    void filterMatchesTheValueTheInstanceHasAndNoOther(Map.Entry<String, String> row) {
        String name = row.getKey();
        String value = row.getValue();

        assertTrue(matches(name, value), "the value itself");
        assertTrue(matches(name, NO_SUCH_VALUE, value), "one of several values");
        assertTrue(matches(name, value.substring(0, 1) + "*"), "a wildcard for the rest");
        assertFalse(matches(name, NO_SUCH_VALUE), "a value the instance does not have");
        assertFalse(matches(name, value + "-extra"), "the whole value, not a prefix of it");
    }

    @Test
    void everyAcceptedNameIsAnsweredByAValueTheTagMatcherOrNone() {
        Set<String> withValues = Ec2InstanceFilters.namesWithValues();
        Set<String> withoutValues = Ec2InstanceFilters.NAMES_WITHOUT_VALUES;

        Set<String> covered = new HashSet<>(valuesByName().keySet());
        covered.addAll(CAPACITY_RESERVATION_TARGET_NAMES);

        assertEquals(covered, withValues, "a case for every name with a value, and no other");
        assertTrue(Collections.disjoint(withValues, withoutValues));
        assertTrue(Collections.disjoint(withValues, TAG_FILTER_NAMES));
        assertTrue(Collections.disjoint(withoutValues, TAG_FILTER_NAMES));
        Set<String> accounted = new HashSet<>(withValues);
        accounted.addAll(withoutValues);
        accounted.addAll(TAG_FILTER_NAMES);
        assertEquals(Ec2Service.DESCRIBE_INSTANCES_FILTER_NAMES, accounted);
    }

    @Test
    void aNameWithoutAValueMatchesNothingWhateverItIsGiven() {
        for (String name : Ec2InstanceFilters.NAMES_WITHOUT_VALUES) {
            assertFalse(matches(name, "*"), name);
            assertFalse(matches(name, ""), name);
            assertFalse(matches(name, NO_SUCH_VALUE), name);
        }
    }

    @Test
    void aNameTheTableDoesNotListMatchesNothing() {
        assertFalse(matches("floci-test-unknown-instance-filter", "*"));
        assertFalse(matches("tag-key", "*"), "the tag matcher answers the tag filters, not this one");
    }

    @Test
    void everyNameWithAValueMatchesNothingForAnInstanceThatHasNoneOfThem() {
        Instance bare = new Instance();
        bare.setInstanceId("i-0bare");
        NoLookups none = new NoLookups();
        for (String name : Ec2InstanceFilters.namesWithValues()) {
            assertFalse(Ec2InstanceFilters.matches(bare, none, name, List.of(NO_SUCH_VALUE)), name);
        }
    }

    @Test
    void anInstanceThatLacksAFieldMatchesNothingForIt() {
        Instance bare = new Instance();
        bare.setInstanceId("i-0bare");
        NoLookups none = new NoLookups();

        for (String name : List.of("key-name", "iam-instance-profile.arn", "iam-instance-profile.id", "dns-name",
                "ip-address", "launch-time", "instance-state-name", "instance-state-code", "availability-zone",
                "tenancy", "operator.principal", "state-reason-code", "capacity-reservation-id",
                "block-device-mapping.volume-id", "network-interface.network-interface-id",
                "network-interface.association.public-ip", "network-interface.tag-key", "instance.group-id")) {
            assertFalse(Ec2InstanceFilters.matches(bare, none, name, List.of("*")), name);
        }
    }

    @Test
    void aFilterWithoutValuesMatchesNothing() {
        assertFalse(matches("instance-type"));
        assertFalse(Ec2InstanceFilters.matches(instance, lookups, "instance-type", null));
    }

    @Test
    void aNameWithSeveralValuesMatchesWhenAnyOfThemDoes() {
        instance.setSecurityGroups(List.of(new GroupIdentifier("sg-1", "web"), new GroupIdentifier("sg-2", "db")));

        assertTrue(matches("instance.group-id", "sg-1"));
        assertTrue(matches("instance.group-id", "sg-2"));
        assertTrue(matches("instance.group-name", "db"));
        assertFalse(matches("instance.group-id", "sg-3"));
    }

    @Test
    void interfaceNamesAreReadFromEveryInterfaceOfTheInstance() {
        lookups.standalone = null;
        InstanceNetworkInterface second = new InstanceNetworkInterface();
        second.setNetworkInterfaceId("eni-0second");
        second.setPrivateIpAddress("10.0.9.9");
        second.setDeviceIndex(1);
        second.setIpv6Addresses(List.of("2001:db8:1::1"));
        second.setGroups(List.of(new GroupIdentifier("sg-second", "second-group")));
        second.setDeleteOnTermination(true);
        instance.getNetworkInterfaces().add(second);

        assertTrue(matches("network-interface.network-interface-id", "eni-0second"));
        assertTrue(matches("network-interface.network-interface-id", "eni-0123456789abcdef0"));
        assertTrue(matches("network-interface.private-ip-address", "10.0.9.9"));
        assertTrue(matches("network-interface.group-id", "sg-second"));
        assertTrue(matches("network-interface.ipv6-address", "2001:db8:1::1"));
        assertTrue(matches("network-interface.ipv6-address", "2001:db8::1"));
        assertTrue(matches("network-interface.attachment.device-index", "1"));
        assertTrue(matches("network-interface.attachment.delete-on-termination", "true"));
        assertFalse(matches("network-interface.network-interface-id", "eni-0third"));
    }

    @Test
    void theInstanceIpv6AddressIsTheFirstOneOnThePrimaryInterface() {
        assertTrue(matches("ipv6-address", "2001:db8::1"));
        assertFalse(matches("ipv6-address", "2001:db8::2"));
        assertTrue(matches("network-interface.ipv6-address", "2001:db8::2"));

        InstanceNetworkInterface second = new InstanceNetworkInterface();
        second.setDeviceIndex(1);
        second.setIpv6Addresses(List.of("2001:db8:1::1"));
        instance.getNetworkInterfaces().add(second);

        assertFalse(matches("ipv6-address", "2001:db8:1::1"));
    }

    @Test
    void wildcardsStandForAnyRunAndForOneCharacter() {
        assertTrue(matches("instance-type", "m5.*"));
        assertTrue(matches("instance-type", "m?.large"));
        assertTrue(matches("instance-type", "*large"));
        assertFalse(matches("instance-type", "m?large"));
        assertFalse(matches("instance-type", "c5.*"));
    }

    @Test
    void launchTimeIsMatchedAsTheResponseWritesIt() {
        assertTrue(matches("launch-time", "2026-03-04T05:06:07.089Z"));
        assertTrue(matches("launch-time", "2026-03-04T05:*"));
        assertFalse(matches("launch-time", "2026-03-04T06:*"));
        assertFalse(matches("launch-time", "2026-03-04T05:06:07Z"));
    }

    @Test
    void platformIsWindowsOnlyForAWindowsImage() {
        lookups.platformDetails = "Linux/UNIX";

        assertFalse(matches("platform", "windows"));
        assertFalse(matches("platform", "*"));
        assertTrue(matches("platform-details", "Linux/UNIX"));
        assertFalse(matches("platform-details", "Windows"));
    }

    @Test
    void instanceLifecycleIsSpotOnlyForASpotInstance() {
        instance.setSpot(false);
        lookups.spotInstanceRequestId = null;

        assertFalse(matches("instance-lifecycle", "spot"));
        assertFalse(matches("instance-lifecycle", "*"));
        assertFalse(matches("instance-lifecycle", "scheduled"));
    }

    @Test
    void anInstanceASpotRequestLaunchedIsSpotWhateverItsFlag() {
        instance.setSpot(false);

        assertTrue(matches("instance-lifecycle", "spot"));
        assertTrue(matches("spot-instance-request-id", "sir-0123456789abcdef0"));
    }

    @Test
    void anInstanceNoSpotRequestLaunchedHasNoSpotRequestId() {
        lookups.spotInstanceRequestId = null;

        assertFalse(matches("spot-instance-request-id", "*"));
        assertFalse(matches("spot-instance-request-id", ""));
        assertTrue(matches("instance-lifecycle", "spot"), "the instance's own flag still makes it spot");
    }

    @Test
    void anInstanceOfNoOperatorIsNotManaged() {
        instance.setOperator(null);

        assertTrue(matches("operator.managed", "false"));
        assertFalse(matches("operator.managed", "true"));
        assertFalse(matches("operator.principal", "*"));
    }

    @Test
    void anInterfaceIsNotIpv6OnlyOperatorManagedOrBarredFromTheInternetGateway() {
        for (String name : List.of("network-interface.deny-all-igw-traffic", "network-interface.ipv6-native",
                "network-interface.operator.managed")) {
            assertTrue(matches(name, "false"), name);
            assertFalse(matches(name, "true"), name);
        }

        Instance bare = new Instance();
        bare.setInstanceId("i-0bare");
        assertFalse(Ec2InstanceFilters.matches(bare, new NoLookups(), "network-interface.ipv6-native",
                List.of("false")), "an instance without an interface has none to be false");
    }

    @Test
    void aCapacityReservationTargetIsShownInPlaceOfThePreference() {
        instance.setCapacityReservationTarget("cr-0target");

        assertFalse(matches("capacity-reservation-specification.capacity-reservation-preference", "*"));
        String targetId = "capacity-reservation-specification.capacity-reservation-target.capacity-reservation-id";
        assertTrue(matches(targetId, "cr-0target"));
        assertTrue(matches(targetId, "cr-0t*"));
        assertFalse(matches(targetId, NO_SUCH_VALUE));
        assertFalse(matches(
                "capacity-reservation-specification.capacity-reservation-target"
                        + ".capacity-reservation-resource-group-arn",
                "*"));
    }

    @Test
    void aCapacityReservationGroupIsShownInPlaceOfThePreference() {
        instance.setCapacityReservationGroupArn("arn:aws:resource-groups:us-east-1:123456789012:group/reserved");

        assertFalse(matches("capacity-reservation-specification.capacity-reservation-preference", "*"));
        String groupArn = "capacity-reservation-specification.capacity-reservation-target"
                + ".capacity-reservation-resource-group-arn";
        assertTrue(matches(groupArn, "arn:aws:resource-groups:*:group/reserved"));
        assertFalse(matches(groupArn, NO_SUCH_VALUE));
        assertFalse(matches(
                "capacity-reservation-specification.capacity-reservation-target.capacity-reservation-id", "*"));
    }

    @Test
    void metadataOptionsAreAwsLaunchDefaultsWhenTheInstanceStoresNone() {
        instance.setMetadataOptions(null);

        assertTrue(matches("metadata-options.http-tokens", "optional"));
        assertTrue(matches("metadata-options.http-endpoint", "enabled"));
        assertTrue(matches("metadata-options.http-protocol-ipv6", "disabled"));
        assertTrue(matches("metadata-options.http-put-response-hop-limit", "1"));
        assertTrue(matches("metadata-options.instance-metadata-tags", "disabled"));
        assertTrue(matches("metadata-options.state", "applied"));
        assertFalse(matches("metadata-options.http-tokens", "required"));
    }

    @Test
    void anInterfaceWithoutAStandaloneRecordReportsItsOwnFlagsAndTheInstanceZone() {
        lookups.standalone = null;

        assertTrue(matches("network-interface.attachment.delete-on-termination", "true"));
        assertFalse(matches("network-interface.attachment.delete-on-termination", "false"));
        assertTrue(matches("network-interface.availability-zone", "us-east-1a"));
        assertTrue(matches("network-interface.requester-managed", "false"));
        assertFalse(matches("network-interface.requester-managed", "true"));
        assertFalse(matches("network-interface.requester-id", "*"));
        assertFalse(matches("network-interface.tag-key", "*"));
    }

    @Test
    void theStandaloneRecordSetsTheZoneAndTheDeleteOnTerminationFlagOfAnInterface() {
        lookups.standalone.setAvailabilityZone("us-east-1b");
        lookups.standalone.getAttachment().setDeleteOnTermination(true);

        assertTrue(matches("network-interface.availability-zone", "us-east-1b"));
        assertFalse(matches("network-interface.availability-zone", "us-east-1a"));
        assertTrue(matches("network-interface.attachment.delete-on-termination", "true"));
        assertFalse(matches("network-interface.attachment.delete-on-termination", "false"));
    }

    @Test
    void anInterfaceWithoutAPublicAddressHasNoAssociation() {
        lookups.association = null;

        assertFalse(matches("network-interface.association.public-ip", "*"));
        assertFalse(matches("network-interface.addresses.association.allocation-id", "*"));
        assertFalse(matches("network-interface.public-dns-name", "*"));
    }

    @Test
    void anInstanceWithNoReservationIsListedUnderOneNamedAfterItself() {
        instance.setReservationId(null);

        assertTrue(matches("reservation-id", "r-0abc123def4567890"));
    }

    private boolean matches(String name, String... patterns) {
        return Ec2InstanceFilters.matches(instance, lookups, name, List.of(patterns));
    }

    private static Instance richInstance() {
        Instance instance = new Instance();
        instance.setInstanceId("i-0abc123def4567890");
        instance.setReservationId("r-0abc123def4567890");
        instance.setOwnerId(ACCOUNT);
        instance.setImageId("ami-0123456789abcdef0");
        instance.setState(InstanceState.running());
        instance.setStateTransitionReason("User initiated (2026-03-04 05:06:07 GMT)");
        instance.setStateReasonCode("Client.UserInitiatedShutdown");
        instance.setStateReasonMessage("Client.UserInitiatedShutdown: User initiated shutdown");
        instance.setInstanceType("m5.large");
        instance.setSpot(true);
        instance.setArchitecture("x86_64");
        instance.setHypervisor("nitro");
        instance.setVirtualizationType("hvm");
        instance.setRootDeviceName("/dev/sda1");
        instance.setRootDeviceType("ebs");
        instance.setClientToken("token-0001");
        instance.setKeyName("deploy-key");
        instance.setKernelId("aki-0a1b2c3d");
        instance.setRamdiskId("ari-0a1b2c3d");
        instance.setAmiLaunchIndex(3);
        instance.setLaunchTime(Instant.parse("2026-03-04T05:06:07.089Z"));
        instance.setMonitoring("enabled");
        instance.setEbsOptimized(true);
        instance.setEnaSupport(false);
        instance.setSourceDestCheck(false);
        instance.setSubnetId("subnet-0123456789abcdef0");
        instance.setVpcId("vpc-0123456789abcdef0");
        instance.setPrivateIpAddress("10.0.1.5");
        instance.setPrivateDnsName("ip-10-0-1-5.ec2.internal");
        instance.setPublicIpAddress("203.0.113.9");
        instance.setPublicDnsName("ec2-203-0-113-9.compute-1.amazonaws.com");
        instance.setIamInstanceProfileArn("arn:aws:iam::123456789012:instance-profile/web");
        instance.setIamInstanceProfileId("AIPA0123456789EXAMPLE");
        instance.setOperator(new InstanceOperator(true, "eks.amazonaws.com", false));
        instance.setSecurityGroups(List.of(new GroupIdentifier("sg-0123456789abcdef0", "web")));
        instance.setRegion("us-east-1");

        Placement placement = new Placement("us-east-1a");
        placement.setAvailabilityZoneId("use1-az1");
        placement.setTenancy("dedicated");
        placement.setGroupName("cluster-a");
        placement.setPartitionNumber(2);
        placement.setAffinity("host");
        placement.setHostId("h-0123456789abcdef0");
        instance.setPlacement(placement);

        LaunchTemplateData.MetadataOptions options = new LaunchTemplateData.MetadataOptions();
        options.setState("pending");
        options.setHttpTokens("required");
        options.setHttpPutResponseHopLimit(2);
        options.setHttpEndpoint("enabled");
        options.setHttpProtocolIpv6("enabled");
        options.setInstanceMetadataTags("enabled");
        instance.setMetadataOptions(options);

        InstanceNetworkInterface primary = new InstanceNetworkInterface();
        primary.setNetworkInterfaceId("eni-0123456789abcdef0");
        primary.setSubnetId("subnet-0123456789abcdef0");
        primary.setVpcId("vpc-0123456789abcdef0");
        primary.setDescription("primary interface");
        primary.setOwnerId(ACCOUNT);
        primary.setStatus("in-use");
        primary.setMacAddress("0a:1b:2c:3d:4e:5f");
        primary.setPrivateIpAddress("10.0.1.5");
        primary.setPrivateDnsName("ip-10-0-1-5.ec2.internal");
        primary.setSourceDestCheck(false);
        primary.setGroups(List.of(new GroupIdentifier("sg-0fedcba9876543210", "interface-group")));
        primary.setAttachmentId("eni-attach-0123456789abcdef0");
        primary.setDeviceIndex(0);
        primary.setAttachTime("2026-03-04T05:06:07.100Z");
        primary.setDeleteOnTermination(true);
        primary.setIpv6Addresses(List.of("2001:db8::1", "2001:db8::2"));
        primary.setIpv4Prefixes(List.of("10.0.2.0/28"));
        primary.setIpv6Prefixes(List.of("2001:db8:0:0:3::/80"));
        primary.setPrimaryIpv6(true);
        instance.setNetworkInterfaces(new ArrayList<>(List.of(primary)));
        return instance;
    }

    /** What the service resolves for one request, here fixed to what the instance built above has. */
    private static final class StubLookups implements Ec2InstanceFilters.Lookups {
        @Override
        public String attachmentStatus(InstanceNetworkInterface eni) {
            return "attached";
        }


        private String platformDetails = "Windows";
        private String spotInstanceRequestId = "sir-0123456789abcdef0";
        private NetworkInterfaceAssociation association = sampleAssociation();
        private NetworkInterface standalone = sampleStandaloneRecord();

        @Override
        public String accountId() {
            return ACCOUNT;
        }

        @Override
        public String platformDetails(Instance instance) {
            return platformDetails;
        }

        @Override
        public String capacityReservationId(Instance instance) {
            return "cr-0123456789abcdef0";
        }

        @Override
        public List<VolumeAttachment> volumeAttachments(Instance instance) {
            VolumeAttachment attachment = new VolumeAttachment();
            attachment.setVolumeId("vol-0123456789abcdef0");
            attachment.setDevice("/dev/sdf");
            attachment.setState("attached");
            attachment.setDeleteOnTermination(true);
            attachment.setAttachTime(Instant.parse("2026-03-04T05:06:08.250Z"));
            return List.of(attachment);
        }

        @Override
        public NetworkInterfaceAssociation association(Instance instance, InstanceNetworkInterface eni) {
            return association;
        }

        @Override
        public NetworkInterface interfaceRecord(Instance instance, InstanceNetworkInterface eni) {
            return standalone;
        }

        @Override
        public String spotInstanceRequestId(Instance instance) {
            return spotInstanceRequestId;
        }

        private static NetworkInterfaceAssociation sampleAssociation() {
            NetworkInterfaceAssociation association = new NetworkInterfaceAssociation();
            association.setPublicIp("203.0.113.9");
            association.setAllocationId("eipalloc-0123456789abcdef0");
            association.setAssociationId("eipassoc-0123456789abcdef0");
            association.setIpOwnerId(ACCOUNT);
            return association;
        }

        private static NetworkInterface sampleStandaloneRecord() {
            NetworkInterfaceAttachment attachment = new NetworkInterfaceAttachment();
            attachment.setDeleteOnTermination(false);
            NetworkInterface standalone = new NetworkInterface();
            standalone.setAvailabilityZone("us-east-1a");
            standalone.setRequesterManaged(true);
            standalone.setRequesterId("amazon-elb");
            standalone.setAttachment(attachment);
            standalone.setTagSet(List.of(new Tag("Role", "web")));
            return standalone;
        }
    }

    /** Lookups for an instance the service knows nothing more about. */
    private static final class NoLookups implements Ec2InstanceFilters.Lookups {
        @Override
        public String attachmentStatus(InstanceNetworkInterface eni) {
            return "attached";
        }


        @Override
        public String accountId() {
            return null;
        }

        @Override
        public String platformDetails(Instance instance) {
            return null;
        }

        @Override
        public String capacityReservationId(Instance instance) {
            return null;
        }

        @Override
        public List<VolumeAttachment> volumeAttachments(Instance instance) {
            return List.of();
        }

        @Override
        public NetworkInterfaceAssociation association(Instance instance, InstanceNetworkInterface eni) {
            return null;
        }

        @Override
        public NetworkInterface interfaceRecord(Instance instance, InstanceNetworkInterface eni) {
            return null;
        }

        @Override
        public String spotInstanceRequestId(Instance instance) {
            return null;
        }
    }
}
