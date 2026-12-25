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
 * log group, which a {@code GetLogEvents} names only through its stream, a {@code StartQuery} asks for in its query and
 * a {@code GetQueryResults} does not name, so each is asked what a {@code FilterLogEvents} that unmasks the group's
 * events is.
 */
@ApplicationScoped
public class LogUnmaskAuthorizer {

    private static final String ACTION = "logs:Unmask";
    private static final String OPERATION = "logs:FilterLogEvents";

    private final ForwardedRequestAuthorizer requests;
    private final RegionResolver regions;

    @Inject
    public LogUnmaskAuthorizer(ForwardedRequestAuthorizer requests, RegionResolver regions) {
        this.requests = requests;
        this.regions = regions;
    }

    /** @throws AwsException {@code AccessDeniedException} when a policy refuses {@code caller} the group's data */
    void require(Caller caller, String groupName, String region) {
        SentRequest request = SentRequest.json(JsonNodeFactory.instance.objectNode()
                .put("logGroupName", groupName).put("unmask", true));
        requests.actionRefusal(caller, ACTION, OPERATION, request, regions.partitionForRegion(region), region,
                regions.getAccountId()).ifPresent(refusal -> {
                    throw new AwsException("AccessDeniedException", refusal, 400);
                });
    }
}
