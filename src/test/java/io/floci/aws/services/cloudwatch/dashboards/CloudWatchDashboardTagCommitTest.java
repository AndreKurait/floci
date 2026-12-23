package io.floci.aws.services.cloudwatch.dashboards;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.cloudwatch.dashboards.model.Dashboard;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Tags are an authorization input: a store that refuses a tag or untag write must leave readers the stored tags. */
class CloudWatchDashboardTagCommitTest {
    private static final String REGION = "us-east-1";

    private final AtomicBoolean refuse = new AtomicBoolean();
    private CloudWatchDashboardsService service;
    private String arn;

    @BeforeEach
    void setUp() {
        InMemoryStorage<String, Dashboard> dashboards = new InMemoryStorage<>() {
            @Override
            public synchronized void put(String key, Dashboard value) {
                if (refuse.get()) {
                    throw new IllegalStateException("the dashboard store refused the write");
                }
                super.put(key, value);
            }
        };
        service = new CloudWatchDashboardsService(dashboards, new RegionResolver(REGION, "000000000000"));
        arn = service.putDashboard("tagged", "{\"widgets\":[]}", Map.of("owner", "platform", "env", "prod"), REGION)
                .getDashboardArn();
    }

    @Test
    void aRefusedTagWriteLeavesTheStoredTags() {
        refuse.set(true);

        assertThrows(IllegalStateException.class,
                () -> service.tagResource(arn, Map.of("env", "dev", "extra", "x"), REGION));

        assertEquals(Map.of("owner", "platform", "env", "prod"), service.listTagsForResource(arn, REGION));
    }

    @Test
    void aRefusedUntagLeavesTheTagInPlaceForTheNextAuthorization() {
        refuse.set(true);

        assertThrows(IllegalStateException.class,
                () -> service.untagResource(arn, List.of("owner", "env"), REGION));

        assertEquals(Map.of("owner", "platform", "env", "prod"), service.listTagsForResource(arn, REGION));
    }

    @Test
    void aWriteAfterARefusedOneStartsFromTheStoredTags() {
        refuse.set(true);
        assertThrows(IllegalStateException.class, () -> service.tagResource(arn, Map.of("env", "dev"), REGION));
        refuse.set(false);

        service.untagResource(arn, List.of("owner"), REGION);

        assertEquals(Map.of("env", "prod"), service.listTagsForResource(arn, REGION));
    }
}
