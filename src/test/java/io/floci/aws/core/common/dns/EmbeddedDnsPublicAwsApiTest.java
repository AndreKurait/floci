package io.floci.aws.core.common.dns;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsConfigSource;
import io.floci.core.dns.DnsRecord;
import io.floci.core.dns.DnsTarget;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Locale;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EmbeddedDnsPublicAwsApiTest {
    private static final String CLIENT = "10.87.1.10";
    private static final String CONTROL = "172.17.0.1";
    private static final DnsClientVpcSource.ClientVpc VPC =
            new DnsClientVpcSource.ClientVpc("111111111111", "us-east-1", "vpc-caller");

    @Test
    void publicApisUseNativeRoutingOnlyForKnownVpcClients() {
        EmbeddedDnsServer dns = server(true, List.of(), List.of(), VPC);
        for (String suffix : TlsConfigSource.awsEndpointSuffixes()) {
            String name = "ec2.us-east-1." + suffix;
            assertEquals(List.of(EmulatorConfig.VpcRoutingConfig.PUBLIC_AWS_API_ADDRESS),
                    addresses(dns, name, CLIENT));
            assertEquals(List.of(CONTROL), addresses(dns, name, "172.17.0.20"));
        }
        assertEquals(List.of(CONTROL), addresses(dns, "bucket.localhost.floci.io", CLIENT));
        assertEquals(List.of("10.87.1.10"), addresses(dns, "ip-10-87-1-10.ec2.internal", CLIENT));
        assertEquals(EmbeddedDnsServer.QueryPlan.UPSTREAM,
                dns.planQuery("notamazonaws.com", CLIENT, CONTROL, 1));
        assertTrue(dns.planQuery("ec2.us-east-1.amazonaws.com", CLIENT, CONTROL, 28)
                .answer().orElseThrow().addresses().isEmpty());
    }

    /** As a bridge-mode ECS task: in its container instance's VPC, on Floci's Docker network. */
    @Test
    void aVpcClientWithoutTheVpcsRoutesGetsThePublicApiAsAClientOutsideTheVpcDoes() {
        String outside = "172.17.0.20";
        DnsClientVpcSource clients = address -> outside.equals(address) ? Optional.empty() : Optional.of(VPC);
        DnsClientVpcSource routing = new DnsClientVpcSource() {
            @Override
            public Optional<ClientVpc> vpcForClient(String clientAddress) {
                return Optional.empty();
            }

            @Override
            public boolean hasVpcRoutes(String clientAddress) {
                return CLIENT.equals(clientAddress);
            }
        };
        DnsRecordSource privateZone = new DnsRecordSource() {
            @Override
            public Optional<DnsAnswer> resolveIpv4(String name) {
                return Optional.empty();
            }

            /** A public zone an account named like an AWS endpoint, whose records AWS's own name never answers with. */
            @Override
            public Optional<DnsAnswer> resolveAuthoritative(String name, int type) {
                return List.of("sqs.us-east-1.amazonaws.com", "callback.us-east-1.amazonaws.com").contains(name)
                        ? Optional.of(DnsAnswer.records(List.of("198.51.100.7"), 30).withAuthority("us-east-1.amazonaws.com",
                                new DnsRecord.Soa("ns.example hostmaster.example 1 2 3 4 5"), 60))
                        : Optional.empty();
            }

            @Override
            public Optional<DnsAnswer> resolvePrivate(String name, int type, DnsClientVpcSource.ClientVpc origin) {
                return "kms.us-east-1.amazonaws.com".equals(name) && VPC.equals(origin)
                        ? Optional.of(DnsAnswer.records(List.of("10.87.0.9"), 30)) : Optional.empty();
            }
        };
        EmbeddedDnsServer dns = new EmbeddedDnsServer(List.copyOf(TlsConfigSource.awsEndpointSuffixes()),
                List.of(privateZone), List.of(), List.of(clients, routing), true,
                List.of("api.peer.example", "callback.us-east-1.amazonaws.com"), CONTROL);
        String unrouted = "172.17.0.21";

        for (String name : List.of("sts.us-east-1.amazonaws.com", "sts.us-west-2.amazonaws.com")) {
            assertEquals(List.of(EmulatorConfig.VpcRoutingConfig.PUBLIC_AWS_API_ADDRESS), addresses(dns, name, CLIENT));
            assertEquals(List.of(CONTROL), addresses(dns, name, unrouted));
            // The target of a private zone's CNAME, answered through the zone.
            assertEquals(Optional.of(EmulatorConfig.VpcRoutingConfig.PUBLIC_AWS_API_ADDRESS),
                    dns.emulatorAddress(name, VPC, CLIENT));
            assertEquals(dns.getServerIp(), dns.emulatorAddress(name, VPC, unrouted));
        }
        assertEquals(List.of(EmulatorConfig.VpcRoutingConfig.PUBLIC_AWS_API_ADDRESS), dns.resolveOwnedName(
                "sqs.us-east-1.amazonaws.com", 1, CONTROL, VPC, CLIENT).orElseThrow().addresses());
        assertEquals(List.of(CONTROL), dns.resolveOwnedName(
                "sqs.us-east-1.amazonaws.com", 1, CONTROL, VPC, unrouted).orElseThrow().addresses());
        for (String name : List.of("api.peer.example", "pending.peer.example", "callback.us-east-1.amazonaws.com")) {
            assertEquals(dns.planQuery(name, outside, CONTROL, 1), dns.planQuery(name, unrouted, CONTROL, 1), name);
        }
        assertEquals(dns.resolveOwnedName("callback.us-east-1.amazonaws.com", 1, CONTROL, null, outside),
                dns.resolveOwnedName("callback.us-east-1.amazonaws.com", 1, CONTROL, VPC, unrouted));
        assertEquals(List.of("10.87.0.9"), addresses(dns, "kms.us-east-1.amazonaws.com", unrouted),
                "the VPC's private zones still answer it");
        assertEquals(List.of(CONTROL), addresses(dns, "kms.us-east-1.amazonaws.com", outside));
    }

    @Test
    void disabledRoutingRetainsTheExistingSpoofedAddress() {
        assertEquals(List.of(CONTROL), addresses(server(false, List.of(), List.of(), VPC),
                "ec2.us-east-1.amazonaws.com", CLIENT));
    }

    @Test
    void incompleteVpcIdentityCannotSelectThePublicRoute() {
        for (DnsClientVpcSource.ClientVpc incomplete : List.of(
                new DnsClientVpcSource.ClientVpc("", "us-east-1", "vpc-caller"),
                new DnsClientVpcSource.ClientVpc("111111111111", "", "vpc-caller"),
                new DnsClientVpcSource.ClientVpc("111111111111", "us-east-1", ""))) {
            assertEquals(List.of(CONTROL), addresses(server(true, List.of(), List.of(), incomplete),
                    "ec2.us-east-1.amazonaws.com", CLIENT));
        }
    }

    @Test
    void storedPublicResourceAnswersRetainPrecedence() {
        String hostname = "app-123.us-east-1.elb.amazonaws.com";
        DnsRecordSource frontend = new DnsRecordSource() {
            @Override
            public Optional<DnsAnswer> resolveIpv4(String name) {
                return Optional.empty();
            }

            @Override
            public Optional<DnsAnswer> resolveAuthoritative(String name, int type) {
                return hostname.equals(name)
                        ? Optional.of(DnsAnswer.records(List.of("198.51.100.7"), 30)) : Optional.empty();
            }
        };
        EmbeddedDnsServer dns = server(true, List.of(frontend), List.of(), VPC);
        assertEquals(List.of("198.51.100.7"), addresses(dns, hostname, CLIENT));
        assertEquals(List.of("198.51.100.7"), addresses(dns, hostname, "172.17.0.20"));
    }

    @Test
    void ordinaryForwardingRulesStillResolveOutsideAwsSpoofing() {
        DnsForwardingRule rule = DnsForwardingRule.forwardTo("corp.example",
                List.of(new DnsTarget("10.87.0.53")));
        DnsForwardingRuleSource source = (account, region, vpc) -> List.of(rule);
        EmbeddedDnsServer dns = server(true, List.of(), List.of(source), VPC);
        assertEquals(rule.targets(), dns.planQuery("api.corp.example", CLIENT, CONTROL, 1).ruleTargets());
        assertEquals(List.of(EmulatorConfig.VpcRoutingConfig.PUBLIC_AWS_API_ADDRESS),
                addresses(dns, "EC2.US-EAST-1.AMAZONAWS.COM", CLIENT));
    }

    @Test
    void declaredPeerNamesUseThePublicDestinationOnlyForKnownVpcClients() {
        EmbeddedDnsServer dns = server(true, List.of(), List.of(), VPC, List.of("API.PEER.EXAMPLE."));
        assertEquals(List.of(EmulatorConfig.VpcRoutingConfig.PUBLIC_AWS_API_ADDRESS),
                addresses(dns, "api.peer.example", CLIENT));
        assertEquals(List.of(EmulatorConfig.VpcRoutingConfig.PUBLIC_AWS_API_ADDRESS),
                addresses(dns, "API.PEER.EXAMPLE", CLIENT));
        for (String other : List.of("child.api.peer.example", "notapi.peer.example", "other.example")) {
            assertEquals(EmbeddedDnsServer.QueryPlan.UPSTREAM, dns.planQuery(other, CLIENT, CONTROL, 1));
        }
        assertEquals(EmbeddedDnsServer.QueryPlan.UPSTREAM,
                dns.planQuery("api.peer.example", "172.17.0.20", CONTROL, 1));
        assertTrue(dns.planQuery("api.peer.example", CLIENT, CONTROL, 28)
                .answer().orElseThrow().addresses().isEmpty());
        assertEquals(EmbeddedDnsServer.QueryPlan.UPSTREAM,
                server(false, List.of(), List.of(), VPC, List.of("api.peer.example"))
                        .planQuery("api.peer.example", CLIENT, CONTROL, 1));
    }

    @Test
    void declaredAwsDomainPeersUseUpstreamDnsOutsideTheVpc() {
        for (String suffix : TlsConfigSource.awsEndpointSuffixes()) {
            String name = "callback.staging.us-east-1." + suffix;
            EmbeddedDnsServer dns = server(true, List.of(), List.of(), VPC, List.of(name));
            for (int type : List.of(1, 28)) {
                assertEquals(EmbeddedDnsServer.QueryPlan.UPSTREAM,
                        dns.planQuery(name.toUpperCase(Locale.ROOT), "172.17.0.20", CONTROL, type));
            }
            assertEquals(List.of(EmulatorConfig.VpcRoutingConfig.PUBLIC_AWS_API_ADDRESS),
                    addresses(dns, name, CLIENT));
            assertEquals(List.of(CONTROL), addresses(dns, "child." + name, "172.17.0.20"));
            assertEquals(List.of(CONTROL), addresses(dns, "ec2.us-east-1." + suffix, "172.17.0.20"));
        }
    }

    /** Whoever configures the front door has said where the peers are, so no upstream resolver has to know them. */
    @Test
    void outsideTheVpcADeclaredPeerIsAtTheConfiguredFrontDoor() {
        String frontDoor = "172.18.0.2";
        String outside = "172.17.0.20";
        String callback = "callback.us-east-1.amazonaws.com";
        List<String> peers = List.of("api.peer.example", callback);
        EmbeddedDnsServer dns = server(true, List.of(), List.of(), VPC, peers, frontDoor);
        for (String name : List.of("api.peer.example", "API.PEER.EXAMPLE", callback)) {
            assertEquals(List.of(frontDoor), addresses(dns, name, outside));
            assertEquals(Optional.of(DnsAnswer.noData()), dns.planQuery(name, outside, CONTROL, 28).answer());
            assertEquals(Optional.of(frontDoor), dns.emulatorAddress(name, null), "as the target of a CNAME");
            assertEquals(List.of(EmulatorConfig.VpcRoutingConfig.PUBLIC_AWS_API_ADDRESS), addresses(dns, name, CLIENT));
            assertEquals(Optional.of(EmulatorConfig.VpcRoutingConfig.PUBLIC_AWS_API_ADDRESS),
                    dns.emulatorAddress(name, VPC));
        }
        assertEquals(List.of(CONTROL), addresses(dns, "ec2.us-east-1.amazonaws.com", outside), "Floci serves it itself");
        assertEquals(EmbeddedDnsServer.QueryPlan.UPSTREAM, dns.planQuery("child.api.peer.example", outside, CONTROL, 1));

        DnsRecordSource records = name -> peers.contains(name)
                ? Optional.of(DnsAnswer.records(List.of("198.51.100.7"), 30)) : Optional.empty();
        EmbeddedDnsServer recorded = server(true, List.of(records), List.of(), VPC, peers, frontDoor);
        assertEquals(EmbeddedDnsServer.QueryPlan.UPSTREAM, server(false, List.of(), List.of(), VPC, peers, frontDoor)
                .planQuery("api.peer.example", outside, CONTROL, 1), "without the public API's routing");
        for (String name : peers) {
            assertEquals(List.of("198.51.100.7"), addresses(recorded, name, outside), "a record of its own comes first");
        }
    }

    @Test
    void declaredAwsDomainPeersPreserveOwnedAnswersAndDisabledRouting() {
        String name = "callback.staging.us-east-1.amazonaws.com";
        DnsRecordSource records = host -> name.equals(host)
                ? Optional.of(DnsAnswer.records(List.of("198.51.100.7"), 30)) : Optional.empty();
        assertEquals(List.of("198.51.100.7"),
                addresses(server(true, List.of(records), List.of(), VPC, List.of(name)),
                        name, "172.17.0.20"));
        assertEquals(List.of(CONTROL),
                addresses(server(false, List.of(), List.of(), VPC, List.of(name)),
                        name, "172.17.0.20"));
    }

    @Test
    void nativeRecordsAndForwardingRulesPrecedeDeclaredPeerDefaults() {
        DnsRecordSource records = name -> "api.peer.example".equals(name)
                ? Optional.of(DnsAnswer.records(List.of("10.87.2.7"), 30)) : Optional.empty();
        EmbeddedDnsServer dns = server(true, List.of(records), List.of(), VPC, List.of("api.peer.example"));
        assertEquals(List.of("10.87.2.7"), addresses(dns, "api.peer.example", CLIENT));
        DnsForwardingRule rule = DnsForwardingRule.forwardTo("peer.example",
                List.of(new DnsTarget("10.87.0.53")));
        DnsForwardingRuleSource source = (account, region, vpc) -> List.of(rule);
        assertEquals(rule.targets(), server(true, List.of(records), List.of(source), VPC,
                List.of("api.peer.example")).planQuery("api.peer.example", CLIENT, CONTROL, 1).ruleTargets());
    }

    @Test
    void configuredPublicUpstreamOnlyChangesRecursiveAnswersForKnownVpcClients() {
        EmbeddedDnsServer dns = server(true, List.of(), List.of(), VPC, List.of(), CONTROL);
        assertEquals(EmbeddedDnsServer.QueryPlan.ROUTED_UPSTREAM,
                dns.planQuery("pending.peer.example", CLIENT, CONTROL, 1));
        assertEquals(EmbeddedDnsServer.QueryPlan.UPSTREAM,
                dns.planQuery("pending.peer.example", "172.17.0.20", CONTROL, 1));
        assertEquals(EmbeddedDnsServer.QueryPlan.UPSTREAM,
                server(false, List.of(), List.of(), VPC, List.of(), CONTROL)
                        .planQuery("pending.peer.example", CLIENT, CONTROL, 1));
        DnsClientVpcSource.ClientVpc incomplete =
                new DnsClientVpcSource.ClientVpc("", "us-east-1", "vpc-caller");
        assertEquals(EmbeddedDnsServer.QueryPlan.UPSTREAM,
                server(true, List.of(), List.of(), incomplete, List.of(), CONTROL)
                        .planQuery("pending.peer.example", CLIENT, CONTROL, 1));
        assertEquals(List.of(EmulatorConfig.VpcRoutingConfig.PUBLIC_AWS_API_ADDRESS),
                addresses(dns, "sts.us-east-1.amazonaws.com", CLIENT));
    }

    @Test
    void nativeRecordsPrivateZonesAndResolverRulesPrecedeThePublicUpstream() {
        DnsRecordSource records = new DnsRecordSource() {
            @Override
            public Optional<DnsAnswer> resolveIpv4(String name) {
                return "native.peer.example".equals(name)
                        ? Optional.of(DnsAnswer.records(List.of(CONTROL), 30)) : Optional.empty();
            }

            @Override
            public Optional<DnsAnswer> resolvePrivate(String name, int type,
                                                       DnsClientVpcSource.ClientVpc origin) {
                return "sts.us-east-1.amazonaws.com".equals(name)
                        ? Optional.of(DnsAnswer.records(List.of(CONTROL), 30)) : Optional.empty();
            }
        };
        DnsForwardingRule rule = DnsForwardingRule.forwardTo("corp.example",
                List.of(new DnsTarget("10.87.0.53")));
        DnsForwardingRuleSource rules = (account, region, vpc) -> List.of(rule);
        EmbeddedDnsServer dns = server(true, List.of(records), List.of(rules), VPC, List.of(), CONTROL);
        assertEquals(List.of(CONTROL), addresses(dns, "native.peer.example", CLIENT));
        assertEquals(List.of(CONTROL), addresses(dns, "sts.us-east-1.amazonaws.com", CLIENT));
        assertEquals(EmbeddedDnsServer.QueryPlan.forwardingTo(rule.targets()),
                dns.planQuery("api.corp.example", CLIENT, CONTROL, 1));
    }

    /** A peer is served outside Floci, so nobody enters its record in the zone that Floci holds. */
    @Test
    void aZoneWithoutARecordForADeclaredPeerDoesNotDenyThePeer() {
        DnsRecord.Soa soa = new DnsRecord.Soa("ns.example hostmaster.example 1 2 3 4 5");
        DnsRecordSource zone = new DnsRecordSource() {
            @Override
            public Optional<DnsAnswer> resolveIpv4(String name) {
                return Optional.empty();
            }

            @Override
            public Optional<DnsAnswer> resolveAuthoritative(String name, int type) {
                DnsAnswer answer = switch (name) {
                    case "entered.peer.example" -> DnsAnswer.records(List.of("198.51.100.7"), 30);
                    case "peer.example" -> DnsAnswer.noData();
                    default -> DnsAnswer.nxDomain();
                };
                return Optional.of(answer.withAuthority("peer.example", soa, 60));
            }
        };
        List<String> peers = List.of("peer.example", "api.peer.example", "entered.peer.example");
        EmbeddedDnsServer dns = server(true, List.of(zone), List.of(), VPC, peers);
        String outside = "172.17.0.20";
        assertEquals(List.of(EmulatorConfig.VpcRoutingConfig.PUBLIC_AWS_API_ADDRESS),
                addresses(dns, "peer.example", CLIENT), "the zone's own name, where it has only SOA and NS");
        assertEquals(EmbeddedDnsServer.QueryPlan.UPSTREAM, dns.planQuery("peer.example", outside, CONTROL, 1));
        assertEquals(List.of("172.18.0.2"), addresses(server(true, List.of(zone), List.of(), VPC, peers, "172.18.0.2"),
                "peer.example", outside));
        for (int type : List.of(16, 28)) {
            assertEquals("peer.example", dns.planQuery("peer.example", outside, CONTROL, type)
                    .answer().orElseThrow().authority().name(), "the zone itself says that it has no such record");
        }
        assertEquals(List.of(EmulatorConfig.VpcRoutingConfig.PUBLIC_AWS_API_ADDRESS),
                addresses(dns, "API.peer.example", CLIENT));
        assertEquals(EmbeddedDnsServer.QueryPlan.UPSTREAM, dns.planQuery("API.peer.example", outside, CONTROL, 1));
        assertEquals(Optional.empty(), dns.resolveOwnedName("api.peer.example", 1, CONTROL, VPC, CLIENT));
        for (String client : List.of(CLIENT, outside)) {
            assertEquals(List.of("198.51.100.7"), addresses(dns, "entered.peer.example", client));
            assertEquals(3, dns.planQuery("undeclared.peer.example", client, CONTROL, 1)
                    .answer().orElseThrow().responseCode());
        }
    }

    @Test
    void exactPeerNamesSupportSingleLabelsAndUnderscoresWithoutSuffixExpansion() {
        for (String name : List.of("peer", "peer_service.example", "_peer", "123",
                "1.2.3.999", "x".repeat(63) + ".example")) {
            EmbeddedDnsServer dns = server(true, List.of(), List.of(), VPC, List.of(name));
            assertEquals(List.of(EmulatorConfig.VpcRoutingConfig.PUBLIC_AWS_API_ADDRESS),
                    addresses(dns, name, CLIENT));
            assertEquals(EmbeddedDnsServer.QueryPlan.UPSTREAM,
                    dns.planQuery("child." + name, CLIENT, CONTROL, 1));
            assertEquals(EmbeddedDnsServer.QueryPlan.UPSTREAM,
                    dns.planQuery(name, "172.17.0.20", CONTROL, 1));
        }
    }

    @Test
    void publicPeerNamesRejectWildcardsAddressesAndMalformedConfiguration() {
        for (String invalid : List.of("*", "*.peer.example", "https://peer.example", "127.0.0.1",
                "peer.example:443", "-peer.example", "peer-.example", "peer..example", "peer.example\n",
                "x".repeat(64) + ".example")) {
            assertThrows(IllegalArgumentException.class,
                    () -> server(true, List.of(), List.of(), VPC, List.of(invalid)), invalid);
        }
    }

    private static EmbeddedDnsServer server(boolean enabled, List<DnsRecordSource> records,
                                            List<DnsForwardingRuleSource> rules,
                                            DnsClientVpcSource.ClientVpc identity) {
        return server(enabled, records, rules, identity, List.of());
    }

    private static EmbeddedDnsServer server(boolean enabled, List<DnsRecordSource> records,
                                            List<DnsForwardingRuleSource> rules,
                                            DnsClientVpcSource.ClientVpc identity, List<String> publicHosts) {
        return server(enabled, records, rules, identity, publicHosts, null);
    }

    private static EmbeddedDnsServer server(boolean enabled, List<DnsRecordSource> records,
                                            List<DnsForwardingRuleSource> rules,
                                            DnsClientVpcSource.ClientVpc identity, List<String> publicHosts,
                                            String publicUpstream) {
        DnsClientVpcSource clients = address -> CLIENT.equals(address)
                ? Optional.of(identity) : Optional.empty();
        return new EmbeddedDnsServer(List.copyOf(TlsConfigSource.awsEndpointSuffixes()),
                records, rules, List.of(clients), enabled, publicHosts, publicUpstream);
    }

    private static List<String> addresses(EmbeddedDnsServer server, String name, String client) {
        return server.planQuery(name, client, CONTROL, 1).answer().orElseThrow().addresses();
    }

    @Test
    void declaredAwsDomainPeersKeepOwnedNegativeAnswersOutsideTheVpc() {
        String name = "callback.staging.us-east-1.amazonaws.com";
        for (DnsAnswer answer : List.of(DnsAnswer.refused(), DnsAnswer.noData(), DnsAnswer.nxDomain())) {
            DnsRecordSource records = host -> name.equals(host) ? Optional.of(answer) : Optional.empty();
            EmbeddedDnsServer dns = server(true, List.of(records), List.of(), VPC, List.of(name));
            assertEquals(answer, dns.planQuery(name, "172.17.0.20", CONTROL, 1).answer().orElseThrow());
        }
    }
}
