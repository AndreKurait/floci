package io.floci.aws.services.route53;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.route53.model.AliasTarget;
import io.floci.aws.services.route53.model.ResourceRecordSet;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Permanently closing an account takes its hosted zones out of what Route 53 answers from, and no other account's. */
class Route53AccountPurgeTest {

    private static final String CLOSED = "111111111111";
    private static final String OPEN = "222222222222";
    private static final String TARGET = "one.elb.example.net.";
    private static final String TARGET_ZONE = "ZALB";

    /** The stored files by name, which the service of each account opens in turn. */
    private final Map<String, InMemoryStorage<String, Object>> files = new HashMap<>();

    @Test
    void theAccountsZonesStopAnsweringBeforeTheirRecordsAreDeleted() {
        Route53Service closed = service(CLOSED);
        createZoneWithAlias(closed, "closed.test.");

        closed.purgeAccount(CLOSED);

        assertNull(closed.lookupPublicAlias("api.closed.test."));
        assertEquals(List.of(), closed.publicDnsZones("api.closed.test."));
    }

    @Test
    void aZoneOfTheSameNameInAnotherAccountGoesOnAnsweringAfterARepeatedPurge() {
        createZoneWithAlias(service(CLOSED), "shared.test.");
        Route53Service open = service(OPEN);
        createZoneWithAlias(open, "shared.test.");
        createZoneWithAlias(open, "open.test.");
        assertNull(open.lookupPublicAlias("api.shared.test.").dnsName(), "two zones claim the name");

        open.purgeAccount(CLOSED);
        open.purgeAccount(CLOSED);

        Route53Service.PublicAlias alias = new Route53Service.PublicAlias(TARGET, TARGET_ZONE);
        assertEquals(alias, open.lookupPublicAlias("api.shared.test."));
        assertEquals(alias, open.lookupPublicAlias("api.open.test."));
        files.values().forEach(file -> List.copyOf(file.keys()).stream()
                .filter(key -> key.startsWith(CLOSED + "/")).forEach(file::delete));
        assertEquals(1, open.publicDnsZones("api.shared.test.").size());
        assertEquals(1, open.publicDnsZones("api.open.test.").size());
    }

    private static void createZoneWithAlias(Route53Service service, String name) {
        String zone = service.createHostedZone(name, name, null, null).zone().getId();
        AliasTarget target = new AliasTarget();
        target.setDnsName(TARGET);
        target.setHostedZoneId(TARGET_ZONE);
        ResourceRecordSet alias = new ResourceRecordSet();
        alias.setName("api." + name);
        alias.setType("A");
        alias.setAliasTarget(target);
        service.changeResourceRecordSets(zone, List.of(Map.of("action", "CREATE", "rrs", alias)), null);
    }

    private Route53Service service(String account) {
        StorageFactory factory = mock(StorageFactory.class);
        when(factory.create(anyString(), anyString(), any())).thenAnswer(call -> new AccountAwareStorageBackend<>(
                files.computeIfAbsent(call.getArgument(1), name -> new InMemoryStorage<>()), null, account));
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.Route53ServiceConfig route53 = mock(EmulatorConfig.Route53ServiceConfig.class);
        when(config.defaultAccountId()).thenReturn(account);
        when(config.services()).thenReturn(services);
        when(services.route53()).thenReturn(route53);
        when(route53.defaultNameserver1()).thenReturn(Optional.empty());
        when(route53.defaultNameserver2()).thenReturn(Optional.empty());
        when(route53.defaultNameserver3()).thenReturn(Optional.empty());
        when(route53.defaultNameserver4()).thenReturn(Optional.empty());
        return new Route53Service(factory, config, new RegionResolver("us-east-1", account), mock(Ec2Service.class));
    }
}
