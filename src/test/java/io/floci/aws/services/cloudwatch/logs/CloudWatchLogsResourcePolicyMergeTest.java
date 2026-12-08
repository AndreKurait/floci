package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudwatch.logs.model.ResourcePolicy;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CloudWatchLogsResourcePolicyMergeTest {
    private static final String REGION = "us-east-1";
    private final AtomicLong clock = new AtomicLong(1000);
    private final CloudWatchLogsService service = new CloudWatchLogsService(
            new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
            new InMemoryStorage<>(), new InMemoryStorage<>(), 100,
            new RegionResolver(REGION, "123456789012"), 0L, clock::get);

    @Test
    void originalAccountPolicyApiUsesTheInjectedClockAndStaysOutsideScopedPolicies() {
        ResourcePolicy original = service.putResourcePolicy("account-policy", "{}", REGION);
        assertEquals(1000, original.getLastUpdatedTime());
        assertEquals(1, service.describeResourcePolicies(REGION).size());
        assertEquals(0, service.describeResourcePolicies(true, null, REGION).size());
    }

    @Test
    void scopedUpdatesRequireTheCurrentRevisionAndUseTheInjectedClock() {
        service.createLogGroup("/merge/policy", null, Map.of(), REGION);
        String arn = "arn:aws:logs:us-east-1:123456789012:log-group:/merge/policy";
        ResourcePolicy first = service.putResourcePolicy(null, "{}", arn, null, REGION);
        assertEquals(1000, first.getLastUpdatedTime());
        assertEquals(0, service.describeResourcePolicies(REGION).size());
        assertEquals(1, service.describeResourcePolicies(true, arn, REGION).size());
        AwsException missing = assertThrows(AwsException.class,
                () -> service.putResourcePolicy(null, "{}", arn, null, REGION));
        assertEquals("InvalidParameterException", missing.getErrorCode());

        clock.set(2000);
        ResourcePolicy next = service.putResourcePolicy(null, "{\"changed\":true}", arn, first.getRevisionId(), REGION);
        assertEquals(2000, next.getLastUpdatedTime());
        assertNotEquals(first.getRevisionId(), next.getRevisionId());
        AwsException stale = assertThrows(AwsException.class,
                () -> service.putResourcePolicy(null, "{}", arn, first.getRevisionId(), REGION));
        assertEquals("OperationAbortedException", stale.getErrorCode());
        assertEquals(next.getRevisionId(),
                service.describeResourcePolicies(true, arn, REGION).getFirst().getRevisionId());
    }
}
