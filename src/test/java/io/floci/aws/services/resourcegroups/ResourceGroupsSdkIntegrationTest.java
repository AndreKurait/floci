package io.floci.aws.services.resourcegroups;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.resourcegroups.ResourceGroupsClient;
import software.amazon.awssdk.services.resourcegroups.model.BadRequestException;
import software.amazon.awssdk.services.resourcegroups.model.GroupConfigurationItem;
import software.amazon.awssdk.services.resourcegroups.model.GroupConfigurationParameter;
import software.amazon.awssdk.services.resourcegroups.model.GroupFilter;
import software.amazon.awssdk.services.resourcegroups.model.ListGroupsResponse;
import software.amazon.awssdk.services.resourcegroups.model.QueryType;
import software.amazon.awssdk.services.resourcegroups.model.ResourceIdentifier;
import software.amazon.awssdk.services.resourcegroups.model.ResourceQuery;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
class ResourceGroupsSdkIntegrationTest {
    private static final String ACCOUNT = "128880000001";
    private static final String REGION = "eu-west-1";
    private static final String POOL = "AWS::EC2::CapacityReservationPool";

    @TestHTTPResource("/")
    URI endpoint;

    @Test
    void sdkListingPagesWithinAccountRegionAndFilterAndObservesDeletion() {
        String prefix = "sdk-list-" + UUID.randomUUID();
        GroupFilter filter = GroupFilter.builder().name("configuration-type").values(POOL).build();
        List<Runnable> cleanup = new ArrayList<>();
        try (ResourceGroupsClient owner = client(ACCOUNT, REGION);
             ResourceGroupsClient otherAccount = client("128880000002", REGION);
             ResourceGroupsClient otherRegion = client(ACCOUNT, "us-east-1")) {
            try {
                create(owner, prefix + "-a", cleanup);
                create(owner, prefix + "-b", cleanup);
                create(otherAccount, prefix + "-foreign-account", cleanup);
                create(otherRegion, prefix + "-foreign-region", cleanup);

                ListGroupsResponse first = owner.listGroups(r -> r.filters(filter).maxResults(1));
                assertEquals(List.of(prefix + "-a"),
                        first.groupIdentifiers().stream().map(group -> group.groupName()).toList());
                assertNotNull(first.nextToken());
                assertEquals("SDK list fixture", first.groupIdentifiers().getFirst().description());
                ListGroupsResponse second = owner.listGroups(
                        r -> r.filters(filter).maxResults(1).nextToken(first.nextToken()));
                assertEquals(List.of(prefix + "-b"),
                        second.groupIdentifiers().stream().map(group -> group.groupName()).toList());
                assertNull(second.nextToken());
                assertEquals(second.groupIdentifiers(), owner.listGroups(
                        r -> r.filters(filter).maxResults(1).nextToken(first.nextToken())).groupIdentifiers());
                assertThrows(BadRequestException.class,
                        () -> otherAccount.listGroups(r -> r.filters(filter).nextToken(first.nextToken())));
                assertThrows(BadRequestException.class,
                        () -> otherRegion.listGroups(r -> r.filters(filter).nextToken(first.nextToken())));
                assertThrows(BadRequestException.class,
                        () -> owner.listGroups(r -> r.nextToken(first.nextToken())));
                assertEquals(2, owner.listGroups().groupIdentifiers().size());
                assertTrue(owner.listGroups(r -> r.filters(GroupFilter.builder()
                        .name("resource-type").values("AWS::EC2::CapacityReservation").build()))
                        .groupIdentifiers().isEmpty());
                assertTrue(owner.listGroups(r -> r.filters(GroupFilter.builder()
                        .name("configuration-type").values("AWS::EC2::HostManagement").build()))
                        .groupIdentifiers().isEmpty());
                owner.deleteGroup(r -> r.group(prefix + "-a"));
                cleanup.removeFirst();
                assertEquals(List.of(prefix + "-b"), owner.listGroups().groupIdentifiers().stream()
                        .map(group -> group.groupName()).toList());
            } finally {
                cleanup.reversed().forEach(Runnable::run);
            }
        }
    }

    @Test
    void sdkChangesAGroupItsQueryItsTagsAndAPool() {
        String name = "sdk-change-" + UUID.randomUUID();
        String table = "orders-" + UUID.randomUUID();
        List<Runnable> cleanup = new ArrayList<>();
        try (ResourceGroupsClient client = client(ACCOUNT, REGION);
             CloudFormationClient stacks = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT,
                     Region.of(REGION))) {
            String template = """
                    {"Resources": {"Queue": {"Type": "AWS::SQS::Queue", "Properties": {"QueueName": "%1$s"}},
                      "Topic": {"Type": "AWS::SNS::Topic", "DependsOn": "Queue", "Properties": {"TopicName": "%1$s"}}}}
                    """.formatted(table);
            String stack = CfnStackWaits.createStack(stacks, table, template, "CREATE_COMPLETE").stackId();
            cleanup.add(() -> CfnStackWaits.deleteStack(stacks, table));
            String arn = client.createGroup(r -> r.name(name).resourceQuery(q -> q.type(QueryType.TAG_FILTERS_1_0)
                    .query("{\"TagFilters\":[{\"Key\":\"" + name + "\"}]}")).tags(Map.of("team", "web")))
                    .group().groupArn();
            cleanup.add(() -> client.deleteGroup(r -> r.group(name)));
            try {
                assertEquals("changed", client.updateGroup(r -> r.group(name).description("changed"))
                        .group().description());
                ResourceQuery query = ResourceQuery.builder().type(QueryType.CLOUDFORMATION_STACK_1_0)
                        .query("{\"ResourceTypeFilters\":[\"AWS::AllSupported\"],"
                                + "\"StackIdentifier\":\"" + stack + "\"}")
                        .build();
                assertEquals(query, client.updateGroupQuery(r -> r.group(arn).resourceQuery(query))
                        .groupQuery().resourceQuery());
                List<ResourceIdentifier> members = List.of(
                        identifier("arn:aws:sqs:" + REGION + ":" + ACCOUNT + ":" + table, "AWS::SQS::Queue"),
                        identifier("arn:aws:sns:" + REGION + ":" + ACCOUNT + ":" + table, "AWS::SNS::Topic"));
                assertEquals(members, client.listGroupResources(r -> r.group(name)).resourceIdentifiers());
                assertEquals(members, client.searchResources(r -> r.resourceQuery(query)).resourceIdentifiers());

                Map<String, String> stage = Map.of("stage", "a b/c");
                assertEquals(stage, client.tag(r -> r.arn(arn).tags(stage)).tags());
                assertEquals(Map.of("team", "web", "stage", "a b/c"), client.getTags(r -> r.arn(arn)).tags());
                assertEquals(List.of("team"), client.untag(r -> r.arn(arn).keys("team")).keys());
                assertEquals(stage, client.getTags(r -> r.arn(arn)).tags());

                create(client, name + "-pool", cleanup);
                List<GroupConfigurationItem> configuration = client.getGroupConfiguration(
                        r -> r.group(name + "-pool")).groupConfiguration().configuration();
                assertEquals(2, configuration.size());
                assertEquals(202, client.putGroupConfiguration(
                        r -> r.group(name + "-pool").configuration(configuration)).sdkHttpResponse().statusCode());
                assertEquals(1, client.ungroupResources(r -> r.group(name + "-pool").resourceArns(
                        "arn:aws:ec2:" + REGION + ":" + ACCOUNT + ":capacity-reservation/cr-00000000000000001"))
                        .failed().size());
            } finally {
                cleanup.reversed().forEach(Runnable::run);
            }
        }
    }

    private static ResourceIdentifier identifier(String arn, String type) {
        return ResourceIdentifier.builder().resourceArn(arn).resourceType(type).build();
    }

    @Test
    void queryPaginationRejectsMalformedValuesAndIgnoresUnknownBodyMembers() {
        String auth = "AWS4-HMAC-SHA256 Credential=" + ACCOUNT + "/20261102/"
                + REGION + "/resource-groups/aws4_request";
        for (String maximum : List.of("0", "51", "abc", "2147483648")) {
            given().header("Authorization", auth).contentType("application/json")
                    .queryParam("maxResults", maximum).body("{}").post("/groups-list").then().statusCode(400);
        }
        given().header("Authorization", auth).contentType("application/json")
                .body("{\"MaxResults\":0,\"NextToken\":\"ignored\"}").post("/groups-list").then().statusCode(200);
        given().header("Authorization", auth).contentType("application/json")
                .body("[]").post("/groups-list").then().statusCode(400);
    }

    private ResourceGroupsClient client(String account, String region) {
        return ResourceGroupsClient.builder().endpointOverride(endpoint).region(Region.of(region))
                .httpClientBuilder(Apache5HttpClient.builder())
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(account, "secret")))
                .build();
    }

    private void create(ResourceGroupsClient client, String name, List<Runnable> cleanup) {
        client.createGroup(r -> r.name(name).description("SDK list fixture").configuration(
                GroupConfigurationItem.builder().type(POOL).build(),
                GroupConfigurationItem.builder().type("AWS::ResourceGroups::Generic")
                        .parameters(GroupConfigurationParameter.builder().name("allowed-resource-types")
                                .values("AWS::EC2::CapacityReservation").build()).build()));
        cleanup.add(() -> client.deleteGroup(r -> r.group(name)));
    }
}
