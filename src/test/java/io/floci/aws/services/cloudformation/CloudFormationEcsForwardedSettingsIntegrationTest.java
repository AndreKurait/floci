package io.floci.aws.services.cloudformation;

import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ExtractableResponse;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.testing.CfnRequests.cfn;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * The service and task definition settings an ECS stack declares reach ECS, so DescribeServices
 * and DescribeTaskDefinition report them. Measured on AWS (eu-west-1) with this template's
 * shape: a value a {@code String} parameter gives an {@code AWS::ECS::Service} comes back typed,
 * {@code maximumPercent} 150, {@code enable} true and {@code weight} 2.
 */
@QuarkusTest
class CloudFormationEcsForwardedSettingsIntegrationTest {

    private static final String ECS_TARGET = "AmazonEC2ContainerServiceV20141113";

    private static final String TEMPLATE = """
            {
              "Parameters": {
                "MaxPercent": {"Type": "String", "Default": "150"},
                "Flag": {"Type": "String", "Default": "true"},
                "Weight": {"Type": "String", "Default": "2"},
                "Arch": {"Type": "String", "Default": "ARM64"},
                "Os": {"Type": "String", "Default": "LINUX"}
              },
              "Conditions": {"Never": {"Fn::Equals": ["a", "b"]}},
              "Resources": {
                "Namespace": {
                  "Type": "AWS::ServiceDiscovery::HttpNamespace",
                  "Properties": {"Name": "%1$s"}
                },
                "Registry": {
                  "Type": "AWS::ServiceDiscovery::Service",
                  "Properties": {"Name": "app", "NamespaceId": {"Ref": "Namespace"}}
                },
                "Cluster": {
                  "Type": "AWS::ECS::Cluster",
                  "Properties": {"ClusterName": "%1$s"}
                },
                "TaskDef": {
                  "Type": "AWS::ECS::TaskDefinition",
                  "Properties": {
                    "Family": "%1$s-td",
                    "Cpu": "256",
                    "Memory": "512",
                    "NetworkMode": "awsvpc",
                    "RequiresCompatibilities": ["FARGATE"],
                    "RuntimePlatform": {"CpuArchitecture": {"Ref": "Arch"}, "OperatingSystemFamily": {"Ref": "Os"}},
                    "ContainerDefinitions": [{
                      "Name": "app",
                      "Image": "app:v1",
                      "User": "1000",
                      "HealthCheck": {"Command": ["CMD-SHELL", "true"], "Interval": 30, "Retries": 3}
                    }]
                  }
                },
                "Service": {
                  "Type": "AWS::ECS::Service",
                  "Properties": {
                    "ServiceName": "%1$s-svc",
                    "Cluster": {"Ref": "Cluster"},
                    "TaskDefinition": {"Ref": "TaskDef"},
                    "DesiredCount": 1,
                    "CapacityProviderStrategy": [{"CapacityProvider": "FARGATE", "Weight": {"Ref": "Weight"}}],
                    "DeploymentConfiguration": {
                      "MaximumPercent": {"Ref": "MaxPercent"},
                      "MinimumHealthyPercent": 0,
                      "DeploymentCircuitBreaker": {
                        "Enable": {"Ref": "Flag"},
                        "Rollback": true,
                        "ResetOnHealthyTask": false,
                        "ThresholdConfiguration": {"Type": "COUNT", "Value": 3}
                      },
                      "Alarms": {"Fn::Select": [0, [{"AlarmNames": ["high-errors"], "Enable": false, "Rollback": false}]]}
                    },
                    "ServiceRegistries": [{"Fn::Select": [0, [{
                      "RegistryArn": {"Fn::GetAtt": ["Registry", "Arn"]},
                      "Port": {"Fn::If": ["Never", 80, {"Ref": "AWS::NoValue"}]}
                    }]]}],
                    "NetworkConfiguration": {"AwsvpcConfiguration": {"Subnets": ["%2$s"]}}
                  }
                }
              }
            }
            """;

    private static final String REGISTRIES_SETTING =
            "\"ServiceRegistries\": [{\"RegistryArn\": {\"Fn::GetAtt\": [\"Registry\", \"Arn\"]}}]";
    private static final String STRATEGY_SETTING =
            "\"CapacityProviderStrategy\": [{\"CapacityProvider\": \"FARGATE\", \"Weight\": 2}]";
    private static final String DEPLOYMENT_SETTING =
            "\"DeploymentConfiguration\": {\"MaximumPercent\": 150, \"MinimumHealthyPercent\": 0}";
    private static final String NO_VALUE_DEPLOYMENT_SETTING = "\"DeploymentConfiguration\": "
            + "{\"Fn::If\": [\"Never\", {\"MaximumPercent\": 150}, {\"Ref\": \"AWS::NoValue\"}]}";
    private static final String NO_VALUE_REGISTRIES_SETTING = "\"ServiceRegistries\": "
            + "{\"Fn::If\": [\"Never\", [{\"RegistryArn\": {\"Fn::GetAtt\": [\"Registry\", \"Arn\"]}}], {\"Ref\": \"AWS::NoValue\"}]}";
    private static final String NO_VALUE_STRATEGY_SETTING = "\"CapacityProviderStrategy\": "
            + "{\"Fn::If\": [\"Never\", [{\"CapacityProvider\": \"FARGATE\", \"Weight\": 2}], {\"Ref\": \"AWS::NoValue\"}]}";
    private static final String TASK_SETTINGS = "\"EnableExecuteCommand\": \"true\", \"EnableECSManagedTags\": true, "
            + "\"PropagateTags\": \"SERVICE\", \"HealthCheckGracePeriodSeconds\": \"30\"";
    private static final String TEAM_AND_ENV_TAGS =
            "\"Tags\": [{\"Key\": \"team\", \"Value\": \"core\"}, {\"Key\": \"env\", \"Value\": \"dev\"}]";
    /** A cluster and a task definition also have the tags CloudFormation gives them. */
    private static final String OWN_TAGS = "tags.findAll { !it.key.startsWith('aws:') }";
    private static final String TEAM_TAG = "\"Tags\": [{\"Key\": \"team\", \"Value\": \"platform\"}]";
    private static final String OUTSIDE_REGISTRY_ARN = "arn:aws:servicediscovery:us-east-1:000000000000:service/srv-9";

    /** A service that declares only the settings spliced into %4$s, so a test controls which of the three it declares. */
    private static final String SERVICE_TEMPLATE = """
            {
              "Conditions": {"Never": {"Fn::Equals": ["a", "b"]}},
              "Resources": {
                "Namespace": {
                  "Type": "AWS::ServiceDiscovery::HttpNamespace",
                  "Properties": {"Name": "%1$s"}
                },
                "Registry": {
                  "Type": "AWS::ServiceDiscovery::Service",
                  "Properties": {"Name": "app", "NamespaceId": {"Ref": "Namespace"}}
                },
                "Cluster": {
                  "Type": "AWS::ECS::Cluster",
                  "Properties": {"ClusterName": "%1$s"}
                },
                "TaskDef": {
                  "Type": "AWS::ECS::TaskDefinition",
                  "Properties": {
                    "Family": "%1$s-td",
                    "Cpu": "256",
                    "Memory": "512",
                    "NetworkMode": "awsvpc",
                    "RequiresCompatibilities": ["FARGATE"],
                    "ContainerDefinitions": [{"Name": "app", "Image": "app:v1"}]
                  }
                },
                "Service": {
                  "Type": "AWS::ECS::Service",
                  "Properties": {
                    "ServiceName": "%1$s-svc",
                    "Cluster": {"Ref": "Cluster"},
                    "TaskDefinition": {"Ref": "TaskDef"},
                    "DesiredCount": %3$d,
                    "NetworkConfiguration": {"AwsvpcConfiguration": {"Subnets": ["%2$s"]}}%4$s
                  }
                }
              }
            }
            """;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void createStack_ecsServiceAndTaskDefinition_reportTheDeclaredSettings() {
        String name = stackName();
        submit("CreateStack", name, null);
        assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(name).status());

        ecs("DescribeTaskDefinition", "{\"taskDefinition\": \"" + name + "-td\"}")
            .body("taskDefinition.runtimePlatform.cpuArchitecture", equalTo("ARM64"))
            .body("taskDefinition.runtimePlatform.operatingSystemFamily", equalTo("LINUX"))
            .body("taskDefinition.containerDefinitions[0].user", equalTo("1000"))
            .body("taskDefinition.containerDefinitions[0].healthCheck.command", equalTo(List.of("CMD-SHELL", "true")))
            .body("taskDefinition.containerDefinitions[0].healthCheck.interval", equalTo(30))
            .body("taskDefinition.containerDefinitions[0].healthCheck.retries", equalTo(3));
        describeService(name)
            .body("services[0].deploymentConfiguration.maximumPercent", equalTo(150))
            .body("services[0].deploymentConfiguration.minimumHealthyPercent", equalTo(0))
            .body("services[0].deploymentConfiguration.deploymentCircuitBreaker.enable", equalTo(true))
            .body("services[0].deploymentConfiguration.deploymentCircuitBreaker.rollback", equalTo(true))
            .body("services[0].deploymentConfiguration.deploymentCircuitBreaker.resetOnHealthyTask", equalTo(false))
            .body("services[0].deploymentConfiguration.deploymentCircuitBreaker.thresholdConfiguration.type",
                    equalTo("COUNT"))
            .body("services[0].deploymentConfiguration.deploymentCircuitBreaker.thresholdConfiguration.value",
                    equalTo(3))
            .body("services[0].deploymentConfiguration.alarms.alarmNames", equalTo(List.of("high-errors")))
            .body("services[0].capacityProviderStrategy[0].capacityProvider", equalTo("FARGATE"))
            .body("services[0].capacityProviderStrategy[0].weight", equalTo(2))
            .body("services[0].capacityProviderStrategy[0].base", equalTo(0))
            .body("services[0].serviceRegistries[0].registryArn", containsString(":servicediscovery:us-east-1:"))
            .body("services[0].serviceRegistries[0].port", nullValue());
    }

    /** Registered by a stack or through the API, one definition reads back the same. */
    @Test
    void createStack_taskDefinition_readsBackAsTheSameOneRegisteredThroughTheApi() {
        String name = stackName();
        submitTemplate("CreateStack", name, """
            {"Resources": {"TaskDef": {"Type": "AWS::ECS::TaskDefinition", "Properties": {
              "Family": "%s-stack",
              "NetworkMode": "host",
              "ExecutionRoleArn": "arn:aws:iam::000000000000:role/execution",
              "PidMode": "task",
              "IpcMode": "task",
              "EnableFaultInjection": "true",
              "PlacementConstraints": [{"Type": "memberOf", "Expression": "attribute:ecs.os-type == linux"}],
              "ProxyConfiguration": {"Type": "APPMESH", "ContainerName": "proxy",
                "ProxyConfigurationProperties": [{"Name": "ProxyIngressPort", "Value": "15000"}]},
              "Tags": [{"Key": "team", "Value": "search"}],
              "Volumes": [{"Name": "data"}],
              "ContainerDefinitions": [
                {"Name": "init", "Image": "app:v1", "Memory": 64, "Essential": false},
                {"Name": "proxy", "Image": "app:v1", "Memory": 64, "Essential": false,
                  "HealthCheck": {"Command": ["CMD-SHELL", "true"]}},
                {
                  "Name": "app",
                  "Image": "app:v1",
                  "Cpu": 128,
                  "Memory": 256,
                  "MemoryReservation": 128,
                  "PortMappings": [{"ContainerPort": 80, "Name": "http", "AppProtocol": "http2"}],
                  "Environment": [{"Name": "MODE", "Value": "prod"}],
                  "EnvironmentFiles": [{"Type": "s3", "Value": "arn:aws:s3:::settings/app.env"}],
                  "Secrets": [{"Name": "DB", "ValueFrom": "arn:aws:ssm:us-east-1:000000000000:parameter/db"}],
                  "MountPoints": [{"SourceVolume": "data", "ContainerPath": "/data", "ReadOnly": true}],
                  "VolumesFrom": [{"SourceContainer": "init", "ReadOnly": true}],
                  "DependsOn": [{"ContainerName": "init", "Condition": "SUCCESS"},
                                {"ContainerName": "proxy", "Condition": "HEALTHY"}],
                  "StartTimeout": 120,
                  "StopTimeout": "90",
                  "RestartPolicy": {"Enabled": "true", "IgnoredExitCodes": [0, "143"], "RestartAttemptPeriod": 60},
                  "EntryPoint": ["/entry"],
                  "Command": ["serve"],
                  "User": "1000",
                  "WorkingDirectory": "/srv",
                  "Hostname": "app",
                  "Privileged": false,
                  "ReadonlyRootFilesystem": true,
                  "Interactive": true,
                  "PseudoTerminal": true,
                  "DnsServers": ["10.0.0.2"],
                  "DnsSearchDomains": ["internal"],
                  "DockerSecurityOptions": ["no-new-privileges"],
                  "DockerLabels": {"Team.Name": "search"},
                  "RepositoryCredentials": {"CredentialsParameter": "arn:aws:secretsmanager:us-east-1:000000000000:secret:r"},
                  "Ulimits": [{"Name": "nofile", "SoftLimit": 1024, "HardLimit": 4096}],
                  "SystemControls": [{"Namespace": "net.core.somaxconn", "Value": "1024"}],
                  "ResourceRequirements": [{"Type": "GPU", "Value": "1"}],
                  "VersionConsistency": "disabled",
                  "LogConfiguration": {"LogDriver": "json-file", "Options": {"Max-Size": "10m"}}
                }
              ]
            }}}}
            """.formatted(name));
        assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(name).status());
        ecs("RegisterTaskDefinition", """
            {
              "family": "%s-api",
              "networkMode": "host",
              "executionRoleArn": "arn:aws:iam::000000000000:role/execution",
              "pidMode": "task",
              "ipcMode": "task",
              "enableFaultInjection": true,
              "placementConstraints": [{"type": "memberOf", "expression": "attribute:ecs.os-type == linux"}],
              "proxyConfiguration": {"type": "APPMESH", "containerName": "proxy",
                "properties": [{"name": "ProxyIngressPort", "value": "15000"}]},
              "tags": [{"key": "team", "value": "search"}],
              "volumes": [{"name": "data"}],
              "containerDefinitions": [
                {"name": "init", "image": "app:v1", "memory": 64, "essential": false},
                {"name": "proxy", "image": "app:v1", "memory": 64, "essential": false,
                  "healthCheck": {"command": ["CMD-SHELL", "true"]}},
                {
                  "name": "app",
                  "image": "app:v1",
                  "cpu": 128,
                  "memory": 256,
                  "memoryReservation": 128,
                  "portMappings": [{"containerPort": 80, "name": "http", "appProtocol": "http2"}],
                  "environment": [{"name": "MODE", "value": "prod"}],
                  "environmentFiles": [{"type": "s3", "value": "arn:aws:s3:::settings/app.env"}],
                  "secrets": [{"name": "DB", "valueFrom": "arn:aws:ssm:us-east-1:000000000000:parameter/db"}],
                  "mountPoints": [{"sourceVolume": "data", "containerPath": "/data", "readOnly": true}],
                  "volumesFrom": [{"sourceContainer": "init", "readOnly": true}],
                  "dependsOn": [{"containerName": "init", "condition": "SUCCESS"},
                                {"containerName": "proxy", "condition": "HEALTHY"}],
                  "startTimeout": 120,
                  "stopTimeout": 90,
                  "restartPolicy": {"enabled": true, "ignoredExitCodes": [0, 143], "restartAttemptPeriod": 60},
                  "entryPoint": ["/entry"],
                  "command": ["serve"],
                  "user": "1000",
                  "workingDirectory": "/srv",
                  "hostname": "app",
                  "privileged": false,
                  "readonlyRootFilesystem": true,
                  "interactive": true,
                  "pseudoTerminal": true,
                  "dnsServers": ["10.0.0.2"],
                  "dnsSearchDomains": ["internal"],
                  "dockerSecurityOptions": ["no-new-privileges"],
                  "dockerLabels": {"Team.Name": "search"},
                  "repositoryCredentials": {"credentialsParameter": "arn:aws:secretsmanager:us-east-1:000000000000:secret:r"},
                  "ulimits": [{"name": "nofile", "softLimit": 1024, "hardLimit": 4096}],
                  "systemControls": [{"namespace": "net.core.somaxconn", "value": "1024"}],
                  "resourceRequirements": [{"type": "GPU", "value": "1"}],
                  "versionConsistency": "disabled",
                  "logConfiguration": {"logDriver": "json-file", "options": {"Max-Size": "10m"}}
                }
              ]
            }
            """.formatted(name));

        assertEquals(describeDefinition(name + "-api"), describeDefinition(name + "-stack"));
        describeTaskDefinition(name + "-stack")
            .body("taskDefinition.containerDefinitions[2].dependsOn[1].condition", equalTo("HEALTHY"))
            .body("taskDefinition.containerDefinitions[2].stopTimeout", equalTo(90))
            .body("taskDefinition.containerDefinitions[2].restartPolicy.ignoredExitCodes", equalTo(List.of(0, 143)))
            .body("tags.findAll { !it.key.startsWith('aws:') }.value", equalTo(List.of("search")));
    }

    @Test
    void createStack_containerThatDependsOnAnUnknownOne_failsAsRegisterTaskDefinitionDoes() {
        String name = stackName();
        submitTemplate("CreateStack", name, """
            {"Resources": {"TaskDef": {"Type": "AWS::ECS::TaskDefinition", "Properties": {
              "ContainerDefinitions": [{"Name": "app", "Image": "app:v1", "Memory": 64,
                "DependsOn": [{"ContainerName": "missing", "Condition": "START"}]}]
            }}}}
            """);

        assertEquals("ROLLBACK_COMPLETE", CfnStackWaits.awaitTerminal(name).status());
        assertThat(CfnStackWaits.failedResourceReason(name), containsString("missing"));
    }

    /** What DescribeTaskDefinition reports for {@code family}, without what names the revision and says when it was registered. */
    private static Map<String, Object> describeDefinition(String family) {
        ExtractableResponse<Response> answer = describeTaskDefinition(family).extract();
        Map<String, Object> definition = new HashMap<>(answer.<Map<String, Object>>path("taskDefinition"));
        definition.keySet().removeAll(Set.of("family", "taskDefinitionArn", "registeredAt"));
        definition.put("tags", answer.path("tags.findAll { !it.key.startsWith('aws:') }"));
        return definition;
    }

    private static ValidatableResponse describeTaskDefinition(String family) {
        return ecs("DescribeTaskDefinition", "{\"taskDefinition\": \"" + family + "\", \"include\": [\"TAGS\"]}");
    }

    @Test
    void updateStack_ecsService_appliesAChangedSettingAndKeepsTheOthers() {
        String name = stackName();
        submit("CreateStack", name, null);
        assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(name).status());

        submit("UpdateStack", name, "200");
        assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(name).status());

        describeService(name)
            .body("services[0].deploymentConfiguration.maximumPercent", equalTo(200))
            .body("services[0].capacityProviderStrategy[0].weight", equalTo(2))
            .body("services[0].serviceRegistries[0].registryArn", containsString(":servicediscovery:us-east-1:"));
    }

    @Test
    void updateStack_droppedServiceRegistries_keepTheStoredRegistries() {
        String name = stackName();
        createServiceStack(name, REGISTRIES_SETTING, STRATEGY_SETTING, DEPLOYMENT_SETTING);
        describeService(name).body("services[0].serviceRegistries[0].registryArn", containsString(":servicediscovery:"));

        updateServiceStack(name, 1, STRATEGY_SETTING, DEPLOYMENT_SETTING);

        describeService(name)
            .body("services[0].serviceRegistries[0].registryArn", containsString(":servicediscovery:"))
            .body("services[0].capacityProviderStrategy[0].weight", equalTo(2))
            .body("services[0].deploymentConfiguration.maximumPercent", equalTo(150));
    }

    @Test
    void updateStack_droppedCapacityProviderStrategy_keepTheStoredStrategy() {
        String name = stackName();
        createServiceStack(name, REGISTRIES_SETTING, STRATEGY_SETTING, DEPLOYMENT_SETTING);

        updateServiceStack(name, 1, REGISTRIES_SETTING, DEPLOYMENT_SETTING);

        describeService(name)
            .body("services[0].capacityProviderStrategy[0].capacityProvider", equalTo("FARGATE"))
            .body("services[0].capacityProviderStrategy[0].weight", equalTo(2))
            .body("services[0].serviceRegistries[0].registryArn", containsString(":servicediscovery:"))
            .body("services[0].deploymentConfiguration.maximumPercent", equalTo(150));
    }

    @Test
    void createStack_executeCommandAndPropagatedTags_reachTheService() {
        String name = stackName();
        createServiceStack(name, "\"EnableExecuteCommand\": true", "\"PropagateTags\": \"SERVICE\"");

        describeService(name)
            .body("services[0].enableExecuteCommand", equalTo(true))
            .body("services[0].propagateTags", equalTo("SERVICE"));
    }

    @Test
    void updateStack_droppedExecuteCommandAndPropagateTags_keepTheStoredValues() {
        String name = stackName();
        createServiceStack(name, "\"EnableExecuteCommand\": true", "\"PropagateTags\": \"TASK_DEFINITION\"");

        updateServiceStack(name, 1);

        describeService(name)
            .body("services[0].enableExecuteCommand", equalTo(true))
            .body("services[0].propagateTags", equalTo("TASK_DEFINITION"));
    }

    @Test
    void createStack_healthCheckGracePeriodAndPlatformVersion_reachTheService() {
        String name = stackName();
        createServiceStack(name, "\"HealthCheckGracePeriodSeconds\": 60", "\"PlatformVersion\": \"LATEST\"");

        describeService(name)
            .body("services[0].healthCheckGracePeriodSeconds", equalTo(60))
            .body("services[0].platformVersion", equalTo("LATEST"));
    }

    @Test
    void updateStack_healthCheckGracePeriodChanged_appliesTheNewValue() {
        String name = stackName();
        createServiceStack(name, "\"HealthCheckGracePeriodSeconds\": 60");

        updateServiceStack(name, 1, "\"HealthCheckGracePeriodSeconds\": 90");

        describeService(name).body("services[0].healthCheckGracePeriodSeconds", equalTo(90));
    }

    @Test
    void updateStack_droppedHealthCheckGracePeriod_keepsItAndADroppedPlatformVersionIsLatestAgain() {
        String name = stackName();
        createServiceStack(name, "\"HealthCheckGracePeriodSeconds\": 60", "\"PlatformVersion\": \"1.4.0\"");

        updateServiceStack(name, 1);

        describeService(name)
            .body("services[0].healthCheckGracePeriodSeconds", equalTo(60))
            .body("services[0].platformVersion", equalTo("LATEST"));
    }

    @Test
    void updateStack_droppedDeploymentConfiguration_isReadBackAsNeverSet() {
        String name = stackName();
        createServiceStack(name, REGISTRIES_SETTING, STRATEGY_SETTING, DEPLOYMENT_SETTING);

        updateServiceStack(name, 1, REGISTRIES_SETTING, STRATEGY_SETTING);

        describeService(name)
            .body("services[0]", not(hasKey("deploymentConfiguration")))
            .body("services[0].capacityProviderStrategy[0].weight", equalTo(2))
            .body("services[0].serviceRegistries[0].registryArn", containsString(":servicediscovery:"));
    }

    @Test
    void updateStack_deploymentConfigurationChosenAsNoValue_isReadBackAsNeverSet() {
        String name = stackName();
        createServiceStack(name, DEPLOYMENT_SETTING);

        updateServiceStack(name, 1, NO_VALUE_DEPLOYMENT_SETTING);

        describeService(name).body("services[0]", not(hasKey("deploymentConfiguration")));
    }

    @Test
    void updateStack_serviceRegistriesChosenAsNoValue_keepTheStoredRegistries() {
        String name = stackName();
        createServiceStack(name, REGISTRIES_SETTING);

        updateServiceStack(name, 1, NO_VALUE_REGISTRIES_SETTING);

        describeService(name).body("services[0].serviceRegistries[0].registryArn", containsString(":servicediscovery:"));
    }

    @Test
    void updateStack_capacityProviderStrategyChosenAsNoValue_keepTheStoredStrategy() {
        String name = stackName();
        createServiceStack(name, STRATEGY_SETTING);

        updateServiceStack(name, 1, NO_VALUE_STRATEGY_SETTING);

        describeService(name)
            .body("services[0].capacityProviderStrategy[0].capacityProvider", equalTo("FARGATE"))
            .body("services[0].capacityProviderStrategy[0].weight", equalTo(2));
    }

    @Test
    void updateStack_strategyDeclaredDirectlyAsNoValue_keepsTheStoredStrategy() {
        String name = stackName();
        createServiceStack(name, STRATEGY_SETTING);

        updateServiceStack(name, 1, "\"CapacityProviderStrategy\": {\"Ref\": \"AWS::NoValue\"}");

        describeService(name).body("services[0].capacityProviderStrategy[0].weight", equalTo(2));
    }

    @Test
    void updateStack_emptyStrategyAndEmptyRegistries_clearBoth() {
        String name = stackName();
        createServiceStack(name, REGISTRIES_SETTING, STRATEGY_SETTING);

        updateServiceStack(name, 1, "\"ServiceRegistries\": []", "\"CapacityProviderStrategy\": []");

        describeService(name)
            .body("services[0].serviceRegistries", nullValue())
            .body("services[0].capacityProviderStrategy", nullValue())
            .body("services[0].launchType", equalTo("FARGATE"));
    }

    @Test
    void updateStack_emptyDeploymentConfiguration_isStoredAsGivenAndClearedWhenDroppedLater() {
        String name = stackName();
        createServiceStack(name, DEPLOYMENT_SETTING);

        updateServiceStack(name, 1, "\"DeploymentConfiguration\": {}");
        describeService(name).body("services[0].deploymentConfiguration", equalTo(Map.of()));

        updateServiceStack(name, 1);
        describeService(name).body("services[0]", not(hasKey("deploymentConfiguration")));
    }

    @Test
    void updateStack_omittedDeploymentCircuitBreaker_removesItFromTheDeclaredConfiguration() {
        String name = stackName();
        createServiceStack(name, "\"DeploymentConfiguration\": {\"MaximumPercent\": 150,"
                + " \"MinimumHealthyPercent\": 0, \"DeploymentCircuitBreaker\": "
                + "{\"Enable\": true, \"Rollback\": true}}");

        updateServiceStack(name, 1, DEPLOYMENT_SETTING);

        describeService(name)
            .body("services[0].deploymentConfiguration.maximumPercent", equalTo(150))
            .body("services[0].deploymentConfiguration", not(hasKey("deploymentCircuitBreaker")));
    }

    @Test
    void createStack_taskSettings_reachTheServiceAndItsTasks() {
        String name = stackName();
        createServiceStack(name, TASK_SETTINGS, TEAM_AND_ENV_TAGS);

        describeService(name)
            .body("services[0].enableExecuteCommand", equalTo(true))
            .body("services[0].enableECSManagedTags", equalTo(true))
            .body("services[0].propagateTags", equalTo("SERVICE"))
            .body("services[0].healthCheckGracePeriodSeconds", equalTo(30));
        String task = ecs("ListTasks", "{\"cluster\": \"%1$s\", \"serviceName\": \"%1$s-svc\"}".formatted(name))
            .extract().path("taskArns[0]");
        ecs("DescribeTasks", """
                {"cluster": "%s", "tasks": ["%s"], "include": ["TAGS"]}
                """.formatted(name, task))
            .body("tasks[0].enableExecuteCommand", equalTo(true))
            .body("tasks[0].tags", containsInAnyOrder(tag("team", "core"), tag("env", "dev"),
                    tag("aws:ecs:clusterName", name), tag("aws:ecs:serviceName", name + "-svc")));
    }

    @Test
    void updateStack_serviceTags_changeInPlaceKeepingTheOnesAddedOutside() {
        String name = stackName();
        createServiceStack(name, TEAM_AND_ENV_TAGS);
        String arn = describeService(name).extract().path("services[0].serviceArn");
        ecs("TagResource", """
                {"resourceArn": "%s", "tags": [{"key": "owner", "value": "ops"}]}
                """.formatted(arn));

        updateServiceStack(name, 1, TEAM_TAG);
        tagsOf(arn).body("tags", containsInAnyOrder(tag("team", "platform"), tag("owner", "ops")));

        updateServiceStack(name, 1);
        tagsOf(arn).body("tags", contains(tag("owner", "ops")));
    }

    @Test
    void updateStack_taskDefinitionTags_changeInPlaceAndAnyOtherChangeRegistersATaggedRevision() {
        String name = stackName();
        submitTaskDefinition("CreateStack", name, "256", TEAM_AND_ENV_TAGS, "", "CREATE_COMPLETE");
        String first = taskDefinitionArn(name);
        tagsOf(first).body(OWN_TAGS, containsInAnyOrder(tag("team", "core"), tag("env", "dev")));
        ecs("TagResource", """
                {"resourceArn": "%s", "tags": [{"key": "owner", "value": "ops"}]}
                """.formatted(first));

        submitTaskDefinition("UpdateStack", name, "256", TEAM_TAG, "", "UPDATE_COMPLETE");
        assertEquals(first, taskDefinitionArn(name));
        tagsOf(first).body(OWN_TAGS, containsInAnyOrder(tag("team", "platform"), tag("owner", "ops")));

        submitTaskDefinition("UpdateStack", name, "512", TEAM_TAG, "", "UPDATE_COMPLETE");
        String second = taskDefinitionArn(name);
        assertEquals(first.replaceAll(":1$", ":2"), second);
        tagsOf(second).body(OWN_TAGS, contains(tag("team", "platform")));
    }

    @Test
    void updateStack_thatFailsLater_putsTheTaskDefinitionTagsBack() {
        String name = stackName();
        submitTaskDefinition("CreateStack", name, "256", TEAM_AND_ENV_TAGS, "", "CREATE_COMPLETE");

        submitTaskDefinition("UpdateStack", name, "256", TEAM_TAG, CfnStackWaits.failingResourceAfter("TaskDef"),
                "UPDATE_ROLLBACK_COMPLETE");

        tagsOf(taskDefinitionArn(name))
            .body(OWN_TAGS, containsInAnyOrder(tag("team", "core"), tag("env", "dev")));
    }

    @Test
    void updateStack_clusterTags_changeInPlaceKeepingTheOnesAddedOutside() {
        String name = stackName();
        submitCluster("CreateStack", name, TEAM_AND_ENV_TAGS, "", "CREATE_COMPLETE");
        String arn = clusterArn(name);
        tagsOf(arn).body(OWN_TAGS, containsInAnyOrder(tag("team", "core"), tag("env", "dev")));
        ecs("TagResource", """
                {"resourceArn": "%s", "tags": [{"key": "owner", "value": "ops"}]}
                """.formatted(arn));

        submitCluster("UpdateStack", name, TEAM_TAG, "", "UPDATE_COMPLETE");
        tagsOf(arn).body(OWN_TAGS, containsInAnyOrder(tag("team", "platform"), tag("owner", "ops")));
    }

    @Test
    void updateStack_thatFailsLater_putsTheClusterTagsBack() {
        String name = stackName();
        submitCluster("CreateStack", name, TEAM_AND_ENV_TAGS, "", "CREATE_COMPLETE");

        submitCluster("UpdateStack", name, TEAM_TAG, CfnStackWaits.failingResourceAfter("Cluster"),
                "UPDATE_ROLLBACK_COMPLETE");

        tagsOf(clusterArn(name)).body(OWN_TAGS, containsInAnyOrder(tag("team", "core"), tag("env", "dev")));
    }

    private static void submitCluster(String action, String stackName, String tags, String later, String status) {
        submitTemplate(action, stackName, """
                {"Resources": {"Cluster": {"Type": "AWS::ECS::Cluster", "Properties": {
                  "ClusterName": "%1$s", %2$s}}%3$s}}
                """.formatted(stackName, tags, later));
        assertEquals(status, CfnStackWaits.awaitTerminal(stackName).status());
    }

    private static String clusterArn(String name) {
        return ecs("DescribeClusters", "{\"clusters\": [\"%s\"]}".formatted(name))
                .extract().path("clusters[0].clusterArn");
    }

    private static void submitTaskDefinition(String action, String stackName, String cpu, String tags, String later,
                                             String status) {
        submitTemplate(action, stackName, """
                {"Resources": {"TaskDef": {"Type": "AWS::ECS::TaskDefinition", "Properties": {
                  "Family": "%s-td", "Cpu": "%s", "Memory": "1024", %s,
                  "ContainerDefinitions": [{"Name": "app", "Image": "app:v1"}]
                }}%s}}
                """.formatted(stackName, cpu, tags, later));
        assertEquals(status, CfnStackWaits.awaitTerminal(stackName).status());
    }

    private static String taskDefinitionArn(String stackName) {
        return CfnRequests.physicalIdUnauthenticated(stackName, "TaskDef");
    }

    private static ValidatableResponse tagsOf(String arn) {
        return ecs("ListTagsForResource", "{\"resourceArn\": \"%s\"}".formatted(arn));
    }

    private static Map<String, String> tag(String key, String value) {
        return Map.of("key", key, "value", value);
    }

    @Test
    void updateStack_taskSettings_areChangedInPlaceAndKeptWhenDropped() {
        String name = stackName();
        createServiceStack(name, TASK_SETTINGS);

        updateServiceStack(name, 1, "\"EnableExecuteCommand\": false, \"PropagateTags\": \"TASK_DEFINITION\"");

        describeService(name)
            .body("services[0].enableExecuteCommand", equalTo(false))
            .body("services[0].enableECSManagedTags", equalTo(true))
            .body("services[0].propagateTags", equalTo("TASK_DEFINITION"))
            .body("services[0].healthCheckGracePeriodSeconds", equalTo(30));
    }

    @Test
    void updateStack_settingsSetThroughTheApi_surviveAnUpdateThatStillDoesNotDeclareThem() {
        String name = stackName();
        createServiceStack(name);
        ecs("UpdateService", """
                {"cluster": "%1$s", "service": "%1$s-svc",
                 "deploymentConfiguration": {"maximumPercent": 111},
                 "capacityProviderStrategy": [{"capacityProvider": "FARGATE_SPOT", "weight": 1}],
                 "serviceRegistries": [{"registryArn": "%2$s"}]}
                """.formatted(name, OUTSIDE_REGISTRY_ARN));

        updateServiceStack(name, 2);

        describeService(name)
            .body("services[0].desiredCount", equalTo(2))
            .body("services[0].deploymentConfiguration.maximumPercent", equalTo(111))
            .body("services[0].capacityProviderStrategy[0].capacityProvider", equalTo("FARGATE_SPOT"))
            .body("services[0].serviceRegistries[0].registryArn", equalTo(OUTSIDE_REGISTRY_ARN));
    }

    @Test
    void updateStack_droppingOneSetting_leavesASettingSetThroughTheApiAlone() {
        String name = stackName();
        createServiceStack(name, DEPLOYMENT_SETTING);
        ecs("UpdateService", """
                {"cluster": "%1$s", "service": "%1$s-svc",
                 "capacityProviderStrategy": [{"capacityProvider": "FARGATE_SPOT", "weight": 1}]}
                """.formatted(name));

        updateServiceStack(name, 1);

        describeService(name)
            .body("services[0]", not(hasKey("deploymentConfiguration")))
            .body("services[0].capacityProviderStrategy[0].capacityProvider", equalTo("FARGATE_SPOT"));
    }

    private static final String MONITORING_SETTING = "\"Monitoring\": {\"MetricConfigurations\": "
            + "[{\"MetricNames\": [\"CPUUtilization\", \"MemoryUtilization\"], \"ResolutionSeconds\": \"20\"}]}";
    private static final String VOLUMES_SETTING = "\"VolumeConfigurations\": [{\"Name\": \"data\", "
            + "\"ManagedEBSVolume\": {\"RoleArn\": \"arn:aws:iam::000000000000:role/ecs-infrastructure\", "
            + "\"SizeInGiB\": \"10\", \"VolumeType\": \"gp3\", \"Encrypted\": \"true\"}}]";
    private static final String LATTICE_SETTING = "\"VpcLatticeConfigurations\": [{\"PortName\": \"http\", "
            + "\"RoleArn\": \"arn:aws:iam::000000000000:role/ecs-infrastructure\", "
            + "\"TargetGroupArn\": \"arn:aws:vpc-lattice:us-east-1:000000000000:targetgroup/tg-0123456789abcdef0\"}]";
    private static final String GATEWAY_SETTING = "\"GatewayConnectors\": [{\"PortName\": \"http\", "
            + "\"Filters\": {\"AccessTypes\": [\"PUBLIC\"]}, "
            + "\"HealthCheck\": {\"HealthCheckPath\": \"/\", \"HealthCheckPort\": \"8080\"}}]";

    @Test
    void createStack_monitoringVolumesLatticeAndGatewayConnectors_reachTheServiceTyped() {
        String name = stackName();
        createServiceStack(name, MONITORING_SETTING, VOLUMES_SETTING, LATTICE_SETTING, GATEWAY_SETTING);

        describeService(name)
            .body("services[0].monitoring.metricConfigurations[0].metricNames",
                    equalTo(List.of("CPUUtilization", "MemoryUtilization")))
            .body("services[0].monitoring.metricConfigurations[0].resolutionSeconds", equalTo(20))
            .body("services[0].volumeConfigurations[0].name", equalTo("data"))
            .body("services[0].volumeConfigurations[0].managedEBSVolume.sizeInGiB", equalTo(10))
            .body("services[0].volumeConfigurations[0].managedEBSVolume.encrypted", equalTo(true))
            .body("services[0].volumeConfigurations[0].managedEBSVolume.volumeType", equalTo("gp3"))
            .body("services[0].vpcLatticeConfigurations[0].portName", equalTo("http"))
            .body("services[0].vpcLatticeConfigurations[0].targetGroupArn", containsString(":targetgroup/"))
            .body("services[0].gatewayConnectors[0].filters.accessTypes", equalTo(List.of("PUBLIC")))
            .body("services[0].gatewayConnectors[0].healthCheck.healthCheckPort", equalTo(8080));
    }

    @Test
    void updateStack_volumesAndMonitoring_areChangedClearedByAnEmptyListAndKeptWhenDropped() {
        String name = stackName();
        createServiceStack(name, MONITORING_SETTING, VOLUMES_SETTING, GATEWAY_SETTING);

        updateServiceStack(name, 1, MONITORING_SETTING, "\"VolumeConfigurations\": []", GATEWAY_SETTING);
        describeService(name)
            .body("services[0].volumeConfigurations", equalTo(List.of()))
            .body("services[0].monitoring.metricConfigurations[0].resolutionSeconds", equalTo(20));

        updateServiceStack(name, 1, VOLUMES_SETTING);
        describeService(name)
            .body("services[0].volumeConfigurations[0].managedEBSVolume.sizeInGiB", equalTo(10))
            .body("services[0].monitoring.metricConfigurations[0].resolutionSeconds", equalTo(20))
            .body("services[0].gatewayConnectors[0].portName", equalTo("http"));
    }

    @Test
    void updateStack_forceNewDeployment_startsADeploymentOnlyWhenEnabled() {
        String name = stackName();
        createServiceStack(name, MONITORING_SETTING);
        String first = primaryDeploymentId(name);

        updateServiceStack(name, 1, MONITORING_SETTING, "\"ForceNewDeployment\": "
                + "{\"EnableForceNewDeployment\": false, \"ForceNewDeploymentNonce\": \"one\"}");
        assertEquals(first, primaryDeploymentId(name));

        updateServiceStack(name, 1, MONITORING_SETTING, "\"ForceNewDeployment\": "
                + "{\"EnableForceNewDeployment\": true, \"ForceNewDeploymentNonce\": \"two\"}");
        assertNotEquals(first, primaryDeploymentId(name));
    }

    private static String primaryDeploymentId(String name) {
        return describeService(name).extract().path("services[0].deployments.find { it.status == 'PRIMARY' }.id");
    }

    /**
     * One row per case of the AWS::ECS::Service DesiredCount contract: a new service without it gets 1, and an
     * update that leaves it out omits it from UpdateService, so the stored count stays. Columns: the declaration
     * at create (null: none), the count set through the ECS API after create (null: none), the declaration at
     * update (null: none), the count DescribeServices reports at the end.
     */
    private static Stream<Arguments> desiredCountCases() {
        String noValue = "{\"Fn::If\": [\"Never\", 3, {\"Ref\": \"AWS::NoValue\"}]}";
        return Stream.of(
            Arguments.of("createWithoutIt", null, null, null, 1),
            Arguments.of("updateDropsIt", "3", null, null, 3),
            Arguments.of("neverDeclaredButSetThroughTheApi", null, 4, null, 4),
            Arguments.of("updateChoosesNoValue", "3", null, noValue, 3),
            Arguments.of("updateDeclaresZero", "3", null, "0", 0));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("desiredCountCases")
    void updateStack_desiredCount_followsTheContract(String row, String atCreate, Integer setThroughTheApi,
                                                     String atUpdate, int expected) {
        String name = stackName();
        submitTemplate("CreateStack", name, withDesiredCount(name, atCreate, REGISTRIES_SETTING));
        assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(name).status());
        if (atCreate == null && setThroughTheApi == null) {
            describeService(name).body("services[0].desiredCount", equalTo(expected));
            return;
        }
        if (setThroughTheApi != null) {
            ecs("UpdateService", "{\"cluster\": \"%1$s\", \"service\": \"%1$s-svc\", \"desiredCount\": %2$d}"
                    .formatted(name, setThroughTheApi));
        }

        submitTemplate("UpdateStack", name, withDesiredCount(name, atUpdate, STRATEGY_SETTING));
        assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(name).status());

        describeService(name).body("services[0].desiredCount", equalTo(expected));
    }

    /** SERVICE_TEMPLATE with DesiredCount set to {@code value} (a JSON value), or without the property when null. */
    private static String withDesiredCount(String stackName, String value, String setting) {
        return serviceTemplate(stackName, 0, setting)
            .replace("\"DesiredCount\": 0,", value == null ? "" : "\"DesiredCount\": " + value + ",");
    }

    private void createServiceStack(String name, String... settings) {
        submitService("CreateStack", name, 1, settings);
        assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(name).status());
    }

    private void updateServiceStack(String name, int desiredCount, String... settings) {
        submitService("UpdateStack", name, desiredCount, settings);
        assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(name).status());
    }

    /** Submits SERVICE_TEMPLATE whose service declares exactly {@code settings} besides its fixed properties. */
    private static void submitService(String action, String stackName, int desiredCount, String... settings) {
        submitTemplate(action, stackName, serviceTemplate(stackName, desiredCount, settings));
    }

    private static String serviceTemplate(String stackName, int desiredCount, String... settings) {
        String declared = List.of(settings).stream().map(setting -> ", " + setting).collect(Collectors.joining());
        if (List.of(settings).stream().noneMatch(setting -> setting.contains("\"CapacityProviderStrategy\""))) {
            declared += ", \"LaunchType\": \"FARGATE\"";
        }
        return SERVICE_TEMPLATE.formatted(stackName, Ec2Service.defaultSubnetId("us-east-1", "a", "000000000000"), desiredCount, declared);
    }

    private static void submitTemplate(String action, String stackName, String template) {
        cfn(action, stackName)
            .formParam("TemplateBody", template)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    void createStack_healthCheckWithoutACommand_failsAsRegisterTaskDefinitionDoes() {
        String name = stackName();
        cfn("CreateStack", name)
            .formParam("TemplateBody", """
                {"Resources": {"TaskDef": {"Type": "AWS::ECS::TaskDefinition", "Properties": {
                  "ContainerDefinitions": [{"Name": "app", "Image": "app:v1", "HealthCheck": {"Interval": 30}}]
                }}}}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        assertEquals("ROLLBACK_COMPLETE", CfnStackWaits.awaitTerminal(name).status());
        assertEquals("HealthCheck command is required.", CfnStackWaits.failedResourceReason(name));
    }

    private String stackName() {
        String name = "cfn-ecs-settings-" + Long.toString(System.nanoTime(), 36);
        cleanup.register(() -> CfnStackWaits.deleteStack(name));
        return name;
    }

    /** Submits the template for {@code stackName}, with {@code maxPercent} as its MaxPercent when not null. */
    private static void submit(String action, String stackName, String maxPercent) {
        RequestSpecification request = cfn(action, stackName)
            .formParam("TemplateBody", TEMPLATE.formatted(stackName, Ec2Service.defaultSubnetId("us-east-1", "a", "000000000000")));
        if (maxPercent != null) {
            request.formParam("Parameters.member.1.ParameterKey", "MaxPercent")
                .formParam("Parameters.member.1.ParameterValue", maxPercent);
        }
        request
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    private static ValidatableResponse describeService(String name) {
        return ecs("DescribeServices", "{\"cluster\": \"" + name + "\", \"services\": [\"" + name + "-svc\"]}");
    }

    private static ValidatableResponse ecs(String action, String body) {
        return RestAssuredJsonUtils.awsAction(ECS_TARGET, action, body)
        .then()
            .statusCode(200);
    }
}
