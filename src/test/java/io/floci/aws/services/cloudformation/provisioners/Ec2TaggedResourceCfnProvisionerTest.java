package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2CustomerGatewayService;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.CapacityReservation;
import io.floci.aws.services.ec2.model.CustomerGateway;
import io.floci.aws.services.ec2.model.Host;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.testing.Ec2ServiceFixtures;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static io.floci.aws.testing.AwsRefusals.assertRefused;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

/** Customer gateways, Dedicated Hosts and Capacity Reservations of a stack over the real EC2 services. */
class Ec2TaggedResourceCfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final String GATEWAY = "AWS::EC2::CustomerGateway";
    private static final String HOST = "AWS::EC2::Host";
    private static final String RESERVATION = "AWS::EC2::CapacityReservation";
    private static final String TAGS = "\"Tags\": [{\"Key\": \"team\", \"Value\": \"a\"}]";
    private static final String OTHER_TAGS = "\"Tags\": [{\"Key\": \"stage\", \"Value\": \"b\"}]";
    /** Each with one property that replaces the resource, whose value is "one". */
    private static final Map<String, String> PROPERTIES = Map.of(
            GATEWAY, "{\"Type\": \"ipsec.1\", \"IpAddress\": \"198.51.100.7\", \"BgpAsn\": \"65010\", "
                    + "\"DeviceName\": \"one\", " + TAGS + "}",
            HOST, "{\"AvailabilityZone\": \"us-east-1a\", \"InstanceFamily\": \"m5\", \"AssetId\": \"one\", "
                    + "\"AutoPlacement\": \"on\", " + TAGS + "}",
            RESERVATION, "{\"AvailabilityZone\": \"us-east-1a\", \"InstanceType\": \"t3.micro\", "
                    + "\"InstancePlatform\": \"Linux/UNIX\", \"InstanceCount\": \"2\", \"PlacementGroupArn\": \"one\", "
                    + "\"TagSpecifications\": [{\"ResourceType\": \"capacity-reservation\", " + TAGS + "}]}");

    private final Ec2Service ec2 = spy(Ec2ServiceFixtures.mockModeService());
    private final Ec2CustomerGatewayService gateways =
            new Ec2CustomerGatewayService(new InMemoryStorageFactory(Ec2ServiceFixtures.ACCOUNT), ec2);
    private final Ec2TaggedResourceCfnProvisioner provisioner = new Ec2TaggedResourceCfnProvisioner(ec2, gateways);

    @Test
    void aCustomerGatewayHasWhatTheTemplateSays() {
        StackResource made = provisioned(GATEWAY, PROPERTIES.get(GATEWAY));

        String id = made.getPhysicalId();
        assertEquals(Map.of("CustomerGatewayId", id), attributes(made));
        assertEquals(new CustomerGateway(id, "available", "ipsec.1", "198.51.100.7", 65010, null, null, "one"),
                gateway(id));
        assertEquals(Map.of("team", "a"), tags(made));

        provisioner.delete(made, REGION);
        provisioner.delete(made, REGION);
        assertEquals("deleted", gateway(id).state());
    }

    /** The ASNs that take more than 31 bits, as a template's number or text. */
    @ParameterizedTest
    @ValueSource(strings = {"4200000001", "\"4200000001\""})
    void aCustomerGatewayTakesAnExtendedAsn(String asn) {
        StackResource made = provisioned(GATEWAY, """
                {"Type": "ipsec.1", "IpAddress": "198.51.100.7", "BgpAsnExtended": %s,
                 "CertificateArn": "arn:aws:acm:us-east-1:000000000000:certificate/one"}""".formatted(asn));

        String id = made.getPhysicalId();
        assertEquals(new CustomerGateway(id, "available", "ipsec.1", "198.51.100.7", null, 4200000001L,
                "arn:aws:acm:us-east-1:000000000000:certificate/one", null), gateway(id));
    }

    @Test
    void aHostHasWhatTheTemplateSays() {
        StackResource made = provisioned(HOST, """
                {"AvailabilityZone": "us-east-1b", "InstanceType": "m5.large", "HostRecovery": "on",
                 "HostMaintenance": "off", "OutpostArn": "arn:aws:outposts:us-east-1:000000000000:outpost/op-1",
                 "AssetId": "one", %s}""".formatted(TAGS));

        String id = made.getPhysicalId();
        assertEquals(Map.of("HostId", id), attributes(made));
        Host host = host(id);
        assertEquals(Arrays.asList("us-east-1b", "m5.large", null, "off", "on", "off",
                        "arn:aws:outposts:us-east-1:000000000000:outpost/op-1", "one", "available"),
                Arrays.asList(host.getAvailabilityZone(), host.getInstanceType(), host.getInstanceFamily(),
                        host.getAutoPlacement(), host.getHostRecovery(), host.getHostMaintenance(),
                        host.getOutpostArn(), host.getAssetId(), host.getState()));
        assertEquals(Map.of("team", "a"), tags(made));

        provisioner.delete(made, REGION);
        provisioner.delete(made, REGION);
        assertEquals("released", host(id).getState());
    }

    @Test
    void aReservationHasWhatTheTemplateSays() {
        StackResource made = provisioned(RESERVATION, """
                {"AvailabilityZone": "us-east-1a", "InstanceType": "t3.micro", "InstancePlatform": "Linux/UNIX",
                 "InstanceCount": 2, "Tenancy": "dedicated", "EbsOptimized": true, "EphemeralStorage": "true",
                 "EndDateType": "limited", "EndDate": "2040-01-01T00:00:00Z", "InstanceMatchCriteria": "targeted",
                 "TagSpecifications": [{"ResourceType": "capacity-reservation", %s},
                   {"ResourceType": "instance", %s}]}""".formatted(TAGS, OTHER_TAGS));

        String id = made.getPhysicalId();
        CapacityReservation held = reservation(id);
        assertEquals(List.of("t3.micro", "Linux/UNIX", true, true, "limited", "2040-01-01T00:00:00Z", "targeted"),
                List.of(held.getInstanceType(), held.getInstancePlatform(), held.isEbsOptimized(),
                        held.isEphemeralStorage(), held.getEndDateType(), held.getEndDate().toString(),
                        held.getInstanceMatchCriteria()));
        Map<String, String> expected = new TreeMap<>(Map.of("Id", id, "CapacityReservationArn",
                "arn:aws:ec2:us-east-1:" + Ec2ServiceFixtures.ACCOUNT + ":capacity-reservation/" + id,
                "OwnerId", Ec2ServiceFixtures.ACCOUNT, "AvailabilityZone", "us-east-1a", "InstanceType", "t3.micro",
                "Tenancy", "dedicated", "ReservationType", "default", "State", "active"));
        expected.putAll(Map.of("TotalInstanceCount", "2", "AvailableInstanceCount", "2",
                "StartDate", held.getStartDate().toString(), "CreateDate", held.getCreateDate().toString()));
        assertEquals(expected, attributes(made));
        assertEquals(Map.of("team", "a"), tags(made));

        provisioner.delete(made, REGION);
        provisioner.delete(made, REGION);
        assertEquals("cancelled", reservation(id).getState());
    }

    /** What the template leaves keeps what somebody else gave it, and what it drops goes back to the default. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            AWS::EC2::Host | "AutoPlacement": "on", | | on, on, on | off, on, on
            AWS::EC2::Host | "AutoPlacement": "on", | "HostMaintenance": "off", | on, on, on | off, on, off
            AWS::EC2::CapacityReservation | "InstanceCount": "2", | "InstanceCount": 3, "InstanceMatchCriteria": \
            "targeted", | 2, open, unlimited, null | 3, targeted, unlimited, null
            AWS::EC2::CapacityReservation | "InstanceCount": "2", | "InstanceCount": 1, "EndDateType": "limited", \
            "EndDate": "2040-01-01T00:00:00Z", | 2, open, unlimited, null | 1, open, limited, 2040-01-01T00:00:00Z
            """)
    void settingsAreWrittenInPlaceAndARollbackPutsThemBack(String type, String setting, String changed, String before,
                                                           String after) {
        StackResource made = provisioned(type, PROPERTIES.get(type));
        if (HOST.equals(type)) {
            ec2.modifyHost(REGION, made.getPhysicalId(), null, "on", null, null, null);
        }
        String properties = PROPERTIES.get(type).replace(setting, changed == null ? "" : changed);

        StackResource updated = updated(made, PROPERTIES.get(type), properties);
        assertEquals(made.getPhysicalId(), updated.getPhysicalId());
        assertEquals(after, settings(updated));

        provisioner.rollbackUpdate(updated);
        assertEquals(before, settings(updated));
        assertEquals(made.getAttributes(), updated.getAttributes());

        StackResource committed = updated(made, PROPERTIES.get(type), properties);
        provisioner.completeUpdate(committed);
        assertEquals(HOST.equals(type) ? "on, on, on" : before,
                settings(updated(committed, properties, PROPERTIES.get(type))));
    }

    @ParameterizedTest
    @ValueSource(strings = {GATEWAY, HOST, RESERVATION})
    void otherTagsStayOnTheResourceAndARollbackPutsTheStacksOwnBack(String type) {
        StackResource made = provisioned(type, PROPERTIES.get(type));
        ec2.createTags(REGION, List.of(made.getPhysicalId()), List.of(new Tag("hand", "made")));

        StackResource updated = updated(made, PROPERTIES.get(type), PROPERTIES.get(type).replace(TAGS, OTHER_TAGS));
        assertEquals(made.getPhysicalId(), updated.getPhysicalId());
        assertEquals(Map.of("stage", "b", "hand", "made"), tags(updated));

        provisioner.rollbackUpdate(updated);
        assertEquals(Map.of("team", "a", "hand", "made"), tags(updated));
        assertEquals(made.getAttributes(), updated.getAttributes());
    }

    @ParameterizedTest
    @ValueSource(strings = {GATEWAY, HOST, RESERVATION})
    void anUpdateWhoseTagsFailPutsEverythingBack(String type) {
        StackResource made = provisioned(type, PROPERTIES.get(type));
        String before = settings(made);
        doThrow(new AwsException("RequestLimitExceeded", "later", 503)).doCallRealMethod()
                .when(ec2).createTags(any(), any(), any());

        assertEquals("CREATE_FAILED", updated(made, PROPERTIES.get(type), PROPERTIES.get(type)
                .replace(TAGS, OTHER_TAGS).replace("\"on\"", "\"off\"").replace("\"2\"", "3")).getStatus());

        assertEquals(before, settings(made));
        assertEquals(Map.of("team", "a"), tags(made));
    }

    @Test
    void aHostThatCannotBeTaggedIsReleased() {
        doThrow(new AwsException("RequestLimitExceeded", "later", 503)).when(ec2).createTags(any(), any(), any());

        assertRefused("RequestLimitExceeded", 503, "later", () -> provisioned(HOST, PROPERTIES.get(HOST)));

        assertEquals(List.of("released"), ec2.describeHosts(REGION, List.of(), Map.of()).stream()
                .map(Host::getState).toList());
    }

    @ParameterizedTest
    @ValueSource(strings = {GATEWAY, HOST, RESERVATION})
    void anyOtherChangeReplacesTheResource(String type) {
        StackResource made = provisioned(type, PROPERTIES.get(type));
        String changed = PROPERTIES.get(type).replace("\"one\"", "\"two\"");

        StackResource rolledBack = updated(made, PROPERTIES.get(type), changed);
        assertNotEquals(made.getPhysicalId(), rolledBack.getPhysicalId());
        assertEquals(2, standing(type).size());
        provisioner.rollbackUpdate(rolledBack);
        assertEquals(List.of(made.getPhysicalId()), standing(type));

        StackResource committed = updated(made, PROPERTIES.get(type), changed);
        provisioner.completeUpdate(committed);
        assertEquals(List.of(committed.getPhysicalId()), standing(type));
        assertEquals(Map.of("team", "a"), tags(committed));
    }

    /** EC2 would answer with the gateway that somebody else made, and the stack would delete it one day. */
    @Test
    void aGatewayThatStandsAlreadyIsNotTheStacks() {
        String standing = provisioned(GATEWAY, PROPERTIES.get(GATEWAY)).getPhysicalId();

        assertRefused("AlreadyExists",
                "Resource of type 'AWS::EC2::CustomerGateway' with identifier '" + standing + "' already exists.",
                () -> provisioned(GATEWAY, PROPERTIES.get(GATEWAY)));

        assertEquals(List.of(standing), standing(GATEWAY));
    }

    /** The default ASN written out is a change that replaces, but it asks EC2 for the gateway the stack has. */
    @Test
    void anUpdateThatAsksForItsOwnGatewayKeepsIt() {
        String before = PROPERTIES.get(GATEWAY).replace("\"BgpAsn\": \"65010\", ", "");
        String after = PROPERTIES.get(GATEWAY).replace("65010", "65000").replace(TAGS, OTHER_TAGS);
        StackResource made = provisioned(GATEWAY, before);

        StackResource rolledBack = updated(made, before, after);
        assertEquals(made.getPhysicalId(), rolledBack.getPhysicalId());
        assertEquals(Map.of("stage", "b"), tags(made));
        provisioner.rollbackUpdate(rolledBack);
        assertEquals(List.of(made.getPhysicalId()), standing(GATEWAY));
        assertEquals(Map.of("team", "a"), tags(made));

        provisioner.completeUpdate(updated(made, before, after));
        assertEquals(List.of(made.getPhysicalId()), standing(GATEWAY));
        assertEquals(Map.of("stage", "b"), tags(made));
    }

    /** A stack from before the types had a provisioner names nothing. */
    @ParameterizedTest
    @ValueSource(strings = {GATEWAY, HOST, RESERVATION})
    void aStubGetsAResourceThatARollbackTakesAway(String type) {
        StackResource stub = new StackResource();
        stub.setLogicalId("Made");
        stub.setResourceType(type);
        stub.setPhysicalId("Made-0123abcd");
        stub.getAttributes().put("Arn", "arn:aws:stub:::Made");

        StackResource updated = updated(stub, PROPERTIES.get(type), PROPERTIES.get(type));
        assertEquals(List.of(updated.getPhysicalId()), standing(type));
        provisioner.rollbackUpdate(updated);

        assertEquals(List.of(), standing(type));
        assertEquals("Made-0123abcd", updated.getPhysicalId());
        provisioner.delete(updated, REGION);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            AWS::EC2::CustomerGateway | {"Type": "ipsec.1"} | InvalidRequest | \
            Model validation failed (#: required key [IpAddress] not found)
            AWS::EC2::CustomerGateway | {"Type": "ipsec.1", "IpAddress": "198.51.100.7", "BgpAsn": 0} | \
            InvalidParameterValue | Value (0) for parameter bgpAsn is invalid. Invalid Format.
            AWS::EC2::Host | {} | InvalidRequest | \
            Model validation failed (#: required key [AvailabilityZone] not found)
            AWS::EC2::Host | {"AvailabilityZone": "us-east-1a", "InstanceType": "m5.large", "InstanceFamily": "m5"} | \
            InvalidParameterCombination | Specify exactly one of InstanceType or InstanceFamily.
            AWS::EC2::CapacityReservation | {"InstanceType": "t3.micro", "InstancePlatform": "Linux/UNIX"} | \
            InvalidRequest | Model validation failed (#: required key [InstanceCount] not found)
            AWS::EC2::CapacityReservation | {"InstanceType": "t3.micro", "InstancePlatform": "Linux/UNIX", \
            "InstanceCount": 1, "AvailabilityZone": "us-east-1a", "EndDateType": "limited", "EndDate": "soon"} | \
            InvalidParameterValue | Value (soon) for parameter EndDate is invalid.
            AWS::EC2::CapacityReservation | {"InstanceType": "t3.micro", "InstancePlatform": "Linux/UNIX", \
            "InstanceCount": 1, "AvailabilityZone": "us-east-1a", \
            "UnusedReservationBillingOwnerId": "111122223333"} | ValidationError | \
            AWS::EC2::CapacityReservation property UnusedReservationBillingOwnerId is not supported by Floci
            """)
    void aTemplateThatIsNotTakenMakesNothing(String type, String properties, String code, String message) {
        assertRefused(code, message, () -> provisioned(type, properties));

        assertEquals(List.of(), standing(type));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            AWS::EC2::CustomerGateway     | CustomerGatewayId          | "mine"
            AWS::EC2::Host                | HostId                     | "mine"
            AWS::EC2::CapacityReservation | AvailableInstanceCount     | 1
            AWS::EC2::CapacityReservation | CapacityAllocationSet      | []
            AWS::EC2::CapacityReservation | CapacityReservationArn     | "mine"
            AWS::EC2::CapacityReservation | CapacityReservationFleetId | "mine"
            AWS::EC2::CapacityReservation | CommitmentInfo             | {}
            AWS::EC2::CapacityReservation | CreateDate                 | "mine"
            AWS::EC2::CapacityReservation | DeliveryPreference         | "mine"
            AWS::EC2::CapacityReservation | Id                         | "mine"
            AWS::EC2::CapacityReservation | OwnerId                    | "mine"
            AWS::EC2::CapacityReservation | ReservationType            | "mine"
            AWS::EC2::CapacityReservation | StartDate                  | "mine"
            AWS::EC2::CapacityReservation | State                      | "mine"
            AWS::EC2::CapacityReservation | TotalInstanceCount         | 1
            """)
    void aTemplateThatSetsAReadOnlyPropertyMakesNothing(String type, String property, String value) {
        ProvisionContexts.assertReadOnlyRefused(provisioner, type, PROPERTIES.get(type), property, value);

        assertEquals(List.of(), standing(type));
    }

    private CustomerGateway gateway(String id) {
        return gateways.describe(REGION, List.of(id)).getFirst();
    }

    private Host host(String id) {
        return ec2.describeHosts(REGION, List.of(id), Map.of()).getFirst();
    }

    private CapacityReservation reservation(String id) {
        return ec2.describeCapacityReservations(REGION, List.of(id), Map.of()).getFirst();
    }

    /** What an update of the type writes besides the tags. */
    private String settings(StackResource resource) {
        String id = resource.getPhysicalId();
        return switch (resource.getResourceType()) {
            case HOST -> String.join(", ", host(id).getAutoPlacement(), host(id).getHostRecovery(),
                    host(id).getHostMaintenance());
            case RESERVATION -> reservation(id).getTotalInstanceCount() + ", " + reservation(id)
                    .getInstanceMatchCriteria() + ", " + reservation(id).getEndDateType() + ", "
                    + reservation(id).getEndDate();
            default -> "";
        };
    }

    private List<String> standing(String type) {
        return switch (type) {
            case GATEWAY -> gateways.describe(REGION, List.of()).stream().filter(gateway -> !gateway.isDeleted())
                    .map(CustomerGateway::customerGatewayId).toList();
            case HOST -> ec2.describeHosts(REGION, List.of(), Map.of()).stream()
                    .filter(host -> "available".equals(host.getState())).map(Host::getHostId).toList();
            default -> ec2.describeCapacityReservations(REGION, List.of(), Map.of()).stream()
                    .filter(held -> "active".equals(held.getState()))
                    .map(CapacityReservation::getCapacityReservationId).toList();
        };
    }

    private static Map<String, String> attributes(StackResource resource) {
        Map<String, String> attributes = new TreeMap<>(resource.getAttributes());
        attributes.keySet().removeIf(name -> name.startsWith("__Floci"));
        return attributes;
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
