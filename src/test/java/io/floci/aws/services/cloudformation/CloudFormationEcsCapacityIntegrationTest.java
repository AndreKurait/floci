package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.StackTags;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ecs.EcsClient;
import software.amazon.awssdk.services.ecs.model.CapacityProvider;
import software.amazon.awssdk.services.ecs.model.CapacityProviderStatus;
import software.amazon.awssdk.services.ecs.model.CapacityProviderUpdateStatus;
import software.amazon.awssdk.services.ecs.model.DescribeCapacityProvidersResponse;
import software.amazon.awssdk.services.ecs.model.Tag;

import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.blankOrNullString;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;

/**
 * End-to-end check that CloudFormation provisions ECS capacity providers and
 * cluster associations (issue #1998) into EcsService, and unwinds both on stack
 * delete. Control-plane only.
 */
@QuarkusTest
class CloudFormationEcsCapacityIntegrationTest {

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/cloudformation/aws4_request";
    private static final String ECS_TARGET = "AmazonEC2ContainerServiceV20141113.";
    private static final String ECS_CT = "application/x-amz-json-1.1";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void capacityProviderAndAssociationsProvision() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-ecscap-" + suffix;
        String clusterName = "cap-cluster-" + suffix;
        String providerName = "cap-provider-" + suffix;

        createStack(stackName, template(clusterName, providerName));

        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackStatus>CREATE_COMPLETE</StackStatus>"));

        given()
            .header("X-Amz-Target", ECS_TARGET + "DescribeClusters")
            .contentType(ECS_CT)
            .body("{\"clusters\":[\"" + clusterName + "\"]}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString(providerName));

        // Tags declared on the capacity provider reach ECS instead of being replaced by an empty map.
        String providers = describeCapacityProviders(providerName);
        assertThat(providers, containsString(providerName));
        assertThat(providers, containsString("owner"));
        assertThat(providers, containsString("platform"));
        // The stack gives its own tags to a provider too, beside the template's: the create must not refuse them.
        assertThat(providers, containsString("aws:cloudformation:stack-name"));
    }

    @Test
    void stackUpdateReusesTheCapacityProviderItAlreadyCreated() {
        // UpdateStack re-executes every resource with the physical id it got at create time, and
        // createCapacityProvider rejects an existing name, so the whole update used to fail. The
        // aws-bench CDK scenarios redeploy iteratively, which is where this surfaces.
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-ecscap-upd-" + suffix;
        String clusterName = "cap-cluster-upd-" + suffix;
        String providerName = "cap-provider-upd-" + suffix;

        createStack(stackName, template(clusterName, providerName));

        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE", CFN_AUTH);
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "UpdateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template(clusterName, providerName)
                    .replace("\"TargetCapacity\": 80", "\"TargetCapacity\": 40")
                    .replace("{\"Key\": \"owner\", \"Value\": \"platform\"}",
                             "{\"Key\": \"owner\", \"Value\": \"infra\"}"))
        .when()
            .post("/")
        .then()
            .statusCode(200);

        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE", CFN_AUTH);
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackStatus>UPDATE_COMPLETE</StackStatus>"));

        // One provider still, carrying the updated tag value and the updated scaling target.
        String providers = describeCapacityProviders(providerName);
        assertThat(providers, containsString(providerName));
        assertThat(providers, containsString("infra"));
        assertThat(providers, not(containsString("platform")));
        assertThat(providers, containsString("\"targetCapacity\":40"));
    }

    @Test
    void stackUpdateRecreatesAnInactiveProviderAndStackDeleteToleratesItsRemoval() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String name = "cap-provider-recreate-" + suffix;
        String stack = "cfn-ecscap-recreate-" + suffix;
        String template = """
                {
                  "Resources": {
                    "Provider": {
                      "Type": "AWS::ECS::CapacityProvider",
                      "Properties": {
                        "Name": "%s",
                        "AutoScalingGroupProvider": {
                          "AutoScalingGroupArn": "arn:aws:autoscaling:us-east-1:000000000000:autoScalingGroup:x:autoScalingGroupName/asg-x"
                        },
                        "Tags": [{"Key": "owner", "Value": "before"}]
                      }
                    }
                  }
                }
                """.formatted(name);
        createStack(stack, template);
        try (EcsClient ecs = AwsTestClients.create(EcsClient.builder(), "test", Region.US_EAST_1)) {
            CapacityProvider deleting = ecs.deleteCapacityProvider(request -> request.capacityProvider(name))
                    .capacityProvider();
            assertThat(deleting.status(), equalTo(CapacityProviderStatus.DEPROVISIONING));
            assertThat(deleting.updateStatus(), equalTo(CapacityProviderUpdateStatus.DELETE_IN_PROGRESS));
            CfnRequests.cfn("UpdateStack", stack).header("Authorization", CFN_AUTH)
                    .formParam("TemplateBody", template.replace("before", "after"))
                    .when().post("/").then().statusCode(200);
            CfnStackWaits.awaitStatus(stack, "UPDATE_COMPLETE", CFN_AUTH);
            CapacityProvider recreated = ecs.describeCapacityProviders(
                    request -> request.capacityProviders(name).includeWithStrings("TAGS")).capacityProviders().getFirst();
            assertThat(recreated.statusAsString(), equalTo("ACTIVE"));
            assertThat(StackTags.others(recreated.tags(), Tag::key),
                    equalTo(List.of(Tag.builder().key("owner").value("after").build())));
            ecs.deleteCapacityProvider(request -> request.capacityProvider(name));
        } finally {
            CfnStackWaits.deleteStack(stack, CFN_AUTH);
        }
    }

    @Test
    void clusterNameAndManagedInstancesProviderAreStoredAndUpdatedInPlace() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-ecsmi-" + suffix;
        String clusterName = "mi-cluster-" + suffix;
        String providerName = "mi-provider-" + suffix;

        createStack(stackName, managedInstancesTemplate(clusterName, providerName, "CAPACITY_PROVIDER"));

        String created = describeCapacityProviders(providerName);
        assertThat(created, containsString("\"type\":\"MANAGED_INSTANCES\""));
        assertThat(created, containsString("\"cluster\":\"" + clusterName + "\""));
        assertThat(created, containsString("\"infrastructureRoleArn\":\"arn:aws:iam::000000000000:role/infra\""));
        assertThat(created, containsString("\"propagateTags\":\"CAPACITY_PROVIDER\""));
        assertThat(created, containsString("\"subnets\":[\"subnet-1\"]"));

        CfnRequests.cfn("UpdateStack", stackName).header("Authorization", CFN_AUTH)
                .formParam("TemplateBody", managedInstancesTemplate(clusterName, providerName, "NONE"))
                .when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE", CFN_AUTH);

        String updated = describeCapacityProviders(providerName);
        assertThat(updated, containsString("\"propagateTags\":\"NONE\""));
        assertThat(updated, not(containsString("CAPACITY_PROVIDER\"")));
        assertThat(updated, containsString("\"cluster\":\"" + clusterName + "\""));
    }

    @Test
    void changingTheClusterNameOfANamedProviderIsRefusedAndRolledBack() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-ecsmi-repl-" + suffix;
        String clusterName = "mi-cluster-repl-" + suffix;
        String otherCluster = "mi-other-repl-" + suffix;
        String providerName = "mi-provider-repl-" + suffix;
        String template = managedInstancesTemplate(clusterName, providerName, "NONE");

        createStack(stackName, template);
        CfnRequests.cfn("UpdateStack", stackName).header("Authorization", CFN_AUTH)
                .formParam("TemplateBody", template.replace(
                        "\"ClusterName\": \"" + clusterName + "\",", "\"ClusterName\": \"" + otherCluster + "\",")
                        .replace("\"Resources\": {", "\"Resources\": {\"Other\": {\"Type\": \"AWS::ECS::Cluster\","
                                + " \"Properties\": {\"ClusterName\": \"" + otherCluster + "\"}},"))
                .when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stackName, "UPDATE_ROLLBACK_COMPLETE", CFN_AUTH);

        assertThat(describeCapacityProviders(providerName),
                containsString("\"cluster\":\"" + clusterName + "\""));
        String events = CfnRequests.cfn("DescribeStackEvents", stackName).header("Authorization", CFN_AUTH)
                .when().post("/").then().statusCode(200).extract().asString();
        assertThat(events, containsString("CloudFormation cannot update a stack when a custom-named resource "
                + "requires replacing. Rename " + providerName + " and update the stack again."));
    }

    @Test
    void changingTheClusterNameOfAnUnnamedProviderReplacesItAndDeletesTheOldOne() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-ecsmi-new-" + suffix;
        String first = "mi-first-" + suffix;
        String second = "mi-second-" + suffix;

        CfnRequests.deploy("CreateStack", stackName, unnamedProviderTemplate(first, second, first, ""),
                CFN_AUTH, "CREATE_COMPLETE");
        String before = CfnRequests.physicalId(stackName, "Provider", CFN_AUTH);
        assertThat(describeCapacityProviders(before), containsString("\"cluster\":\"" + first + "\""));

        CfnRequests.deploy("UpdateStack", stackName, unnamedProviderTemplate(first, second, second, ""),
                CFN_AUTH, "UPDATE_COMPLETE");

        String after = CfnRequests.physicalId(stackName, "Provider", CFN_AUTH);
        assertThat(after, not(equalTo(before)));
        String replacement = describeCapacityProviders(after);
        assertThat(replacement, containsString("\"cluster\":\"" + second + "\""));
        assertThat(replacement, containsString("\"status\":\"ACTIVE\""));
        String old = describeCapacityProviders(before);
        assertThat(old, containsString("\"status\":\"INACTIVE\""));
    }

    @Test
    void aFailedUpdateThatReplacedAProviderDeletesTheNewOneAndKeepsTheOldOne() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-ecsmi-back-" + suffix;
        String first = "mi-first-back-" + suffix;
        String second = "mi-second-back-" + suffix;

        CfnRequests.deploy("CreateStack", stackName, unnamedProviderTemplate(first, second, first, ""),
                CFN_AUTH, "CREATE_COMPLETE");
        String before = CfnRequests.physicalId(stackName, "Provider", CFN_AUTH);

        CfnRequests.deploy("UpdateStack", stackName, unnamedProviderTemplate(first, second, second,
                CfnStackWaits.failingResourceAfter("Provider")), CFN_AUTH, "UPDATE_ROLLBACK_COMPLETE");

        assertThat(CfnRequests.physicalId(stackName, "Provider", CFN_AUTH), equalTo(before));
        String kept = describeCapacityProviders(before);
        assertThat(kept, containsString("\"cluster\":\"" + first + "\""));
        assertThat(kept, containsString("\"status\":\"ACTIVE\""));
        try (EcsClient ecs = AwsTestClients.create(EcsClient.builder(), "test", Region.US_EAST_1)) {
            List<String> active = ecs.describeCapacityProviders(request -> { }).capacityProviders().stream()
                    .filter(provider -> provider.name().startsWith(stackName + "-Provider-"))
                    .filter(provider -> "ACTIVE".equals(provider.statusAsString()))
                    .map(CapacityProvider::name)
                    .toList();
            assertThat(active, equalTo(List.of(before)));
        }
    }

    @Test
    void aReservedTagFailsTheStackAndCreatesNoProvider() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stack = "cfn-ecscap-tag-" + suffix;
        String name = "cap-provider-tag-" + suffix;
        String template = template("cap-cluster-tag-" + suffix, name)
                .replace("\"Key\": \"owner\"", "\"Key\": \"aws:owner\"");
        try (EcsClient ecs = AwsTestClients.create(EcsClient.builder(), "test", Region.US_EAST_1)) {
            CfnRequests.deploy("CreateStack", stack, template, CFN_AUTH, "ROLLBACK_COMPLETE");
            assertThat(CfnStackWaits.failedResourceReason(stack, CFN_AUTH),
                    containsString("Tag keys cannot start with aws:, which is reserved for AWS use."));
            assertThat(ecs.describeCapacityProviders(request -> request.capacityProviders(name)).capacityProviders(),
                    empty());
        } finally {
            CfnStackWaits.deleteStack(stack, CFN_AUTH);
        }
    }

    @Test
    void stackDeletionLeavesTheCapacityProviderInactive() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-ecscap-del-" + suffix;
        String clusterName = "cap-cluster-del-" + suffix;
        String providerName = "cap-provider-del-" + suffix;

        String stackArn = createStack(stackName, template(clusterName, providerName));
        try (EcsClient ecs = AwsTestClients.create(EcsClient.builder(), "test", Region.US_EAST_1)) {
            DescribeCapacityProvidersResponse before = ecs.describeCapacityProviders(
                    request -> request.capacityProviders(providerName));
            assertThat(before.failures(), empty());
            assertThat(before.capacityProviders(), hasSize(1));
            CapacityProvider provider = before.capacityProviders().getFirst();
            assertThat(provider.name(), equalTo(providerName));
            assertThat(provider.capacityProviderArn(), not(blankOrNullString()));

            CfnRequests.cfn("DeleteStack", stackName).header("Authorization", CFN_AUTH)
                    .when().post("/").then().statusCode(200);
            CfnStackWaits.awaitStatus(stackArn, "DELETE_COMPLETE", CFN_AUTH);

            DescribeCapacityProvidersResponse after = ecs.describeCapacityProviders(
                    request -> request.capacityProviders(providerName));
            assertThat(after.failures(), empty());
            assertThat(after.capacityProviders(), hasSize(1));
            CapacityProvider deleted = after.capacityProviders().getFirst();
            assertThat(deleted.capacityProviderArn(), equalTo(provider.capacityProviderArn()));
            assertThat(deleted.statusAsString(), equalTo("INACTIVE"));
            assertThat(deleted.updateStatusAsString(), equalTo("DELETE_COMPLETE"));
        }
    }

    private static String template(String clusterName, String providerName) {
        return """
                {
                  "Resources": {
                    "Cluster": {
                      "Type": "AWS::ECS::Cluster",
                      "Properties": {"ClusterName": "%s"}
                    },
                    "Provider": {
                      "Type": "AWS::ECS::CapacityProvider",
                      "Properties": {
                        "Name": "%s",
                        "AutoScalingGroupProvider": {
                          "AutoScalingGroupArn": "arn:aws:autoscaling:us-east-1:000000000000:autoScalingGroup:x:autoScalingGroupName/asg-x",
                          "ManagedTerminationProtection": "ENABLED",
                          "ManagedDraining": "ENABLED",
                          "ManagedScaling": {"Status": "ENABLED", "TargetCapacity": 80}
                        },
                        "Tags": [{"Key": "owner", "Value": "platform"}]
                      }
                    },
                    "Assoc": {
                      "Type": "AWS::ECS::ClusterCapacityProviderAssociations",
                      "Properties": {
                        "Cluster": {"Ref": "Cluster"},
                        "CapacityProviders": [{"Ref": "Provider"}, "FARGATE"],
                        "DefaultCapacityProviderStrategy": [
                          {"CapacityProvider": {"Ref": "Provider"}, "Weight": 1}
                        ]
                      }
                    }
                  }
                }
                """.formatted(clusterName, providerName);
    }

    /** A cluster, and a Managed Instances provider that belongs to it by name (a literal, so a test can change it). */
    private static String managedInstancesTemplate(String clusterName, String providerName, String propagateTags) {
        return """
                {
                  "Resources": {
                    "Cluster": {
                      "Type": "AWS::ECS::Cluster",
                      "Properties": {"ClusterName": "%s"}
                    },
                    "Provider": {
                      "Type": "AWS::ECS::CapacityProvider",
                      "DependsOn": "Cluster",
                      "Properties": {
                        "Name": "%s",
                        "ClusterName": "%s",
                        "ManagedInstancesProvider": {
                          "InfrastructureRoleArn": "arn:aws:iam::000000000000:role/infra",
                          "PropagateTags": "%s",
                          "InstanceLaunchTemplate": {
                            "Ec2InstanceProfileArn": "arn:aws:iam::000000000000:instance-profile/ecs",
                            "NetworkConfiguration": {"Subnets": ["subnet-1"]}
                          }
                        }
                      }
                    }
                  }
                }
                """.formatted(clusterName, providerName, clusterName, propagateTags);
    }

    /**
     * Two clusters and a Managed Instances provider without a Name that belongs to {@code providerCluster}, a
     * literal so a test can change it; {@code after} is appended to the resources.
     */
    private static String unnamedProviderTemplate(String first, String second, String providerCluster,
                                                  String after) {
        return """
                {
                  "Resources": {
                    "First": {"Type": "AWS::ECS::Cluster", "Properties": {"ClusterName": "%s"}},
                    "Second": {"Type": "AWS::ECS::Cluster", "Properties": {"ClusterName": "%s"}},
                    "Provider": {
                      "Type": "AWS::ECS::CapacityProvider",
                      "DependsOn": ["First", "Second"],
                      "Properties": {
                        "ClusterName": "%s",
                        "ManagedInstancesProvider": {
                          "InfrastructureRoleArn": "arn:aws:iam::000000000000:role/infra",
                          "PropagateTags": "NONE",
                          "InstanceLaunchTemplate": {
                            "Ec2InstanceProfileArn": "arn:aws:iam::000000000000:instance-profile/ecs",
                            "NetworkConfiguration": {"Subnets": ["subnet-1"]}
                          }
                        }
                      }
                    }%s
                  }
                }
                """.formatted(first, second, providerCluster, after);
    }

    private String createStack(String stackName, String template) {
        String xml = given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackId>"))
            .extract().asString();
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE", CFN_AUTH);
        return xml.substring(xml.indexOf("<StackId>") + "<StackId>".length(), xml.indexOf("</StackId>"));
    }

    /** Asks for TAGS explicitly: without the include, AWS leaves them out of the response. */
    private String describeCapacityProviders(String providerName) {
        return given()
            .header("X-Amz-Target", ECS_TARGET + "DescribeCapacityProviders")
            .contentType(ECS_CT)
            .body("{\"capacityProviders\":[\"" + providerName + "\"],\"include\":[\"TAGS\"]}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().asString();
    }
}
