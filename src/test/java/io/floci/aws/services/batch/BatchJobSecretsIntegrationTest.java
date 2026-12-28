package io.floci.aws.services.batch;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.batch.model.BatchJob;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.secretsmanager.RoleSecretReader;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.ssm.RoleParameterReader;
import io.floci.aws.services.ssm.SsmService;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RoleSecretFixture;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.floci.aws.testing.RoleSecretFixture.ACCOUNT;
import static io.floci.aws.testing.RoleSecretFixture.OTHER_ACCOUNT;
import static io.floci.aws.testing.RoleSecretFixture.REGION;
import static io.floci.aws.testing.RoleSecretFixture.principalStatement;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * With IAM enforcement on, the {@code secrets} of a job's container are read as its execution role, which needs
 * {@code secretsmanager:GetSecretValue} and {@code ssm:GetParameters}. The reason of a job whose role may not read one
 * says so and holds no value.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class BatchJobSecretsIntegrationTest {

    private static final String ECS_TASKS = "ecs-tasks.amazonaws.com";
    private static final String GET_SECRET_VALUE = "secretsmanager:GetSecretValue";
    private static final String GET_PARAMETERS = "ssm:GetParameters";
    private static final String UNREADABLE = "ResourceInitializationError: unable to pull secrets or registry auth: ";

    @Inject
    IamService iam;

    @Inject
    SecretsManagerService secrets;

    @Inject
    SsmService ssm;

    @Inject
    KmsService kms;

    @Inject
    RoleSecretReader roleSecrets;

    @Inject
    RoleParameterReader roleParameters;

    @Inject
    BatchJobSecrets jobSecrets;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private RoleSecretFixture fixture;

    @BeforeEach
    void setUp() {
        fixture = new RoleSecretFixture(cleanup, iam, secrets, ssm);
    }

    @Test
    void theExecutionRoleReadsASecretOneOfItsKeysAndAParameter() {
        String secret = fixture.secret(ACCOUNT, "{\"token\":\"from-secret\"}");
        String name = uniqueName("batch-parameter-");
        String parameter = fixture.parameter(ACCOUNT, name, "from-parameter");
        String role = fixture.role(ECS_TASKS, statement("Allow", GET_SECRET_VALUE, secret),
                statement("Allow", GET_PARAMETERS, parameter));

        assertEquals(List.of("WHOLE={\"token\":\"from-secret\"}", "TOKEN=from-secret", "BY_ARN=from-parameter",
                        "BY_NAME=from-parameter"),
                jobSecrets.environment(job(role), List.of(secret("WHOLE", secret), secret("TOKEN", secret + ":token::"),
                        secret("BY_ARN", parameter), secret("BY_NAME", name)), null));
    }

    @Test
    void aRoleThatMayNotReadTheSecretFailsTheJobWithoutShowingTheValue() {
        String secret = fixture.secret(ACCOUNT, "hidden-value");
        String role = fixture.role(ECS_TASKS, statement("Allow", GET_PARAMETERS, "*"));

        assertDenied(secret, job(role), null);
    }

    @Test
    void aRoleThatMayNotReadTheParameterFailsTheJobWithoutShowingTheValue() {
        String parameter = fixture.parameter(ACCOUNT, uniqueName("batch-parameter-"), "hidden-value");
        String role = fixture.role(ECS_TASKS, statement("Allow", GET_SECRET_VALUE, "*"));

        assertDenied(parameter, job(role), null);
    }

    @Test
    void aJobWithoutAnExecutionRoleReadsNothing() {
        String secret = fixture.secret(ACCOUNT, "hidden-value");

        assertDenied(secret, job(null), null);
        assertDenied(secret, job(" "), " ");
    }

    @Test
    void aRoleThatDoesNotTrustTheTasksReadsNothing() {
        String secret = fixture.secret(ACCOUNT, "hidden-value");
        String role = fixture.role("ec2.amazonaws.com", statement("Allow", GET_SECRET_VALUE, secret));

        assertDenied(secret, job(role), null);
    }

    /** The condition is the one the Amazon ECS guide has in the trust policy of a task's role. */
    @Test
    void aRoleIsAssumedForTheTaskThatRunsTheJob() {
        String secret = fixture.secret(ACCOUNT, "hidden-value");
        String role = fixture.role(ECS_TASKS, statement("Allow", GET_SECRET_VALUE, secret));

        trustTasksOf(role, REGION);
        assertEquals(List.of("VALUE=hidden-value"),
                jobSecrets.environment(job(role), List.of(secret("VALUE", secret)), null));

        trustTasksOf(role, "us-west-2");
        assertDenied(secret, job(role), null);
    }

    @Test
    void aNodeReadsAsTheRoleOfItsOwnContainer() {
        String secret = fixture.secret(ACCOUNT, "hidden-value");
        String allowed = fixture.role(ECS_TASKS, statement("Allow", GET_SECRET_VALUE, secret));
        String refused = fixture.role(ECS_TASKS);

        assertEquals(List.of("VALUE=hidden-value"),
                jobSecrets.environment(job(refused), List.of(secret("VALUE", secret)), allowed));
        assertDenied(secret, job(allowed), refused);
    }

    @Test
    void aSecretOfAnotherAccountNeedsThatAccountsPermissionToo() {
        String reader = fixture.role(ECS_TASKS, statement("Allow", GET_SECRET_VALUE, "*"),
                statement("Allow", "kms:Decrypt", "*"));
        String secret = fixture.secret(OTHER_ACCOUNT, "hidden-value", RoleSecretFixture.sharedKey(kms, reader));

        assertDenied(secret, job(reader), null);

        fixture.secretPolicy(OTHER_ACCOUNT, secret, principalStatement("Allow", reader, GET_SECRET_VALUE));
        assertEquals(List.of("VALUE=hidden-value"),
                jobSecrets.environment(job(reader), List.of(secret("VALUE", secret)), null));
    }

    @Test
    void withoutEnforcementTheValuesAreThoseOfTheJobsAccount() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(false);
        BatchJobSecrets unchecked = new BatchJobSecrets(config, roleSecrets, roleParameters, secrets, ssm);
        String name = uniqueName("batch-parameter-");
        fixture.parameter(ACCOUNT, name, "of-the-account");
        fixture.parameter(OTHER_ACCOUNT, name, "of-another-account");
        String secret = fixture.secret(ACCOUNT, "from-secret");

        assertEquals(List.of("PARAMETER=of-the-account", "SECRET=from-secret"), unchecked.environment(job(null),
                List.of(secret("PARAMETER", name), secret("SECRET", secret)), null));

        String missing = secret + "-missing";
        AwsException refused = assertThrows(AwsException.class,
                () -> unchecked.environment(job(null), List.of(secret("SECRET", missing)), null));
        assertTrue(refused.getMessage().startsWith(UNREADABLE + missing + ": "), refused.getMessage());
    }

    private void trustTasksOf(String role, String region) {
        String trust = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"sts:AssumeRole",
                  "Principal":{"Service":"%s"},
                  "Condition":{"ArnLike":{"aws:SourceArn":"arn:aws:ecs:%s:%s:*"},
                               "StringEquals":{"aws:SourceAccount":"%s"}}}]}""".formatted(ECS_TASKS, region, ACCOUNT,
                ACCOUNT);
        RequestScopes.runAs(ACCOUNT, REGION,
                () -> iam.updateAssumeRolePolicy(role.substring(role.lastIndexOf('/') + 1), trust));
    }

    private void assertDenied(String valueFrom, BatchJob job, String nodeRole) {
        AwsException refused = assertThrows(AwsException.class,
                () -> jobSecrets.environment(job, List.of(secret("VALUE", valueFrom)), nodeRole));
        assertEquals("ResourceInitializationError", refused.getErrorCode());
        assertTrue(refused.getMessage().startsWith(UNREADABLE + valueFrom + ": AccessDeniedException: "),
                refused.getMessage());
        assertFalse(refused.getMessage().contains("hidden-value"), refused.getMessage());
    }

    private static Map<String, Object> secret(String name, String valueFrom) {
        return Map.of("name", name, "valueFrom", valueFrom);
    }

    private static BatchJob job(String executionRole) {
        BatchJob job = new BatchJob();
        job.setJobId("job-1");
        job.setJobArn("arn:aws:batch:" + REGION + ":" + ACCOUNT + ":job/job-1");
        job.setAccountId(ACCOUNT);
        job.setRegion(REGION);
        job.setExecutionRoleArn(executionRole);
        return job;
    }
}
