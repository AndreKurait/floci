package io.floci.aws.testing;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestConditionSpelling;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.dynamodb.DynamoDbFacade;
import jakarta.enterprise.inject.Instance;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The condition keys of stored resources for a test that decides a call with them: a real
 * {@link IamConditionContextResolver} over the resources a test names, as the check of a direct request reads them.
 */
public final class StoredResourceKeys {

    private StoredResourceKeys() {
    }

    /** The resolver a direct request's check reads the keys of its resource with, over {@code stores} alone. */
    @SuppressWarnings("unchecked")
    public static IamConditionContextResolver resolver(String account, String region, StoredResourceArns... stores) {
        RequestContext requestContext = new RequestContext();
        requestContext.setAccountId(account);
        requestContext.setRegion(region);
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.defaultRegion()).thenReturn(region);
        Instance<StoredResourceArns> stored = mock(Instance.class);
        when(stored.iterator()).thenAnswer(call -> List.of(stores).iterator());
        Instance<RequestConditionSpelling> spellings = mock(Instance.class);
        when(spellings.isUnsatisfied()).thenReturn(true);
        when(spellings.iterator()).thenAnswer(call -> List.<RequestConditionSpelling>of().iterator());
        // No DynamoDB either: a table's keys are those a store names.
        Instance<DynamoDbFacade> tables = mock(Instance.class);
        return new IamConditionContextResolver(tables, null, null, null, null, spellings, stored, null,
                requestContext, new RegionResolver(region, account), config, null, mock(ResolvedServiceCatalog.class));
    }

    /** What {@code namespace}'s service holds: {@code tags} on {@code resource}, and no other resource. */
    public static StoredResourceArns tagged(String namespace, String resource, Map<String, String> tags) {
        return new StoredResourceArns() {
            @Override
            public String namespace() {
                return namespace;
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }

            @Override
            public Map<String, String> storedTags(String arn) {
                return resource.equals(arn) ? tags : Map.of();
            }
        };
    }

    /** A service whose store cannot be read: the keys of any of its resources fail to resolve. */
    public static StoredResourceArns unreadable(String namespace) {
        return new StoredResourceArns() {
            @Override
            public String namespace() {
                return namespace;
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }

            @Override
            public Map<String, String> storedTags(String arn) {
                throw new IllegalStateException("the " + namespace + " store cannot be read");
            }
        };
    }
}
