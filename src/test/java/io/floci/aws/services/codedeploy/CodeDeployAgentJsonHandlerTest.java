package io.floci.aws.services.codedeploy;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.SessionCredential;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** The default agent API refuses a caller that is not the command's instance as an {@code AccessDeniedException}. */
class CodeDeployAgentJsonHandlerTest {

    private static final String ACCOUNT = "111111111111";
    private static final String REGION = "us-east-1";
    private static final String KEY = "ASIAINSTANCEPROFILE";
    private static final String HOST = "arn:aws:ec2:us-east-1:111111111111:instance/i-agent";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final CodeDeployAgentCommands commands = mock(CodeDeployAgentCommands.class);
    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final RequestContext context = mock(RequestContext.class);
    private final IamService iam = mock(IamService.class);
    private CodeDeployAgentJsonHandler handler;

    @BeforeEach
    void enforceIam() {
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        when(context.getAccessKeyId()).thenReturn(KEY);
        handler = new CodeDeployAgentJsonHandler(commands, config, context, iam);
    }

    @Test
    void aRequestWithoutTheInstanceProfileSessionIsAnAccessDeniedExceptionWithStatus400() {
        when(context.getVerifiedSession()).thenReturn(null);
        assertRefused(poll(HOST));
        verifyNoInteractions(commands);
    }

    @Test
    void aSessionThatIsNotTheLiveInstanceProfileSessionIsAnAccessDeniedExceptionWithStatus400() {
        when(context.getVerifiedSession()).thenReturn(session());
        when(iam.ec2InstanceProfileSession(KEY)).thenReturn(Optional.empty());
        assertRefused(poll(HOST));
        verifyNoInteractions(commands);
    }

    @Test
    void anotherInstanceIsAnAccessDeniedExceptionWithStatus400() {
        SessionCredential session = session();
        when(context.getVerifiedSession()).thenReturn(session);
        when(iam.ec2InstanceProfileSession(KEY)).thenReturn(Optional.of(session));
        assertRefused(poll(HOST + "-other"));
        verifyNoInteractions(commands);
    }

    private void assertRefused(JsonNode request) {
        AwsException refused = assertThrows(AwsException.class,
                () -> handler.handle("PollHostCommand", request, REGION, ACCOUNT, true));
        assertEquals("AccessDeniedException", refused.getErrorCode());
        // A JSON 1.1 API answers AccessDeniedException with 400, as the IAM filter does for the same API.
        assertEquals(400, refused.getHttpStatus());
    }

    private JsonNode poll(String host) {
        return mapper.valueToTree(Map.of("HostIdentifier", host));
    }

    private static SessionCredential session() {
        SessionCredential session = new SessionCredential();
        session.setEc2InstanceId("i-agent");
        session.setEc2InstanceArn(HOST);
        session.setOriginAccountId(ACCOUNT);
        return session;
    }
}
