package io.floci.aws.core.common;

import io.floci.aws.services.apigateway.ExecuteApiResourceType;
import io.floci.aws.services.emrcontainers.EmrContainersResourceType;
import io.floci.aws.services.lambda.LambdaResourceType;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@link ArnResourcePrefix#segment()} and the encoded execute-api prefix replace the {@code prefix().replace(...)}
 * cuts that service classes made of the same prefixes. Each assertion pins the word the cut produced, so the patterns
 * and path checks built from them are the strings they were.
 */
class ArnResourcePrefixSegmentTest {

    @Test
    void segmentIsTheKindAloneWithoutItsSeparators() {
        assertEquals("user", IamResourceType.USER.segment());
        assertEquals("role", IamResourceType.ROLE.segment());
        assertEquals("jobruns", EmrContainersResourceType.JOB_RUN.segment());
        assertEquals("endpoints", EmrContainersResourceType.ENDPOINT.segment());
        assertEquals("revision", LambdaResourceType.WEB_REVISION.segment());
        assertEquals("endpoint", LambdaResourceType.WEB_ENDPOINT.segment());
    }

    @Test
    void segmentEqualsTheSlashCutItReplaces() {
        for (ArnResourcePrefix kind : new ArnResourcePrefix[] {IamResourceType.USER, IamResourceType.ROLE,
                EmrContainersResourceType.JOB_RUN, EmrContainersResourceType.ENDPOINT,
                LambdaResourceType.WEB_REVISION, LambdaResourceType.WEB_ENDPOINT}) {
            assertEquals(kind.prefix().replace("/", ""), kind.segment(), kind.prefix());
        }
    }

    @Test
    void segmentOfAColonKindDropsTheColon() {
        ArnResourcePrefix colon = () -> "db:";
        assertEquals("db", colon.segment());
    }

    @Test
    void theConnectionsPrefixIsAlsoAvailablePercentEncoded() {
        assertEquals("/@connections", ExecuteApiResourceType.CONNECTIONS.prefix());
        assertEquals("/%40connections", ExecuteApiResourceType.CONNECTIONS.encodedPrefix());
        assertEquals("/authorizers/", ExecuteApiResourceType.AUTHORIZER.encodedPrefix());
    }
}
