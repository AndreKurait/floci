package io.floci.aws.services.route53;

import io.floci.aws.core.common.dns.DnsAnswer;
import io.floci.aws.core.common.dns.DnsClientVpcSource.ClientVpc;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.MutableClock;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.route53.Route53Client;
import software.amazon.awssdk.services.route53.model.Change;
import software.amazon.awssdk.services.route53.model.ChangeAction;
import software.amazon.awssdk.services.route53.model.ChangeGuardrail;
import software.amazon.awssdk.services.route53.model.ChangeGuardrailName;
import software.amazon.awssdk.services.route53.model.ChangeGuardrailStatus;
import software.amazon.awssdk.services.route53.model.CreateHostedZoneRequest;
import software.amazon.awssdk.services.route53.model.HostedZone;
import software.amazon.awssdk.services.route53.model.HostedZoneTier;
import software.amazon.awssdk.services.route53.model.ResourceRecord;
import software.amazon.awssdk.services.route53.model.ResourceRecordSet;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The tiers and the optional features of hosted zones, by the Route 53 developer guide's
 * <a href="https://docs.aws.amazon.com/Route53/latest/DeveloperGuide/hosted-zone-tiers.html">Hosted zone tiers</a> and
 * <a href="https://docs.aws.amazon.com/Route53/latest/DeveloperGuide/hosted-zones-change-guardrails.html">Change
 * Guardrails for hosted zones</a>.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class Route53HostedZoneFeaturesIntegrationTest {

    private static final String ACCOUNT = "867711120001";
    private static final String OTHER = "867711120002";
    private static final Set<String> ALWAYS_ON = Set.of("NS_FORMAT_CHECK", "NS_DELEGATION_AUTHORITY_CHECK");
    private static final String VPC = Ec2Service.defaultVpcId("us-east-1", ACCOUNT);

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    MutableClock clock;

    @Inject
    Route53DnsRecordSource dns;

    private Route53Client route53;
    private final String domain = uniqueName("zone-") + ".example";

    @BeforeEach
    void setUp() {
        cleanup.register(clock::reset);
        route53 = client(ACCOUNT);
    }

    @Test
    void aZoneMovesToTheAdvancedTierAndBackOnceItsFeaturesAreOff() {
        String zone = publicZone(domain);
        HostedZone made = zone(zone);
        assertEquals(HostedZoneTier.STANDARD, made.config().hostedZoneTier());
        assertEquals("DISABLED", made.features().acceleratedRecoveryStatusAsString());
        assertEquals("DISABLED", made.features().publicDNSFallbackStatusAsString());
        assertEquals("DISABLED", made.features().changeHistory().statusAsString());
        assertNull(made.features().changeHistory().retentionStartsAt());
        assertEquals(6, made.features().changeGuardrails().size());
        assertEquals(ALWAYS_ON, guardrailsOf(zone));

        assertAwsError("InvalidInput", 400, () -> guard(zone, ChangeGuardrailName.ACTIVE_RECORD_CHECK, true));
        route53.updateHostedZoneTier(request -> request.hostedZoneId(zone).hostedZoneTier("ADVANCED").dryRun(true));
        assertEquals(HostedZoneTier.STANDARD, zone(zone).config().hostedZoneTier());
        advance(zone);
        assertEquals("ENABLED", zone(zone).features().changeHistory().statusAsString());
        assertNotNull(zone(zone).features().changeHistory().retentionStartsAt());

        guard(zone, ChangeGuardrailName.ACTIVE_RECORD_CHECK, true);
        guard(zone, ChangeGuardrailName.NS_OCCLUSION_CHECK, true);
        assertEquals(Set.of("NS_FORMAT_CHECK", "NS_DELEGATION_AUTHORITY_CHECK", "NS_OCCLUSION_CHECK",
                "ACTIVE_RECORD_CHECK"), guardrailsOf(zone));
        assertAwsError("InvalidInput", 400, () -> tier(zone, "STANDARD"));
        guard(zone, ChangeGuardrailName.ACTIVE_RECORD_CHECK, false);
        tier(zone, "STANDARD");
        assertEquals("DISABLED", zone(zone).features().changeHistory().statusAsString());
        assertEquals(Set.of("NS_FORMAT_CHECK", "NS_DELEGATION_AUTHORITY_CHECK", "NS_OCCLUSION_CHECK"),
                guardrailsOf(zone));
        assertEquals(HostedZoneTier.STANDARD, route53.listHostedZones().hostedZones().stream()
                .filter(listed -> listed.id().endsWith(zone)).findFirst().orElseThrow().config().hostedZoneTier());
    }

    @Test
    void featuresThatTheZoneOrItsTierDoesNotHaveAreRefused() {
        String zone = publicZone(domain);
        assertAwsError("InvalidInput", 400, () -> guard(zone, ChangeGuardrailName.NS_FORMAT_CHECK, false));
        assertAwsError("InvalidInput", 400, () -> tier(zone, "PREMIUM"));
        assertAwsError("InvalidInput", 400, () -> route53.updateHostedZoneFeatures(request -> request
                .hostedZoneId(zone).enablePublicDNSFallback(true)));
        assertAwsError("NoSuchHostedZone", 404, () -> tier("Z00000000000000", "ADVANCED"));
        assertAwsError("NoSuchHostedZone", 404, () -> client(OTHER).updateHostedZoneFeatures(request -> request
                .hostedZoneId(zone).enableAcceleratedRecovery(true)));

        String standard = privateZone(domain, request -> { });
        assertAwsError("InvalidInput", 400, () -> route53.updateHostedZoneFeatures(request -> request
                .hostedZoneId(standard).enablePublicDNSFallback(true)));
        assertAwsError("InvalidInput", 400, () -> route53.updateHostedZoneFeatures(request -> request
                .hostedZoneId(standard).enableAcceleratedRecovery(true)));
        assertAwsError("InvalidInput", 400, () -> route53.createHostedZone(request -> request.name(domain)
                .callerReference("refused-" + domain).changeGuardrails(on(ChangeGuardrailName.ALIAS_TARGET_CHECK))));
        assertEquals(Set.of("NS_FORMAT_CHECK"), guardrailsOf(standard),
                "the authority check doesn't apply to a private zone");
    }

    @Test
    void aZoneWithAcceleratedRecoveryIsNotDeleted() {
        String zone = publicZone(domain);
        route53.updateHostedZoneFeatures(request -> request.hostedZoneId(zone).enableAcceleratedRecovery(true));
        assertEquals("ENABLED", zone(zone).features().acceleratedRecoveryStatusAsString());
        assertAwsError("InvalidInput", 400, () -> route53.deleteHostedZone(request -> request.id(zone)));
        route53.updateHostedZoneFeatures(request -> request.hostedZoneId(zone).enableAcceleratedRecovery(false));
        assertEquals("DISABLED", zone(zone).features().acceleratedRecoveryStatusAsString());
    }

    @Test
    void whoMayChangeAZoneIsAskedForEachRequest() {
        String zone = publicZone(domain);
        String other = publicZone("other-" + domain);
        String user = uniqueName("zones-");
        String key = EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(ACCOUNT, "iam"), user)
                .accessKeyId();
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), user, "zones", policyOf(
                statement("Allow", "route53:UpdateHostedZoneTier", "arn:aws:route53:::hostedzone/" + zone)));
        Route53Client limited = client(key);
        limited.updateHostedZoneTier(request -> request.hostedZoneId(zone).hostedZoneTier("ADVANCED"));
        assertAwsError("AccessDenied", 403, () -> limited.updateHostedZoneTier(request -> request
                .hostedZoneId(other).hostedZoneTier("ADVANCED")));
        assertAwsError("AccessDenied", 403, () -> limited.updateHostedZoneFeatures(request -> request
                .hostedZoneId(zone).enableAcceleratedRecovery(true)));
    }

    @Test
    void aDelegationNamesTheNameServersOfTheSubdomainsZone() {
        String zone = publicZone(domain);
        String child = "dev." + domain;
        for (String wrong : List.of("ns-1234.awsdns-56.og", "ns-1234.awsdns-56.org.example.com",
                "ns-1234.awsdns-56.org,")) {
            assertRejected("NS_FORMAT_CHECK", () -> change(zone, upsert(record(child, "NS", wrong))));
        }
        change(zone, upsert(record(child, "NS", "ns1.elsewhere.example")));
        assertRejected("NS_DELEGATION_AUTHORITY_CHECK",
                () -> change(zone, upsert(record(child, "NS", "ns-1234.awsdns-56.org"))));

        Route53Client other = client(OTHER);
        String childZone = other.createHostedZone(request -> request.name(child).callerReference(child))
                .hostedZone().id().replace("/hostedzone/", "");
        String[] nameServers = other.getHostedZone(request -> request.id(childZone)).delegationSet().nameServers()
                .toArray(String[]::new);
        change(zone, upsert(record(child, "NS", nameServers)));
        assertRejected("NS_DELEGATION_AUTHORITY_CHECK",
                () -> change(zone, upsert(record("prod." + domain, "NS", nameServers))));
        other.deleteHostedZone(request -> request.id(childZone));
        assertRejected("NS_DELEGATION_AUTHORITY_CHECK", () -> change(zone, upsert(record(child, "NS", nameServers))));
        assertEquals(List.of(nameServers), records(zone, child, "NS").getFirst().resourceRecords().stream()
                .map(ResourceRecord::value).toList());

        String inVpc = privateZone(domain, request -> { });
        change(inVpc, upsert(record(child, "NS", "ns-1234.awsdns-56.org")));
        assertRejected("NS_FORMAT_CHECK", () -> change(inVpc, upsert(record(child, "NS", "ns-1.awsdns-01.orgg"))));
    }

    @Test
    void aDelegationHidesNoRecordOfTheZone() {
        String zone = publicZone(domain);
        String sub = "sub." + domain;
        String app = "app." + sub;
        change(zone, create(record(app, "A", "192.0.2.1")));
        guard(zone, ChangeGuardrailName.NS_OCCLUSION_CHECK, true);

        ResourceRecordSet delegation = record(sub, "NS", "ns1.elsewhere.example", "ns1." + sub);
        assertRejected("NS_OCCLUSION_CHECK", () -> change(zone, create(delegation)));
        change(zone, create(delegation), delete(record(app, "A", "192.0.2.1")));
        assertRejected("NS_OCCLUSION_CHECK", () -> change(zone, create(record(app, "A", "192.0.2.1"))));
        assertRejected("NS_OCCLUSION_CHECK", () -> change(zone, create(record(sub, "TXT", "\"hidden\""))));
        change(zone, create(record("ns1." + sub, "A", "192.0.2.53")),
                create(record(sub, "DS", "1 13 2 " + "AB".repeat(32))), create(record("beside." + domain, "A",
                        "192.0.2.2")));

        guard(zone, ChangeGuardrailName.NS_OCCLUSION_CHECK, false);
        change(zone, create(record(app, "A", "192.0.2.1")));
        guard(zone, ChangeGuardrailName.NS_OCCLUSION_CHECK, true);
        change(zone, upsert(record(app, "A", "192.0.2.3")));
    }

    @Test
    void theTargetOfAnAliasIsNotDeletedAlone() {
        String zone = publicZone(domain);
        advance(zone);
        guard(zone, ChangeGuardrailName.ALIAS_TARGET_CHECK, true);
        ResourceRecordSet target = record("app." + domain, "A", "192.0.2.1");
        ResourceRecordSet alias = ResourceRecordSet.builder().name("www." + domain).type("A")
                .aliasTarget(to -> to.hostedZoneId(zone).dnsName("app." + domain).evaluateTargetHealth(false)).build();
        change(zone, create(target), create(alias), create(record("app." + domain, "TXT", "\"beside\"")));

        assertRejected("ALIAS_TARGET_CHECK", () -> change(zone, delete(target)));
        assertEquals(1, records(zone, "app." + domain, "A").size());
        change(zone, delete(record("app." + domain, "TXT", "\"beside\"")));
        change(zone, upsert(record("app." + domain, "A", "192.0.2.2")));
        change(zone, delete(record("app." + domain, "A", "192.0.2.2")), delete(alias));
        assertEquals(List.of(), records(zone, "app." + domain, "A"));
    }

    @Test
    void aRecordThatAnswersQueriesIsNotDeleted() {
        String zone = publicZone(domain);
        advance(zone);
        ResourceRecordSet api = record("api." + domain, "A", "192.0.2.1");
        ResourceRecordSet idle = record("idle." + domain, "A", "192.0.2.2");
        change(zone, create(api), create(idle));
        assertEquals(List.of("192.0.2.1"), dns.resolveAuthoritative("api." + domain, 1).orElseThrow().addresses());
        guard(zone, ChangeGuardrailName.ACTIVE_RECORD_CHECK, true);

        assertRejected("ACTIVE_RECORD_CHECK", () -> change(zone, delete(idle), delete(api)));
        assertEquals(1, records(zone, "idle." + domain, "A").size(), "none of the request's changes is made");
        change(zone, delete(idle));
        clock.advance(Duration.ofSeconds(15 * 60 + 299));
        assertRejected("ACTIVE_RECORD_CHECK", () -> change(zone, delete(api)));
        clock.advance(Duration.ofSeconds(1));
        change(zone, delete(api));
    }

    @Test
    void aRecordOfAPrivateZoneIsInUseForNoLongerThanAnHour() {
        String zone = privateZone(domain, request -> request.hostedZoneConfig(config -> config
                .hostedZoneTier("ADVANCED")).changeGuardrails(on(ChangeGuardrailName.ACTIVE_RECORD_CHECK)));
        ResourceRecordSet api = record("api." + domain, "A", "10.0.0.1").copy(record -> record.ttl(86400L));
        change(zone, create(api));
        assertEquals(List.of("10.0.0.1"), fromVpc("api." + domain).orElseThrow().addresses());
        assertRejected("ACTIVE_RECORD_CHECK", () -> change(zone, delete(api)));
        clock.advance(Duration.ofHours(1));
        change(zone, delete(api));
    }

    @Test
    void aDelegationThatResolversUseIsNotDeleted() {
        String zone = publicZone(domain);
        advance(zone);
        guard(zone, ChangeGuardrailName.ACTIVE_DELEGATION_CHECK, true);
        String elsewhere = "us." + domain;
        ResourceRecordSet outside = record(elsewhere, "NS", "ns1.elsewhere.example");
        change(zone, create(outside));
        dns.resolveAuthoritative("app." + elsewhere, 1);
        assertRejected("ACTIVE_DELEGATION_CHECK", () -> change(zone, delete(outside)));

        String child = "eu." + domain;
        String childZone = publicZone(child);
        ResourceRecordSet delegation = record(child, "NS", route53.getHostedZone(request -> request.id(childZone))
                .delegationSet().nameServers().toArray(String[]::new));
        change(zone, create(delegation));
        change(zone, delete(delegation), create(record("beside." + domain, "A", "192.0.2.1")));
        change(zone, create(delegation));
        dns.resolveAuthoritative("app." + child, 1);
        assertRejected("ACTIVE_DELEGATION_CHECK", () -> change(zone, delete(delegation)));
        clock.advance(Duration.ofMinutes(20));
        change(zone, delete(delegation), delete(outside));
    }

    @Test
    void aNameThatAPrivateZoneDoesNotHaveIsAskedInPublicDns() {
        String shared = publicZone(domain);
        change(shared, create(record("only-public." + domain, "A", "192.0.2.1")),
                create(record("both." + domain, "A", "192.0.2.2")), create(record("deep." + domain, "A", "192.0.2.3")));
        String zone = privateZone(domain, request -> request.hostedZoneConfig(config -> config
                .hostedZoneTier("ADVANCED")));
        change(zone, create(record("both." + domain, "TXT", "\"private\"")),
                create(record("x.deep." + domain, "A", "10.0.0.3")));
        assertFalse(fromVpc("only-public." + domain).orElseThrow().nameExists());
        assertEquals(Optional.empty(), publicAnswer("only-public." + domain));

        route53.updateHostedZoneFeatures(request -> request.hostedZoneId(zone).enablePublicDNSFallback(true));
        assertEquals("ENABLED", zone(zone).features().publicDNSFallbackStatusAsString());
        assertTrue(fromVpc("only-public." + domain).isEmpty());
        assertEquals(List.of("192.0.2.1"), publicAnswer("only-public." + domain).orElseThrow().addresses());
        assertEquals(List.of(), fromVpc("both." + domain).orElseThrow().addresses());
        assertEquals(List.of(), fromVpc("deep." + domain).orElseThrow().addresses());
        assertEquals(List.of("10.0.0.3"), fromVpc("x.deep." + domain).orElseThrow().addresses());

        change(zone, create(record("*." + domain, "TXT", "\"any\"")));
        assertEquals(List.of(), fromVpc("only-public." + domain).orElseThrow().addresses(), "a wildcard is a name");
        assertAwsError("InvalidInput", 400, () -> tier(zone, "STANDARD"));
    }

    private Optional<DnsAnswer> fromVpc(String name) {
        return dns.resolve(name, 1, new ClientVpc(ACCOUNT, "us-east-1", VPC));
    }

    private Optional<DnsAnswer> publicAnswer(String name) {
        return dns.resolveAuthoritative(name, 1, new ClientVpc(ACCOUNT, "us-east-1", VPC));
    }

    private static Route53Client client(String accessKey) {
        return AwsTestClients.create(Route53Client.builder(), accessKey, Region.US_EAST_1);
    }

    private String publicZone(String name) {
        return zone(request -> request.name(name).callerReference("public-" + name));
    }

    private String privateZone(String name, Consumer<CreateHostedZoneRequest.Builder> more) {
        return zone(request -> more.accept(request.name(name).callerReference("private-" + name)
                .vpc(vpc -> vpc.vpcId(VPC).vpcRegion("us-east-1"))));
    }

    /** A zone that is deleted after the test, with its records and whatever keeps them. */
    private String zone(Consumer<CreateHostedZoneRequest.Builder> request) {
        String id = route53.createHostedZone(request).hostedZone().id().replace("/hostedzone/", "");
        cleanup.register(() -> {
            clock.advance(Duration.ofHours(1));
            Map<Boolean, List<Change>> deletes = route53.listResourceRecordSets(list -> list.hostedZoneId(id))
                    .resourceRecordSets().stream()
                    .filter(record -> !record.name().equals(zone(id).name()))
                    .map(Route53HostedZoneFeaturesIntegrationTest::delete)
                    .collect(Collectors.partitioningBy(change -> change.resourceRecordSet().aliasTarget() != null));
            for (List<Change> batch : List.of(deletes.get(true), deletes.get(false))) {
                if (!batch.isEmpty()) {
                    change(id, batch.toArray(Change[]::new));
                }
            }
            route53.deleteHostedZone(delete -> delete.id(id));
        });
        return id;
    }

    private HostedZone zone(String id) {
        return route53.getHostedZone(request -> request.id(id)).hostedZone();
    }

    private Set<String> guardrailsOf(String zone) {
        return zone(zone).features().changeGuardrails().stream()
                .filter(guardrail -> guardrail.status() == ChangeGuardrailStatus.ENABLED)
                .map(ChangeGuardrail::nameAsString).collect(Collectors.toSet());
    }

    private void advance(String zone) {
        tier(zone, "ADVANCED");
    }

    private void tier(String zone, String tier) {
        route53.updateHostedZoneTier(request -> request.hostedZoneId(zone).hostedZoneTier(tier));
    }

    private void guard(String zone, ChangeGuardrailName name, boolean enabled) {
        route53.updateHostedZoneFeatures(request -> request.hostedZoneId(zone).changeGuardrails(on(name).copy(
                guardrail -> guardrail.status(enabled ? "ENABLED" : "DISABLED"))));
    }

    private static ChangeGuardrail on(ChangeGuardrailName name) {
        return ChangeGuardrail.builder().name(name).status(ChangeGuardrailStatus.ENABLED).build();
    }

    private List<ResourceRecordSet> records(String zone, String name, String type) {
        return route53.listResourceRecordSets(request -> request.hostedZoneId(zone)).resourceRecordSets().stream()
                .filter(record -> record.name().equals(name + ".") && record.typeAsString().equals(type)).toList();
    }

    private void change(String zone, Change... changes) {
        route53.changeResourceRecordSets(request -> request.hostedZoneId(zone)
                .changeBatch(batch -> batch.changes(changes)));
    }

    private static void assertRejected(String guardrail, Executable change) {
        assertThat(assertAwsError("InvalidChangeBatch", 400, change).getMessage(), containsString(guardrail));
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

    private static ResourceRecordSet record(String name, String type, String... values) {
        return ResourceRecordSet.builder().name(name).type(type).ttl(300L).resourceRecords(Arrays.stream(values)
                .map(value -> ResourceRecord.builder().value(value).build()).toList()).build();
    }
}
