package io.floci.aws.services.codebuild;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.services.codebuild.model.Build;
import io.floci.aws.services.codebuild.model.Project;
import io.floci.aws.services.codebuild.model.ProjectEnvironment;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.ssm.SsmService;
import io.floci.aws.testing.AwsTestClients;
import io.floci.core.docker.ContainerDetector;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.ParameterType;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** A build runs on a thread that carries no request, yet its variables are read in the project's account. */
@QuarkusTest
class CodeBuildProjectAccountIntegrationTest {
    private static final String ACCOUNT = "418273645092";
    private static final String DEFAULT_ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";

    @Inject
    SsmService ssmService;

    @Inject
    SecretsManagerService secretsManagerService;

    @Inject
    EmulatorConfig config;

    @Inject
    ContainerDetector containerDetector;

    @Inject
    ContainerReachableEndpoint containerEndpoint;

    @Test
    void parametersAndSecretsAreReadInTheProjectsAccount() {
        String name = "cb-" + UUID.randomUUID();
        CodeBuildRunner runner = new CodeBuildRunner(null, null, null, null, null, null, ssmService,
                secretsManagerService, config, containerDetector, null, containerEndpoint, null, null, null, null, null);
        Build build = new Build();
        build.setId("p:1");
        build.setBuildNumber(1L);
        Project project = new Project();
        project.setName("p");
        project.setArn("arn:aws:codebuild:" + REGION + ":" + ACCOUNT + ":project/p");
        ProjectEnvironment environment = new ProjectEnvironment();
        environment.setImage("image");
        project.setEnvironment(environment);
        for (String account : List.of(ACCOUNT, DEFAULT_ACCOUNT)) {
            try (SsmClient ssm = AwsTestClients.create(SsmClient.builder(), account, Region.US_EAST_1);
                 SecretsManagerClient secrets = AwsTestClients.create(SecretsManagerClient.builder(), account,
                         Region.US_EAST_1)) {
                ssm.putParameter(request -> request.name(name).type(ParameterType.STRING).value("of " + account));
                secrets.createSecret(request -> request.name(name).secretString("of " + account));
            }
        }
        BuildspecParser.ParsedBuildspec buildspec = BuildspecParser.parse("""
                version: 0.2
                env:
                  parameter-store:
                    PARAMETER: %1$s
                  secrets-manager:
                    SECRET: %1$s
                """.formatted(name));

        List<String> env = runner.buildEnvList(REGION, build, project, buildspec, "log", Map.of(), null);
        for (String account : List.of(ACCOUNT, DEFAULT_ACCOUNT)) {
            try (SsmClient ssm = AwsTestClients.create(SsmClient.builder(), account, Region.US_EAST_1);
                 SecretsManagerClient secrets = AwsTestClients.create(SecretsManagerClient.builder(), account,
                         Region.US_EAST_1)) {
                ssm.deleteParameter(request -> request.name(name));
                secrets.deleteSecret(request -> request.secretId(name).forceDeleteWithoutRecovery(true));
            }
        }

        assertTrue(env.containsAll(List.of("PARAMETER=of " + ACCOUNT, "SECRET=of " + ACCOUNT)), env.toString());
    }
}
