package io.floci.aws.services.cloudtrail;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.ContainerLogSink;
import io.floci.aws.services.cloudtrail.model.Trail;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class TrailLogGroupAccessTest {

    private static final String ACCOUNT = "123456789012";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/trail-to-logs";
    private static final String STREAM = ACCOUNT + "_CloudTrail_us-east-1";
    /** 2026-10-16T08:00:00Z. */
    private static final long EVENT_TIME = 1792137600000L;

    private final ContainerLogSink sink = mock(ContainerLogSink.class);
    private final ContainerLogSink asRole = mock(ContainerLogSink.class);
    private final TrailLogGroupAccess access = new TrailLogGroupAccess(mock(ServiceRoleAuthorizer.class),
            mock(CloudWatchLogsService.class), sink);

    @BeforeEach
    void writeAsARole() {
        when(sink.writingAs(any())).thenReturn(asRole);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", ":*"})
    void eventsArePutAsTheTrailsRoleInTheStreamNamedAfterTheTrailsAccountAndRegion(String everyStream) {
        ObjectNode event = event(0);

        access.write(trail(ACCOUNT, everyStream), List.of(event));

        verify(sink).writingAs(new ContainerLogSink.Writer(ACCOUNT, ROLE, "cloudtrail.amazonaws.com", null));
        verify(asRole).ensureStream(ACCOUNT, "audit", STREAM, "us-east-1");
        verify(asRole).putEvents(ACCOUNT, "audit", STREAM,
                List.of(new ContainerLogSink.Event(EVENT_TIME, event.toString())), "us-east-1");
    }

    /** "CloudTrail does not send events over 256 KB to CloudWatch Logs or EventBridge." */
    @Test
    void anEventOver256KilobytesIsLeftOut() {
        int empty = event(0).toString().length();
        ObjectNode largest = event(TrailLogGroupAccess.MAX_EVENT_BYTES - empty);
        ObjectNode tooLarge = event(TrailLogGroupAccess.MAX_EVENT_BYTES - empty + 1);
        assertEquals(256 * 1024, largest.toString().length());

        access.write(trail(ACCOUNT, ":*"), List.of(tooLarge, largest));

        verify(asRole).putEvents(ACCOUNT, "audit", STREAM,
                List.of(new ContainerLogSink.Event(EVENT_TIME, largest.toString())), "us-east-1");
    }

    @Test
    void eventsAreNotPutInTheLogGroupOfThatNameWhenTheTrailNamesAnotherAccounts() {
        AwsException refused = assertThrows(AwsException.class,
                () -> access.write(trail("210987654321", ":*"), List.of(event(0))));

        assertEquals("ResourceNotFoundException", refused.getErrorCode());

        verifyNoInteractions(sink);
    }

    private static ObjectNode event(int padding) {
        return JacksonConfig.jsonMapper().createObjectNode().put("eventTime", "2026-10-16T08:00:00Z")
                .put("eventName", "CreateUser").put("userAgent", "a".repeat(padding));
    }

    private static Trail trail(String groupAccount, String everyStream) {
        return new Trail("audit", "arn:aws:cloudtrail:us-east-1:" + ACCOUNT + ":trail/audit", "audit-files", null, null,
                true, true, "us-east-1", false, false, false, false, null,
                "arn:aws:logs:us-east-1:" + groupAccount + ":log-group:audit" + everyStream, ROLE);
    }
}
