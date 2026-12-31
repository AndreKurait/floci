package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.PrincipalOrganization.OrganizationContext;
import io.floci.aws.services.iam.RequestCallerResolver;
import io.floci.aws.services.lambda.model.LambdaLayerVersion;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A layer version of another account is read through its own resource-based policy: "To use a layer in another
 * account, the owner of that account must grant your account permission in a resource-based policy" (Lambda Developer
 * Guide, "Providing access to layers"). It is shared with the caller only when that policy allows
 * {@code lambda:GetLayerVersion} for the caller, and with the account of a function only when it allows that account's
 * root, which is all a function that starts without a request can be asked.
 */
class LambdaSharedLayersTest {

    private static final String OWNER = "111111111111";
    private static final String CALLER = "222222222222";
    private static final String OTHER = "333333333333";
    private static final String REGION = "us-east-1";
    private static final String ORGANIZATION = "o-abcde12345";
    private static final String NAME = "shared";

    private AccountAwareStorageBackend<LambdaLayerVersion> storage;
    private IamService iamService;
    private LambdaSharedLayers shared;
    private LambdaLayerService layers;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        storage = AccountAwareStorageBackend.inMemory(CALLER);
        iamService = mock(IamService.class);
        when(iamService.resolveCallerArns(any())).thenReturn(Optional.empty());
        Instance<RequestContext> requestContext = mock(Instance.class);
        ObjectMapper objectMapper = JacksonConfig.jsonMapper();
        RegionResolver regionResolver = new RegionResolver(REGION, CALLER);
        LambdaLayerStore store = new LambdaLayerStore(storage);
        shared = new LambdaSharedLayers(store, new IamPolicyEvaluator(objectMapper),
                new RequestCallerResolver(iamService, regionResolver, requestContext), iamService, regionResolver,
                objectMapper);
        layers = new LambdaLayerService(store, null, null, null, regionResolver, null, null, shared,
                false);
    }

    private static String arn(String account) {
        return "arn:aws:lambda:" + REGION + ":" + account + ":layer:" + NAME + ":1";
    }

    private static Map<String, Object> allow(String account, Object principal, Map<String, Object> condition) {
        Map<String, Object> statement = new LinkedHashMap<>();
        statement.put("Sid", "share");
        statement.put("Effect", "Allow");
        statement.put("Principal", principal);
        statement.put("Action", "lambda:GetLayerVersion");
        statement.put("Resource", arn(account));
        if (condition != null) {
            statement.put("Condition", condition);
        }
        return statement;
    }

    private static Map<String, Object> accountRoot(String account) {
        return Map.of("AWS", "arn:aws:iam::" + account + ":root");
    }

    private void publish(String account, List<Map<String, Object>> policy) {
        LambdaLayerVersion layer = LambdaLayerFixtures.layer(account, REGION, NAME, 1);
        layer.setPolicy(policy);
        storage.putForAccount(account, "layer::" + REGION + "::" + NAME + "::1", layer);
    }

    private void publishSharedWith(Object principal) {
        publish(OWNER, List.of(allow(OWNER, principal, null)));
    }

    private static Map<String, Object> organization(String id) {
        return Map.of("StringEquals", Map.of("aws:PrincipalOrgID", id));
    }

    private void callerIsInOrganization(String id) {
        when(iamService.organizationContextOf(CALLER))
                .thenReturn(Optional.of(new OrganizationContext(id, Map.of(), null)));
    }

    @Test
    void aLayerGrantedToTheAccountOfTheCallerIsSharedWithIt() {
        publishSharedWith(accountRoot(CALLER));

        Optional<LambdaLayerVersion> found = shared.sharedWithCaller(arn(OWNER));

        assertTrue(found.isPresent());
        assertEquals(arn(OWNER), found.get().getLayerVersionArn());
    }

    @Test
    void aLayerGrantedToEveryoneIsSharedWithTheCaller() {
        publishSharedWith("*");

        assertTrue(shared.sharedWithCaller(arn(OWNER)).isPresent());
    }

    @Test
    void aLayerGrantedToAnotherAccountIsNotSharedWithTheCaller() {
        publishSharedWith(accountRoot(OTHER));

        assertEquals(Optional.empty(), shared.sharedWithCaller(arn(OWNER)));
    }

    @Test
    void aLayerWithNoPolicyOrAnEmptyOneIsNotShared() {
        publish(OWNER, null);
        assertEquals(Optional.empty(), shared.sharedWithCaller(arn(OWNER)));

        publish(OWNER, List.of());
        assertEquals(Optional.empty(), shared.sharedWithCaller(arn(OWNER)));
    }

    @Test
    void aDenyForTheCallerOverridesTheGrant() {
        Map<String, Object> deny = new LinkedHashMap<>(allow(OWNER, accountRoot(CALLER), null));
        deny.put("Sid", "refuse");
        deny.put("Effect", "Deny");
        publish(OWNER, List.of(allow(OWNER, "*", null), deny));

        assertEquals(Optional.empty(), shared.sharedWithCaller(arn(OWNER)));
    }

    @Test
    void aLayerThatDoesNotExistIsNotShared() {
        assertEquals(Optional.empty(), shared.sharedWithCaller(arn(OWNER)));
    }

    @Test
    void theCallersOwnLayerAndAnArnOfAnotherPartitionAreNotShared() {
        publish(CALLER, List.of(allow(CALLER, "*", null)));
        assertEquals(Optional.empty(), shared.sharedWithCaller(arn(CALLER)));

        publishSharedWith("*");
        assertEquals(Optional.empty(), shared.sharedWithCaller(
                "arn:aws-cn:lambda:cn-north-1:" + OWNER + ":layer:" + NAME + ":1"));
    }

    @Test
    void aMalformedArnIsNotShared() {
        publishSharedWith("*");

        assertEquals(Optional.empty(), shared.sharedWithCaller(null));
        assertEquals(Optional.empty(), shared.sharedWithCaller("not-an-arn"));
        assertEquals(Optional.empty(), shared.sharedWithCaller("arn:aws:lambda:" + REGION + ":" + OWNER
                + ":function:" + NAME));
    }

    @Test
    void anOrganizationGrantIsSharedOnlyWithAnAccountOfThatOrganization() {
        publish(OWNER, List.of(allow(OWNER, "*", organization(ORGANIZATION))));
        assertEquals(Optional.empty(), shared.sharedWithCaller(arn(OWNER)));

        callerIsInOrganization("o-zzzzzzzzzz");
        assertEquals(Optional.empty(), shared.sharedWithCaller(arn(OWNER)));

        callerIsInOrganization(ORGANIZATION);
        assertTrue(shared.sharedWithCaller(arn(OWNER)).isPresent());
    }

    @Test
    void aFunctionsAccountIsGrantedOnlyByAPolicyThatNamesItsRoot() {
        publishSharedWith(accountRoot(OTHER));
        assertTrue(shared.sharedWithAccount(arn(OWNER), OTHER, REGION).isPresent());
        assertEquals(Optional.empty(), shared.sharedWithAccount(arn(OWNER), CALLER, REGION));

        publishSharedWith("*");
        assertTrue(shared.sharedWithAccount(arn(OWNER), CALLER, REGION).isPresent());
    }

    @Test
    void aPolicyNamingOnlyAUserOfTheAccountDoesNotMountTheLayerWhenAFunctionStarts() {
        publishSharedWith(Map.of("AWS", "arn:aws:iam::" + CALLER + ":user/alice"));

        assertEquals(Optional.empty(), shared.sharedWithAccount(arn(OWNER), CALLER, REGION));
    }

    @Test
    void theOwnersAccountIsNotAForeignAccountOfItsOwnLayer() {
        publishSharedWith("*");

        assertEquals(Optional.empty(), shared.sharedWithAccount(arn(OWNER), OWNER, REGION));
    }

    @Test
    void theLayerServiceReadsASharedLayerByItsArnAndNoOtherForeignOne() {
        publishSharedWith(accountRoot(CALLER));

        assertEquals(arn(OWNER), layers.getLayerVersionByArn(arn(OWNER)).getLayerVersionArn());
        assertEquals(arn(OWNER), layers.getLayerVersion(REGION, arn(OWNER).replaceFirst(":1$", ""), 1)
                .getLayerVersionArn());
        assertTrue(layers.isSharedWithCaller(arn(OWNER)));
        assertEquals(404, assertThrows(AwsException.class,
                () -> layers.getLayerVersionByArn(arn(OTHER))).getHttpStatus());
    }

    @Test
    void aSharedLayerIsNeverChangedOrDeletedThroughTheCallerOfAnotherAccount() {
        publishSharedWith(accountRoot(CALLER));
        String layerArn = arn(OWNER).replaceFirst(":1$", "");

        assertEquals(404, assertThrows(AwsException.class,
                () -> layers.getOwnLayerVersion(REGION, layerArn, 1)).getHttpStatus());
        layers.deleteLayerVersion(REGION, layerArn, 1);

        assertTrue(shared.sharedWithCaller(arn(OWNER)).isPresent(), "the owner's layer version is still stored");
    }

    @Test
    void aFunctionStartedInTheGrantedAccountResolvesTheSharedLayer() {
        publishSharedWith(accountRoot(CALLER));

        assertEquals(arn(OWNER), layers.resolveLayerByArnForAccount(arn(OWNER), CALLER, REGION)
                .getLayerVersionArn());
        assertNull(layers.resolveLayerByArnForAccount(arn(OWNER), OTHER, REGION));
    }
}
