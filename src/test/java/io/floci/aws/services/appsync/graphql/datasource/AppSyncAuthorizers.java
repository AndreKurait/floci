package io.floci.aws.services.appsync.graphql.datasource;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.PassedRoleLookups;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ResourceArnBuilder;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ScpProvider;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.testing.StoredResourceKeys;
import jakarta.enterprise.inject.Instance;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The AppSync data source authorizer, with the role checks a real server gives it and the stores a test names. What a
 * caller's own credentials allow is not decided here.
 */
final class AppSyncAuthorizers {

    private AppSyncAuthorizers() {
    }

    static AppSyncDataSourceAuthorizer authorizer(IamService iam, RdsService rds, RegionResolver regions,
                                                  ObjectMapper mapper, EmulatorConfig config,
                                                  StoredResourceArns... stores) {
        return authorizerOver(new ResourceArnBuilder(), iam, rds, regions, mapper, config, stores);
    }

    /** An authorizer whose role requests find their resources with {@code arns}. */
    @SuppressWarnings("unchecked")
    static AppSyncDataSourceAuthorizer authorizerOver(ResourceArnBuilder arns, IamService iam, RdsService rds,
                                                      RegionResolver regions, ObjectMapper mapper,
                                                      EmulatorConfig config, StoredResourceArns... stores) {
        IamPolicyEvaluator evaluator = new IamPolicyEvaluator(mapper);
        Instance<ResourcePolicyProvider> providers = mock(Instance.class);
        when(providers.iterator()).thenAnswer(ignored -> List.<ResourcePolicyProvider>of().iterator());
        Instance<ScpProvider> scps = mock(Instance.class);
        when(scps.isResolvable()).thenReturn(false);
        RoleResourceAccessAuthorizer access = new RoleResourceAccessAuthorizer(iam, evaluator, providers, scps,
                arns, StoredResourceKeys.resolver("000000000000", "us-east-1", stores),
                new PassedRoleLookups(iam, List.of()));
        return new AppSyncDataSourceAuthorizer(iam, new AssumeRolePolicyEvaluator(mapper, evaluator), access,
                mock(ForwardedRequestAuthorizer.class), rds, regions, config);
    }
}
