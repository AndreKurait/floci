package io.floci.aws.services.route53;

import io.floci.aws.core.common.dns.DnsAnswer;
import io.floci.aws.core.common.dns.DnsClientVpcSource.ClientVpc;
import io.floci.aws.core.common.dns.SrvRecord;
import io.floci.aws.services.ec2.Ec2MetadataServer;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.Placement;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.route53.Route53Client;
import software.amazon.awssdk.services.route53.model.AZAffinity;
import software.amazon.awssdk.services.route53.model.Change;
import software.amazon.awssdk.services.route53.model.ChangeAction;
import software.amazon.awssdk.services.route53.model.ChangeGuardrailName;
import software.amazon.awssdk.services.route53.model.CreateHostedZoneRequest;
import software.amazon.awssdk.services.route53.model.ResourceRecord;
import software.amazon.awssdk.services.route53.model.ResourceRecordSet;

import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Records that answer for the location a query comes from
 * (https://docs.aws.amazon.com/Route53/latest/DeveloperGuide/routing-policy-azaffinity.html).
 */
@QuarkusTest
class Route53AzAffinityIntegrationTest {

    private static final String ACCOUNT = "867711120003";
    private static final String VPC = Ec2Service.defaultVpcId("us-east-1", ACCOUNT);
    private static final ClientVpc HERE = new ClientVpc(ACCOUNT, "us-east-1", VPC);
    private static final ClientVpc FAR = new ClientVpc(ACCOUNT, "eu-west-1", "vpc-far");
    private static final String IN_A = "198.18.53.1";
    private static final String IN_B = "198.18.53.2";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    Route53DnsRecordSource dns;

    @Inject
    Ec2MetadataServer instances;

    private Route53Client route53;
    private final String domain = uniqueName("near-") + ".example";

    @BeforeEach
    void setUp() {
        route53 = AwsTestClients.create(Route53Client.builder(), ACCOUNT, Region.US_EAST_1);
        instance(IN_A, "us-east-1a");
        instance(IN_B, "us-east-1b");
    }

    @Test
    void aQueryGetsTheRecordOfTheNearestLocationThatHasOne() {
        String zone = publicZone();
        String full = "full." + domain;
        String gaps = "gaps." + domain;
        change(zone, create(at(full, "AvailabilityZone", "use1-az1", "192.0.2.1")),
                create(at(full, "AvailabilityZoneGroup", "us-east-1-zg-1", "192.0.2.2")),
                create(at(full, "Region", "us-east-1", "192.0.2.3")),
                create(at(full, "Partition", "aws", "192.0.2.4")), create(at(full, "Global", "global", "192.0.2.5")),
                create(at(gaps, "AvailabilityZone", "use1-az2", "192.0.2.6")),
                create(at(gaps, "Region", "eu-west-1", "192.0.2.7")));

        assertEquals(List.of("192.0.2.1"), publicly(full, HERE, IN_A));
        assertEquals(List.of("192.0.2.2"), publicly(full, HERE, IN_B));
        assertEquals(List.of("192.0.2.3"), publicly(full, HERE, "198.18.53.99"), "a client whose zone is not known");
        assertEquals(List.of("192.0.2.4"), publicly(full, FAR, null));
        assertEquals(List.of("192.0.2.5"), publicly(full, null, null));
        assertEquals(List.of("192.0.2.6"), publicly(gaps, HERE, IN_B));
        assertEquals(List.of("192.0.2.7"), publicly(gaps, FAR, null));
        DnsAnswer none = dns.resolveAuthoritative(gaps, 1, null, HERE, IN_A).orElseThrow();
        assertTrue(none.nameExists() && none.isEmpty(), "no data, but the name is there");
        assertEquals("REFUSED", route53.testDNSAnswer(request -> request.hostedZoneId(zone).recordName(full)
                .recordType("A")).responseCode());
    }

    @Test
    void theRecordsOfAPrivateZoneAreChosenInTheSameWay() {
        String zone = zone(request -> request.vpc(vpc -> vpc.vpcId(VPC).vpcRegion("us-east-1")));
        String address = "address." + domain;
        String alias = "alias." + domain;
        String name = "name." + domain;
        String service = "service." + domain;
        change(zone, create(at(address, "AvailabilityZone", "use1-az1", "10.0.0.1").copy(record -> record
                        .healthCheckId("00000000-0000-0000-0000-000000000000"))),
                create(at(address, "Region", "us-east-1", "10.0.0.2")),
                create(simple("one." + domain, "A", "10.0.0.3")), create(simple("two." + domain, "A", "10.0.0.4")),
                create(aliasAt(alias, "AvailabilityZone", "use1-az1", zone, "one." + domain)),
                create(aliasAt(alias, "Global", "global", zone, "two." + domain)),
                create(typed(at(name, "AvailabilityZone", "use1-az1", "one." + domain), "CNAME")),
                create(typed(at(name, "Partition", "aws", "two." + domain), "CNAME")),
                create(typed(at(service, "AvailabilityZone", "use1-az1", "1 1 80 one." + domain), "SRV")),
                create(typed(at(service, "Global", "global", "2 1 80 two." + domain), "SRV")));

        assertEquals(List.of("10.0.0.1"), privately(address, IN_A));
        assertEquals(List.of("10.0.0.2"), privately(address, IN_B));
        assertEquals(List.of("10.0.0.3"), privately(alias, IN_A));
        assertEquals(List.of("10.0.0.4"), privately(alias, IN_B));
        assertEquals(List.of("10.0.0.3"), privately(name, IN_A));
        assertEquals(List.of("10.0.0.4"), privately(name, IN_B));
        assertEquals(List.of(new SrvRecord(1, 1, 80, "one." + domain)), dns.resolve(service, 33, HERE, IN_A)
                .orElseThrow().records());
        assertEquals(List.of(new SrvRecord(2, 1, 80, "two." + domain)), dns.resolve(service, 33, HERE, IN_B)
                .orElseThrow().records());
    }

    @Test
    void aRecordSetIsKeptWithItsLocationAndDeletedByIt() {
        String zone = publicZone();
        ResourceRecordSet record = at("kept." + domain, "Region", "us-east-1", "192.0.2.1");
        change(zone, create(record));
        assertEquals(List.of(record.azAffinity()), locations(zone));

        assertAwsError("InvalidChangeBatch", 400, () -> change(zone, delete(record.copy(other -> other
                .azAffinity(location("Region", "us-west-2"))))));
        change(zone, Change.builder().action(ChangeAction.UPSERT).resourceRecordSet(record.copy(other -> other
                .azAffinity(location("Region", "us-west-2")))).build());
        assertEquals(List.of(location("Region", "us-west-2")), locations(zone));
    }

    @ParameterizedTest
    @CsvSource({"AvailabilityZone, us-east-1a", "AvailabilityZone, USE1-AZ1", "AvailabilityZoneGroup, us-east-1",
            "AvailabilityZoneGroup, us-west-2-lax-1", "Region, us-east-1a", "Partition, AWS", "Global, everywhere",
            "Continent, eu", "Region,", ", us-east-1"})
    void whatIsNoLocationIsRefused(String type, String id) {
        String zone = publicZone();
        assertAwsError("InvalidInput", 400, () -> change(zone, create(at("bad." + domain, type, id, "192.0.2.1"))));
        assertEquals(List.of(), locations(zone));
    }

    @Test
    void aLocationNeedsASetIdentifierAndNoOtherRoutingPolicyBesideIt() {
        String zone = publicZone();
        ResourceRecordSet record = at("mixed." + domain, "Global", "global", "192.0.2.1");
        assertAwsError("InvalidInput", 400, () -> change(zone, create(record.copy(other -> other
                .setIdentifier(null)))));
        for (Consumer<ResourceRecordSet.Builder> policy : List.<Consumer<ResourceRecordSet.Builder>>of(
                other -> other.weight(1L), other -> other.region("us-east-1"), other -> other.failover("PRIMARY"),
                other -> other.multiValueAnswer(true), other -> other.geoLocation(place -> place.countryCode("*")))) {
            assertAwsError("InvalidInput", 400, () -> change(zone, create(record.copy(policy))));
        }
        ResourceRecordSet simple = simple("mixed." + domain, "A", "192.0.2.2");
        assertAwsError("InvalidChangeBatch", 400, () -> change(zone, create(simple), create(record)));
        change(zone, create(record));
        assertAwsError("InvalidChangeBatch", 400, () -> change(zone, create(simple)));
        change(zone, create(simple("mixed." + domain, "TXT", "\"another type\"")));
        change(zone, delete(record), create(simple));
    }

    /** So are AZ-affinity records from before Floci kept their location, which a stack changes one by one. */
    @Test
    void aRecordWithoutAnyRoutingPolicyMayBeGivenItsLocationBesideAnother() {
        String zone = publicZone();
        ResourceRecordSet near = at("www." + domain, "Region", "us-east-1", IN_A);
        ResourceRecordSet far = at("www." + domain, "Global", "global", IN_B);
        change(zone, create(withoutLocation(near)), create(withoutLocation(far)));
        change(zone, upsert(near));
        change(zone, upsert(far));
        assertEquals(2, locations(zone).size());
        assertAwsError("InvalidChangeBatch", 400, () -> change(zone,
                create(withoutLocation(far).copy(record -> record.setIdentifier("weighted").weight(1L)))));
    }

    @Test
    void aRecordInUseIsDeletedWhileALargerAreaStillAnswers() {
        String zone = publicZone();
        route53.updateHostedZoneTier(request -> request.hostedZoneId(zone).hostedZoneTier("ADVANCED"));
        String name = "used." + domain;
        ResourceRecordSet near = at(name, "AvailabilityZone", "use1-az1", "192.0.2.1");
        ResourceRecordSet region = at(name, "Region", "us-east-1", "192.0.2.2");
        ResourceRecordSet elsewhere = at(name, "Region", "eu-west-1", "192.0.2.3");
        ResourceRecordSet global = at(name, "Global", "global", "192.0.2.4");
        change(zone, create(near), create(region), create(elsewhere), create(global));
        publicly(name, HERE, IN_A);
        route53.updateHostedZoneFeatures(request -> request.hostedZoneId(zone).changeGuardrails(guardrail -> guardrail
                .name(ChangeGuardrailName.ACTIVE_RECORD_CHECK).status("ENABLED")));

        assertThat(assertAwsError("InvalidChangeBatch", 400, () -> change(zone, delete(global))).getMessage(),
                containsString("ACTIVE_RECORD_CHECK"));
        assertAwsError("InvalidChangeBatch", 400, () -> change(zone, delete(near), delete(region), delete(global)));
        change(zone, delete(near));
        change(zone, delete(region));
        route53.updateHostedZoneFeatures(request -> request.hostedZoneId(zone).changeGuardrails(guardrail -> guardrail
                .name(ChangeGuardrailName.ACTIVE_RECORD_CHECK).status("DISABLED")));
    }

    private void instance(String address, String availabilityZone) {
        Instance instance = new Instance();
        instance.setInstanceId(uniqueName("i-"));
        instance.setOwnerId(ACCOUNT);
        instance.setRegion("us-east-1");
        instance.setVpcId(VPC);
        instance.setPlacement(new Placement(availabilityZone));
        instances.registerContainer(address, instance.getInstanceId(), instance);
        cleanup.register(() -> instances.unregisterInstance(instance));
    }

    private List<String> publicly(String name, ClientVpc origin, String client) {
        return dns.resolveAuthoritative(name, 1, null, origin, client).orElseThrow().addresses();
    }

    private List<String> privately(String name, String client) {
        return dns.resolve(name, 1, HERE, client).orElseThrow().addresses();
    }

    private String publicZone() {
        return zone(request -> { });
    }

    /** A zone that is deleted after the test with its records, the aliases among them first. */
    private String zone(Consumer<CreateHostedZoneRequest.Builder> more) {
        String id = route53.createHostedZone(request -> more.accept(request.name(domain).callerReference(domain)))
                .hostedZone().id().replace("/hostedzone/", "");
        cleanup.register(() -> {
            Change[] deletes = recordsOf(id).map(Route53AzAffinityIntegrationTest::delete).toArray(Change[]::new);
            if (deletes.length > 0) {
                change(id, deletes);
            }
            route53.deleteHostedZone(request -> request.id(id));
        });
        return id;
    }

    private List<AZAffinity> locations(String zone) {
        return recordsOf(zone).map(ResourceRecordSet::azAffinity).toList();
    }

    private Stream<ResourceRecordSet> recordsOf(String zone) {
        return route53.listResourceRecordSets(request -> request.hostedZoneId(zone)).resourceRecordSets().stream()
                .filter(record -> !record.name().equals(domain + "."));
    }

    private void change(String zone, Change... changes) {
        route53.changeResourceRecordSets(request -> request.hostedZoneId(zone)
                .changeBatch(batch -> batch.changes(changes)));
    }

    private static Change create(ResourceRecordSet record) {
        return Change.builder().action(ChangeAction.CREATE).resourceRecordSet(record).build();
    }

    private static Change upsert(ResourceRecordSet record) {
        return Change.builder().action(ChangeAction.UPSERT).resourceRecordSet(record).build();
    }

    private static Change delete(ResourceRecordSet record) {
        return Change.builder().action(ChangeAction.DELETE).resourceRecordSet(record).build();
    }

    private static AZAffinity location(String type, String id) {
        return AZAffinity.builder().locationType(type).locationId(id).build();
    }

    private static ResourceRecordSet at(String name, String type, String id, String value) {
        return simple(name, "A", value).copy(record -> record.setIdentifier(type + " " + id)
                .azAffinity(location(type, id)));
    }

    private static ResourceRecordSet withoutLocation(ResourceRecordSet record) {
        return record.copy(other -> other.azAffinity((AZAffinity) null));
    }

    private static ResourceRecordSet aliasAt(String name, String type, String id, String zone, String target) {
        return ResourceRecordSet.builder().name(name).type("A").setIdentifier(type + " " + id)
                .azAffinity(location(type, id)).aliasTarget(alias -> alias.hostedZoneId(zone).dnsName(target)
                        .evaluateTargetHealth(true)).build();
    }

    private static ResourceRecordSet typed(ResourceRecordSet record, String type) {
        return record.copy(other -> other.type(type));
    }

    private static ResourceRecordSet simple(String name, String type, String... values) {
        return ResourceRecordSet.builder().name(name).type(type).ttl(60L).resourceRecords(Arrays.stream(values)
                .map(value -> ResourceRecord.builder().value(value).build()).toList()).build();
    }
}
