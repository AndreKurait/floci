package io.floci.aws.testing;

import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.testing.PublishedFunction.Grant;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.mockito.InjectSpy;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.mockito.ArgumentCaptor;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * What decides whether an API of API Gateway may invoke its Lambda function, asked over HTTP with IAM enforcement on:
 * the function's own policy, or the role of the integration or the authorizer. A subclass makes the API and says how
 * it is called; the scenarios that every kind of API has to pass stand here. A function that may not be invoked
 * answers 500 and is not called.
 */
public abstract class ApiLambdaPermissionScenarios {

    /** The Region of every API. A function may be in another one. */
    protected static final String REGION = "us-east-1";
    protected static final String FOREIGN = "343434343434";
    protected static final String LIVE = PublishedFunction.ALIAS;
    protected static final String API_GATEWAY = "apigateway.amazonaws.com";
    protected static final String TRUST = EnforcementFixtures.serviceTrust(API_GATEWAY);
    protected static final String BACKEND_ANSWER = "{\"statusCode\":200,\"body\":\"ok\"}";
    protected static final String AUTHORIZER_ANSWER = "{\"principalId\":\"user\",\"policyDocument\":"
            + IamTestPolicies.allow("\"execute-api:Invoke\"", "*") + "}";

    private static final String INVOKE = "lambda:InvokeFunction";
    /** The name {@link EnforcementFixtures#createRole} gives a role's inline policy. */
    private static final String POLICY = "p";

    /** The account of the API and of the role it invokes with. */
    protected final String owner;
    /** What a request answers that may invoke the function. */
    protected final int allowed;
    /** How often such a request, or the ones {@link #invoke} sends together, invokes it. */
    protected final int invocations;

    @InjectSpy
    protected LambdaService lambda;

    @InjectSpy
    protected IamService iamService;

    @TestHTTPResource("/")
    protected URI baseUri;

    @RegisterExtension
    protected final PartitionCleanup cleanup = new PartitionCleanup();

    protected ApiLambdaPermissionScenarios(String owner, int allowed, int invocations) {
        this.owner = owner;
        this.allowed = allowed;
        this.invocations = invocations;
    }

    /** An API, the function it invokes, and the part of its ARN that a permission's source names. */
    public record Target(PublishedFunction function, String apiId, String source) {
    }

    /** Calls the API and asserts the status it answers. */
    protected abstract void invoke(Target target, int status) throws Exception;

    /** Only the alias's own grant for this API lets it through, and only until it is removed. */
    protected void grantDecides(Target target, List<Grant> others) throws Exception {
        String region = target.function().region();
        Grant grant = new Grant(LIVE, API_GATEWAY, sourceArn(target, region), owner);
        List<Grant> refused = new ArrayList<>(others);
        refused.add(new Grant(null, API_GATEWAY, grant.sourceArn(), owner));
        refused.add(new Grant(LIVE, API_GATEWAY, grant.sourceArn(), FOREIGN));
        if (!REGION.equals(region)) {
            refused.add(new Grant(LIVE, API_GATEWAY, sourceArn(target, REGION), owner));
        }
        invoke(target, 500);
        for (Grant other : refused) {
            target.function().allow("invoke", other);
            invoke(target, 500);
            target.function().revoke("invoke", other);
        }
        verifyInvocations(target, 0);
        target.function().allow("invoke", grant);
        invoke(target, allowed);
        verifyInvocations(target, invocations);
        target.function().revoke("invoke", grant);
        invoke(target, 500);
        verifyInvocations(target, invocations);
    }

    /** A Deny in the function's policy overrides the grant. */
    protected void denialOverridesTheGrant(Target target) throws Exception {
        PublishedFunction function = target.function();
        function.allow("invoke", new Grant(LIVE, API_GATEWAY, sourceArn(target, REGION), owner));
        invoke(target, allowed);
        List<Map<String, Object>> statements =
                new ArrayList<>(lambda.policyStatements(function.owner(), REGION, function.name()));
        statements.add(Map.of("Effect", "Deny", "Principal", "*", "Action", INVOKE, "Resource", function.arn()));
        doReturn(statements).when(lambda).policyStatements(function.owner(), REGION, function.name());
        try {
            invoke(target, 500);
            verifyInvocations(target, invocations);
        } finally {
            doCallRealMethod().when(lambda).policyStatements(function.owner(), REGION, function.name());
        }
    }

    /** The configured role has to exist, to be allowed to invoke, and in another account to be allowed there too. */
    protected void roleDecides(Function<String, Target> api) throws Exception {
        String name = EnforcementFixtures.uniqueName("api-invokes");
        String role = roleArn("/service-role/", name);
        Target target = api.apply(role);
        invoke(target, 500);
        createRole("/service-role/", name, TRUST, IamTestPolicies.EMPTY_POLICY_DOCUMENT);
        invoke(target, 500);
        putRolePolicy(name, allows(target));
        if (!owner.equals(target.function().owner())) {
            invoke(target, 500);
            target.function().allow("role", new Grant(LIVE, role, null, null));
        }
        invoke(target, allowed);
        verifyInvocations(target, invocations);
        putRolePolicy(name, denies(target));
        invoke(target, 500);
        verifyInvocations(target, invocations);
    }

    /**
     * A condition on what only the role's session has decides, on an Allow or on a Deny as {@code scenario} says, and
     * the {@code sessions} opened for it are closed again.
     */
    protected void sessionMetadataDecides(String scenario, int sessions, Function<String, Target> api)
            throws Exception {
        String name = EnforcementFixtures.uniqueName("api-session");
        Target target = api.apply(roleArn("/team/", name));
        String condition = switch (scenario.substring(scenario.indexOf('-') + 1)) {
            case "userid" -> "\"Null\":{\"aws:userid\":\"false\"}";
            case "token" -> "\"Null\":{\"aws:TokenIssueTime\":\"false\"}";
            case "tag" -> "\"StringEquals\":{\"aws:PrincipalTag/purpose\":\"invoke\"}";
            default -> throw new AssertionError(scenario);
        };
        boolean allows = scenario.startsWith("allow");
        String arn = target.function().arn();
        String conditional = "{\"Effect\":\"" + (allows ? "Allow" : "Deny") + "\",\"Action\":\"" + INVOKE
                + "\",\"Resource\":\"" + arn + "\",\"Condition\":{" + condition + "}}";
        createRole("/team/", name, TRUST, EnforcementFixtures.policyOf(allows ? conditional
                : EnforcementFixtures.statement("Allow", INVOKE, arn) + "," + conditional));
        tagRole(name, "invoke");
        invoke(target, allows ? allowed : 500);
        verifyInvocations(target, allows ? invocations : 0);
        verifyClosedSessions(roleArn("/team/", name), sessions);
    }

    /** Asserts that {@code count} sessions of {@code role} were opened and that none is left. */
    protected void verifyClosedSessions(String role, int count) {
        ArgumentCaptor<String> keys = ArgumentCaptor.forClass(String.class);
        verify(iamService, times(count)).registerSessionForAccount(eq(owner), keys.capture(), anyString(), anyString(),
                eq(role), any(Instant.class), isNull(), anyString(), nullable(String.class));
        for (String key : keys.getAllValues()) {
            assertTrue(iamService.resolveCallerArns(key).isEmpty());
        }
    }

    protected PublishedFunction function(String functionOwner, String region) {
        return PublishedFunction.create(cleanup, baseUri.getPort(), EnforcementFixtures.uniqueName("api-permission"),
                functionOwner, region);
    }

    /** Has the function answer {@code payload} without running it. */
    protected void answers(PublishedFunction function, String payload) {
        doReturn(new InvokeResult(200, null, payload.getBytes(StandardCharsets.UTF_8), null, "permission-test"))
                .when(lambda).invokeTarget(eq(REGION), eq(function.arn()), any(byte[].class),
                        eq(InvocationType.RequestResponse));
    }

    protected void verifyInvocations(Target target, int count) {
        verify(lambda, times(count)).invokeTarget(eq(REGION), eq(target.function().arn()), any(byte[].class),
                eq(InvocationType.RequestResponse));
    }

    protected String sourceArn(Target target, String region) {
        return EnforcementFixtures.executeApiArn(region, owner, target.apiId(), target.source());
    }

    protected String roleArn(String path, String name) {
        return "arn:aws:iam::" + owner + ":role" + path + name;
    }

    protected String createRole(String path, String name, String trust, String policy) {
        return EnforcementFixtures.createRole(cleanup, baseUri.getPort(), owner, path, name, trust, policy);
    }

    protected void putRolePolicy(String name, String policy) {
        iam(owner, "PutRolePolicy", "RoleName", name, "PolicyName", POLICY, "PolicyDocument", policy);
    }

    protected void tagRole(String name, String purpose) {
        iam(owner, "TagRole", "RoleName", name, "Tags.member.1.Key", "purpose", "Tags.member.1.Value", purpose);
    }

    protected ValidatableResponse iam(String account, String action, String... parameters) {
        return EnforcementFixtures.query(baseUri.getPort(), EnforcementFixtures.auth(account, "iam"), action,
                parameters).statusCode(200);
    }

    protected static String allows(Target target) {
        return IamTestPolicies.allow("\"" + INVOKE + "\"", target.function().arn());
    }

    protected static String denies(Target target) {
        return allows(target).replace("\"Allow\"", "\"Deny\"");
    }
}
