package io.floci.aws.services.rds;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.rds.container.RdsContainerManager;
import io.floci.aws.services.rds.model.DbCluster;
import io.floci.aws.services.rds.model.DbInstance;
import io.floci.aws.services.rds.model.DbInstanceStatus;
import io.floci.aws.services.rds.proxy.RdsProxyManager;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/** The stores of one Floci, which can be copied at any moment to start another one on what a stop leaves behind. */
final class RdsDisk {

    static final String INSTANCES = "rds-instances.json";
    static final String CLUSTERS = "rds-clusters.json";
    static final String UNFINISHED = "rds-unfinished-copies.json";
    static final String VOLUME_SETUPS = "rds-volume-setups.json";
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "123456789012";
    private static final JsonMapper MAPPER = JacksonConfig.jsonMapper();

    final Map<String, AccountAwareStorageBackend<Object>> stores = new HashMap<>();
    private final Map<String, TypeReference<Map<String, Object>>> types = new HashMap<>();

    StorageFactory factory() {
        StorageFactory factory = mock(StorageFactory.class);
        when(factory.create(eq("rds"), any(), any())).thenAnswer(call -> {
            String name = call.getArgument(1);
            types.put(name, call.getArgument(2));
            return stores.computeIfAbsent(name, ignored -> spy(AccountAwareStorageBackend.inMemory(ACCOUNT)));
        });
        return factory;
    }

    /** What a Floci that stops at this moment leaves behind. */
    RdsDisk copy() {
        RdsDisk copy = new RdsDisk();
        copy.types.putAll(types);
        stores.forEach((name, store) -> {
            AccountAwareStorageBackend<Object> copied = AccountAwareStorageBackend.inMemory(ACCOUNT);
            MAPPER.readValue(MAPPER.writeValueAsString(store.scanAllAccountsWithRawKeys()), types.get(name))
                    .forEach((key, value) -> copied.putForAccount(key.substring(0, 12), key.substring(13), value));
            copy.stores.put(name, copied);
        });
        return copy;
    }

    DbInstance copiedInstance() {
        return stores.get(INSTANCES).scanAllAccounts().stream().map(DbInstance.class::cast)
                .filter(instance -> !"source".equals(instance.getDbInstanceIdentifier())).findFirst().orElseThrow();
    }

    DbCluster copiedCluster() {
        return stores.get(CLUSTERS).scanAllAccounts().stream().map(DbCluster.class::cast)
                .filter(cluster -> !"source".equals(cluster.getDbClusterIdentifier())).findFirst().orElseThrow();
    }

    boolean hasTheCopy(boolean cluster) {
        return stores.get(cluster ? CLUSTERS : INSTANCES).scanAllAccounts().size() > 1;
    }

    DbInstanceStatus statusOfTheCopy(boolean cluster) {
        return cluster ? copiedCluster().getStatus() : copiedInstance().getStatus();
    }

    List<Object> unfinished() {
        return stores.get(UNFINISHED).scanAllAccounts();
    }

    /** The volumes noted as still being set up. */
    List<Object> volumeSetups() {
        return stores.get(VOLUME_SETUPS).scanAllAccounts();
    }

    RdsService service(RdsContainerManager containers, RdsProxyManager proxies, Ec2Service ec2, EmulatorConfig config) {
        return new RdsService(containers, proxies, ec2, new RegionResolver(REGION, ACCOUNT), config, factory(), null,
                null, null, null, null, null);
    }

    static EmulatorConfig config() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        when(config.services().rds().proxyBasePort()).thenReturn(7000);
        when(config.services().rds().proxyMaxPort()).thenReturn(7099);
        when(config.services().rds().mock()).thenReturn(false);
        return config;
    }

    /** An EC2 with a default VPC of two subnets. */
    static Ec2Service ec2Service() {
        Ec2Service ec2 = mock(Ec2Service.class);
        when(ec2.resolveDefaultVpcId(any())).thenReturn("vpc-default");
        when(ec2.describeSubnets(any(), anyList(), any())).thenAnswer(call -> List.of("a", "b").stream()
                .map(zone -> {
                    Subnet subnet = new Subnet();
                    subnet.setSubnetId("subnet-" + zone);
                    subnet.setVpcId("vpc-default");
                    subnet.setAvailabilityZone(call.getArgument(0) + zone);
                    return subnet;
                }).toList());
        return ec2;
    }
}
