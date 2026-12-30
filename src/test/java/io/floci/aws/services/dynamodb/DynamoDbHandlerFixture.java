package io.floci.aws.services.dynamodb;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.dynamodb.backend.DynamoDbTableAccess;
import io.floci.aws.services.dynamodb.backend.NativeDynamoDbBackend;
import io.floci.aws.services.iam.CreatedServiceLinkedRoles;
import tools.jackson.databind.ObjectMapper;

import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.withSettings;

/** The handler requests reach first, over the native engine. */
final class DynamoDbHandlerFixture {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private DynamoDbHandlerFixture() {}

    static DynamoDbJsonHandler handler(DynamoDbService service, DynamoDbStreamService streams, RegionResolver regions) {
        NativeDynamoDbJsonHandler nativeHandler = new NativeDynamoDbJsonHandler(service, streams, null, MAPPER);
        return new DynamoDbJsonHandler(
                new NativeDynamoDbBackend(nativeHandler, null, null, service, streams, null, MAPPER),
                regions, new DynamoDbTableKeyAuthorizer(null, null, unrecorded(DynamoDbTableAccess.class), regions),
                new DynamoDbRequestMetrics(null, null, null, mock(EmulatorConfig.class, RETURNS_DEEP_STUBS)),
                unrecorded(CreatedServiceLinkedRoles.class), unrecorded(DynamoDbCallerAccess.class));
    }

    /** A mock that keeps none of its calls, as a long run makes one with each request. */
    private static <T> T unrecorded(Class<T> type) {
        return mock(type, withSettings().stubOnly());
    }
}
