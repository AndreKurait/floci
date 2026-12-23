package io.floci.aws.services.cloudformation;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudformation.provisioners.CfnDynamicReferences;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.InMemoryStorageFactory;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;

import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A real {@link CloudFormationService} over in-memory storage, shared by the tests that need one. */
public final class CloudFormationServiceFixture {

    private static final String ACCOUNT = "000000000000";

    private CloudFormationServiceFixture() {
    }

    public static CloudFormationService create(CfnResourceDispatcher dispatcher) {
        return create(dispatcher, mock(S3Service.class), Clock.systemUTC(), new InMemoryStorageFactory(ACCOUNT));
    }

    /** A service that creates up to {@code maxConcurrentResources} of a stack's resources at once. */
    static CloudFormationService create(CfnResourceDispatcher dispatcher, int maxConcurrentResources,
            WaitConditionSignals waitConditionSignals) {
        return create(dispatcher, mock(S3Service.class), maxConcurrentResources, waitConditionSignals);
    }

    static CloudFormationService create(CfnResourceDispatcher dispatcher, S3Service s3Service,
            int maxConcurrentResources, WaitConditionSignals waitConditionSignals) {
        return create(dispatcher, s3Service, Clock.systemUTC(), new InMemoryStorageFactory(ACCOUNT), null,
                mock(GetStackOutputRoleAuthorizer.class), maxConcurrentResources, waitConditionSignals);
    }

    public static CloudFormationService create(CfnResourceDispatcher dispatcher, S3Service s3Service, Clock clock,
            StorageFactory storageFactory) {
        return create(dispatcher, s3Service, clock, storageFactory, null);
    }

    static CloudFormationService create(CfnResourceDispatcher dispatcher, S3Service s3Service, Clock clock,
            StorageFactory storageFactory, CloudFormationEventPublisher eventPublisher) {
        return create(dispatcher, s3Service, clock, storageFactory, eventPublisher,
                mock(GetStackOutputRoleAuthorizer.class));
    }

    static CloudFormationService create(CfnResourceDispatcher dispatcher, S3Service s3Service, Clock clock,
            StorageFactory storageFactory, CloudFormationEventPublisher eventPublisher,
            GetStackOutputRoleAuthorizer stackOutputRoles) {
        return create(dispatcher, s3Service, clock, storageFactory, eventPublisher, stackOutputRoles, 1,
                new WaitConditionSignals());
    }

    private static CloudFormationService create(CfnResourceDispatcher dispatcher, S3Service s3Service, Clock clock,
            StorageFactory storageFactory, CloudFormationEventPublisher eventPublisher,
            GetStackOutputRoleAuthorizer stackOutputRoles, int maxConcurrentResources,
            WaitConditionSignals waitConditionSignals) {
        ObjectMapper objectMapper = JacksonConfig.jsonMapper();
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        when(config.services().cloudformation().maxConcurrentResources()).thenReturn(maxConcurrentResources);
        RegionResolver regionResolver = mock(RegionResolver.class);
        when(regionResolver.getAccountId()).thenReturn(ACCOUNT);
        return new CloudFormationService(dispatcher, CfnResourceAccesses.uncheckedDocuments(s3Service),
                mock(CfnReadAccess.class),
                stackOutputRoles, new CfnDynamicReferences(null, objectMapper),
                objectMapper, config, regionResolver, clock, storageFactory, eventPublisher,
                waitConditionSignals);
    }
}
