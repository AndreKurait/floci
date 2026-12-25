package io.floci.aws.services.eks;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.RequestCallerResolver;
import io.floci.core.storage.InMemoryStorage;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

import java.time.Clock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class EksAccessPolicyRouteTest {
    @ParameterizedTest
    @ValueSource(strings = {"aws", "aws-us-gov", "aws-cn"})
    void routePreservesPolicyFieldsAndUsesSignedPartitionScopedPages(String partition) {
        EksService service = mock(EksService.class);
        when(service.requestPartition()).thenReturn(partition);
        EksAccessEntryService entries = new EksAccessEntryService(new InMemoryStorage<>(), mock(IamService.class),
                Clock.systemUTC(), mock(RequestCallerResolver.class));
        EksController controller = new EksController(service, entries, null, null,
                JacksonConfig.jsonMapper(), null, null);
        String token;
        String firstName;
        try (Response first = controller.listAccessPolicies("1", null)) {
            assertEquals(200, first.getStatus());
            JsonNode body = JacksonConfig.jsonMapper().valueToTree(first.getEntity());
            assertEquals(1, body.path("accessPolicies").size());
            JsonNode policy = body.path("accessPolicies").get(0);
            firstName = policy.path("name").asString();
            assertEquals(EksAccessPolicyCatalog.names().getFirst(), firstName);
            assertEquals("arn:" + partition + ":eks::aws:cluster-access-policy/" + firstName,
                    policy.path("arn").asString());
            token = body.path("nextToken").asString();
        }
        try (Response second = controller.listAccessPolicies("1", token)) {
            JsonNode body = JacksonConfig.jsonMapper().valueToTree(second.getEntity());
            String secondName = body.path("accessPolicies").get(0).path("name").asString();
            assertEquals(EksAccessPolicyCatalog.names().get(1), secondName);
            assertNotEquals(firstName, secondName);
        }
        assertThrows(AwsException.class, () -> controller.listAccessPolicies("1", token + "x"));
        when(service.requestPartition()).thenReturn("aws".equals(partition) ? "aws-cn" : "aws");
        AwsException refused = assertThrows(AwsException.class,
                () -> controller.listAccessPolicies("1", token));
        assertEquals("InvalidParameterException", refused.getErrorCode());
    }
}
