package io.floci.aws.services.cloudcontrol;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.GetStackOutputRoleAuthorizer;
import io.floci.aws.services.cloudformation.GetStackOutputRoleAuthorizer.ExecutionIdentity;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.testing.AwsRefusals;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** What a request is refused with whose caller or role is gone by the time its handler is to run as it. */
class CloudControlJsonHandlerTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String ROLE = "arn:aws:iam::000000000000:role/handler";

    private final ObjectMapper mapper = JsonMapper.builder().build();
    private final CloudControlService service = mock(CloudControlService.class);
    private final GetStackOutputRoleAuthorizer identities = mock(GetStackOutputRoleAuthorizer.class);
    private final IamEnforcementFilter enforcement = mock(IamEnforcementFilter.class);
    private final CloudControlJsonHandler handler = new CloudControlJsonHandler(service, mapper,
            mock(CloudControlHandlerAuthorizer.class),
            new CfnOperationCaller(identities, enforcement, mock(RegionResolver.class)));

    @BeforeEach
    void enforce() {
        when(enforcement.enforces()).thenReturn(true);
    }

    @ParameterizedTest
    @ValueSource(strings = {"CreateResource", "UpdateResource", "DeleteResource"})
    void aCallerWhoseSessionHasEndedIsToldSo(String action) {
        when(identities.captureCaller(any(), any()))
                .thenThrow(new AwsException("ExpiredTokenException", "expired", 403));

        AwsRefusals.assertRefused("ExpiredTokenException", 403, "expired",
                () -> handler.handle(action, request(), REGION, ACCOUNT));
        AwsRefusals.assertRefused("ExpiredTokenException", 403, "expired",
                () -> handler.handle(action, request().put("RoleArn", ROLE), REGION, ACCOUNT));

        verifyNoInteractions(service);
    }

    @ParameterizedTest
    @ValueSource(strings = {"CreateResource", "UpdateResource", "DeleteResource"})
    void aRoleGoneSinceItWasCheckedIsNotAssumed(String action) {
        when(identities.captureCaller(any(), any())).thenReturn(new ExecutionIdentity(
                CallerArns.accountRoot("arn:aws:iam::" + ACCOUNT + ":root", ACCOUNT), CallerContext.accountRoot()));
        when(identities.executionIdentity(eq(ROLE), any(), any(), any(), any()))
                .thenThrow(new AwsException("AccessDenied", "gone", 403));
        AwsException unassumable = CloudControlHandlerRefusals.unassumableRole(ROLE);

        AwsRefusals.assertRefused(unassumable.getErrorCode(), unassumable.getHttpStatus(), unassumable.getMessage(),
                () -> handler.handle(action, request().put("RoleArn", ROLE), REGION, ACCOUNT));

        verifyNoInteractions(service);
    }

    private ObjectNode request() {
        return mapper.createObjectNode().put("TypeName", "AWS::SQS::Queue").put("Identifier", "queue")
                .put("DesiredState", "{}").put("PatchDocument", "[]");
    }
}
