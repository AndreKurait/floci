package io.floci.aws.services.memorydb;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.VpcResource;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.elasticache.proxy.SigV4Validator;
import io.floci.aws.services.memorydb.container.MemoryDbContainerHandle;
import io.floci.aws.services.memorydb.container.MemoryDbContainerManager;
import io.floci.aws.services.memorydb.model.Acl;
import io.floci.aws.services.memorydb.model.AuthMode;
import io.floci.aws.services.memorydb.model.Cluster;
import io.floci.aws.services.memorydb.model.ClusterStatus;
import io.floci.aws.services.memorydb.model.User;
import io.floci.aws.services.memorydb.proxy.MemoryDbAuthProxy;
import io.floci.aws.services.memorydb.proxy.MemoryDbProxyManager;
import io.floci.aws.testing.Ec2ServiceFixtures;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.NamedVpcs;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class MemoryDbServiceTest {

    private MemoryDbService service;
    private MemoryDbGroupService groups;
    private MemoryDbContainerManager containerManager;
    private MemoryDbProxyManager proxyManager;
    private SigV4Validator sigV4Validator;
    private EmulatorConfig.MemoryDbServiceConfig mdbConfig;
    private EmulatorConfig config;
    private RegionResolver regionResolver;

    @BeforeEach
    void setUp() {
        containerManager = mock(MemoryDbContainerManager.class);
        proxyManager = mock(MemoryDbProxyManager.class);
        sigV4Validator = mock(SigV4Validator.class);
        when(sigV4Validator.admits(any(), any(), any(), any(), any())).thenCallRealMethod();
        StorageFactory storageFactory = mock(StorageFactory.class);
        config = mock(EmulatorConfig.class);
        regionResolver = new RegionResolver("us-east-1", "000000000000");

        EmulatorConfig.ServicesConfig servicesConfig = mock(EmulatorConfig.ServicesConfig.class);
        mdbConfig = mock(EmulatorConfig.MemoryDbServiceConfig.class);
        when(config.services()).thenReturn(servicesConfig);
        when(servicesConfig.memorydb()).thenReturn(mdbConfig);
        when(mdbConfig.proxyBasePort()).thenReturn(16400);
        when(mdbConfig.proxyMaxPort()).thenReturn(16419);
        when(mdbConfig.defaultImage()).thenReturn("valkey/valkey:8");
        when(config.hostname()).thenReturn(Optional.of("localhost"));

        when(storageFactory.create(anyString(), anyString(), any())).thenAnswer(inv -> AccountAwareStorageBackend.inMemory("000000000000"));
        when(containerManager.tryStart(anyString(), anyString(), any(), anyString(), anyString(), anyString()))
                .thenReturn(new MemoryDbContainerHandle("cid", "cluster", "localhost", 6379));
        doNothing().when(proxyManager).startProxy(anyString(), anyBoolean(), anyInt(), anyString(), anyInt(), any());

        groups = new MemoryDbGroupService(storageFactory, regionResolver, mock(Ec2Service.class), new NamedVpcs());
        service = new MemoryDbService(containerManager, proxyManager, sigV4Validator,
                storageFactory, config, regionResolver, groups);
    }

    @Test
    void recreatedPersistentClusterDoesNotReuseRetainedDataVolume() {
        EmulatorConfig.StorageConfig storage = mock(EmulatorConfig.StorageConfig.class);
        when(config.storage()).thenReturn(storage);
        when(storage.mode()).thenReturn("persistent");
        when(containerManager.tryStart(anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(new MemoryDbContainerHandle("cid", "durable", "localhost", 6379));
        Cluster spec = new Cluster();
        spec.setName("durable");
        spec.setAclName("open-access");

        Cluster first = service.createCluster(spec, "us-east-1");
        service.deleteCluster("durable", "us-east-1");
        Cluster replacement = service.createCluster(spec, "us-east-1");

        assertNotEquals(first.getVolumeId(), replacement.getVolumeId());
        verify(containerManager).removeStorage("000000000000-us-east-1-durable", first.getVolumeId());
        verify(containerManager).tryStart(eq("000000000000-us-east-1-durable"), eq("valkey/valkey:8"),
                eq(first.getVolumeId()), eq("000000000000"), eq("us-east-1"), eq("durable"));
        verify(containerManager).tryStart(eq("000000000000-us-east-1-durable"), eq("valkey/valkey:8"),
                eq(replacement.getVolumeId()), eq("000000000000"), eq("us-east-1"), eq("durable"));
    }

    /** Two deletes of one cluster can overlap: the slower one ends when the name may be another cluster's. */
    @Test
    void aDeleteThatEndsLateLeavesAClusterCreatedSinceUnderTheName() {
        service.createCluster(openCluster("orders"), "us-east-1");
        AtomicReference<Cluster> since = new AtomicReference<>();
        AtomicInteger stops = new AtomicInteger();
        doAnswer(inv -> {
            if (stops.incrementAndGet() == 1) {
                service.deleteCluster("orders", "us-east-1");
                since.set(service.createCluster(openCluster("orders"), "us-east-1"));
            }
            return null;
        }).when(containerManager).stop(any());

        service.deleteCluster("orders", "us-east-1");

        assertSame(since.get(), service.getCluster("orders", "us-east-1"));
        assertEquals(ClusterStatus.AVAILABLE, since.get().getStatus());
        assertNotEquals(since.get().getProxyPort(),
                service.createCluster(openCluster("other"), "us-east-1").getProxyPort(),
                "The port of the cluster that runs must stay taken");
    }

    @Test
    void anUpdateThatWaitedForTheDeleteDoesNotStoreTheClusterAgain() throws InterruptedException {
        AtomicReference<RuntimeException> refusal = new AtomicReference<>();
        Thread update = new Thread(() -> {
            try {
                service.updateCluster("orders", "changed", "us-east-1");
            } catch (RuntimeException e) {
                refusal.set(e);
            }
        });
        InMemoryStorage<String, Cluster> clusters = new InMemoryStorage<>() {
            @Override
            public void delete(String key) {
                update.start();
                while (update.isAlive() && update.getState() != Thread.State.BLOCKED) {
                    Thread.onSpinWait();
                }
                super.delete(key);
            }
        };
        service = new MemoryDbService(containerManager, proxyManager, sigV4Validator,
                new InMemoryStorageFactory("000000000000").withStore("memorydb-clusters.json", clusters),
                config, regionResolver, groups);
        service.createCluster(openCluster("orders"), "us-east-1");

        service.deleteCluster("orders", "us-east-1");
        update.join();

        assertEquals("ClusterNotFoundFault", assertInstanceOf(AwsException.class, refusal.get()).getErrorCode());
        assertEquals(List.of(), List.copyOf(service.describeClusters(null, "us-east-1")));
    }

    @Test
    void aTagCallBesideADeleteDoesNotStoreTheClusterAgain() throws InterruptedException {
        AtomicReference<Thread> besideTheNextWrite = new AtomicReference<>();
        InMemoryStorage<String, Cluster> clusters = new InMemoryStorage<>() {
            @Override
            public void put(String key, Cluster cluster) {
                Thread beside = besideTheNextWrite.getAndSet(null);
                if (beside != null) {
                    beside.start();
                    while (beside.isAlive() && beside.getState() != Thread.State.BLOCKED) {
                        Thread.onSpinWait();
                    }
                }
                super.put(key, cluster);
            }
        };
        service = new MemoryDbService(containerManager, proxyManager, sigV4Validator,
                new InMemoryStorageFactory("000000000000").withStore("memorydb-clusters.json", clusters),
                config, regionResolver, groups);
        String arn = service.createCluster(openCluster("orders"), "us-east-1").getArn();
        Thread delete = new Thread(() -> service.deleteCluster("orders", "us-east-1"));
        besideTheNextWrite.set(delete);

        service.tagResource(arn, Map.of("team", "orders"));
        delete.join();

        assertNull(besideTheNextWrite.get());
        assertEquals(List.of(), List.copyOf(service.describeClusters(null, "us-east-1")));
    }

    private static Cluster openCluster(String name) {
        Cluster spec = new Cluster();
        spec.setName(name);
        spec.setAclName("open-access");
        return spec;
    }

    @Test
    void createAndDescribeCluster() {
        Cluster spec = new Cluster();
        spec.setName("my-cluster");
        spec.setNodeType("db.t4g.small");
        spec.setAclName("open-access");
        Cluster created = service.createCluster(spec, "us-east-1");

        assertEquals("my-cluster", created.getName());
        assertEquals(ClusterStatus.AVAILABLE, created.getStatus());
        assertEquals("arn:aws:memorydb:us-east-1:000000000000:cluster/my-cluster", created.getArn());
        assertEquals("localhost", created.getClusterEndpoint().address());

        assertEquals(1, service.describeClusters("my-cluster").size());
        assertEquals(1, service.describeClusters(null).size());
    }

    @Test
    void duplicateClusterRejected() {
        Cluster spec = new Cluster();
        spec.setName("dupe");
        spec.setAclName("open-access");
        service.createCluster(spec, "us-east-1");

        Cluster again = new Cluster();
        again.setName("dupe");
        again.setAclName("open-access");
        assertThrows(AwsException.class, () -> service.createCluster(again, "us-east-1"));
    }

    @Test
    void deleteClusterRemovesIt() {
        Cluster spec = new Cluster();
        spec.setName("temp");
        spec.setAclName("open-access");
        service.createCluster(spec, "us-east-1");

        service.deleteCluster("temp");

        assertThrows(AwsException.class, () -> service.getCluster("temp"));
    }

    @Test
    void tagAndUntagResource() {
        Cluster spec = new Cluster();
        spec.setName("tagged");
        spec.setAclName("open-access");
        Cluster created = service.createCluster(spec, "us-east-1");
        String arn = created.getArn();

        service.tagResource(arn, Map.of("env", "dev"));
        assertEquals("dev", service.listTags(arn).get("env"));

        service.untagResource(arn, List.of("env"));
        assertFalse(service.listTags(arn).containsKey("env"));
    }

    /**
     * Each map of tags MemoryDB answers is a copy: changing it leaves the stored tags as they are, and a later tag
     * change leaves an earlier answer as it was, so IAM's read of them ({@code storedTags}) can neither change them nor
     * see them change under it.
     */
    @Test
    void theTagsAnsweredAreCopiesOfTheStoredOnes() {
        User userSpec = new User();
        userSpec.setName("copy-user");
        userSpec.setAuthMode(AuthMode.PASSWORD);
        userSpec.setPasswords(List.of("passwordpassword1"));
        userSpec.setAccessString("on ~* +@all");
        userSpec.setTags(new LinkedHashMap<>(Map.of("team", "red")));
        String arn = service.createUser(userSpec, "us-east-1").getArn();

        Map<String, String> listed = service.listTags(arn);
        Map<String, String> stored = service.storedTags(arn);
        Map<String, String> tagged = service.tagResource(arn, Map.of("env", "dev"));
        Map<String, String> untagged = service.untagResource(arn, List.of("env"));
        for (Map<String, String> answer : List.of(listed, stored, tagged, untagged)) {
            answer.put("forged", "yes");
        }

        assertEquals(Map.of("team", "red"), service.listTags(arn));
        assertEquals(Map.of("team", "red"), service.storedTags(arn));
        service.tagResource(arn, Map.of("later", "change"));
        assertEquals(Map.of("team", "red", "forged", "yes"), listed);
        assertEquals(Map.of("team", "red", "env", "dev", "forged", "yes"), tagged);
    }

    @Test
    void usersAndAclsKeepCreateTagsAndCanBeTagged() {
        User userSpec = new User();
        userSpec.setName("tag-user");
        userSpec.setAuthMode(AuthMode.PASSWORD);
        userSpec.setPasswords(List.of("passwordpassword1"));
        userSpec.setAccessString("on ~* +@all");
        userSpec.setTags(new LinkedHashMap<>(Map.of("team", "red")));
        String userArn = service.createUser(userSpec, "us-east-1").getArn();

        Acl aclSpec = new Acl();
        aclSpec.setName("tag-acl");
        aclSpec.setUserNames(List.of("tag-user"));
        aclSpec.setTags(new LinkedHashMap<>(Map.of("team", "red")));
        String aclArn = service.createAcl(aclSpec, "us-east-1").getArn();

        assertEquals(Map.of("team", "red"), service.listTags(userArn));
        assertEquals(Map.of("team", "red"), service.listTags(aclArn));

        service.tagResource(userArn, Map.of("env", "dev"));
        assertEquals(Map.of(), service.untagResource(aclArn, List.of("team")));
        assertEquals(Map.of("team", "red", "env", "dev"), service.listTags(userArn));
        assertEquals(Map.of(), service.listTags(aclArn));

        AwsException absent = assertThrows(AwsException.class,
                () -> service.untagResource(userArn, List.of("team", "absent")));
        assertEquals("TagNotFoundFault", absent.jsonType());
        assertEquals("Failing request. These tags are not present : absent", absent.getMessage());
        assertEquals(400, absent.getHttpStatus());
        assertEquals(Map.of("team", "red", "env", "dev"), service.listTags(userArn));
        assertEquals(Map.of("env", "dev"), service.untagResource(userArn, List.of("team")));
    }

    @Test
    void unknownUserOrAclArnRaisesItsNotFoundFault() {
        AwsException user = assertThrows(AwsException.class,
                () -> service.listTags("arn:aws:memorydb:us-east-1:000000000000:user/missing"));
        assertEquals("UserNotFoundFault", user.jsonType());
        AwsException acl = assertThrows(AwsException.class,
                () -> service.tagResource("arn:aws:memorydb:us-east-1:000000000000:acl/missing", Map.of("env", "dev")));
        assertEquals("ACLNotFoundFault", acl.jsonType());
    }

    @Test
    void notFoundFaultsAnswer400() {
        String arn = "arn:aws:memorydb:us-east-1:000000000000:";
        assertNotFoundFault("ClusterNotFoundFault", () -> service.getCluster("missing", "us-east-1"));
        assertNotFoundFault("ClusterNotFoundFault", () -> service.listTags(arn + "cluster/missing"));
        assertNotFoundFault("ParameterGroupNotFoundFault", () -> service.listTags(arn + "parametergroup/missing"));
        assertNotFoundFault("SubnetGroupNotFoundFault", () -> service.listTags(arn + "subnetgroup/missing"));
        assertNotFoundFault("UserNotFoundFault", () -> service.describeUsers("missing", "us-east-1"));
        assertNotFoundFault("UserNotFoundFault", () -> service.deleteUser("missing", "us-east-1"));
        assertNotFoundFault("UserNotFoundFault", () -> service.createAcl(acl("an-acl", "missing"), "us-east-1"));
        assertNotFoundFault("UserNotFoundFault", () -> service.listTags(arn + "user/missing"));
        assertNotFoundFault("ACLNotFoundFault", () -> service.describeAcls("missing", "us-east-1"));
        assertNotFoundFault("ACLNotFoundFault", () -> service.deleteAcl("missing", "us-east-1"));
        assertNotFoundFault("ACLNotFoundFault",
                () -> service.createCluster(cluster("a-cluster", "missing"), "us-east-1"));
        assertNotFoundFault("ACLNotFoundFault", () -> service.listTags(arn + "acl/missing"));
    }

    /** IAM checks such a request on the resource of that name, and not on all of them. */
    @Test
    void aBlankNamesNoResourceAndDoesNotListThem() {
        assertNotFoundFault("InvalidParameterValueException", () -> service.describeClusters(" ", "us-east-1"));
        assertNotFoundFault("UserNotFoundFault", () -> service.describeUsers(" ", "us-east-1"));
        assertNotFoundFault("ACLNotFoundFault", () -> service.describeAcls(" ", "us-east-1"));
        assertFalse(service.describeUsers("", "us-east-1").isEmpty());
    }

    @Test
    void anArnOfAnotherAccountRegionOrPartitionIsRefused() {
        for (String arn : List.of("arn:aws:memorydb:eu-west-1:000000000000:cluster/orders",
                "arn:aws:memorydb:us-east-1:111111111111:cluster/orders",
                "arn:aws-cn:memorydb:us-east-1:000000000000:cluster/orders")) {
            AwsException refused = assertThrows(AwsException.class, () -> service.listTags(arn));
            assertEquals("InvalidParameterValueException", refused.jsonType(), arn);
            assertEquals(Map.of(), service.storedTags(arn));
        }
    }

    // Catches: a policy decided on the tags of a group of another account, Region or partition with the same name.
    @Test
    void iamReadsTheTagsOfExactlyTheParameterGroupNamed() {
        String arn = service.createParameterGroup("orders", "memorydb_valkey7", null, Map.of("team", "blue"),
                "us-east-1").arn();

        assertEquals(Map.of("team", "blue"), service.storedTags(arn));
        for (String other : List.of(arn.replace("000000000000", "111111111111"), arn.replace("us-east-1", "eu-west-1"),
                arn.replace("arn:aws:", "arn:aws-cn:"), arn + "/more", "*")) {
            assertEquals(Map.of(), service.storedTags(other), other);
        }
        assertEquals(Map.of(), service.storedTags(null));
    }

    /** An earlier Floci stored the name as the request had it. */
    @Test
    void aGroupIsInUseByAClusterThatNamesItInCapitals() {
        service.createParameterGroup("orders", "memorydb_valkey7", null, null, "us-east-1");
        Cluster cluster = cluster("a-cluster", "open-access");
        cluster.setEngine("valkey");
        cluster.setEngineVersion("7.2");
        cluster.setParameterGroupName("orders");
        service.createCluster(cluster, "us-east-1").setParameterGroupName("ORDERS");
        assertEquals("ORDERS", service.describeClusters("a-cluster", "us-east-1").iterator().next()
                .getParameterGroupName());

        AwsException refused = assertThrows(AwsException.class,
                () -> service.deleteParameterGroup("orders", "us-east-1"));

        assertEquals("InvalidParameterGroupStateFault", refused.jsonType());
    }

    @Test
    void aGroupBeingTakenByAClusterIsNotDeleted() {
        service.createParameterGroup("orders", "memorydb_valkey7", null, null, "us-east-1");
        try (MemoryDbGroupService.Hold first = groups.hold("us-east-1", "valkey", "7.2", "ORDERS", null)) {
            assertEquals("orders", first.parameterGroup());
            groups.hold("us-east-1", "valkey", "7.2", "orders", null).close();
            AwsException refused = assertThrows(AwsException.class,
                    () -> service.deleteParameterGroup("orders", "us-east-1"));
            assertEquals("InvalidParameterGroupStateFault", refused.jsonType());
        }
        service.deleteParameterGroup("orders", "us-east-1");
    }

    @Test
    void malformedOrOtherServiceArnRaisesInvalidArnFault() {
        for (String arn : List.of("not-an-arn", "arn:aws:s3:::bucket")) {
            for (Executable call : List.<Executable>of(
                    () -> service.listTags(arn),
                    () -> service.tagResource(arn, Map.of("env", "dev")),
                    () -> service.untagResource(arn, List.of("env")))) {
                AwsException ex = assertThrows(AwsException.class, call);
                assertEquals("InvalidARNFault", ex.jsonType(), arn);
                assertEquals(400, ex.getHttpStatus(), arn);
            }
        }
    }

    @Test
    void openAccessClusterRequiresNoAuth() {
        Cluster spec = new Cluster();
        spec.setName("open");
        spec.setAclName("open-access");
        service.createCluster(spec, "us-east-1");

        // open-access maps to the no-auth path: any AUTH attempt is accepted
        assertTrue(service.authenticate("open", null, "anything"));
    }

    @Test
    void passwordAuthResolvesThroughAclUser() {
        User userSpec = new User();
        userSpec.setName("app-user");
        userSpec.setAuthMode(AuthMode.PASSWORD);
        userSpec.setPasswords(List.of("s3cret"));
        userSpec.setAccessString("on ~* +@all");
        service.createUser(userSpec, "us-east-1");

        Acl aclSpec = new Acl();
        aclSpec.setName("app-acl");
        aclSpec.setUserNames(List.of("app-user"));
        service.createAcl(aclSpec, "us-east-1");

        Cluster spec = new Cluster();
        spec.setName("secure");
        spec.setAclName("app-acl");
        service.createCluster(spec, "us-east-1");

        assertTrue(service.authenticate("secure", "app-user", "s3cret"));
        assertFalse(service.authenticate("secure", "app-user", "wrong"));
        assertFalse(service.authenticate("secure", "unknown-user", "s3cret"));
    }

    @Test
    void theProxyOfAClusterWithAnAclOfItsOwnGetsItsMembersAccessStrings() {
        User userSpec = new User();
        userSpec.setName("reader");
        userSpec.setAuthMode(AuthMode.PASSWORD);
        userSpec.setPasswords(List.of("s3cret"));
        userSpec.setAccessString("on ~app:* -@all +get");
        service.createUser(userSpec, "us-east-1");
        legacyAcl("reader-acl", "default", "reader");
        Cluster spec = new Cluster();
        spec.setName("reads");
        spec.setAclName("reader-acl");

        service.createCluster(spec, "us-east-1");

        MemoryDbAuthProxy.AuthValidator validator = startedProxyValidator();
        assertTrue(validator.enforcesAccessStrings());
        assertEquals("on ~app:* -@all +get", validator.accessString("reader"));
        assertEquals("on ~* &* +@all", validator.accessString("default"));
        assertNull(validator.accessString("stranger"), "a user the ACL does not hold has no access string");
        assertTrue(validator.authenticate("reader", "s3cret"));
    }

    @Test
    void theProxyOfAnOpenAccessClusterLeavesItsSessionsUnrestricted() {
        Cluster spec = new Cluster();
        spec.setName("open");
        spec.setAclName("open-access");

        service.createCluster(spec, "us-east-1");

        assertFalse(startedProxyValidator().enforcesAccessStrings());
    }

    @Test
    void theProxyOfAClusterKnowsWhichOfItsAclUsersSignInWithIam() {
        User iamSpec = new User();
        iamSpec.setName("iam-user");
        iamSpec.setAuthMode(AuthMode.IAM);
        iamSpec.setAccessString("on ~* +@all");
        service.createUser(iamSpec, "us-east-1");
        User passwordSpec = new User();
        passwordSpec.setName("reader");
        passwordSpec.setAuthMode(AuthMode.PASSWORD);
        passwordSpec.setPasswords(List.of("s3cret"));
        passwordSpec.setAccessString("on ~app:* -@all +get");
        service.createUser(passwordSpec, "us-east-1");
        Acl aclSpec = new Acl();
        aclSpec.setName("mixed-acl");
        aclSpec.setUserNames(List.of("iam-user", "reader"));
        service.createAcl(aclSpec, "us-east-1");
        Cluster spec = new Cluster();
        spec.setName("mixed");
        spec.setAclName("mixed-acl");

        service.createCluster(spec, "us-east-1");

        MemoryDbAuthProxy.AuthValidator validator = startedProxyValidator();
        assertTrue(validator.signsInWithIam("iam-user"));
        assertFalse(validator.signsInWithIam("reader"));
        assertFalse(validator.signsInWithIam(null), "the default user signs in with a password or none");
        assertFalse(validator.signsInWithIam("stranger"), "a user the ACL does not hold is no IAM user of it");
    }

    @Test
    void theBuiltInDefaultUserSignsInOnlyOnTheOpenAccessAcl() {
        User userSpec = new User();
        userSpec.setName("reader");
        userSpec.setAuthMode(AuthMode.PASSWORD);
        userSpec.setPasswords(List.of("s3cret"));
        userSpec.setAccessString("on ~app:* -@all +get");
        service.createUser(userSpec, "us-east-1");
        legacyAcl("reader-acl", "default", "reader");
        Cluster restricted = new Cluster();
        restricted.setName("restricted");
        restricted.setAclName("reader-acl");
        service.createCluster(restricted, "us-east-1");
        Cluster open = new Cluster();
        open.setName("open-default");
        open.setAclName("open-access");
        service.createCluster(open, "us-east-1");

        assertFalse(service.authenticate("restricted", "default", "anything"),
                "a client must not escape the ACL's access strings as the unrestricted default user");
        assertFalse(service.authenticate("restricted", null, "anything"));
        assertTrue(service.authenticate("restricted", "reader", "s3cret"));
        assertTrue(service.authenticate("open-default", "default", "anything"));
    }

    private MemoryDbAuthProxy.AuthValidator startedProxyValidator() {
        ArgumentCaptor<MemoryDbAuthProxy.AuthValidator> validator =
                ArgumentCaptor.forClass(MemoryDbAuthProxy.AuthValidator.class);
        verify(proxyManager).startProxy(anyString(), anyBoolean(), anyInt(), anyString(), anyInt(), validator.capture());
        return validator.getValue();
    }

    /**
     * "The IAM identity needs an associated policy to grant the memorydb:Connect action to the MemoryDB cluster and
     * MemoryDB user": a token whose signature holds signs in only when its signer may connect to both, and a long-term
     * key is looked up in the cluster's account.
     */
    @Test
    void iamAuthDelegatesToSigV4Validator() {
        when(sigV4Validator.validate("presigned-token",
                new SigV4Validator.Cache("memorydb", "us-east-1", "iam-cluster", "000000000000"), "iam-user")).thenReturn(true);
        List<String> resources = List.of("arn:aws:memorydb:us-east-1:000000000000:cluster/iam-cluster",
                "arn:aws:memorydb:us-east-1:000000000000:user/iam-user");

        User userSpec = new User();
        userSpec.setName("iam-user");
        userSpec.setAuthMode(AuthMode.IAM);
        userSpec.setAccessString("on ~* +@all");
        service.createUser(userSpec, "us-east-1");

        Acl aclSpec = new Acl();
        aclSpec.setName("iam-acl");
        aclSpec.setUserNames(List.of("iam-user"));
        service.createAcl(aclSpec, "us-east-1");

        Cluster spec = new Cluster();
        spec.setName("iam-cluster");
        spec.setAclName("iam-acl");
        service.createCluster(spec, "us-east-1");

        assertFalse(service.authenticate("iam-cluster", "iam-user", "presigned-token", "us-east-1"),
                "a signer refused memorydb:Connect");
        when(sigV4Validator.authorizes("presigned-token", resources, null)).thenReturn(true);
        assertTrue(service.authenticate("iam-cluster", "iam-user", "presigned-token", "us-east-1"));
        // A proxy's connection checks from where it comes.
        assertFalse(startedProxyValidator().authenticate("iam-user", "presigned-token", "203.0.113.7"));
        when(sigV4Validator.authorizes("presigned-token", resources, "203.0.113.7")).thenReturn(true);
        assertTrue(startedProxyValidator().authenticate("iam-user", "presigned-token", "203.0.113.7"));
    }

    /** A cluster and user persisted without their ARNs are named by the ARNs MemoryDB mints for them. */
    @Test
    void iamTokenConnectsToTheMintedArnsOfAClusterAndUserStoredWithoutThem() {
        when(sigV4Validator.validate("presigned-token",
                new SigV4Validator.Cache("memorydb", "us-east-1", "iam-cluster", "000000000000"), "iam-user")).thenReturn(true);
        when(sigV4Validator.authorizes("presigned-token", List.of(
                "arn:aws:memorydb:us-east-1:000000000000:cluster/iam-cluster",
                "arn:aws:memorydb:us-east-1:000000000000:user/iam-user"), null)).thenReturn(true);

        User userSpec = new User();
        userSpec.setName("iam-user");
        userSpec.setAuthMode(AuthMode.IAM);
        userSpec.setAccessString("on ~* +@all");
        User user = service.createUser(userSpec, "us-east-1");

        Acl aclSpec = new Acl();
        aclSpec.setName("iam-acl");
        aclSpec.setUserNames(List.of("iam-user"));
        service.createAcl(aclSpec, "us-east-1");

        Cluster spec = new Cluster();
        spec.setName("iam-cluster");
        spec.setAclName("iam-acl");
        Cluster cluster = service.createCluster(spec, "us-east-1");
        user.setArn(null);
        cluster.setArn(null);

        assertTrue(service.authenticate("iam-cluster", "iam-user", "presigned-token", "us-east-1"));
    }

    @Test
    void createClusterWithUnknownAclRejected() {
        Cluster spec = new Cluster();
        spec.setName("bad");
        spec.setAclName("does-not-exist");
        assertThrows(AwsException.class, () -> service.createCluster(spec, "us-east-1"));
    }

    @Test
    void passwordUserRequiresPassword() {
        User userSpec = new User();
        userSpec.setName("no-pass");
        userSpec.setAuthMode(AuthMode.PASSWORD);
        userSpec.setAccessString("on ~* +@all");
        assertThrows(AwsException.class, () -> service.createUser(userSpec, "us-east-1"));
    }

    @Test
    void createClusterRequiresAclName() {
        Cluster spec = new Cluster();
        spec.setName("no-acl");
        AwsException ex = assertThrows(AwsException.class, () -> service.createCluster(spec, "us-east-1"));
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void createUserRequiresAccessString() {
        User userSpec = new User();
        userSpec.setName("no-access");
        userSpec.setAuthMode(AuthMode.PASSWORD);
        userSpec.setPasswords(List.of("p"));
        assertThrows(AwsException.class, () -> service.createUser(userSpec, "us-east-1"));
    }

    @Test
    void createUserRejectsNoPasswordType() {
        // "no-password" is a valid wire enum value but is output-only: AWS rejects it on
        // CreateUser ("all newly-created users require a password" / IAM).
        User userSpec = new User();
        userSpec.setName("npr");
        userSpec.setAuthMode(AuthMode.NO_PASSWORD);
        userSpec.setAccessString("on ~* +@all");
        AwsException ex = assertThrows(AwsException.class, () -> service.createUser(userSpec, "us-east-1"));
        assertEquals("InvalidParameterValueException", ex.jsonType());
    }

    @Test
    void createUserRejectsInvalidUserName() {
        User userSpec = new User();
        userSpec.setName("1-bad-start"); // must start with a letter
        userSpec.setAuthMode(AuthMode.PASSWORD);
        userSpec.setPasswords(List.of("p"));
        userSpec.setAccessString("on ~* +@all");
        AwsException ex = assertThrows(AwsException.class, () -> service.createUser(userSpec, "us-east-1"));
        assertEquals("InvalidParameterValueException", ex.jsonType());
    }

    /** AWS refuses the default user in any ACL but open-access, and the other ACL refusals with their own messages. */
    @Test
    void theDefaultUserIsRefusedInAnAclOtherThanOpenAccessWithAwsMessages() {
        createUser("solo", "on ~* +@all");
        createAcl("plain", "solo");

        assertRefusal("InvalidParameterValueException", "default user can't be added to another ACL.",
                () -> createAcl("with-default", "default", "solo"));
        assertRefusal("InvalidParameterValueException", "default user can't be added to another ACL.",
                () -> service.updateAcl("plain", List.of("default"), List.of(), "us-east-1"));
        assertEquals(List.of("solo"), service.describeAcls("plain", "us-east-1").iterator().next().getUserNames());

        assertRefusal("InvalidParameterValueException", "open-access ACL can't be modified.",
                () -> service.updateAcl("open-access", List.of("solo"), List.of(), "us-east-1"));
        assertRefusal("InvalidParameterCombinationException", "solo is already a member of plain.",
                () -> service.updateAcl("plain", List.of("solo"), List.of(), "us-east-1"));
        assertRefusal("InvalidParameterValueException", "User other is not a member of ACL plain.",
                () -> service.updateAcl("plain", List.of(), List.of("other"), "us-east-1"));
        assertRefusal("InvalidParameterCombinationException",
                "Please specify the list of user names to be added or removed.",
                () -> service.updateAcl("plain", List.of(), List.of(), "us-east-1"));
        assertRefusal("UserNotFoundFault", "User missing not found.",
                () -> service.updateAcl("plain", List.of("missing"), List.of(), "us-east-1"));
        assertRefusal("ACLAlreadyExistsFault", "ACL plain already exists. Please retry with another name.",
                () -> createAcl("plain", "solo"));
        assertRefusal("UserNotFoundFault", "User missing not found.", () -> createAcl("unknown-acl", "missing"));
    }

    /** MemoryDB's guide: open-access is the only ACL that has the default user, and an ACL may have no users. */
    @Test
    void anAclNeedsNeitherTheDefaultUserNorAnyOther() {
        createUser("solo", "on ~* +@all");

        assertEquals(List.of("solo"), createAcl("no-default-acl", "solo").getUserNames());
        assertEquals(List.of(), createAcl("empty-acl").getUserNames());
    }

    @Test
    void aClusterWhoseAclHasNoUsersLetsNobodyIn() {
        createAcl("empty-acl");
        createCluster("closed", "empty-acl");

        assertTrue(startedWithAuth());
        assertFalse(service.authenticate("closed", null, ""));
        assertFalse(service.authenticate("closed", "default", ""));
    }

    /** MemoryDB's guide on open-access: "This is the only ACL the default user can be a member of." */
    @Test
    void aClusterWhoseAclHasTheDefaultUserAloneRequiresSigningIn() {
        legacyAcl("only-default", "default");
        createCluster("closed", "only-default");

        assertTrue(startedWithAuth());
    }

    @Test
    void takingTheLastUserWithACredentialOffAnAclStillRequiresSigningIn() {
        createUser("app", "on ~* +@all");
        legacyAcl("team", "default", "app");
        createCluster("c", "team");

        service.updateAcl("team", List.of(), List.of("app"), "us-east-1");

        assertTrue(endedSessions(true).test("app"));
    }

    @Test
    void updateUserChangesWhatItIsGivenAndRefreshesOpenSessions() {
        createUser("app", "on ~* +@all");
        createAcl("app-acl", "app");
        createCluster("c", "app-acl");

        service.updateUser("app", AuthMode.PASSWORD, List.of("new"), null, "us-east-1");

        assertTrue(service.authenticate("c", "app", "new"));
        assertFalse(service.authenticate("c", "app", "p"));
        verify(proxyManager, never()).refreshUser(anyString(), anyString());

        User updated = service.updateUser("app", null, null, "on ~app:* +get", "us-east-1");

        assertEquals("on ~app:* +get", updated.getAccessString());
        assertTrue(service.authenticate("c", "app", "new"));
        verify(proxyManager).refreshUser(anyString(), eq("app"));
    }

    @Test
    void updateUserRefusesTheDefaultUserAnUnknownOneAndMissingCredentials() {
        createUser("app", "on ~* +@all");

        assertEquals("InvalidParameterValueException", jsonType(() ->
                service.updateUser("default", null, null, "on ~* +@all", "us-east-1")));
        assertEquals("UserNotFoundFault", jsonType(() ->
                service.updateUser("gone", null, null, "on ~* +@all", "us-east-1")));
        assertEquals("InvalidParameterValueException", jsonType(() ->
                service.updateUser("app", AuthMode.PASSWORD, List.of(), null, "us-east-1")));
        assertEquals("InvalidParameterValueException", jsonType(() ->
                service.updateUser("app", AuthMode.NO_PASSWORD, null, null, "us-east-1")));
    }

    @Test
    void updateAclEndsTheSessionsOfUsersItTakesOff() {
        createUser("stays", "on ~* +@all");
        createUser("leaves", "on ~* +@all");
        createUser("comes", "on ~* +@all");
        createAcl("team", "stays", "leaves");
        createCluster("c", "team");

        Acl updated = service.updateAcl("team", List.of("comes"), List.of("leaves"), "us-east-1");

        assertEquals(List.of("stays", "comes"), updated.getUserNames());
        assertTrue(service.authenticate("c", "comes", "p"));
        assertFalse(service.authenticate("c", "leaves", "p"));
        Predicate<String> ended = endedSessions(true);
        assertTrue(ended.test("leaves"));
        assertFalse(ended.test("stays"));
        assertFalse(ended.test("comes"));
    }

    /** DeleteUser: "The user will be removed from all ACLs and in turn removed from all clusters." */
    @Test
    void aDeletedUserIsInNoAclAnyMore() {
        createUser("stays", "on ~* +@all");
        createUser("leaves", "on ~* +@all");
        createAcl("team", "stays", "leaves");
        createAcl("alone", "leaves");
        createCluster("c", "team");

        service.deleteUser("leaves", "us-east-1");

        assertEquals(List.of("stays"), service.describeAcls("team", "us-east-1").iterator().next().getUserNames());
        assertEquals(List.of(), service.describeAcls("alone", "us-east-1").iterator().next().getUserNames());
        Predicate<String> ended = endedSessions(true);
        assertTrue(ended.test("leaves"));
        assertFalse(ended.test("stays"));

        createUser("leaves", "on ~* +@all");

        assertFalse(service.authenticate("c", "leaves", "p"), "a new user of the name is in no ACL");
        assertEquals(List.of("stays", "leaves"),
                service.updateAcl("team", List.of("leaves"), List.of(), "us-east-1").getUserNames());
    }

    @Test
    void aClusterWhoseAclADeletedUserLeavesWithTheDefaultUserStillRequiresSigningIn() {
        createUser("app", "on ~* +@all");
        legacyAcl("team", "default", "app");
        createCluster("c", "team");

        service.deleteUser("app", "us-east-1");

        Predicate<String> ended = endedSessions(true);
        assertTrue(ended.test("app"));
        assertTrue(ended.test("default"));
    }

    @Test
    void updateAclRefusesOpenAccessUnknownUsersAndOnesItHas() {
        createUser("app", "on ~* +@all");
        createAcl("team", "app");

        assertEquals("InvalidParameterValueException", jsonType(() ->
                service.updateAcl("open-access", List.of("app"), List.of(), "us-east-1")));
        assertEquals("ACLNotFoundFault", jsonType(() ->
                service.updateAcl("gone", List.of("app"), List.of(), "us-east-1")));
        assertEquals("UserNotFoundFault", jsonType(() ->
                service.updateAcl("team", List.of("gone"), List.of(), "us-east-1")));
        assertEquals("InvalidParameterCombinationException", jsonType(() ->
                service.updateAcl("team", List.of("app"), List.of(), "us-east-1")));
    }

    @Test
    void aClusterThatGetsAnAclOfItsOwnRequiresSigningIn() {
        createUser("app", "on ~* +@all");
        createAcl("team", "app");
        createCluster("c", "open-access");
        Cluster changes = new Cluster();
        changes.setAclName("team");

        Cluster updated = service.updateCluster("c", changes, "us-east-1");

        assertEquals("team", updated.getAclName());
        assertFalse(service.authenticate("c", null, ""));
        assertTrue(service.authenticate("c", "app", "p"));
        Predicate<String> ended = endedSessions(true);
        assertTrue(ended.test("default"), "a session that never signed in must not go on");
        assertTrue(ended.test("app"), "open access took any password for a member's name");
        changes.setAclName("gone");
        assertEquals("ACLNotFoundFault", jsonType(() -> service.updateCluster("c", changes, "us-east-1")));
        assertEquals("team", service.getCluster("c", "us-east-1").getAclName());
    }

    @Test
    void settingsPutBackFromOpenAccessEndEverySession() {
        createUser("app", "on ~* +@all");
        createAcl("team", "app");
        createCluster("c", "open-access");
        Cluster held = new Cluster();
        held.setAclName("team");

        service.restoreSettings("c", held, "us-east-1");

        assertTrue(endedSessions(true).test("app"));
    }

    private User createUser(String name, String accessString) {
        User user = new User();
        user.setName(name);
        user.setAuthMode(AuthMode.PASSWORD);
        user.setPasswords(List.of("p"));
        user.setAccessString(accessString);
        return service.createUser(user, "us-east-1");
    }

    private Acl createAcl(String name, String... users) {
        Acl acl = new Acl();
        acl.setName(name);
        acl.setUserNames(List.of(users));
        return service.createAcl(acl, "us-east-1");
    }

    /**
     * An ACL as it was stored before the default user was refused outside open-access: its members are set by the
     * restore a stack's rollback makes, which may name the default user.
     */
    private Acl legacyAcl(String name, String... users) {
        createAcl(name);
        return service.restoreAclMembers(name, List.of(users), "us-east-1");
    }

    private void assertRefusal(String code, String message, Executable call) {
        AwsException ex = assertThrows(AwsException.class, call);
        assertEquals(code, ex.jsonType());
        assertEquals(message, ex.getMessage());
    }

    private void createCluster(String name, String acl) {
        Cluster cluster = new Cluster();
        cluster.setName(name);
        cluster.setAclName(acl);
        service.createCluster(cluster, "us-east-1");
    }

    private boolean startedWithAuth() {
        ArgumentCaptor<Boolean> authRequired = ArgumentCaptor.forClass(Boolean.class);
        verify(proxyManager).startProxy(anyString(), authRequired.capture(), anyInt(), anyString(), anyInt(), any());
        return authRequired.getValue();
    }

    /** Whose sessions the one ACL change so far ended; it left the cluster requiring sign-in or not. */
    @SuppressWarnings("unchecked")
    private Predicate<String> endedSessions(boolean authRequired) {
        ArgumentCaptor<Predicate<String>> ended = ArgumentCaptor.forClass(Predicate.class);
        verify(proxyManager).aclChanged(anyString(), eq(authRequired), ended.capture());
        return ended.getValue();
    }

    private static String jsonType(Executable call) {
        return assertThrows(AwsException.class, call).jsonType();
    }

    @Test
    void createAclRejectsDuplicateUserNames() {
        User userSpec = new User();
        userSpec.setName("dup");
        userSpec.setAuthMode(AuthMode.PASSWORD);
        userSpec.setPasswords(List.of("p"));
        userSpec.setAccessString("on ~* +@all");
        service.createUser(userSpec, "us-east-1");

        Acl aclSpec = new Acl();
        aclSpec.setName("dup-acl");
        aclSpec.setUserNames(List.of("dup", "dup"));
        AwsException ex = assertThrows(AwsException.class, () -> service.createAcl(aclSpec, "us-east-1"));
        assertEquals("InvalidParameterValueException", ex.jsonType());
        assertEquals("Duplicate user name specified.", ex.getMessage());
    }

    @Test
    void describeIncludesBuiltinDefaults() {
        assertTrue(service.describeUsers(null, "us-east-1").stream()
                .anyMatch(u -> "default".equals(u.getName())));
        assertTrue(service.describeAcls(null, "us-east-1").stream()
                .anyMatch(a -> "open-access".equals(a.getName())));
    }

    @Test
    void builtinDefaultsCannotBeDeleted() {
        assertThrows(AwsException.class, () -> service.deleteUser("default"));
        assertThrows(AwsException.class, () -> service.deleteAcl("open-access"));
    }

    @Test
    void aclInUseCannotBeDeleted() {
        User userSpec = new User();
        userSpec.setName("u1");
        userSpec.setAuthMode(AuthMode.PASSWORD);
        userSpec.setPasswords(List.of("p"));
        userSpec.setAccessString("on ~* +@all");
        service.createUser(userSpec, "us-east-1");

        Acl aclSpec = new Acl();
        aclSpec.setName("in-use");
        aclSpec.setUserNames(List.of("u1"));
        service.createAcl(aclSpec, "us-east-1");

        Cluster spec = new Cluster();
        spec.setName("c");
        spec.setAclName("in-use");
        service.createCluster(spec, "us-east-1");

        assertThrows(AwsException.class, () -> service.deleteAcl("in-use"));
    }

    @Test
    void nullClusterNameYieldsValidationErrorNotNpe() {
        AwsException ex = assertThrows(AwsException.class, () -> service.getCluster(null));
        assertEquals(400, ex.getHttpStatus());
        assertThrows(AwsException.class, () -> service.deleteCluster(null));
        assertThrows(AwsException.class, () -> service.updateCluster("  ", "desc", "us-east-1"));
    }

    @Test
    void failedProvisioningReleasesProxyPort() {
        when(mdbConfig.proxyBasePort()).thenReturn(16400);
        when(mdbConfig.proxyMaxPort()).thenReturn(16400); // exactly one port available
        when(containerManager.tryStart(anyString(), anyString(), any(), anyString(), anyString(), anyString()))
                .thenThrow(new RuntimeException("docker unavailable"))
                .thenReturn(new MemoryDbContainerHandle("cid", "c2", "localhost", 6379));

        Cluster first = new Cluster();
        first.setName("c1");
        first.setAclName("open-access");
        assertThrows(RuntimeException.class, () -> service.createCluster(first, "us-east-1"));

        // The single port must have been released, so a second create still succeeds
        Cluster second = new Cluster();
        second.setName("c2");
        second.setAclName("open-access");
        Cluster created = service.createCluster(second, "us-east-1");
        assertEquals(ClusterStatus.AVAILABLE, created.getStatus());
    }

    @Test
    void failedProvisioningRollsBackContainerAndReleasesProxyPort() {
        MemoryDbContainerHandle handle = new MemoryDbContainerHandle("cid", "c1", "localhost", 6379);
        when(containerManager.tryStart(anyString(), anyString(), any(), anyString(), anyString(), anyString())).thenReturn(handle);

        // Proxy startup blows up after the port is reserved and the container is started.
        doThrow(new RuntimeException("proxy boom"))
                .when(proxyManager).startProxy(eq("000000000000-us-east-1-c1"), anyBoolean(), anyInt(), anyString(), anyInt(), any());

        Cluster spec = new Cluster();
        spec.setName("c1");
        spec.setAclName("open-access");

        // The original failure must propagate to the caller (we clean up, then rethrow).
        assertThrows(RuntimeException.class, () -> service.createCluster(spec, "us-east-1"));

        // Rollback stopped the proxy and the already-started container. Stopped by the exact
        // handle from this request, not by name: a concurrent create for the same cluster name
        // could have raced ahead and overwritten the registered container, and looking it up by
        // name here would risk stopping that other request's container instead of this one's.
        verify(proxyManager).stopProxy("000000000000-us-east-1-c1");
        verify(containerManager).stop(handle);
        verify(containerManager, never()).stopByClusterName(anyString(), anyString(), anyString(), anyString());

        // The reserved proxy port was released: a subsequent successful create reuses the base port
        // instead of skipping to the next one (which is what a leak would cause).
        doNothing().when(proxyManager)
                .startProxy(anyString(), anyBoolean(), anyInt(), anyString(), anyInt(), any());
        Cluster second = new Cluster();
        second.setName("c2");
        second.setAclName("open-access");
        Cluster recovered = service.createCluster(second, "us-east-1");
        assertEquals(16400, recovered.getProxyPort(),
                "Port from the failed create must be released so the next cluster reuses it");
    }

    @Test
    void failedContainerStartupCleansUpContainerByNameAndReleasesPort() {
        // containerManager.tryStart(...) throws — this models both a container that never started
        // and (crucially) a readiness timeout, where start() created + registered the container
        // before throwing, so no handle ever reaches the service.
        doThrow(new RuntimeException("readiness boom"))
                .when(containerManager).tryStart(eq("000000000000-us-east-1-c1"), anyString(), any(),
                        anyString(), anyString(), anyString());

        Cluster spec = new Cluster();
        spec.setName("c1");
        spec.setAclName("open-access");

        // The original failure must propagate to the caller (we clean up, then rethrow).
        assertThrows(RuntimeException.class, () -> service.createCluster(spec, "us-east-1"));

        // No handle returned, so the proxy never started and must not be stopped...
        verify(proxyManager, never()).stopProxy(anyString());
        // ...but the container must still be cleaned up by name, since start() may have created
        // and registered it before failing. Cleaning up by handle here would orphan it.
        verify(containerManager).stopByClusterName(eq("000000000000-us-east-1-c1"), anyString(), anyString(), anyString());

        // The reserved proxy port was still released: a subsequent successful create reuses the base port.
        when(containerManager.tryStart(anyString(), anyString(), any(), anyString(), anyString(), anyString()))
                .thenReturn(new MemoryDbContainerHandle("cid", "c2", "localhost", 6379));
        Cluster second = new Cluster();
        second.setName("c2");
        second.setAclName("open-access");
        Cluster recovered = service.createCluster(second, "us-east-1");
        assertEquals(16400, recovered.getProxyPort(),
                "Port from the failed create must be released so the next cluster reuses it");
    }

    @Test
    void mockModeSkipsContainerAndReportsStandardPort() {
        when(mdbConfig.mock()).thenReturn(true);

        Cluster spec = new Cluster();
        spec.setName("mock-cluster");
        spec.setAclName("open-access");
        Cluster created = service.createCluster(spec, "us-east-1");

        assertEquals(ClusterStatus.AVAILABLE, created.getStatus());
        assertEquals("localhost", created.getClusterEndpoint().address());
        assertEquals(6379, created.getClusterEndpoint().port());
        verifyNoInteractions(containerManager);
    }

    @Test
    void concurrentCreateForSameNameIsRejectedWhileFirstIsProvisioning() throws InterruptedException {
        CountDownLatch startedLatch = new CountDownLatch(1);
        CountDownLatch releaseLatch = new CountDownLatch(1);
        when(containerManager.tryStart(anyString(), anyString(), any(), anyString(), anyString(), anyString())).thenAnswer(inv -> {
            startedLatch.countDown();
            assertTrue(releaseLatch.await(5, TimeUnit.SECONDS), "test timed out waiting for release");
            return new MemoryDbContainerHandle("cid", "c1", "localhost", 6379);
        });

        Cluster spec = new Cluster();
        spec.setName("c1");
        spec.setAclName("open-access");

        Thread firstRequest = new Thread(() -> service.createCluster(spec, "us-east-1"));
        firstRequest.start();
        assertTrue(startedLatch.await(5, TimeUnit.SECONDS), "first request never reached container start");

        Cluster spec2 = new Cluster();
        spec2.setName("c1");
        spec2.setAclName("open-access");
        AwsException ex = assertThrows(AwsException.class, () -> service.createCluster(spec2, "us-east-1"));
        assertEquals("ClusterAlreadyExistsFault", ex.jsonType());
        verify(containerManager, never()).stop(any());
        verify(containerManager, never()).stopByClusterName(anyString(), anyString(), anyString(), anyString());

        releaseLatch.countDown();
        firstRequest.join(5000);

        assertEquals(ClusterStatus.AVAILABLE, service.getCluster("c1").getStatus());
    }

    /**
     * A create that checked the name before another create of it finished must not go on to start
     * a second cluster once the first has released its claim: exactly one of the two creates
     * succeeds and the other is refused, whichever order they end up in.
     */
    @Test
    void createRacingAFinishingCreateOfTheSameNameStartsOneCluster() throws Exception {
        AccountAwareStorageBackend<Cluster> clusterStore = spy(AccountAwareStorageBackend.<Cluster>inMemory("000000000000"));
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any())).thenAnswer(inv ->
                "memorydb-clusters.json".equals(inv.getArgument(1))
                        ? clusterStore
                        : AccountAwareStorageBackend.inMemory("000000000000"));
        MemoryDbService racedService = new MemoryDbService(containerManager, proxyManager, sigV4Validator,
                storageFactory, config, regionResolver, groups);
        CountDownLatch slowCreateLookedUp = new CountDownLatch(1);
        CountDownLatch otherCreateDone = new CountDownLatch(1);
        AtomicBoolean heldOnce = new AtomicBoolean();
        doAnswer(inv -> {
            Object found = inv.callRealMethod();
            if ("slow-create".equals(Thread.currentThread().getName()) && heldOnce.compareAndSet(false, true)) {
                slowCreateLookedUp.countDown();
                assertTrue(otherCreateDone.await(5, TimeUnit.SECONDS), "the other create never ended");
            }
            return found;
        }).when(clusterStore).getForAccount(anyString(), anyString());

        CompletableFuture<Cluster> slow = new CompletableFuture<>();
        Thread slowCreate = new Thread(() -> {
            try {
                slow.complete(racedService.createCluster(cluster("raced", "open-access"), "us-east-1"));
            } catch (RuntimeException e) {
                slow.completeExceptionally(e);
            }
        }, "slow-create");
        slowCreate.start();
        assertTrue(slowCreateLookedUp.await(5, TimeUnit.SECONDS), "the slow create never looked the name up");
        CompletableFuture<Cluster> other = new CompletableFuture<>();
        try {
            other.complete(racedService.createCluster(cluster("raced", "open-access"), "us-east-1"));
        } catch (RuntimeException e) {
            other.completeExceptionally(e);
        } finally {
            otherCreateDone.countDown();
        }

        int succeeded = 0;
        for (CompletableFuture<Cluster> outcome : List.of(slow, other)) {
            try {
                outcome.get(5, TimeUnit.SECONDS);
                succeeded++;
            } catch (ExecutionException refused) {
                AwsException cause = assertInstanceOf(AwsException.class, refused.getCause());
                assertEquals("ClusterAlreadyExistsFault", cause.jsonType());
            }
        }
        assertEquals(1, succeeded, "exactly one create of the name succeeds");
        verify(containerManager, times(1)).tryStart(anyString(), anyString(), any(), anyString(), anyString(), anyString());
    }

    @Test
    void sameNamesAreScopedToRegion() {
        User firstUser = passwordUser("shared-user", "one");
        User secondUser = passwordUser("shared-user", "two");
        service.createUser(firstUser, "us-east-1");
        service.createUser(secondUser, "eu-west-1");

        Acl firstAcl = acl("shared-acl", "shared-user");
        Acl secondAcl = acl("shared-acl", "shared-user");
        service.createAcl(firstAcl, "us-east-1");
        service.createAcl(secondAcl, "eu-west-1");

        Cluster first = cluster("shared-cluster", "shared-acl");
        Cluster second = cluster("shared-cluster", "shared-acl");
        service.createCluster(first, "us-east-1");
        service.createCluster(second, "eu-west-1");

        assertEquals("one", service.describeUsers("shared-user", "us-east-1").iterator().next()
                .getPasswords().get(0));
        assertEquals("two", service.describeUsers("shared-user", "eu-west-1").iterator().next()
                .getPasswords().get(0));
        assertEquals("arn:aws:memorydb:us-east-1:000000000000:cluster/shared-cluster",
                service.getCluster("shared-cluster", "us-east-1").getArn());
        assertEquals("arn:aws:memorydb:eu-west-1:000000000000:cluster/shared-cluster",
                service.getCluster("shared-cluster", "eu-west-1").getArn());
        assertThrows(AwsException.class, () -> service.getCluster("shared-cluster", "ap-southeast-1"));
    }

    private User passwordUser(String name, String password) {
        User user = new User();
        user.setName(name);
        user.setAuthMode(AuthMode.PASSWORD);
        user.setPasswords(List.of(password));
        user.setAccessString("on ~* +@all");
        return user;
    }

    private Acl acl(String name, String userName) {
        Acl acl = new Acl();
        acl.setName(name);
        acl.setUserNames(List.of(userName));
        return acl;
    }

    private Cluster cluster(String name, String aclName) {
        Cluster cluster = new Cluster();
        cluster.setName(name);
        cluster.setAclName(aclName);
        return cluster;
    }

    private void assertNotFoundFault(String code, Executable call) {
        AwsException ex = assertThrows(AwsException.class, call);
        assertEquals(code, ex.jsonType());
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void createWithoutDockerDaemonStillReachesAvailable() {
        // tryStart() returns null when no Docker daemon is reachable. The cluster record is
        // metadata, so the create still succeeds, the cluster reaches 'available' on the first
        // describe (what SDK/Terraform waiters poll), and no auth proxy is started.
        when(containerManager.tryStart(anyString(), anyString(), any(), anyString(), anyString(), anyString())).thenReturn(null);

        Cluster spec = new Cluster();
        spec.setName("no-docker-cluster");
        spec.setAclName("open-access");
        Cluster created = service.createCluster(spec, "us-east-1");

        assertEquals(ClusterStatus.AVAILABLE, created.getStatus());
        assertEquals("localhost", created.getClusterEndpoint().address());
        assertEquals(16400, created.getProxyPort());
        verify(proxyManager, never()).startProxy(anyString(), anyBoolean(), anyInt(), anyString(), anyInt(), any());

        assertEquals("no-docker-cluster", service.getCluster("no-docker-cluster").getName());

        // Delete must not reach for a container that was never created.
        service.deleteCluster("no-docker-cluster");
        verify(containerManager, never()).stop(any());
    }

    // Catches: a cluster left in a subnet group that was deleted while the cluster was being created.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aClustersSubnetGroupIsNotDeletedMeanwhile(boolean mock) {
        String region = "us-east-1";
        MemoryDbService placing = overRealSubnets(region);
        AtomicInteger asked = new AtomicInteger();
        // Asked for the cluster's volume first, and then with the cluster's groups held.
        when(mdbConfig.mock()).thenAnswer(ignored -> {
            if (asked.incrementAndGet() == 2) {
                assertEquals("SubnetGroupInUseFault", assertThrows(AwsException.class,
                        () -> placing.deleteSubnetGroup("orders", region)).getErrorCode());
            }
            return mock;
        });

        assertEquals("orders", placing.createCluster(inOrders(), region).getSubnetGroupName());

        assertTrue(asked.get() >= 2);
        assertEquals("SubnetGroupInUseFault", assertThrows(AwsException.class,
                () -> placing.deleteSubnetGroup("orders", region)).getErrorCode());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aClusterWhoseSubnetGroupIsGoneIsNotCreated(boolean mock) {
        String region = "us-east-1";
        MemoryDbService placing = overRealSubnets(region);
        when(mdbConfig.mock()).thenReturn(mock);
        placing.deleteSubnetGroup("orders", region);

        AwsException refused = assertThrows(AwsException.class, () -> placing.createCluster(inOrders(), region));

        assertEquals("InvalidParameterCombinationException", refused.getErrorCode());
        assertTrue(placing.describeClusters(null, region).isEmpty());
        verify(containerManager, never()).tryStart(any(), any(), any(), any(), any(), any());
        Cluster anywhere = inOrders();
        anywhere.setSubnetGroupName(null);
        assertEquals("default", placing.createCluster(anywhere, region).getSubnetGroupName());
    }

    /** A service whose account has the subnet group {@code orders}. */
    private MemoryDbService overRealSubnets(String region) {
        Ec2Service ec2 = Ec2ServiceFixtures.mockModeService();
        String vpc = ec2.createVpc(region, "10.61.0.0/16", false).getVpcId();
        String subnet = ec2.createSubnet(region, vpc, "10.61.1.0/24", region + "a").getSubnetId();
        InMemoryStorageFactory storage = new InMemoryStorageFactory("000000000000");
        MemoryDbService made = new MemoryDbService(containerManager, proxyManager, sigV4Validator, storage, config,
                regionResolver, new MemoryDbGroupService(storage, regionResolver, ec2, new NamedVpcs()));
        made.createSubnetGroup("orders", null, List.of(subnet), Map.of(), region);
        return made;
    }

    private static Cluster inOrders() {
        Cluster spec = new Cluster();
        spec.setName("placed");
        spec.setAclName("open-access");
        spec.setSubnetGroupName("orders");
        return spec;
    }

    // The known limit: one stored without its subnet group may be in any VPC of the account and Region.
    @Test
    void aClusterIsReachedInTheVpcOfItsSubnetGroup() {
        Cluster spec = new Cluster();
        spec.setName("placed");
        spec.setAclName("open-access");
        Cluster created = service.createCluster(spec, "eu-west-1");

        assertEquals("default", created.getSubnetGroupName());
        assertEquals(NamedVpcs.named("000000000000", "eu-west-1", NamedVpcs.DEFAULT), startedProxyValidator().vpc());
        created.setSubnetGroupName(null);
        assertEquals(VpcResource.inAnyVpcOf("000000000000", "eu-west-1"), startedProxyValidator().vpc());
    }
}
