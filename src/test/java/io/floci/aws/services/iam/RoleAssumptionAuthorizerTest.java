package io.floci.aws.services.iam;

import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PassedRoleLookups;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.IamRole;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RoleAssumptionAuthorizerTest {

    private static final String ACCOUNT = "111122223333";
    private static final String CALLER = "arn:aws:iam::" + ACCOUNT + ":role/scraper";
    private static final String TARGET = "arn:aws:iam::" + ACCOUNT + ":role/writer";
    private static final String ACTION = "sts:AssumeRole";
    private static final String TRUST_ACCOUNT = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"sts:AssumeRole"}]}"""
            .formatted(ACCOUNT);
    private static final String TRUST_CALLER = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Allow","Principal":{"AWS":"%s"},"Action":"sts:AssumeRole"}]}""".formatted(CALLER);
    private static final String TRUST_CALLER_OVER_TLS = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Allow","Principal":{"AWS":"%s"},"Action":"sts:AssumeRole",
               "Condition":{"Bool":{"aws:SecureTransport":"true"}}}]}""".formatted(CALLER);
    private static final String ASSUME_ONLY_OVER_TLS = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Allow","Action":"sts:AssumeRole","Resource":"*",
               "Condition":{"Bool":{"aws:SecureTransport":"true"}}}]}""";
    private static final String ASSUME_ANYTHING = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Allow","Action":"sts:AssumeRole","Resource":"*"}]}""";
    private static final String DENY_PLAIN_TRANSPORT = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Deny","Action":"sts:AssumeRole","Resource":"*",
               "Condition":{"BoolIfExists":{"aws:SecureTransport":"false"}}}]}""";

    private static final String DENY_OLDER_SESSIONS = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Deny","Action":"*","Resource":"*",
               "Condition":{"DateLessThan":{"aws:TokenIssueTime":"2026-06-01T00:00:00Z"}}}]}""";
    private static final String SESSION = "arn:aws:sts::" + ACCOUNT + ":assumed-role/scraper/reader";

    private IamService iamService;
    private IamRole target;
    private RoleAssumptionAuthorizer authorizer;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        iamService = mock(IamService.class);
        IamRole caller = new IamRole();
        caller.setArn(CALLER);
        caller.setRoleId("AROACALLER");
        when(iamService.findRole(ACCOUNT, "scraper")).thenReturn(Optional.of(caller));
        target = new IamRole("AROATARGET", "writer", "/", TARGET, TRUST_ACCOUNT);
        when(iamService.findRole(ACCOUNT, "writer")).thenReturn(Optional.of(target));
        Instance<ResourcePolicyProvider> providers = mock(Instance.class);
        when(providers.iterator()).thenAnswer(call -> List.<ResourcePolicyProvider>of().iterator());
        IamConditionContextResolver conditions = mock(IamConditionContextResolver.class);
        when(conditions.withResourceContext(any(), anyString(), anyString()))
                .thenAnswer(call -> call.getArgument(0));
        IamPolicyEvaluator evaluator = new IamPolicyEvaluator(JacksonConfig.jsonMapper());
        RoleResourceAccessAuthorizer access = new RoleResourceAccessAuthorizer(iamService, evaluator, providers,
                new ResourceArnBuilder(), conditions, new PassedRoleLookups(iamService, List.of()));
        authorizer = new RoleAssumptionAuthorizer(iamService, evaluator,
                new AssumeRolePolicyEvaluator(JacksonConfig.jsonMapper(), evaluator), access);
    }

    private void callerPolicies(String... documents) {
        when(iamService.resolvePrincipalContext(CALLER)).thenReturn(CallerContext.of(List.of(documents)));
    }

    private Optional<String> refusal(Map<String, List<String>> requestKeys) {
        return authorizer.refusal(CALLER, ACTION, TARGET, "us-east-1", requestKeys);
    }

    @Test
    void aGrantOnSecureTransportAdmitsAServicesAssumptionOfARole() {
        callerPolicies(ASSUME_ONLY_OVER_TLS);

        assertThat(refusal(Map.of()), equalTo(Optional.empty()));
    }

    @Test
    void aTrustPolicyOnSecureTransportAdmitsAServicesAssumptionOfARole() {
        target.setAssumeRolePolicyDocument(TRUST_CALLER_OVER_TLS);
        callerPolicies(ASSUME_ANYTHING);

        assertThat(refusal(Map.of()), equalTo(Optional.empty()));
    }

    @Test
    void aDenyOfRequestsNotSentOverTlsDoesNotRefuseAServicesAssumptionOfARole() {
        target.setAssumeRolePolicyDocument(TRUST_CALLER);
        callerPolicies(ASSUME_ANYTHING, DENY_PLAIN_TRANSPORT);

        assertThat(refusal(Map.of()), equalTo(Optional.empty()));
    }

    @Test
    void anAssumptionTheServiceSentWithoutTlsIsRefusedWhateverTheServiceDefaultsTo() {
        callerPolicies(ASSUME_ONLY_OVER_TLS);
        Map<String, List<String>> plain = Map.of("aws:SecureTransport", List.of("false"));

        assertThat(refusal(plain).isPresent(), equalTo(true));

        target.setAssumeRolePolicyDocument(TRUST_CALLER);
        callerPolicies(ASSUME_ANYTHING, DENY_PLAIN_TRANSPORT);

        assertThat(refusal(plain).isPresent(), equalTo(true));
    }

    private Optional<String> sessionRefusal(String issuedAt) {
        CallerArns session = new CallerArns(SESSION, CALLER, CallerArns.TYPE_ASSUMED_ROLE, "AROACALLER:reader", null)
                .withTokenIssueTime(Instant.parse(issuedAt));
        return authorizer.sessionRefusal(session, ACTION, TARGET, "us-east-1", Map.of());
    }

    @Test
    void aSessionsAssumptionOfARoleIsDecidedOnWhenItWasIssued() {
        callerPolicies(ASSUME_ANYTHING, DENY_OLDER_SESSIONS);

        assertThat(sessionRefusal("2026-05-31T23:59:59Z").isPresent(), equalTo(true));
        assertThat(sessionRefusal("2026-06-01T00:00:00Z"), equalTo(Optional.empty()));
    }

    @Test
    void aTrustPolicyNamingASessionAdmitsThatSessionAlone() {
        target.setAssumeRolePolicyDocument(TRUST_CALLER.replace(CALLER, SESSION));
        callerPolicies(ASSUME_ANYTHING);

        assertThat(sessionRefusal("2026-06-01T00:00:00Z"), equalTo(Optional.empty()));
        assertThat(refusal(Map.of()).isPresent(), equalTo(true));
    }
}
