package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.cloudwatch.logs.model.LogDestination;
import io.floci.aws.testing.RefusingStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import static io.floci.aws.testing.TagCommitAssertions.assertRefusedWritesLeaveTags;
import static io.floci.aws.testing.TagCommitAssertions.tags;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

/** Tags are an authorization input: a store that refuses a tag or untag write must leave readers the stored tags. */
class CloudWatchLogsDestinationTagCommitTest {
    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String TARGET = "arn:aws:kinesis:us-east-1:" + ACCOUNT + ":stream/owned";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/owned";

    private final RefusingStore<LogDestination> destinations = new RefusingStore<>();
    private CloudWatchLogsCrossAccountService service;
    private String arn;

    @BeforeEach
    void setUp() {
        service = new CloudWatchLogsCrossAccountService(destinations, new InMemoryStorage<>(),
                new RegionResolver(REGION, ACCOUNT), new ObjectMapper(),
                mock(CloudWatchLogsDestinationTargetService.class));
        arn = service.putDestination("tagged", TARGET, ROLE, tags(), REGION).getArn();
    }

    @Test
    void aRefusedTagWriteLeavesTheStoredTags() {
        assertRefusedWritesLeaveTags(destinations::refuse, tags -> service.tagDestination(arn, tags, REGION),
                keys -> service.untagDestination(arn, keys, REGION), () -> service.listDestinationTags(arn, REGION));
    }

    @Test
    void thePolicyOfADestinationLeavesItsTags() {
        service.putDestinationPolicy("tagged", "{\"Statement\":[]}", REGION);

        assertEquals(tags(), service.listDestinationTags(arn, REGION));
    }

    @Test
    void updatingADestinationLeavesItsTags() {
        service.putDestination("tagged", TARGET + "-other", ROLE, REGION);

        assertEquals(tags(), service.listDestinationTags(arn, REGION));
    }
}
