package io.floci.aws.services.memorydb;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.VpcResources;
import io.floci.aws.services.elasticache.proxy.SigV4Validator;
import io.floci.aws.services.memorydb.container.MemoryDbContainerManager;
import io.floci.aws.services.memorydb.model.Acl;
import io.floci.aws.services.memorydb.model.Cluster;
import io.floci.aws.services.memorydb.model.MemoryDbParameterGroup;
import io.floci.aws.services.memorydb.model.SubnetGroup;
import io.floci.aws.services.memorydb.model.User;
import io.floci.aws.services.memorydb.proxy.MemoryDbProxyManager;
import io.floci.aws.testing.LegacyOwnerContract;

import java.util.List;
import java.util.Map;

import static org.mockito.Mockito.mock;

/**
 * Clusters, users, ACLs, subnet groups and parameter groups saved before stores kept accounts apart sit under bare
 * keys. Each goes to the account its ARN names; one that names no usable account is the default account's.
 */
class MemoryDbLegacyOwnerTest extends LegacyOwnerContract {

    private static final String KEY = REGION + ":legacy";

    @Override
    protected List<Saved> saved() {
        return List.of(
                Saved.byArn("memorydb-clusters.json", KEY, "memorydb", "cluster/legacy",
                        MemoryDbLegacyOwnerTest::cluster),
                Saved.byArn("memorydb-users.json", KEY, "memorydb", "user/legacy", MemoryDbLegacyOwnerTest::user),
                Saved.byArn("memorydb-acls.json", KEY, "memorydb", "acl/legacy", MemoryDbLegacyOwnerTest::acl),
                Saved.byArn("memorydb-subnet-groups.json", KEY, "memorydb", "subnetgroup/legacy",
                        MemoryDbLegacyOwnerTest::subnetGroup),
                Saved.byArn("memorydb-parameter-groups.json", KEY, "memorydb", "parametergroup/legacy",
                        MemoryDbLegacyOwnerTest::parameterGroup));
    }

    @Override
    protected void start(StorageFactory stores) {
        new MemoryDbService(mock(MemoryDbContainerManager.class), mock(MemoryDbProxyManager.class),
                mock(SigV4Validator.class), stores, mock(EmulatorConfig.class), regions);
        new MemoryDbSubnetGroups(stores, regions, mock(Ec2Service.class), mock(VpcResources.class));
        new MemoryDbParameterGroupService(stores, new MemoryDbParameterCatalog(JacksonConfig.jsonMapper()), regions,
                JacksonConfig.jsonMapper());
    }

    private static Cluster cluster(String arn) {
        Cluster cluster = new Cluster();
        cluster.setName("legacy");
        cluster.setArn(arn);
        return cluster;
    }

    private static User user(String arn) {
        User user = new User();
        user.setName("legacy");
        user.setArn(arn);
        return user;
    }

    private static Acl acl(String arn) {
        Acl acl = new Acl();
        acl.setName("legacy");
        acl.setArn(arn);
        return acl;
    }

    private static SubnetGroup subnetGroup(String arn) {
        SubnetGroup group = new SubnetGroup();
        group.setName("legacy");
        group.setArn(arn);
        return group;
    }

    private static MemoryDbParameterGroup parameterGroup(String arn) {
        return new MemoryDbParameterGroup(null, REGION, "aws", "legacy", arn, "memorydb_redis6", "legacy", "g", 1,
                "v", Map.of(), Map.of());
    }
}
