package io.floci.aws.core.common;

import io.floci.aws.config.EmulatorConfig;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Every service that answers IAM's questions about its stored resources ({@link StoredResourceArns}) is asked about
 * the resource of another account as that account, in the Region the ARN names, as the interface promises: a request
 * of one account that a resource policy lets onto a resource of another is decided on the resource's own tags, not
 * on those of a resource the caller's account holds or on none. The check runs over every reader the application
 * holds, so a reader added later is covered without being named here: each is wrapped to report the account and
 * Region its request scope held when it was asked, and to answer with that account as the tag's value.
 */
@QuarkusTest
class StoredResourceArnsAccountScopeTest {

    private static final String REQUEST_ACCOUNT = "111111111111";
    private static final String OWNER_ACCOUNT = "222222222222";
    private static final String REQUEST_REGION = "us-east-1";
    private static final String OWNER_REGION = "eu-west-1";
    private static final String CLIENT_PROXY = "_ClientProxy";

    @Inject
    Instance<StoredResourceArns> readers;

    @Inject
    RegionResolver regions;

    @Inject
    RequestContext requestContext;

    @Inject
    EmulatorConfig config;

    @Inject
    ResolvedServiceCatalog serviceCatalog;

    /** What a reader's request scope held when it was asked for a resource's tags. */
    private record Seen(String reader, String account, String region) {
    }

    @Test
    void everyReaderIsAskedForAnotherAccountsResourceAsThatAccountAndRegion() {
        List<Seen> seen = new CopyOnWriteArrayList<>();
        Set<String> names = new TreeSet<>();
        IamConditionContextResolver resolver = resolverOver(seen, names);

        RequestScopes.callAs(REQUEST_ACCOUNT, REQUEST_REGION, () -> {
            for (String namespace : namespaces()) {
                resolver.resourceTags(arn(namespace, OWNER_ACCOUNT, OWNER_REGION));
            }
            return null;
        });

        assertTrue(names.size() > 50, "the readers the application holds: " + names);
        assertEquals(Set.of(), difference(names, seen), "readers the resolver never asked");
        assertEquals(List.of(), seen.stream()
                .filter(read -> !OWNER_ACCOUNT.equals(read.account()) || !OWNER_REGION.equals(read.region()))
                .toList(), "readers asked in the request's own account or Region");
    }

    @Test
    void theTagsOfAnotherAccountsResourceAreTheOnesItsOwnAccountHolds() {
        IamConditionContextResolver resolver = resolverOver(new CopyOnWriteArrayList<>(), new TreeSet<>());

        Map<String, Map<String, List<String>>> conditions = RequestScopes.callAs(REQUEST_ACCOUNT, REQUEST_REGION,
                () -> Map.of(
                        "sqs", resolver.resourceTags("sqs:SendMessage", queue("sqs", OWNER_ACCOUNT, OWNER_REGION)),
                        "sns", resolver.resourceTags("sns:Publish", queue("sns", OWNER_ACCOUNT, OWNER_REGION))));

        assertEquals(List.of(OWNER_ACCOUNT), conditions.get("sqs").get("aws:ResourceTag/scope"));
        assertEquals(List.of(OWNER_ACCOUNT), conditions.get("sns").get("aws:ResourceTag/scope"));
    }

    @Test
    void aResourceOfTheRequestsOwnAccountAndRegionIsReadAsTheRequestStands() {
        List<Seen> seen = new CopyOnWriteArrayList<>();
        IamConditionContextResolver resolver = resolverOver(seen, new TreeSet<>());

        RequestScopes.callAs(REQUEST_ACCOUNT, REQUEST_REGION, () -> {
            for (String namespace : namespaces()) {
                resolver.resourceTags(arn(namespace, REQUEST_ACCOUNT, REQUEST_REGION));
            }
            return null;
        });

        assertFalse(seen.isEmpty());
        assertEquals(List.of(), seen.stream()
                .filter(read -> !REQUEST_ACCOUNT.equals(read.account()) || !REQUEST_REGION.equals(read.region()))
                .toList());
    }

    @Test
    void anArnNamingNoAccountOrRegionLeavesThatPartOfTheScopeAlone() {
        List<Seen> seen = new CopyOnWriteArrayList<>();
        IamConditionContextResolver resolver = resolverOver(seen, new TreeSet<>());

        RequestScopes.callAs(REQUEST_ACCOUNT, REQUEST_REGION, () -> {
            resolver.resourceTags("arn:aws:s3:::scope-guard-bucket");
            return null;
        });

        assertFalse(seen.isEmpty());
        assertEquals(List.of(), seen.stream()
                .filter(read -> !REQUEST_ACCOUNT.equals(read.account()) || !REQUEST_REGION.equals(read.region()))
                .toList());
    }

    private Set<String> namespaces() {
        Set<String> namespaces = new TreeSet<>();
        for (StoredResourceArns reader : readers) {
            if (reader.namespace() != null && !reader.namespace().isBlank()) {
                namespaces.add(reader.namespace());
            }
        }
        return namespaces;
    }

    private static String arn(String namespace, String account, String region) {
        return "arn:aws:" + namespace + ":" + region + ":" + account + ":scope-guard/probe";
    }

    private static String queue(String namespace, String account, String region) {
        return "arn:aws:" + namespace + ":" + region + ":" + account + ":scope-guard-orders";
    }

    private static Set<String> difference(Set<String> names, List<Seen> seen) {
        Set<String> missing = new TreeSet<>(names);
        seen.forEach(read -> missing.remove(read.reader()));
        return missing;
    }

    @SuppressWarnings("unchecked")
    private IamConditionContextResolver resolverOver(List<Seen> seen, Set<String> names) {
        List<StoredResourceArns> watched = new ArrayList<>();
        int index = 0;
        for (StoredResourceArns reader : readers) {
            String name = reader.getClass().getSimpleName().replace(CLIENT_PROXY, "") + "#" + index++;
            names.add(name);
            watched.add(watching(reader, name, seen));
        }
        Instance<StoredResourceArns> instance = mock(Instance.class);
        when(instance.iterator()).thenAnswer(call -> watched.iterator());
        Instance<RequestConditionSpelling> spellings = mock(Instance.class);
        when(spellings.isUnsatisfied()).thenReturn(true);
        when(spellings.iterator()).thenAnswer(call -> List.<RequestConditionSpelling>of().iterator());
        return new IamConditionContextResolver(null, null, null, null, null, spellings, instance, null, requestContext,
                regions, config, null, serviceCatalog);
    }

    private StoredResourceArns watching(StoredResourceArns reader, String name, List<Seen> seen) {
        return (StoredResourceArns) Proxy.newProxyInstance(StoredResourceArns.class.getClassLoader(),
                new Class<?>[] {StoredResourceArns.class}, (proxy, method, args) -> {
                    if ("storedTags".equals(method.getName())) {
                        seen.add(new Seen(name, regions.getAccountId(), regions.getRegion()));
                        return Map.of("scope", regions.getAccountId());
                    }
                    try {
                        return method.invoke(reader, args);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
    }
}
