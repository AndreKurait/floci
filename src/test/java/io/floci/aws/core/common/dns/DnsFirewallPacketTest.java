package io.floci.aws.core.common.dns;

import io.floci.aws.services.route53resolver.Route53ResolverDnsForwardingRules;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.Route53ResolverRequests;
import io.floci.core.dns.DnsRecord;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.vertx.core.Vertx;
import io.vertx.core.datagram.DatagramSocket;
import io.vertx.core.datagram.DatagramSocketOptions;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.core.common.dns.DnsTestQuery.assertAddress;
import static io.floci.aws.core.common.dns.DnsTestQuery.rcode;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** What a DNS client in a VPC is answered under the rule groups that were made with the API. */
@QuarkusTest
class DnsFirewallPacketTest {

    private static final String LOOPBACK = "127.0.0.1";
    private static final String ACCOUNT = "111100007522";
    private static final String REGION = "us-east-1";
    private static final String AUTH = "AWS4-HMAC-SHA256 Credential=" + ACCOUNT
            + "/20260101/us-east-1/route53resolver/aws4_request";
    private static final String BLOCK = "\"Action\": \"BLOCK\", \"BlockResponse\": ";

    @Inject
    Vertx vertx;

    @Inject
    Route53ResolverDnsForwardingRules rules;

    @BeforeAll
    static void contentTypes() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aBlockedNameIsAnsweredAsItsRuleSaysAndEveryOtherOneAsBefore() throws Exception {
        String vpc = vpc();
        String group = group(vpc, 200);
        rule(group, list("bad.example", "*.bad.example"), 10, BLOCK + "\"NXDOMAIN\"");
        rule(group, list("empty.example"), 20, BLOCK + "\"NODATA\"");
        rule(group, list("moved.example"), 30, BLOCK + "\"OVERRIDE\", \"BlockOverrideDomain\": \"sink.example\", "
                + "\"BlockOverrideDnsType\": \"CNAME\", \"BlockOverrideTtl\": 7");
        rule(group, list("typed.example"), 40, BLOCK + "\"NXDOMAIN\", \"Qtype\": \"TYPE1\"");
        rule(group, list("watched.example"), 50, "\"Action\": \"ALERT\"");

        DatagramSocket server = listen(vpc);
        try {
            assertEquals(3, rcode(DnsTestQuery.query(server, "bad.example", 1)));
            assertEquals(3, rcode(DnsTestQuery.query(server, "deep.WWW.Bad.example", 28)));
            assertAddress(DnsTestQuery.query(server, "notbad.example", 1), "192.0.2.9", "notbad.example");
            byte[] empty = DnsTestQuery.query(server, "empty.example", 1);
            assertEquals(0, rcode(empty));
            assertEquals(0, ByteBuffer.wrap(empty).getShort(6));

            byte[] moved = DnsTestQuery.query(server, "moved.example", 1);
            byte[] target = new DnsRecord.Cname("sink.example").data();
            assertEquals(1, ByteBuffer.wrap(moved).getShort(6));
            assertArrayEquals(target, Arrays.copyOfRange(moved, moved.length - target.length, moved.length));
            assertEquals(7, ByteBuffer.wrap(moved).getInt(moved.length - target.length - 6));

            assertEquals(3, rcode(DnsTestQuery.query(server, "typed.example", 1)));
            assertEquals(0, rcode(DnsTestQuery.query(server, "typed.example", 16)));
            assertAddress(DnsTestQuery.query(server, "watched.example", 1), "192.0.2.9", "watched.example");
        } finally {
            close(server);
        }
        DatagramSocket elsewhere = listen(vpc());
        try {
            assertAddress(DnsTestQuery.query(elsewhere, "bad.example", 1), "192.0.2.9", "another VPC");
        } finally {
            close(elsewhere);
        }
    }

    @Test
    void theFirstMatchingRuleOfTheFirstGroupDecides() throws Exception {
        String vpc = vpc();
        String later = group(vpc, 300);
        String first = group(vpc, 200);
        rule(later, list("*"), 1, BLOCK + "\"NXDOMAIN\"");
        String good = list("good.example");
        rule(first, good, 20, "\"Action\": \"ALLOW\"");

        DatagramSocket server = listen(vpc);
        try {
            assertAddress(DnsTestQuery.query(server, "good.example", 1), "192.0.2.9", "allowed first");
            assertEquals(3, rcode(DnsTestQuery.query(server, "other.example", 1)));
            assertAddress(DnsTestQuery.query(server, "bucket.localhost.floci.io", 1), LOOPBACK, "Floci's own name");

            rule(first, list("*.example"), 10, BLOCK + "\"NODATA\"");
            byte[] answer = DnsTestQuery.query(server, "good.example", 1);
            assertEquals(0, rcode(answer));
            assertEquals(0, ByteBuffer.wrap(answer).getShort(6));
            call("UpdateFirewallRule", "\"FirewallRuleGroupId\": \"" + first + "\", \"FirewallDomainListId\": \"" + good
                    + "\", \"Priority\": 5");
            assertAddress(DnsTestQuery.query(server, "good.example", 1), "192.0.2.9", "allowed first again");
        } finally {
            close(server);
        }
    }

    /** The resolver behind Floci might read a blocked name where the firewall reads none. */
    @Test
    void aQueryTheFirewallCannotReadGoesOnOnlyWithoutOne() throws Exception {
        String vpc = vpc();
        String group = group(vpc, 200);
        rule(group, list("bad.example"), 10, BLOCK + "\"NXDOMAIN\"");
        byte[] bad = DnsTestQuery.query("bad.example", 1, 1234);
        byte[] twoQuestions = join(DnsTestQuery.query("good.example", 1, 1234),
                Arrays.copyOfRange(bad, 12, bad.length));
        twoQuestions[5] = 2;
        byte[] unknownLabel = DnsTestQuery.query("a.example", 1, 1234);
        unknownLabel[12] = 0x41;
        List<byte[]> unreadable = List.of(twoQuestions, pointers(17), unknownLabel);

        DatagramSocket server = listen(vpc);
        try {
            for (byte[] query : unreadable) {
                byte[] answer = DnsTestQuery.ask(server, query);
                assertEquals(1, rcode(answer));
                assertEquals(12, answer.length);
                assertEquals(1234, ByteBuffer.wrap(answer).getShort());
            }
            assertEquals(3, rcode(DnsTestQuery.ask(server, pointers(16))));
        } finally {
            close(server);
        }
        DatagramSocket elsewhere = listen(vpc());
        try {
            assertAddress(DnsTestQuery.ask(elsewhere, twoQuestions), "192.0.2.9", "two questions");
            assertAddress(DnsTestQuery.ask(elsewhere, pointers(17)), "192.0.2.9", "pointers");
        } finally {
            close(elsewhere);
        }
    }

    /** A query for {@code bad.example} whose name is found over {@code count} pointers, one to the next. */
    private static byte[] pointers(int count) {
        ByteBuffer query = ByteBuffer.allocate(512).put(DnsTestQuery.query("bad.example", 1, 1234), 0, 12);
        int next = 18;
        query.putShort((short) (0xC000 | next)).putShort((short) 1).putShort((short) 1);
        for (int i = 1; i < count; i++) {
            next += 2;
            query.putShort((short) (0xC000 | next));
        }
        query.put(DnsTestQuery.query("bad.example", 1, 1234), 12, 13);
        return Arrays.copyOf(query.array(), query.position());
    }

    private static byte[] join(byte[] first, byte[] second) {
        return ByteBuffer.allocate(first.length + second.length).put(first).put(second).array();
    }

    /** A server on the loopback for clients in {@code vpc}, which answers every name with one address. */
    private DatagramSocket listen(String vpc) throws Exception {
        DnsRecordSource records = name -> Optional.of(DnsAnswer.records(List.of("192.0.2.9"), 60));
        EmbeddedDnsServer dns = new EmbeddedDnsServer(List.of(), List.of(records), List.of(rules),
                List.of(address -> Optional.of(new DnsClientVpcSource.ClientVpc(ACCOUNT, REGION, vpc))));
        DatagramSocket server = vertx.createDatagramSocket(new DatagramSocketOptions().setIpV6(false));
        server.listen(0, LOOPBACK).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        server.handler(packet -> dns.handleQuery(vertx, server, packet.data().getBytes(), packet.sender().host(),
                packet.sender().port(), LOOPBACK));
        return server;
    }

    private static void close(DatagramSocket server) throws Exception {
        server.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private static String vpc() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1)) {
            return ec2.createVpc(r -> r.cidrBlock("10.65.0.0/16")).vpc().vpcId();
        }
    }

    private static String list(String... domains) {
        String id = call("CreateFirewallDomainList", "\"Name\": \"list\", " + token())
                .extract().path("FirewallDomainList.Id");
        call("UpdateFirewallDomains", "\"FirewallDomainListId\": \"" + id + "\", \"Operation\": \"ADD\", "
                + "\"Domains\": [\"" + String.join("\", \"", domains) + "\"]");
        return id;
    }

    private static String group(String vpc, int priority) {
        String id = call("CreateFirewallRuleGroup", "\"Name\": \"group\", " + token())
                .extract().path("FirewallRuleGroup.Id");
        call("AssociateFirewallRuleGroup", "\"Name\": \"link\", " + token() + ", \"FirewallRuleGroupId\": \"" + id
                + "\", \"VpcId\": \"" + vpc + "\", \"Priority\": " + priority);
        return id;
    }

    private static void rule(String group, String list, int priority, String settings) {
        call("CreateFirewallRule", "\"Name\": \"rule\", " + token() + ", \"FirewallRuleGroupId\": \"" + group
                + "\", \"FirewallDomainListId\": \"" + list + "\", \"Priority\": " + priority + ", " + settings);
    }

    private static String token() {
        return "\"CreatorRequestId\": \"" + UUID.randomUUID() + "\"";
    }

    private static ValidatableResponse call(String action, String members) {
        return Route53ResolverRequests.call(action, "{" + members + "}", AUTH).statusCode(200);
    }
}
