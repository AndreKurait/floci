package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.cloudwatch.logs.model.AccountPolicy;
import io.floci.aws.services.cloudwatch.logs.model.Delivery;
import io.floci.aws.services.cloudwatch.logs.model.DeliveryDestination;
import io.floci.aws.services.cloudwatch.logs.model.DeliverySource;
import io.floci.aws.services.cloudwatch.logs.model.LogDestination;
import io.floci.aws.services.cloudwatch.logs.model.LogExportTask;
import io.floci.aws.services.cloudwatch.logs.model.ResourcePolicy;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testutil.LogCapture;
import io.floci.core.storage.InMemoryStorage;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * CloudWatch Logs values saved before stores kept accounts apart sit under bare keys. Each store gives one to the
 * account its ARN (or its account id) names and to no other, and to the default account when that names no usable
 * account.
 */
class CloudWatchLogsLegacyOwnerTest {

    private static final String REGION = "us-east-1";
    private static final String DEFAULT_ACCOUNT = "000000000000";
    private static final String OWNER = "111111111111";
    private static final String OTHER = "222222222222";
    private static final List<String> OTHERS_FIRST = List.of(OTHER, OWNER, DEFAULT_ACCOUNT);
    private static final String POLICY_TYPE = "DATA_PROTECTION_POLICY";

    private final AtomicReference<String> caller = new AtomicReference<>(DEFAULT_ACCOUNT);
    private final Instance<RequestContext> requests = requestsFrom(caller);

    private final InMemoryStorage<String, LogDestination> rawDestinations = new InMemoryStorage<>();
    private final InMemoryStorage<String, AccountPolicy> rawAccountPolicies = new InMemoryStorage<>();
    private final InMemoryStorage<String, DeliverySource> rawSources = new InMemoryStorage<>();
    private final InMemoryStorage<String, DeliveryDestination> rawDeliveryDestinations = new InMemoryStorage<>();
    private final InMemoryStorage<String, Delivery> rawDeliveries = new InMemoryStorage<>();
    private final InMemoryStorage<String, LogExportTask> rawTasks = new InMemoryStorage<>();
    private final InMemoryStorage<String, ResourcePolicy> rawResourcePolicies = new InMemoryStorage<>();

    private final AccountAwareStorageBackend<LogDestination> destinations = awareOver(rawDestinations);
    private final AccountAwareStorageBackend<AccountPolicy> accountPolicies = awareOver(rawAccountPolicies);
    private final AccountAwareStorageBackend<DeliverySource> sources = awareOver(rawSources);
    private final AccountAwareStorageBackend<DeliveryDestination> deliveryDestinations =
            awareOver(rawDeliveryDestinations);
    private final AccountAwareStorageBackend<Delivery> deliveries = awareOver(rawDeliveries);
    private final AccountAwareStorageBackend<LogExportTask> tasks = awareOver(rawTasks);
    private final AccountAwareStorageBackend<ResourcePolicy> resourcePolicies = awareOver(rawResourcePolicies);

    /** One store, the bare key an entry is saved under, and how to plant an entry that names an owner. */
    private record Probe(String name, AccountAwareStorageBackend<?> store, InMemoryStorage<String, ?> raw, String key,
                         boolean namesAnArn, Function<String, String> reference, BiConsumer<String, String> plant) {
    }

    private record Started(CloudWatchLogsCrossAccountService crossAccount, CloudWatchLogsDeliveryService delivery,
                           CloudWatchLogsExportService exports, CloudWatchLogsService logs) {
    }

    @SuppressWarnings("unchecked")
    private static Instance<RequestContext> requestsFrom(AtomicReference<String> account) {
        RequestContext context = mock(RequestContext.class);
        when(context.getAccountId()).thenAnswer(invocation -> account.get());
        Instance<RequestContext> instance = mock(Instance.class);
        when(instance.get()).thenReturn(context);
        return instance;
    }

    private <V> AccountAwareStorageBackend<V> awareOver(InMemoryStorage<String, V> raw) {
        return new AccountAwareStorageBackend<>(raw, requests, DEFAULT_ACCOUNT);
    }

    private static String arn(String account, String resource) {
        return new RegionResolver(REGION, account).buildArn("logs", REGION, account, resource);
    }

    private static LogDestination destination(String arn) {
        LogDestination destination = new LogDestination();
        destination.setDestinationName("legacy-dest");
        destination.setArn(arn);
        return destination;
    }

    private static DeliverySource source(String arn) {
        DeliverySource source = new DeliverySource();
        source.setName("legacy-src");
        source.setArn(arn);
        return source;
    }

    private static DeliveryDestination deliveryDestination(String arn) {
        DeliveryDestination destination = new DeliveryDestination();
        destination.setName("legacy-out");
        destination.setArn(arn);
        return destination;
    }

    private static Delivery delivery(String arn) {
        Delivery delivery = new Delivery();
        delivery.setId("legacy-id");
        delivery.setArn(arn);
        return delivery;
    }

    private static ResourcePolicy resourcePolicy(String arn) {
        ResourcePolicy policy = new ResourcePolicy();
        policy.setPolicyName("legacy-policy");
        policy.setResourceArn(arn);
        policy.setPolicyDocument("{}");
        return policy;
    }

    private static AccountPolicy accountPolicy(String accountId) {
        AccountPolicy policy = new AccountPolicy();
        policy.setAccountId(accountId);
        policy.setPolicyName("legacy-policy");
        policy.setPolicyType(POLICY_TYPE);
        policy.setPolicyDocument("{}");
        return policy;
    }

    private static LogExportTask task(String accountId) {
        return new LogExportTask(accountId, REGION, "legacy-task", "name", "group", 1, 2, "bucket", "prefix", 3, 4L,
                "COMPLETED", "done");
    }

    private List<Probe> probes() {
        return List.of(
                new Probe("destinations", destinations, rawDestinations, REGION + "::legacy-dest", true,
                        account -> arn(account, "destination:legacy-dest"),
                        (key, ref) -> rawDestinations.put(key, destination(ref))),
                new Probe("account policies", accountPolicies, rawAccountPolicies,
                        REGION + "::" + POLICY_TYPE + "::legacy-policy", false, account -> account,
                        (key, ref) -> rawAccountPolicies.put(key, accountPolicy(ref))),
                new Probe("delivery sources", sources, rawSources, REGION + "::legacy-src", true,
                        account -> arn(account, "delivery-source:legacy-src"),
                        (key, ref) -> rawSources.put(key, source(ref))),
                new Probe("delivery destinations", deliveryDestinations, rawDeliveryDestinations,
                        REGION + "::legacy-out", true, account -> arn(account, "delivery-destination:legacy-out"),
                        (key, ref) -> rawDeliveryDestinations.put(key, deliveryDestination(ref))),
                new Probe("deliveries", deliveries, rawDeliveries, REGION + "::legacy-id", true,
                        account -> arn(account, "delivery:legacy-id"),
                        (key, ref) -> rawDeliveries.put(key, delivery(ref))),
                new Probe("export tasks", tasks, rawTasks, REGION + "::legacy-task", false, account -> account,
                        (key, ref) -> rawTasks.put(key, task(ref))),
                new Probe("resource policies", resourcePolicies, rawResourcePolicies,
                        REGION + "::scopedpolicy::legacy-group", true,
                        account -> arn(account, "log-group:legacy-group"),
                        (key, ref) -> rawResourcePolicies.put(key, resourcePolicy(ref))));
    }

    private Started start() {
        RegionResolver resolver = new RegionResolver(REGION, DEFAULT_ACCOUNT) {
            @Override
            public String getAccountId() {
                return caller.get();
            }
        };
        CloudWatchLogsCrossAccountService crossAccount = new CloudWatchLogsCrossAccountService(destinations,
                accountPolicies, resolver, new ObjectMapper(),
                mock(CloudWatchLogsDestinationTargetService.class));
        CloudWatchLogsDeliveryService delivery = new CloudWatchLogsDeliveryService(sources, deliveryDestinations,
                deliveries, resolver);
        CloudWatchLogsExportService exports = new CloudWatchLogsExportService(tasks, mock(CloudWatchLogsService.class),
                mock(S3Service.class), mock(IamEnforcementFilter.class), resolver, Clock.systemUTC(),
                mock(ExecutorService.class));
        CloudWatchLogsService logs = new CloudWatchLogsService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), resourcePolicies, 1000,
                Integer.MAX_VALUE, resolver, 0L, System::currentTimeMillis);
        return new Started(crossAccount, delivery, exports, logs);
    }

    private void plantEveryStoreFor(String account) {
        for (Probe probe : probes()) {
            probe.plant().accept(probe.key(), probe.reference().apply(account));
        }
    }

    /** The accounts that find {@code storageKey}, each asking in turn in the order given. */
    private Set<String> accountsFinding(AccountAwareStorageBackend<?> store, String storageKey, List<String> asking) {
        Set<String> found = new TreeSet<>();
        for (String account : asking) {
            caller.set(account);
            if (store.get(storageKey).isPresent()) {
                found.add(account);
            }
        }
        return found;
    }

    @Test
    void everyLegacyValueGoesToTheAccountItsArnOrAccountIdNamesAtStartAndToNoOtherAccount() {
        plantEveryStoreFor(OWNER);

        start();

        assertAll(probes().stream().map(probe -> (Executable) () -> assertAll(probe.name(),
                () -> assertEquals(Set.of(OWNER + "/" + probe.key()), probe.raw().keys()),
                () -> assertEquals(Set.of(OWNER), accountsFinding(probe.store(), probe.key(), OTHERS_FIRST)))));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "not-an-arn", "arn:aws:logs:us-east-1::destination:x",
        "arn:aws:logs:us-east-1:12345:destination:x", "arn:aws:logs:us-east-1:abcdefghijkl:destination:x"})
    void aLegacyValueWhoseArnNamesNoUsableAccountIsTheDefaultAccountsAndNoOtherAccountGetsItByAskingFirst(
            String arn) {
        List<Probe> byArn = probes().stream().filter(Probe::namesAnArn).toList();
        byArn.forEach(probe -> probe.plant().accept(probe.key(), arn));
        start();
        byArn.forEach(probe -> probe.plant().accept(probe.key() + "-after", arn));

        assertAll(byArn.stream().map(probe -> (Executable) () -> assertAll(probe.name(),
                () -> assertEquals(Set.of(DEFAULT_ACCOUNT + "/" + probe.key(), probe.key() + "-after"),
                        probe.raw().keys()),
                () -> assertEquals(Set.of(DEFAULT_ACCOUNT), accountsFinding(probe.store(), probe.key(), OTHERS_FIRST)),
                () -> assertEquals(Set.of(DEFAULT_ACCOUNT),
                        accountsFinding(probe.store(), probe.key() + "-after", OTHERS_FIRST)))));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "not-an-account", "12345", "abcdefghijkl"})
    void aLegacyValueWhoseAccountIdIsNotUsableIsTheDefaultAccountsAndNoOtherAccountGetsItByAskingFirst(
            String accountId) {
        List<Probe> byId = probes().stream().filter(probe -> !probe.namesAnArn()).toList();
        byId.forEach(probe -> probe.plant().accept(probe.key(), accountId));
        start();
        byId.forEach(probe -> probe.plant().accept(probe.key() + "-after", accountId));

        assertAll(byId.stream().map(probe -> (Executable) () -> assertAll(probe.name(),
                () -> assertEquals(Set.of(DEFAULT_ACCOUNT + "/" + probe.key(), probe.key() + "-after"),
                        probe.raw().keys()),
                () -> assertEquals(Set.of(DEFAULT_ACCOUNT), accountsFinding(probe.store(), probe.key(), OTHERS_FIRST)),
                () -> assertEquals(Set.of(DEFAULT_ACCOUNT),
                        accountsFinding(probe.store(), probe.key() + "-after", OTHERS_FIRST)))));
    }

    @Test
    void aLegacyValuePlantedAfterStartIsNotGivenToAnotherAccountThatAsksForItFirst() {
        start();
        plantEveryStoreFor(OWNER);

        assertAll(probes().stream().map(probe -> (Executable) () -> assertEquals(Set.of(OWNER),
                accountsFinding(probe.store(), probe.key(), OTHERS_FIRST), probe.name())));
    }

    @Test
    void theOwnerOfLegacyValuesStillReadsThemThroughTheServicesAfterARestart() {
        plantEveryStoreFor(OWNER);
        start();

        Started restarted = start();

        caller.set(OWNER);
        assertAll(
                () -> assertEquals(1, restarted.crossAccount().describeDestinations(null, null, null, REGION)
                        .items().size()),
                () -> assertEquals(1, restarted.crossAccount().describeAccountPolicies(POLICY_TYPE, null, REGION)
                        .size()),
                () -> assertEquals("legacy-src", restarted.delivery().getDeliverySource("legacy-src", REGION)
                        .getName()),
                () -> assertEquals("legacy-out", restarted.delivery().getDeliveryDestination("legacy-out", REGION)
                        .getName()),
                () -> assertEquals("legacy-id", restarted.delivery().getDelivery("legacy-id", REGION).getId()),
                () -> assertEquals(1, restarted.exports().describe(null, null, 50, null, REGION).tasks().size()),
                () -> assertEquals(1, restarted.logs().describeResourcePolicies(true, null, REGION).size()));
    }

    @Test
    void anotherAccountSeesNoneOfTheLegacyValuesThroughTheServices() {
        plantEveryStoreFor(OWNER);
        Started started = start();

        caller.set(OTHER);
        assertAll(
                () -> assertTrue(started.crossAccount().describeDestinations(null, null, null, REGION).items()
                        .isEmpty()),
                () -> assertTrue(started.crossAccount().describeAccountPolicies(POLICY_TYPE, null, REGION).isEmpty()),
                () -> assertThrows(AwsException.class, () -> started.delivery().getDeliverySource("legacy-src",
                        REGION)),
                () -> assertThrows(AwsException.class, () -> started.delivery().getDeliveryDestination("legacy-out",
                        REGION)),
                () -> assertThrows(AwsException.class, () -> started.delivery().getDelivery("legacy-id", REGION)),
                () -> assertTrue(started.exports().describe(null, null, 50, null, REGION).tasks().isEmpty()),
                () -> assertTrue(started.logs().describeResourcePolicies(true, null, REGION).isEmpty()));
    }

    @Test
    void whereTheOwnerAlreadyHoldsTheKeyItsValueStaysTheOldOneIsDroppedAndOneWarningSaysSoPerValue() {
        plantEveryStoreFor(OWNER);
        List<Object> current = probes().stream().map(probe -> {
            probe.plant().accept(OWNER + "/" + probe.key(), probe.reference().apply(OWNER));
            return (Object) probe.raw().get(OWNER + "/" + probe.key()).orElseThrow();
        }).toList();

        List<String> warnings = LogCapture.warnings(LogCapture.captureFromThisThread(
                AccountAwareStorageBackend.class, this::start));

        List<Probe> probes = probes();
        assertEquals(probes.size(), warnings.size(), warnings::toString);
        assertAll(probes.stream().map(probe -> (Executable) () -> assertAll(probe.name(),
                () -> assertEquals(Set.of(OWNER + "/" + probe.key()), probe.raw().keys()),
                () -> assertSame(current.get(probes.indexOf(probe)),
                        probe.raw().get(OWNER + "/" + probe.key()).orElseThrow()))));
    }

    @Test
    void aSecondStartLeavesWhatTheFirstMovedAloneAndWarnsOfNothing() {
        plantEveryStoreFor(OWNER);
        start();
        List<Set<String>> keysAfterFirstStart = probes().stream().map(probe -> Set.copyOf(probe.raw().keys()))
                .toList();

        List<String> warnings = LogCapture.warnings(LogCapture.captureFromThisThread(
                AccountAwareStorageBackend.class, this::start));

        List<Probe> probes = probes();
        assertTrue(warnings.isEmpty(), warnings::toString);
        assertAll(probes.stream().map(probe -> (Executable) () -> assertEquals(
                keysAfterFirstStart.get(probes.indexOf(probe)), probe.raw().keys(), probe.name())));
    }
}
