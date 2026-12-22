package io.floci.aws.core.common;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.iam.ScpProvider;
import io.floci.aws.services.iam.model.CallerContext;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * A call a signed caller's credentials make through a service on a stored resource (an integration that passes the
 * caller through to a Lambda function) is checked with the keys the resource gives the same call made directly, its
 * tags as {@code aws:ResourceTag}, so a Deny on them holds.
 */
class CallerResourceKeysTest {

    private static final String ACCOUNT = "111122223333";
    private static final String USER = "arn:aws:iam::" + ACCOUNT + ":user/team/caller";
    private static final String FUNCTION = "arn:aws:lambda:us-east-1:" + ACCOUNT + ":function:orders";
    private static final String ACTION = "lambda:InvokeFunction";
    private static final String ALLOW_BUT_NOT_TEAM_X = "{\"Statement\":["
            + "{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\"},"
            + "{\"Effect\":\"Deny\",\"Action\":\"lambda:InvokeFunction\",\"Resource\":\"*\","
            + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"x\"}}}]}";

    private EmulatorConfig config;
    private IamConditionContextResolver conditions;
    private CallerCallAuthorizer authorizer;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        IamService iam = mock(IamService.class);
        when(iam.resolveAccountId("key")).thenReturn(Optional.of(ACCOUNT));
        when(iam.resolveCallerArns("key")).thenReturn(Optional.of(new IamService.CallerArns(USER, USER)));
        when(iam.resolveCallerContext(eq("key"), any()))
                .thenReturn(CallerContext.of(List.of(ALLOW_BUT_NOT_TEAM_X)));
        Instance<ResourcePolicyProvider> providers = mock(Instance.class);
        when(providers.iterator()).thenAnswer(ignored -> List.<ResourcePolicyProvider>of().iterator());
        Instance<ScpProvider> scps = mock(Instance.class);
        when(scps.isResolvable()).thenReturn(false);
        conditions = mock(IamConditionContextResolver.class);
        authorizer = new CallerCallAuthorizer(config, iam, new IamPolicyEvaluator(JacksonConfig.jsonMapper()),
                providers, scps, Clock.fixed(Instant.parse("2026-12-22T12:00:00Z"), ZoneOffset.UTC),
                conditions);
    }

    @Test
    void aDenyOnTheResourcesTagsRefusesTheCall() {
        when(conditions.withResourceContext(any(), eq(ACTION), eq(FUNCTION)))
                .thenReturn(Map.of("aws:ResourceTag/team", List.of("x")));

        assertEquals(Decision.DENY,
                authorizer.authorizeWithResourceKeys("key", ACCOUNT, USER, ACTION, FUNCTION, "aws"));
    }

    @Test
    void aResourceWithoutTheDeniedTagIsAllowed() {
        when(conditions.withResourceContext(any(), eq(ACTION), eq(FUNCTION)))
                .thenReturn(Map.of("aws:ResourceTag/team", List.of("y")));

        assertEquals(Decision.ALLOW,
                authorizer.authorizeWithResourceKeys("key", ACCOUNT, USER, ACTION, FUNCTION, "aws"));
    }

    @Test
    void theCheckWithoutTheResourcesKeysDoesNotSeeTheTagAndAllows() {
        assertEquals(Decision.ALLOW, authorizer.authorize("key", ACCOUNT, USER, ACTION, FUNCTION, "aws"));
    }

    @Test
    void aResourceWhoseKeysCannotBeReadIsRefused() {
        when(conditions.withResourceContext(any(), eq(ACTION), eq(FUNCTION)))
                .thenThrow(new IllegalStateException("tags unreadable"));

        assertEquals(Decision.DENY,
                authorizer.authorizeWithResourceKeys("key", ACCOUNT, USER, ACTION, FUNCTION, "aws"));
    }

    @Test
    void withEnforcementOffNothingIsRead() {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);

        assertEquals(Decision.ALLOW,
                authorizer.authorizeWithResourceKeys(null, null, null, ACTION, FUNCTION, "aws"));
        verifyNoInteractions(conditions);
    }
}
