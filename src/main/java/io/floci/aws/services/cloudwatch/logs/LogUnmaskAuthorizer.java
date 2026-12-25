package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.node.JsonNodeFactory;

/**
 * Checks {@code logs:Unmask} for a caller who asks for what a data protection policy masked. The permission acts on a
 * log group, which a {@code StartQuery} asks for in its query and a {@code GetQueryResults} does not name, so each is
 * asked what a {@code FilterLogEvents} that unmasks the group's events is. AWS checks a {@code GetLogEvents} on the
 * group's streams without naming the one, as in {@code log-group:NAME:log-stream:}, so a policy whose resource is the
 * group alone does not cover it.
 */
@ApplicationScoped
public class LogUnmaskAuthorizer {

    private static final String ACTION = "logs:Unmask";
    private static final String OPERATION = "logs:FilterLogEvents";
    private static final String STREAMS = ":" + CloudWatchLogsResourceType.LOG_STREAM.prefix();

    private final ForwardedRequestAuthorizer requests;
    private final RegionResolver regions;

    @Inject
    public LogUnmaskAuthorizer(ForwardedRequestAuthorizer requests, RegionResolver regions) {
        this.requests = requests;
        this.regions = regions;
    }

    /** @throws AwsException {@code AccessDeniedException} when a policy refuses {@code caller} the group's data */
    void require(Caller caller, String groupName, String region) {
        require(caller, groupName, "", region);
    }

    /** As {@link #require}, for a request that reads one of the group's streams. */
    void requireOfStream(Caller caller, String groupName, String region) {
        require(caller, groupName, STREAMS, region);
    }

    private void require(Caller caller, String groupName, String below, String region) {
        SentRequest request = SentRequest.json(JsonNodeFactory.instance.objectNode()
                .put("logGroupName", groupName).put("unmask", true));
        requests.actionRefusal(caller, ACTION, OPERATION, request, below, regions.partitionForRegion(region), region,
                regions.getAccountId()).ifPresent(refusal -> {
                    throw new AwsException("AccessDeniedException", refusal, 400);
                });
    }
}
