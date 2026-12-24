package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.docker.ContainerLogSink;
import io.floci.aws.services.iam.ServiceRoleRequestAuthorizer;
import io.floci.aws.services.iam.ServiceRoleRequestAuthorizer.ServiceRole;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Sends container log lines to CloudWatch Logs. An {@link AwsException} from creating a log group or stream,
 * most often because it already exists, is not a failure here.
 */
@ApplicationScoped
public class CloudWatchLogsContainerLogSink implements ContainerLogSink {

    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();

    private final CloudWatchLogsService cloudWatchLogsService;
    private final ServiceRoleRequestAuthorizer roleRequests;

    @Inject
    public CloudWatchLogsContainerLogSink(CloudWatchLogsService cloudWatchLogsService,
                                          ServiceRoleRequestAuthorizer roleRequests) {
        this.cloudWatchLogsService = cloudWatchLogsService;
        this.roleRequests = roleRequests;
    }

    @Override
    public ContainerLogSink writingAs(Writer writer) {
        ServiceRole role = new ServiceRole(writer.roleArn(), writer.accountId(), writer.servicePrincipal(),
                writer.sourceArn());
        return new CheckedSink(writer.accountId(), (operation, request, owner, region) ->
                roleRequests.refusal(role, operation, request, owner, region));
    }

    @Override
    public ContainerLogSink writingAsSession(String accountId, String accessKeyId) {
        return new CheckedSink(accountId, (operation, request, owner, region) ->
                roleRequests.sessionRefusal(accessKeyId, operation, request, owner, region));
    }

    @Override
    public void ensureGroup(String accountId, String logGroup, String kmsKeyArn, String region) {
        try {
            cloudWatchLogsService.createLogGroupForAccount(accountId, logGroup, null, null, false, kmsKeyArn,
                    region);
        } catch (AwsException e) {
            if (kmsKeyArn != null && "ResourceAlreadyExistsException".equals(e.getErrorCode())) {
                RequestScopes.runAs(accountId, region,
                        () -> cloudWatchLogsService.associateKmsKey(logGroup, kmsKeyArn, region));
            }
        }
    }

    @Override
    public void ensureStream(String accountId, String logGroup, String logStream, String region) {
        try {
            cloudWatchLogsService.createLogStreamForAccount(accountId, logGroup, logStream, region);
        } catch (AwsException ignored) {
            // Already exists
        }
    }

    @Override
    public void putEvents(String accountId, String logGroup, String logStream, List<Event> events, String region) {
        List<Map<String, Object>> logEvents = new ArrayList<>(events.size());
        for (Event event : events) {
            Map<String, Object> logEvent = new HashMap<>();
            logEvent.put("timestamp", event.timestamp());
            logEvent.put("message", event.message());
            logEvents.add(logEvent);
        }
        cloudWatchLogsService.putLogEventsForAccount(accountId, logGroup, logStream, logEvents, region);
    }

    /** Why a writer may not make a request, or empty when it may. */
    @FunctionalInterface
    private interface Decision {

        Optional<String> refusal(String operation, ObjectNode request, String ownerAccount, String region);
    }

    /** The same store, each request decided for its writer first. */
    private final class CheckedSink implements ContainerLogSink {

        private final String writerAccount;
        private final Decision decision;

        private CheckedSink(String writerAccount, Decision decision) {
            this.writerAccount = writerAccount;
            this.decision = decision;
        }

        @Override
        public ContainerLogSink writingAs(Writer writer) {
            return CloudWatchLogsContainerLogSink.this.writingAs(writer);
        }

        @Override
        public ContainerLogSink writingAsSession(String accountId, String accessKeyId) {
            return CloudWatchLogsContainerLogSink.this.writingAsSession(accountId, accessKeyId);
        }

        @Override
        public void ensureGroup(String accountId, String logGroup, String kmsKeyArn, String region) {
            String owner = owner(accountId);
            boolean exists = cloudWatchLogsService.logGroupExistsForAccount(owner, logGroup, region);
            if (exists && kmsKeyArn == null) {
                return;
            }
            ObjectNode request = JSON.createObjectNode().put("logGroupName", logGroup);
            if (kmsKeyArn != null) {
                request.put("kmsKeyId", kmsKeyArn);
            }
            require(exists ? "logs:AssociateKmsKey" : "logs:CreateLogGroup", request, owner, region);
            CloudWatchLogsContainerLogSink.this.ensureGroup(owner, logGroup, kmsKeyArn, region);
        }

        @Override
        public void ensureStream(String accountId, String logGroup, String logStream, String region) {
            String owner = owner(accountId);
            if (cloudWatchLogsService.logStreamExistsForAccount(owner, logGroup, logStream, region)) {
                return;
            }
            require("logs:CreateLogStream", stream(logGroup, logStream), owner, region);
            CloudWatchLogsContainerLogSink.this.ensureStream(owner, logGroup, logStream, region);
        }

        @Override
        public void putEvents(String accountId, String logGroup, String logStream, List<Event> events,
                              String region) {
            String owner = owner(accountId);
            require("logs:PutLogEvents", stream(logGroup, logStream), owner, region);
            CloudWatchLogsContainerLogSink.this.putEvents(owner, logGroup, logStream, events, region);
        }

        private String owner(String accountId) {
            return accountId == null ? writerAccount : accountId;
        }

        private static ObjectNode stream(String logGroup, String logStream) {
            return JSON.createObjectNode().put("logGroupName", logGroup).put("logStreamName", logStream);
        }

        private void require(String operation, ObjectNode request, String owner, String region) {
            Optional<String> refusal = decision.refusal(operation, request, owner, region);
            if (refusal.isPresent()) {
                throw new AwsException("AccessDeniedException", refusal.get(), 400);
            }
        }
    }
}
