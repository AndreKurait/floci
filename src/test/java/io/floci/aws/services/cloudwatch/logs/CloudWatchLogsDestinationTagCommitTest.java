package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.cloudwatch.logs.model.LogDestination;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/** Tags are an authorization input: a store that refuses a tag or untag write must leave readers the stored tags. */
class CloudWatchLogsDestinationTagCommitTest {
    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String TARGET = "arn:aws:kinesis:us-east-1:" + ACCOUNT + ":stream/owned";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/owned";

    private final AtomicBoolean refuse = new AtomicBoolean();
    private CloudWatchLogsCrossAccountService service;
    private String arn;

    @BeforeEach
    void setUp() {
        InMemoryStorage<String, LogDestination> destinations = new InMemoryStorage<>() {
            @Override
            public synchronized void put(String key, LogDestination value) {
                if (refuse.get()) {
                    throw new IllegalStateException("the destination store refused the write");
                }
                super.put(key, value);
            }
        };
        service = new CloudWatchLogsCrossAccountService(destinations, new InMemoryStorage<>(),
                new RegionResolver(REGION, ACCOUNT), new ObjectMapper(),
                mock(CloudWatchLogsDestinationTargetService.class));
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("owner", "platform");
        tags.put("env", "prod");
        arn = service.putDestination("tagged", TARGET, ROLE, tags, REGION).getArn();
    }

    @Test
    void aRefusedTagWriteLeavesTheStoredTags() {
        refuse.set(true);

        assertThrows(IllegalStateException.class,
                () -> service.tagDestination(arn, Map.of("env", "dev", "extra", "x"), REGION));

        assertEquals(Map.of("owner", "platform", "env", "prod"), service.listDestinationTags(arn, REGION));
    }

    @Test
    void aRefusedUntagLeavesTheTagInPlaceForTheNextAuthorization() {
        refuse.set(true);

        assertThrows(IllegalStateException.class,
                () -> service.untagDestination(arn, List.of("owner", "env"), REGION));

        assertEquals(Map.of("owner", "platform", "env", "prod"), service.listDestinationTags(arn, REGION));
    }

    @Test
    void aWriteAfterARefusedOneStartsFromTheStoredTags() {
        refuse.set(true);
        assertThrows(IllegalStateException.class, () -> service.tagDestination(arn, Map.of("env", "dev"), REGION));
        refuse.set(false);

        service.untagDestination(arn, List.of("owner"), REGION);

        assertEquals(Map.of("env", "prod"), service.listDestinationTags(arn, REGION));
    }

    @Test
    void thePolicyOfADestinationLeavesItsTags() {
        service.putDestinationPolicy("tagged", "{\"Statement\":[]}", REGION);

        assertEquals(Map.of("owner", "platform", "env", "prod"), service.listDestinationTags(arn, REGION));
    }

    @Test
    void updatingADestinationLeavesItsTags() {
        service.putDestination("tagged", TARGET + "-other", ROLE, REGION);

        assertEquals(Map.of("owner", "platform", "env", "prod"), service.listDestinationTags(arn, REGION));
    }
}
