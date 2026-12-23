package io.floci.aws.services.organizations;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.organizations.model.CreateAccountStatus;
import io.floci.aws.services.organizations.model.Handshake;
import io.floci.aws.services.organizations.model.Organization;
import io.floci.aws.services.organizations.model.OrganizationAccount;
import io.floci.aws.services.organizations.model.OrganizationPolicy;
import io.floci.aws.services.organizations.model.OrganizationalUnit;
import io.floci.aws.testutil.LogCapture;
import io.floci.core.storage.InMemoryStorage;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * An entry kept without an account prefix is given out, or moved, only to the account its ARN names
 * (the management account of its organization), and to the default account when the ARN names none.
 */
class OrganizationsLegacyOwnerTest {

    private static final String DEFAULT_ACCOUNT = "000000000000";
    private static final String OWNER = "111111111111";
    private static final String OTHER = "222222222222";
    private static final List<String> OTHERS_FIRST = List.of(OTHER, OWNER, DEFAULT_ACCOUNT);

    private final AtomicReference<String> caller = new AtomicReference<>(DEFAULT_ACCOUNT);
    private final Instance<RequestContext> requests = requestsFrom(caller);

    private final InMemoryStorage<String, Organization> rawOrganizations = new InMemoryStorage<>();
    private final InMemoryStorage<String, OrganizationAccount> rawAccounts = new InMemoryStorage<>();
    private final InMemoryStorage<String, OrganizationalUnit> rawUnits = new InMemoryStorage<>();
    private final InMemoryStorage<String, OrganizationPolicy> rawPolicies = new InMemoryStorage<>();
    private final InMemoryStorage<String, CreateAccountStatus> rawStatuses = new InMemoryStorage<>();
    private final InMemoryStorage<String, Handshake> rawHandshakes = new InMemoryStorage<>();

    private final AccountAwareStorageBackend<Organization> organizations = awareOver(rawOrganizations);
    private final AccountAwareStorageBackend<OrganizationAccount> accounts = awareOver(rawAccounts);
    private final AccountAwareStorageBackend<OrganizationalUnit> units = awareOver(rawUnits);
    private final AccountAwareStorageBackend<OrganizationPolicy> policies = awareOver(rawPolicies);
    private final AccountAwareStorageBackend<CreateAccountStatus> statuses = awareOver(rawStatuses);
    private final AccountAwareStorageBackend<Handshake> handshakes = awareOver(rawHandshakes);

    private record Probe(String name, AccountAwareStorageBackend<?> store, InMemoryStorage<String, ?> raw, String key,
                         BiConsumer<String, String> plant) { }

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
        return "arn:aws:organizations::" + account + ":" + resource;
    }

    private <V> Probe probe(String name, AccountAwareStorageBackend<V> store, InMemoryStorage<String, V> raw,
                            Function<String, V> value) {
        return new Probe(name, store, raw, "legacy-" + name, (key, arn) -> raw.put(key, value.apply(arn)));
    }

    private List<Probe> probes() {
        return List.of(
                probe("organization", organizations, rawOrganizations, arn -> {
                    Organization value = new Organization();
                    value.setArn(arn);
                    return value;
                }),
                probe("account", accounts, rawAccounts, arn -> {
                    OrganizationAccount value = new OrganizationAccount();
                    value.setArn(arn);
                    return value;
                }),
                probe("unit", units, rawUnits, arn -> {
                    OrganizationalUnit value = new OrganizationalUnit();
                    value.setArn(arn);
                    return value;
                }),
                probe("policy", policies, rawPolicies, arn -> {
                    OrganizationPolicy value = new OrganizationPolicy();
                    value.setArn(arn);
                    return value;
                }),
                probe("handshake", handshakes, rawHandshakes, arn -> {
                    Handshake value = new Handshake();
                    value.setArn(arn);
                    return value;
                }));
    }

    private void start() {
        new OrganizationsService(JacksonConfig.jsonMapper(), new RegionResolver("us-east-1", DEFAULT_ACCOUNT),
                organizations, accounts, units, policies, statuses, handshakes);
    }

    private void plantEveryStoreFor(String arnAccountOrNull) {
        String arn = arnAccountOrNull == null ? null : arn(arnAccountOrNull, "thing/legacy");
        probes().forEach(probe -> probe.plant().accept(probe.key(), arn));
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
    void everyLegacyValueGoesToTheAccountItsArnNamesAtStart() {
        plantEveryStoreFor(OWNER);

        start();

        assertAll(probes().stream().map(probe -> (Executable) () -> {
            assertEquals(Set.of(OWNER + "/" + probe.key()), probe.raw().keys(), probe.name());
            assertEquals(Set.of(OWNER), accountsFinding(probe.store(), probe.key(), OTHERS_FIRST), probe.name());
        }));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "not-an-arn", "arn:aws:organizations:::thing/x", "arn:aws:organizations::aws:thing/x"})
    void aLegacyValueWhoseArnNamesNoUsableAccountIsTheDefaultAccounts(String arn) {
        probes().forEach(probe -> probe.plant().accept(probe.key(), arn));

        start();

        assertAll(probes().stream().map(probe -> (Executable) () -> assertEquals(Set.of(DEFAULT_ACCOUNT),
                accountsFinding(probe.store(), probe.key(), OTHERS_FIRST), probe.name())));
    }

    @Test
    void aLegacyValuePlantedAfterStartIsGivenOnlyToTheAccountItsArnNames() {
        start();
        plantEveryStoreFor(OWNER);

        assertAll(probes().stream().map(probe -> (Executable) () -> assertEquals(Set.of(OWNER),
                accountsFinding(probe.store(), probe.key(), OTHERS_FIRST), probe.name())));
    }

    @Test
    void whereTheOwnerAlreadyHoldsTheKeyItsEntryStaysAndTheOldOneIsDropped() {
        plantEveryStoreFor(OWNER);
        List<Probe> probes = probes();
        probes.forEach(probe -> probe.plant().accept(OWNER + "/" + probe.key(), arn(OWNER, "thing/kept")));
        List<?> held = probes.stream().map(probe -> probe.raw().get(OWNER + "/" + probe.key()).orElseThrow())
                .toList();

        List<String> warnings = LogCapture.warnings(LogCapture.captureFromThisThread(
                AccountAwareStorageBackend.class, this::start));

        assertEquals(probes.size(), warnings.size(), warnings::toString);
        assertAll(probes.stream().map(probe -> (Executable) () -> {
            assertEquals(Set.of(OWNER + "/" + probe.key()), probe.raw().keys(), probe.name());
            assertSame(held.get(probes.indexOf(probe)), probe.raw().get(OWNER + "/" + probe.key()).orElseThrow(),
                    probe.name());
        }));
    }

    @Test
    void aSecondStartMovesNothingAndWarnsOfNothing() {
        plantEveryStoreFor(OWNER);
        start();
        Set<String> after = Set.copyOf(rawOrganizations.keys());

        List<String> warnings = LogCapture.warnings(LogCapture.captureFromThisThread(
                AccountAwareStorageBackend.class, this::start));

        assertTrue(warnings.isEmpty(), warnings::toString);
        assertEquals(after, rawOrganizations.keys());
    }
}
