package io.floci.aws.services.cloudcontrol;

import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudcontrol.CloudControlHandlerAuthorizer.HandlerPrincipal;
import io.floci.aws.services.cloudformation.CfnHandlerPermissions.Handler;
import io.floci.aws.services.cloudformation.CloudFormationServiceRole;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ResourceArnBuilder;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer.HeldDecision;
import io.floci.aws.services.iam.ScpProvider;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The resources each handler's call is decided on, for what a resource's properties name them by. */
class CloudControlHandlerAuthorizerTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "111111111111";

    private CloudControlHandlerAuthorizer authorizer;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        IamEnforcementFilter enforcement = mock(IamEnforcementFilter.class);
        when(enforcement.enforces()).thenReturn(true);
        IamConditionContextResolver conditionContext = mock(IamConditionContextResolver.class);
        when(conditionContext.withResourceContext(any(), anyString(), anyString()))
                .thenAnswer(call -> call.getArgument(0));
        authorizer = new CloudControlHandlerAuthorizer(enforcement, mock(CloudFormationServiceRole.class),
                new RoleResourceAccessAuthorizer(mock(IamService.class),
                        new IamPolicyEvaluator(JacksonConfig.jsonMapper()),
                        (Instance<ResourcePolicyProvider>) mock(Instance.class),
                        (Instance<ScpProvider>) mock(Instance.class), new ResourceArnBuilder(), conditionContext),
                mock(CfnResourceDispatcher.class));
    }

    /** Allows each check it is asked for, and records it. */
    private static final class Recording implements HandlerPrincipal {

        private final Set<String> asked = new TreeSet<>();

        @Override
        public Optional<String> refusal(String action, String resource, Map<String, List<String>> keys) {
            asked.add(action + " " + resource);
            return Optional.empty();
        }

        @Override
        public HeldDecision held() {
            return held -> Optional.empty();
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = ';', quoteCharacter = '"', value = {
            "AWS::SNS::Topic; arn:aws:sns:us-east-1:111111111111:mine; "
                    + "{'TopicArn': 'arn:aws:sns:us-east-1:111111111111:other'}; "
                    + "sns:DeleteTopic arn:aws:sns:us-east-1:111111111111:mine",
            "AWS::AppConfig::Environment; mine; {'ApplicationId': 'app', 'EnvironmentId': 'other'}; "
                    + "appconfig:DeleteEnvironment arn:aws:appconfig:us-east-1:111111111111:application/app"
                    + "/environment/mine",
            "AWS::Logs::LogStream; mine; {'LogGroupName': 'group'}; "
                    + "logs:DeleteLogStream arn:aws:logs:us-east-1:111111111111:log-group:group:log-stream:mine"})
    void anIdTheServiceAssignsIsTheResourcesOwnWhateverItsTemplateSays(String type, String id, String properties,
                                                                      String check) {
        Recording principal = new Recording();

        assertEquals(Optional.empty(), authorizer.refusal(type, Handler.DELETE, id, json(properties), principal, REGION,
                ACCOUNT));

        assertTrue(principal.asked.contains(check), principal.asked::toString);
        assertTrue(principal.asked.stream().noneMatch(asked -> asked.contains("other")), principal.asked::toString);
    }

    @Test
    void anUpdateOfTheTagsIsDecidedOnTheResourcesOwnIdToo() {
        Recording principal = new Recording();
        JsonNode before = json("{'TopicArn': 'arn:aws:sns:us-east-1:111111111111:other'}");
        JsonNode after = json("{'TopicArn': 'arn:aws:sns:us-east-1:111111111111:other', "
                + "'Tags': [{'Key': 'stage', 'Value': 'dev'}]}");

        assertEquals(Optional.empty(), authorizer.taggingRefusal("AWS::SNS::Topic",
                "arn:aws:sns:us-east-1:111111111111:mine", after, before, after, principal, REGION, ACCOUNT));

        assertEquals(Set.of("sns:TagResource arn:aws:sns:us-east-1:111111111111:mine"), principal.asked);
    }

    private static JsonNode json(String text) {
        return JacksonConfig.jsonMapper().readTree(text.replace('\'', '"'));
    }
}
