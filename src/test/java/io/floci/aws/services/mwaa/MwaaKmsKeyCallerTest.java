package io.floci.aws.services.mwaa;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Decision;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamAuthorizedActions.Forwarded;
import io.floci.aws.services.kms.CallerKeyRequests;
import io.floci.aws.services.kms.KmsJsonHandler;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.kms.model.KmsGrant;
import io.floci.aws.services.kms.model.KmsKey;
import io.floci.aws.services.mwaa.model.Environment;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The requests Amazon MWAA makes to AWS KMS for an environment's customer managed key: decided as the caller in the
 * order the generated table gives them, for the environment; and the table's grants are the ones {@link MwaaKmsKey}
 * makes.
 */
class MwaaKmsKeyCallerTest {

    private static final String KEY_ID = "1234abcd-12ab-34cd-56ef-1234567890ab";
    private static final String KEY = "arn:aws:kms:eu-west-1:111122223333:key/" + KEY_ID;
    private static final String ENVIRONMENT = "arn:aws:airflow:eu-west-1:111122223333:environment/etl";
    private static final String AUTHORIZATION = "AWS4-HMAC-SHA256 Credential=AKIDEXAMPLE/20261223/eu-west-1/airflow/"
            + "aws4_request, SignedHeaders=host, Signature=0";
    /** The environment's name, which the table leaves to the service: a grant is named after it. */
    private static final Map<String, String> NAMED = Map.of("<Name>", "etl");

    private final ForwardedRequestAuthorizer forwarded = mock(ForwardedRequestAuthorizer.class);
    private final MwaaKmsKey keys = keysOn(mock(KmsService.class), mock(RegionResolver.class));

    private MwaaKmsKey keysOn(KmsService kms, RegionResolver regionResolver) {
        return new MwaaKmsKey(new CallerKeyRequests(forwarded, kms, new KmsJsonHandler(kms, JacksonConfig.jsonMapper(),
                regionResolver, null, null, null, null)), kms, regionResolver);
    }

    /** A grant's name, what it lets its grantee do, and who the grantee and the retiring principal are. */
    private record Grant(String name, Set<String> operations, String grantee, String retiring) {
    }

    @Test
    void aRequestNamingNoKeyAsksNothingOfKms() {
        keys.authorize(null, ENVIRONMENT, AUTHORIZATION);

        verifyNoInteractions(forwarded);
    }

    @Test
    void theCallerIsDecidedForTheKeyAndTheEnvironmentInTheOrderTheTableGives() {
        decided(KEY, new Decision.Allowed());

        keys.authorize(KEY, ENVIRONMENT, AUTHORIZATION);

        ArgumentCaptor<List<Forwarded>> uses = ArgumentCaptor.captor();
        verify(forwarded).decide(eq(Caller.signer(AUTHORIZATION)), uses.capture(), eq(KEY), eq(ENVIRONMENT), eq(NAMED));
        assertEquals(List.of("kms:DescribeKey", "kms:CreateGrant", "kms:CreateGrant", "kms:CreateGrant",
                "kms:CreateGrant"), uses.getValue().stream().map(Forwarded::action).toList());
    }

    @Test
    void aKeyNamedByItsIdOrByItsKeyPathIsDecidedByItsId() {
        decided(KEY_ID, new Decision.Allowed());

        keys.authorize(KEY_ID, ENVIRONMENT, AUTHORIZATION);
        keys.authorize("key/" + KEY_ID, ENVIRONMENT, AUTHORIZATION);

        verify(forwarded, times(2)).decide(any(), any(), eq(KEY_ID), eq(ENVIRONMENT), eq(NAMED));
    }

    @Test
    void aRequestTheCallerIsRefusedIsAnsweredWithKmsWords() {
        decided(KEY, new Decision.Refused("User: u is not authorized to perform: kms:CreateGrant"));

        AwsException refused = assertThrows(AwsException.class,
                () -> keys.authorize(KEY, ENVIRONMENT, AUTHORIZATION));

        assertEquals("AccessDeniedException", refused.getErrorCode());
        assertEquals(403, refused.getHttpStatus());
        assertEquals("User: u is not authorized to perform: kms:CreateGrant", refused.getMessage());
    }

    @Test
    void aRequestNamingNoCredentialIsAskedOfTheCheckAsOneNamingNobody() {
        when(forwarded.decide(eq(Caller.signer(null)), any(), eq(KEY), eq(ENVIRONMENT), eq(NAMED)))
                .thenReturn(new Decision.Refused("The request names no caller."));

        AwsException refused = assertThrows(AwsException.class,
                () -> keys.authorize(KEY, ENVIRONMENT, (String) null));

        assertEquals("AccessDeniedException", refused.getErrorCode());
        assertEquals(403, refused.getHttpStatus());
    }

    // Catches: a key AWS KMS holds nothing under goes on to the key rules with nobody having decided it for the caller.
    @Test
    void aKeyKmsHoldsNothingUnderIsRefusedAsTheKeyRulesRefuseIt() {
        decided(KEY, new Decision.NoSuchKey(KEY));

        AwsException refused = assertThrows(AwsException.class,
                () -> keys.authorize(KEY, ENVIRONMENT, AUTHORIZATION));

        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals("KmsKey " + KEY + " cannot be used: Key '" + KEY + "' does not exist", refused.getMessage());
    }

    // Catches: an alias, which no environment takes, is decided on the key it points to and answered with that decision.
    @Test
    void anAliasIsRefusedBeforeAnybodyIsDecided() {
        for (String alias : List.of("alias/mwaa", "arn:aws:kms:eu-west-1:111122223333:alias/mwaa")) {
            AwsException refused = assertThrows(AwsException.class,
                    () -> keys.authorize(alias, ENVIRONMENT, AUTHORIZATION));
            assertEquals("ValidationException", refused.getErrorCode());
        }
        verifyNoInteractions(forwarded);
    }

    /** A service principal has the same suffix in every partition, unlike the endpoint a request is sent from. */
    @Test
    void aGrantInAChinaRegionNamesTheServicePrincipal() {
        String china = "arn:aws-cn:airflow:cn-north-1:111122223333:environment/etl";
        when(forwarded.decide(any(), any(), eq(KEY_ID), eq(china), eq(NAMED))).thenReturn(new Decision.Allowed());

        keys.authorize(KEY_ID, china, AUTHORIZATION);

        ArgumentCaptor<List<Forwarded>> uses = ArgumentCaptor.captor();
        verify(forwarded).decide(any(), uses.capture(), eq(KEY_ID), eq(china), eq(NAMED));
        assertEquals("airflow.cn-north-1.amazonaws.com", asked(uses.getValue().get(1), china).grantee());
        assertEquals("mwaa-grant-for-env-mgmt-role-etl", asked(uses.getValue().get(1), china).name());
    }

    @Test
    void aCallerAStackRunsAsIsDecidedAsTheSignerOfARequestIs() {
        Caller stackCaller = Caller.role("arn:aws:iam::111122223333:role/stack");
        decided(KEY, new Decision.Refused("User: r is not authorized to perform: kms:DescribeKey"));

        AwsException refused = assertThrows(AwsException.class,
                () -> keys.authorize(KEY, ENVIRONMENT, stackCaller));

        assertEquals("AccessDeniedException", refused.getErrorCode());
        verify(forwarded).decide(eq(stackCaller), any(), eq(KEY), eq(ENVIRONMENT), eq(NAMED));
    }

    @Test
    void eachGrantTheTableAsksOfTheCallerNamesTheServiceOfTheEnvironmentsRegion() {
        decided(KEY, new Decision.Allowed());
        ArgumentCaptor<List<Forwarded>> uses = ArgumentCaptor.captor();

        keys.authorize(KEY, ENVIRONMENT, AUTHORIZATION);

        verify(forwarded).decide(any(), uses.capture(), eq(KEY), eq(ENVIRONMENT), eq(NAMED));
        for (Forwarded use : uses.getValue().subList(1, uses.getValue().size())) {
            Grant grant = asked(use, ENVIRONMENT);
            assertEquals("airflow.eu-west-1.amazonaws.com", grant.grantee());
            assertEquals("airflow.eu-west-1.amazonaws.com", grant.retiring());
        }
    }

    /** What the caller has to be allowed is what the service takes of the key: the table's grants are its grants. */
    @Test
    void theGrantsTheTableAsksOfTheCallerAreTheOnesTheServiceMakes() {
        String arn = "arn:aws:airflow:us-east-1:000000000000:environment/etl";
        RegionResolver regionResolver = new RegionResolver("us-east-1", "000000000000");
        KmsService kms = new KmsService(new InMemoryStorageFactory("000000000000"), regionResolver);
        KmsKey key = kms.createKey("mwaa", "us-east-1");
        Environment environment = new Environment();
        environment.setName("etl");
        environment.setAccountId("000000000000");
        environment.setArn(arn);
        environment.setKmsKey(key.getKeyId());

        keysOn(kms, regionResolver).attachGrants(environment);

        Map<Grant, Long> made = kms.findKeyGrants(key.getArn()).stream()
                .map(MwaaKmsKeyCallerTest::made)
                .collect(Collectors.groupingBy(grant -> grant, Collectors.counting()));
        Map<Grant, Long> asked = IamAuthorizedActions.forwarded("airflow:CreateEnvironment").stream()
                .filter(use -> "kms:CreateGrant".equals(use.action()))
                .map(use -> asked(use, arn))
                .collect(Collectors.groupingBy(grant -> grant, Collectors.counting()));
        assertEquals(4, made.values().stream().mapToLong(Long::longValue).sum());
        assertEquals(made, asked);
    }

    private static Grant made(KmsGrant grant) {
        return new Grant(grant.getName(), new HashSet<>(grant.getOperations()), grant.getGranteePrincipal(),
                grant.getRetiringPrincipal());
    }

    private static Grant asked(Forwarded use, String environmentArn) {
        JsonNode request = use.request(environmentArn, NAMED);
        Set<String> operations = new HashSet<>();
        for (JsonNode operation : request.path("Operations")) {
            operations.add(operation.asString());
        }
        return new Grant(request.path("Name").asString(), operations, request.path("GranteePrincipal").asString(),
                request.path("RetiringPrincipal").asString());
    }

    private void decided(String name, Decision decision) {
        when(forwarded.decide(any(), any(), eq(name), eq(ENVIRONMENT), eq(NAMED))).thenReturn(decision);
    }
}
