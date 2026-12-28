package io.floci.aws.services.secretsmanager;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.DatabaseSecretCredentials;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.ServiceCaller;
import io.floci.aws.services.iam.ServiceRoleRequestAuthorizer.ServiceRole;
import io.floci.aws.services.iam.ServiceRoleRequestAuthorizer;
import io.floci.aws.services.secretsmanager.RoleSecretReader.Failure;
import io.floci.aws.services.secretsmanager.RoleSecretReader.RoleSecret;
import io.floci.aws.services.secretsmanager.RoleSecretReader.SecretReadException;
import io.floci.aws.services.secretsmanager.model.Secret;
import io.floci.aws.services.secretsmanager.model.SecretVersion;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.JsonNodeFactory;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RoleSecretReaderTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String ROLE = "arn:aws:iam::000000000000:role/reader";
    private static final String PRINCIPAL = "dms.amazonaws.com";
    private static final String SECRET = "arn:aws:secretsmanager:eu-west-1:000000000000:secret:db-AbCdEf";

    private SecretsManagerService secretsManager;
    private ServiceRoleRequestAuthorizer authorizer;
    private SecretKeyAuthorizer keys;
    private RoleSecretReader reader;

    @BeforeEach
    void setUp() {
        secretsManager = mock(SecretsManagerService.class);
        authorizer = mock(ServiceRoleRequestAuthorizer.class);
        when(authorizer.refusal(any(), any(), any(), any(), any())).thenReturn(Optional.empty());
        keys = mock(SecretKeyAuthorizer.class);
        reader = new RoleSecretReader(secretsManager, authorizer, JacksonConfig.jsonMapper(), keys);
    }

    private void secret(String secretId, String region, String value) {
        Secret described = new Secret();
        described.setArn(SECRET);
        when(secretsManager.describeSecret(secretId, region)).thenReturn(described);
        SecretVersion version = new SecretVersion();
        version.setSecretString(value);
        when(keys.getSecretValue(Caller.role(ROLE), SECRET, null, null, region)).thenReturn(version);
    }

    @Test
    void aSecretNamedByNameIsReadInTheFallbackRegionAndCheckedAgainstItsFullArn() {
        secret("db", REGION, "{\"username\":\"svc\",\"password\":\"pw\",\"host\":\"db.local\"}");

        RoleSecret read = reader.read(ROLE, ACCOUNT, PRINCIPAL, "db", REGION);

        assertEquals(SECRET, read.arn());
        assertEquals("db.local", read.value().path("host").asString());
        assertEquals(new DatabaseSecretCredentials("svc", "pw"), read.credentials());
        assertFalse(read.toString().contains("pw"));
        verify(authorizer).refusal(new ServiceRole(ROLE, ACCOUNT, PRINCIPAL, null), "secretsmanager:GetSecretValue",
                JsonNodeFactory.instance.objectNode().put("SecretId", SECRET), ACCOUNT, REGION);
    }

    @Test
    void aSecretNamedByArnIsReadInTheRegionOfItsArn() {
        secret(SECRET, "eu-west-1", "{\"username\":\"svc\",\"password\":\"pw\"}");

        assertEquals(SECRET, reader.read(ROLE, ACCOUNT, PRINCIPAL, SECRET, REGION).arn());
        assertEquals("eu-west-1", AwsArnUtils.regionOrDefault(SECRET, REGION));
        assertEquals(REGION, AwsArnUtils.regionOrDefault("db", REGION));
    }

    @Test
    void aRefusedRoleIsAccessDeniedBeforeTheValueIsRead() {
        secret("db", REGION, "{}");
        when(authorizer.refusal(any(), any(), any(), any(), any())).thenReturn(Optional.of("not authorized"));

        SecretReadException error = assertThrows(SecretReadException.class,
                () -> reader.read(ROLE, ACCOUNT, PRINCIPAL, "db", REGION));

        assertEquals(Failure.ACCESS_DENIED, error.failure());
        assertEquals("not authorized", error.getMessage());
        verify(keys, never()).getSecretValue(any(), any(), any(), any(), any());
    }

    @Test
    void aSecretSecretsManagerCannotFindIsUnreadable() {
        when(secretsManager.describeSecret("db", REGION))
                .thenThrow(new AwsException("ResourceNotFoundException", "Secret not found", 400));

        SecretReadException error = assertThrows(SecretReadException.class,
                () -> reader.read(ROLE, ACCOUNT, PRINCIPAL, "db", REGION));

        assertEquals(Failure.UNREADABLE, error.failure());
    }

    @Test
    void aValueThatIsNotAJsonObjectIsReportedAsSuch() {
        secret("db", REGION, "plain text");
        assertEquals(Failure.NOT_A_JSON_OBJECT, assertThrows(SecretReadException.class,
                () -> reader.read(ROLE, ACCOUNT, PRINCIPAL, "db", REGION)).failure());

        secret("db", REGION, "[1]");
        assertEquals(Failure.NOT_A_JSON_OBJECT, assertThrows(SecretReadException.class,
                () -> reader.read(ROLE, ACCOUNT, PRINCIPAL, "db", REGION)).failure());
    }

    @Test
    void anObjectWithoutUsernameAndPasswordHasNoCredentials() {
        secret("db", REGION, "{\"username\":\"svc\"}");

        RoleSecret read = reader.read(ROLE, ACCOUNT, PRINCIPAL, "db", REGION);

        assertEquals(Failure.NO_CREDENTIALS, assertThrows(SecretReadException.class, read::credentials).failure());
    }

    @Test
    void aRoleTheSecretsKeyRefusesIsDenied() {
        secret("db", REGION, "{\"username\":\"svc\",\"password\":\"pw\"}");
        when(keys.getSecretValue(Caller.role(ROLE), SECRET, null, null, REGION)).thenThrow(
                new AwsException("AccessDeniedException", "not authorized to perform: kms:Decrypt", 400));

        SecretReadException refused = assertThrows(SecretReadException.class,
                () -> reader.read(ROLE, ACCOUNT, PRINCIPAL, "db", REGION));

        assertEquals(Failure.ACCESS_DENIED, refused.failure());
    }

    @Test
    void theVersionTheRequestSelectsIsCheckedAndRead() {
        secret("db", REGION, "{}");
        SecretVersion previous = new SecretVersion();
        when(keys.getSecretValue(Caller.role(ROLE), SECRET, null, "AWSPREVIOUS", REGION)).thenReturn(previous);
        ServiceRole role = new ServiceRole(ROLE, ACCOUNT, PRINCIPAL, null);

        assertSame(previous, reader.readVersion(role, "db", null, "AWSPREVIOUS", REGION));

        verify(authorizer).refusal(role, "secretsmanager:GetSecretValue", JsonNodeFactory.instance.objectNode()
                .put("SecretId", SECRET).put("VersionStage", "AWSPREVIOUS"), ACCOUNT, REGION);
    }

    @Test
    void aMissingSecretIsReportedToARoleAllowedToReadItAlone() {
        ServiceRole role = new ServiceRole(ROLE, ACCOUNT, PRINCIPAL, null);
        when(secretsManager.describeSecret("db", REGION))
                .thenThrow(new AwsException("ResourceNotFoundException", "Secret not found", 400));
        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                () -> reader.readVersion(role, "db", null, null, REGION)).getErrorCode());

        when(authorizer.refusal(any(), any(), any(), any(), any())).thenReturn(Optional.of("not authorized"));
        assertEquals("AccessDeniedException", assertThrows(AwsException.class,
                () -> reader.readVersion(role, "db", null, null, REGION)).getErrorCode());
    }

    @Test
    void aServiceThatCallsAsSeveralPrincipalsIsAllowedOnceTheRoleTrustsAnyOne() {
        secret("db", REGION, "{\"username\":\"svc\",\"password\":\"pw\"}");
        ServiceCaller caller = new ServiceCaller(List.of("redshift-serverless.amazonaws.com", PRINCIPAL),
                "redshift.us-east-1.amazonaws.com", null, ACCOUNT, Map.of());
        when(authorizer.refusal(eq(new ServiceRole(ROLE, ACCOUNT, "redshift-serverless.amazonaws.com", null)),
                any(), any(), any(), any())).thenReturn(Optional.of("not trusted"));

        assertEquals(SECRET, reader.read(ROLE, ACCOUNT, caller, "db", REGION).arn());

        verify(authorizer).refusal(eq(new ServiceRole(ROLE, ACCOUNT, PRINCIPAL, null)), any(), any(), any(), any());
        verify(authorizer, never()).refusal(eq(new ServiceRole(ROLE, ACCOUNT, "redshift.us-east-1.amazonaws.com",
                null)), any(), any(), any(), any());
    }

    @Test
    void aServiceTheRoleDoesNotTrustAsAnyOfItsPrincipalsIsDeniedWithTheFirstReason() {
        secret("db", REGION, "{}");
        ServiceCaller caller = new ServiceCaller(List.of(PRINCIPAL, "redshift.amazonaws.com"),
                "redshift.us-east-1.amazonaws.com", null, ACCOUNT, Map.of());
        when(authorizer.refusal(any(), any(), any(), any(), any())).thenReturn(Optional.of("not trusted"));

        SecretReadException refused = assertThrows(SecretReadException.class,
                () -> reader.read(ROLE, ACCOUNT, caller, "db", REGION));

        assertEquals(Failure.ACCESS_DENIED, refused.failure());
        assertEquals("not trusted", refused.getMessage());
        verify(keys, never()).getSecretValue(any(), any(), any(), any(), any());
    }

    @Test
    void theExternalIdAServiceSendsIsCarriedToTheRolesCheck() {
        secret("db", REGION, "{}");
        ServiceCaller caller = new ServiceCaller(List.of(PRINCIPAL), null, null, ACCOUNT,
                Map.of("sts:ExternalId", List.of("id-1")));

        reader.read(ROLE, ACCOUNT, caller, "db", REGION);

        verify(authorizer).refusal(eq(new ServiceRole(ROLE, ACCOUNT, PRINCIPAL, null, "id-1")), any(), any(), any(),
                any());
    }

    @Test
    void aCallThatSaysMoreThanTheRolesCheckTakesIsDeniedWithoutAskingIt() {
        secret("db", REGION, "{}");
        ServiceCaller otherAccount = new ServiceCaller(List.of(PRINCIPAL), null, null, "111111111111", Map.of());
        ServiceCaller otherKey = new ServiceCaller(List.of(PRINCIPAL), null, null, ACCOUNT,
                Map.of("aws:RequestTag/team", List.of("a")));
        ServiceCaller noService = new ServiceCaller(List.of(), null, null, ACCOUNT, Map.of());

        for (ServiceCaller caller : List.of(otherAccount, otherKey, noService)) {
            assertEquals(Failure.ACCESS_DENIED, assertThrows(SecretReadException.class,
                    () -> reader.read(ROLE, ACCOUNT, caller, "db", REGION)).failure());
        }

        verify(authorizer, never()).refusal(any(), any(), any(), any(), any());
        verify(keys, never()).getSecretValue(any(), any(), any(), any(), any());
    }
}
