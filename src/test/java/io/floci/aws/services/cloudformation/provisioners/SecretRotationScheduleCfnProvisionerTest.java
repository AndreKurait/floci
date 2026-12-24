package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.secretsmanager.RotationFunctions;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.secretsmanager.model.Secret;
import io.floci.aws.services.secretsmanager.model.Secret.RotationRules;
import io.floci.aws.testing.StorageFactories;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.json;
import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.provisionUpdate;
import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.standalone;
import static io.floci.aws.testing.AllowingAuthorizers.allowServiceCalls;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** {@code AWS::SecretsManager::RotationSchedule} over a Secrets Manager service in memory. */
class SecretRotationScheduleCfnProvisionerTest {

    private static final String TYPE = "AWS::SecretsManager::RotationSchedule";
    private static final String REGION = "us-east-1";
    private static final String FUNCTION = "arn:aws:lambda:us-east-1:000000000000:function:rotate";
    private static final String OTHER = FUNCTION + "-other";
    private static final String LATER = "'RotateImmediatelyOnUpdate':false";
    private static final String BEFORE = "{'SecretId':'app','RotationLambdaARN':'" + FUNCTION
            + "','RotationRules':{'AutomaticallyAfterDays':'30'}," + LATER + "}";
    private static final String AFTER = "{'SecretId':'app','RotationLambdaARN':'" + OTHER
            + "','RotationRules':{'ScheduleExpression':'rate(10 days)','Duration':'3h'}," + LATER + "}";

    @TempDir
    Path directory;

    private final LambdaService lambda = mock(LambdaService.class);
    private StorageFactory storage;
    private SecretsManagerService secrets;
    private SecretRotationScheduleCfnProvisioner provisioner;
    private String arn;

    @BeforeEach
    void createSecret() {
        EmulatorConfig config = StorageFactories.config(directory, "000000000000");
        storage = StorageFactories.open(config, "memory");
        InvokeResult succeeded = new InvokeResult();
        succeeded.setStatusCode(200);
        when(lambda.invoke(any(), any(), any(), any())).thenReturn(succeeded);
        secrets = new SecretsManagerService(storage, config, new RegionResolver(REGION, "000000000000"),
                new RotationFunctions(lambda, allowServiceCalls()),
                JacksonConfig.jsonMapper(), null);
        provisioner = new SecretRotationScheduleCfnProvisioner(secrets, CfnResourceAccesses.unchecked());
        arn = secrets.createSecret("app", "value", null, null, null, List.of(), REGION).getArn();
    }

    @AfterEach
    void closeStorage() {
        storage.shutdownAll();
    }

    @Test
    void aScheduleTurnsTheRotationOnAndItsDeleteTurnsItOff() {
        StackResource schedule = created(BEFORE);

        assertEquals(arn, schedule.getPhysicalId());
        assertEquals(arn, schedule.getAttributes().get("Id"));
        assertRotates(FUNCTION, new RotationRules(30, null, null));
        verifyStep(FUNCTION, "testSecret");

        provisioner.delete(TYPE, arn, REGION);
        assertFalse(secret().isRotationEnabled());
        assertNull(secret().getNextRotationDate());
        provisioner.delete(TYPE, arn, REGION);
        secrets.deleteSecret("app", null, true, REGION);
        provisioner.delete(TYPE, arn, REGION);
    }

    @Test
    void theSecretRotatesAtOnceUnlessTheTemplateSaysLater() {
        created(BEFORE.replace("," + LATER, ""));

        verifyStep(FUNCTION, "createSecret");
    }

    @Test
    void anUpdateChangesTheScheduleAndARollbackPutsItBack() {
        StackResource schedule = created(BEFORE);
        awaitTested();
        Instant due = secret().getNextRotationDate();

        StackResource updated = updated(schedule, BEFORE, AFTER);

        assertEquals(arn, updated.getPhysicalId());
        assertRotates(OTHER, new RotationRules(null, "3h", "rate(10 days)"));
        assertTrue(provisioner.rollbackUpdate(updated));
        assertRotates(FUNCTION, new RotationRules(30, null, null));
        assertEquals(due, secret().getNextRotationDate());
    }

    @Test
    void anUpdateThatChangesNoPropertyRotatesNothing() {
        StackResource schedule = created(BEFORE);
        awaitTested();
        secrets.cancelRotateSecret("app", REGION);

        updated(schedule, BEFORE, BEFORE);

        assertFalse(secret().isRotationEnabled());
    }

    @Test
    void anotherSecretReplacesTheSchedule() {
        secrets.createSecret("second", "value", null, null, null, List.of(), REGION);
        StackResource schedule = created(BEFORE);
        String moved = BEFORE.replace("'app'", "'second'");

        StackResource replaced = updated(schedule, BEFORE, moved);
        assertTrue(secrets.describeSecret("second", REGION).isRotationEnabled());
        assertTrue(provisioner.rollbackUpdate(replaced));
        assertFalse(secrets.describeSecret("second", REGION).isRotationEnabled());
        assertTrue(secret().isRotationEnabled());
        assertEquals(arn, replaced.getPhysicalId());

        await().atMost(Duration.ofSeconds(10)).until(() -> untested("second"));
        provisioner.completeUpdate(updated(replaced, BEFORE, moved));
        assertFalse(secret().isRotationEnabled());
    }

    @Test
    void aScheduleForASecretThatRotatesAlreadyIsRefused() {
        secrets.rotateSecret("app", null, OTHER, null, false, REGION);

        AwsException refused = assertThrows(AwsException.class, () -> created(BEFORE));

        assertEquals("AlreadyExists", refused.getErrorCode());
        assertEquals(OTHER, secret().getRotationLambdaArn());
    }

    /** Floci makes no hosted rotation function, and leaves the secret alone. */
    @Test
    void aHostedRotationFunctionIsNotMade() {
        StackResource schedule = created("{'SecretId':'app','HostedRotationLambda':{'RotationType':"
                + "'PostgreSQLSingleUser'}}");

        assertEquals(arn, schedule.getPhysicalId());
        assertFalse(secret().isRotationEnabled());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {'RotationLambdaARN':'rotate'} | ValidationError
            {'SecretId':'none','RotationLambdaARN':'rotate'} | ResourceNotFoundException
            {'SecretId':'app'} | InvalidRequestException
            {'SecretId':'app','RotationLambdaARN':'rotate','RotationRules':{'AutomaticallyAfterDays':'soon'}} | ValidationError
            {'SecretId':'app','RotationLambdaARN':'rotate','RotationRules':{'AutomaticallyAfterDays':5000}} | InvalidParameterException
            """)
    void whatSecretsManagerRefusesTurnsNoRotationOn(String properties, String code) {
        AwsException refused = assertThrows(AwsException.class, () -> created(properties));

        assertEquals(code, refused.getErrorCode());
        assertFalse(secret().isRotationEnabled());
    }

    private void assertRotates(String function, RotationRules rules) {
        assertTrue(secret().isRotationEnabled());
        assertEquals(function, secret().getRotationLambdaArn());
        assertEquals(rules, secret().getRotationRules());
    }

    private void verifyStep(String function, String step) {
        verify(lambda, timeout(10_000)).invoke(eq(REGION), eq(function), argThat(payload ->
                new String(payload, StandardCharsets.UTF_8).contains("\"Step\":\"" + step + "\"")), any());
    }

    /** A schedule that rotates later has the function tested, against a version that goes again. */
    private void awaitTested() {
        verifyStep(FUNCTION, "testSecret");
        await().atMost(Duration.ofSeconds(10)).until(() -> untested("app"));
    }

    private boolean untested(String name) {
        return secrets.describeSecret(name, REGION).getVersions().size() == 1;
    }

    private Secret secret() {
        return secrets.describeSecret("app", REGION);
    }

    private StackResource created(String properties) {
        StackResource resource = ProvisionContexts.resource(TYPE, "Resource");
        provisioner.provision(resource, props(properties), standalone(null, null));
        return resource;
    }

    private StackResource updated(StackResource resource, String before, String after) {
        return provisionUpdate(provisioner, resource, props(after),
                standalone(resource.getPhysicalId(), props(before)));
    }

    private static JsonNode props(String properties) {
        return json(properties.replace('\'', '"'));
    }
}
