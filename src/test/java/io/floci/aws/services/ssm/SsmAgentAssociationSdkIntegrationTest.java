package io.floci.aws.services.ssm;

import io.floci.aws.core.common.Digests;
import io.floci.aws.services.ssm.model.SsmAssociation;
import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.ResourceType;
import software.amazon.awssdk.services.ec2.model.Tag;
import software.amazon.awssdk.services.ec2.model.TagSpecification;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.AssociationDescription;
import software.amazon.awssdk.services.ssm.model.Target;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

@QuarkusTest
class SsmAgentAssociationSdkIntegrationTest {
    private static final String REGION = "us-east-1";
    private static final String DOCUMENT = """
            {"schemaVersion":"2.2","description":"Agent association contract",
             "parameters":{"message":{"type":"String","default":"hello"}},
             "mainSteps":[{"action":"aws:runShellScript","name":"run",
                          "inputs":{"runCommand":["echo {{ message }}"]}}]}
            """;

    @RegisterExtension
    final TestAccount account = new TestAccount();
    @RegisterExtension
    final TestAccount other = new TestAccount();

    @Inject
    ObjectMapper mapper;

    private final SsmClient ssm = account.client(SsmClient.builder());
    private final Ec2Client ec2 = account.client(Ec2Client.builder());

    @BeforeAll
    static void configureJson() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @ParameterizedTest
    @ValueSource(strings = {"us-east-1", "us-gov-west-1", "cn-north-1"})
    void discoversLiveEc2TagTargetsWithoutCompletingThem(String region) {
        String value = UUID.randomUUID().toString();
        SsmClient ssm = account.client(SsmClient.builder(), Region.of(region));
        Ec2Client ec2 = account.client(Ec2Client.builder(), Region.of(region));
        String instance = node(ec2, region, value);
        AssociationDescription association = association(ssm, List.of(
                Target.builder().key("tag:Inventory").values(value).build()));
        Response listed = list(account.id(), region, instance);
        listed.then().statusCode(200).body("Associations", hasSize(1))
                .body("Associations[0].AssociationId", equalTo(association.associationId()))
                .body("Associations[0].InstanceId", equalTo(instance))
                .body("Associations[0].DocumentVersion", equalTo("1"))
                .body("Associations[0].Checksum", equalTo(Digests.sha256Hex(DOCUMENT)))
                .body("Associations[0].DetailedStatus", equalTo("Pending"))
                .body("Associations[0].ScheduleExpression", equalTo("rate(12 hours)"))
                .body("Associations[0].Parameters.message[0]", equalTo("from association"))
                .body("Associations[0].LastExecutionDate", nullValue());
        assertEquals(DOCUMENT, ssm.getDocument(request -> request.name(association.name())
                .documentVersion("1")).content());
        assertEquals("Pending", describe(ssm, association).status().nameAsString());
        ec2.deleteTags(request -> request.resources(instance)
                .tags(Tag.builder().key("Inventory").build()));
        list(account.id(), region, instance).then().statusCode(200).body("Associations", hasSize(0));
        report(account.id(), region, association, instance, "Success", 10).then().statusCode(400)
                .body("__type", equalTo("AssociationDoesNotExist"));
    }

    @Test
    void reportsEachTargetAndDoesNotRewindCompletedExecutions() throws Exception {
        String value = UUID.randomUUID().toString();
        String first = node(ec2, REGION, value);
        String second = node(ec2, REGION, value);
        AssociationDescription association = association(ssm, List.of(
                Target.builder().key("tag:Inventory").values(value).build()));
        report(account.id(), REGION, association, first, "Success", 12.25).then().statusCode(200);
        assertEquals("Pending", describe(ssm, association).status().nameAsString());
        list(account.id(), REGION, first).then().statusCode(200)
                .body("Associations[0].DetailedStatus", equalTo("Success"));
        list(account.id(), REGION, second).then().statusCode(200)
                .body("Associations[0].DetailedStatus", equalTo("Pending"))
                .body("Associations[0].LastExecutionDate", nullValue());
        report(account.id(), REGION, association, second, "Success", 13.5).then().statusCode(200);
        AssociationDescription completed = describe(ssm, association);
        assertEquals("Success", completed.status().nameAsString());
        assertEquals(Instant.ofEpochMilli(13500), completed.lastExecutionDate());
        report(account.id(), REGION, association, first, "InProgress", 12.25).then().statusCode(200);
        report(account.id(), REGION, association, first, "Failed", 11).then().statusCode(200);
        assertEquals("Success", describe(ssm, association).status().nameAsString());

        SsmAssociation saved = new SsmAssociation();
        saved.setInstanceExecutions(Map.of(
                first, new SsmAssociation.InstanceExecution(
                        "1", "Success", Instant.ofEpochMilli(12250), "done", null, null),
                second, new SsmAssociation.InstanceExecution(
                        "1", "Success", Instant.ofEpochMilli(13500), "done", null,
                        mapper.createObjectNode().put("S3OutputUrl", "s3://execution-output/result"))));
        SsmAssociation restored = mapper.readValue(mapper.writeValueAsBytes(saved), SsmAssociation.class);
        assertNull(restored.getInstanceExecutions().get(first).outputUrl());
        assertEquals(saved.getInstanceExecutions(), restored.getInstanceExecutions());
    }

    @Test
    void newAssociationVersionsRequireNewReportsAndReturnSelectedDocumentContent() {
        String instance = node(ec2, REGION, UUID.randomUUID().toString());
        AssociationDescription association = association(ssm, List.of(
                Target.builder().key("InstanceIds").values(instance).build()));
        report(account.id(), REGION, association, instance, "Success", 20).then().statusCode(200);
        String changed = DOCUMENT.replace("hello", "updated");
        ssm.updateDocument(request -> request.name(association.name())
                .content(changed).documentVersion("$LATEST"));
        AssociationDescription updated = ssm.updateAssociation(request ->
                request.associationId(association.associationId()).documentVersion("$LATEST")
                        .associationVersion("1").scheduleExpression("rate(12 hours)")).associationDescription();
        assertEquals("2", updated.associationVersion());
        list(account.id(), REGION, instance).then().statusCode(200)
                .body("Associations[0].DocumentVersion", equalTo("2"))
                .body("Associations[0].AssociationVersion", equalTo("2"))
                .body("Associations[0].Checksum", equalTo(Digests.sha256Hex(changed)))
                .body("Associations[0].DetailedStatus", equalTo("Pending"))
                .body("Associations[0].LastExecutionDate", nullValue());
        report(account.id(), REGION, association, instance, "Success", 30).then().statusCode(400)
                .body("__type", equalTo("InvalidAssociationVersion"));
        assertEquals("Pending", describe(ssm, association).status().nameAsString());
        report(account.id(), REGION, updated, instance, "Success", 31).then().statusCode(200);
        assertEquals("Success", describe(ssm, association).status().nameAsString());
    }

    /** The agent reads each document next, so what it may not read fails that association and hides no other. */
    @Test
    void anAssociationWhoseDocumentIsGoneHidesNoOtherFromTheAgent() {
        String shared = "shared-agent";
        String arn = "arn:aws:ssm:" + REGION + ":" + other.id() + ":document/" + shared;
        SsmClient owner = other.client(SsmClient.builder());
        owner.createDocument(request -> request.name(shared).content(DOCUMENT).documentType("Command"));
        owner.modifyDocumentPermission(request -> request.name(shared).permissionType("Share")
                .accountIdsToAdd(account.id()));
        owner.updateDocument(request -> request.name(shared).content(DOCUMENT.replace("hello", "unshared"))
                .documentVersion("$LATEST"));
        String instance = node(ec2, REGION, UUID.randomUUID().toString());
        Target node = Target.builder().key("InstanceIds").values(instance).build();
        AssociationDescription own = association(ssm, List.of(node));
        // State Manager runs the default version of another account's document, whichever one is asked for.
        String byArn = ssm.createAssociation(request -> request.name(arn).documentVersion("$LATEST").targets(node))
                .associationDescription().associationId();
        assertDocument(instance, own.associationId(), "1", Digests.sha256Hex(DOCUMENT));
        assertDocument(instance, byArn, "1", Digests.sha256Hex(DOCUMENT));
        assertEquals(DOCUMENT, ssm.getDocument(request -> request.name(arn)).content());
        assertEquals(other.id(), ssm.describeDocument(request -> request.name(arn)).document().owner());

        ssm.updateDocument(request -> request.name(own.name()).content(DOCUMENT.replace("hello", "second"))
                .documentVersion("$LATEST"));
        ssm.updateAssociation(request -> request.associationId(own.associationId()).documentVersion("2"));
        ssm.deleteDocument(request -> request.name(own.name()).documentVersion("2"));
        owner.modifyDocumentPermission(request -> request.name(shared).permissionType("Share")
                .accountIdsToRemove(account.id()));

        assertDocument(instance, own.associationId(), "2", "");
        assertDocument(instance, byArn, "$DEFAULT", "");
        AwsSdkErrors.assertAwsError("InvalidDocument", 400, "Document " + arn + " does not exist.",
                () -> ssm.getDocument(request -> request.name(arn)));
    }

    private void assertDocument(String instance, String association, String version, String checksum) {
        list(account.id(), REGION, instance).then().statusCode(200).body("Associations.size()", equalTo(2))
                .rootPath("Associations.find { it.AssociationId == '" + association + "' }")
                .body("DocumentVersion", equalTo(version)).body("Checksum", equalTo(checksum));
    }

    /** A target names nodes for the agent as it does for State Manager; one Floci does not resolve names none. */
    @ParameterizedTest
    @CsvSource({"instanceids,node,1", "tag-key,Inventory,1", "resource-groups:Name,fleet,0", "INSTANCEIDS,node,0"})
    void anAssociationReachesItsNodesAndStopsNoOtherNodesAgent(String key, String value, int reached) {
        String instance = node(ec2, REGION, UUID.randomUUID().toString());
        String otherNode = SsmAgentRequests.register(account.id(), REGION);
        AssociationDescription association = association(ssm, List.of(
                Target.builder().key(key).values("node".equals(value) ? instance : value).build()));
        list(account.id(), REGION, instance).then().statusCode(200).body("Associations", hasSize(reached));
        list(account.id(), REGION, otherNode).then().statusCode(200).body("Associations", hasSize(0));
        report(account.id(), REGION, association, instance, "Success", 10).then()
                .statusCode(reached == 1 ? 200 : 400);
    }

    @Test
    void isolatesManagedNodesAssociationsAndPaginationAcrossOwnersAndRegions() {
        String instance = node(ec2, REGION, UUID.randomUUID().toString());
        AssociationDescription first = association(ssm, List.of(
                Target.builder().key("InstanceIds").values(instance).build()));
        AssociationDescription second = association(ssm, List.of(
                Target.builder().key("InstanceIds").values(instance).build()));
        list(other.id(), REGION, instance).then().statusCode(400).body("__type", equalTo("InvalidInstanceId"));
        SsmAgentRequests.register(other.id(), REGION, instance);
        list(other.id(), REGION, instance).then().statusCode(200).body("Associations", hasSize(0));
        SsmAgentRequests.register(account.id(), "us-west-2", instance);
        list(account.id(), "us-west-2", instance).then().statusCode(200).body("Associations", hasSize(0));
        report(other.id(), REGION, first, instance, "Success", 50).then().statusCode(400)
                .body("__type", equalTo("AssociationDoesNotExist"));
        Response page = SsmAgentRequests.call(account.id(), REGION, "ListInstanceAssociations",
                Map.of("InstanceId", instance, "MaxResults", 1));
        page.then().statusCode(200).body("Associations", hasSize(1));
        String token = page.jsonPath().getString("NextToken");
        Response next = SsmAgentRequests.call(account.id(), REGION, "ListInstanceAssociations",
                Map.of("InstanceId", instance, "MaxResults", 1, "NextToken", token));
        next.then().statusCode(200).body("Associations", hasSize(1)).body("NextToken", nullValue());
        assertNotEquals(page.jsonPath().getString("Associations[0].AssociationId"),
                next.jsonPath().getString("Associations[0].AssociationId"));
        SsmAgentRequests.call(other.id(), REGION, "ListInstanceAssociations",
                Map.of("InstanceId", instance, "MaxResults", 1, "NextToken", token))
                .then().statusCode(400).body("__type", equalTo("InvalidNextToken"));
        SsmAgentRequests.call(account.id(), REGION, "ListInstanceAssociations",
                Map.of("InstanceId", instance, "MaxResults", 0))
                .then().statusCode(400).body("__type", equalTo("ValidationException"));
        Map<String, Object> malformed = new HashMap<>(reportBody(first, instance, "Success", 50));
        malformed.put("ExecutionResult", Map.of("Status", "Success", "ExecutionSummary", "",
                "ExecutionDate", "50"));
        SsmAgentRequests.call(account.id(), REGION, "UpdateInstanceAssociationStatus", malformed)
                .then().statusCode(400).body("__type", equalTo("SerializationException"));
        assertNull(describe(ssm, first).lastExecutionDate());
    }

    private static AssociationDescription association(SsmClient ssm, List<Target> targets) {
        String name = "agent-association-" + UUID.randomUUID();
        ssm.createDocument(request -> request.name(name).content(DOCUMENT).documentType("Command"));
        return ssm.createAssociation(request -> request.name(name).targets(targets)
                .parameters(Map.of("message", List.of("from association")))
                .scheduleExpression("rate(12 hours)")).associationDescription();
    }

    private String node(Ec2Client ec2, String region, String tag) {
        String instance = ec2.runInstances(request -> request.imageId("ami-1234567890abcdef0")
                .instanceType("t3.micro").minCount(1).maxCount(1)
                .tagSpecifications(TagSpecification.builder().resourceType(ResourceType.INSTANCE)
                        .tags(Tag.builder().key("Inventory").value(tag).build()).build()))
                .instances().getFirst().instanceId();
        SsmAgentRequests.register(account.id(), region, instance);
        return instance;
    }

    private static Response list(String account, String region, String instance) {
        return SsmAgentRequests.call(account, region, "ListInstanceAssociations", Map.of("InstanceId", instance));
    }

    private static Map<String, Object> reportBody(AssociationDescription association, String instance,
                                                   String status, double date) {
        return Map.of("AssociationId", association.associationId(),
                "AssociationVersion", association.associationVersion(), "InstanceId", instance,
                "ExecutionResult", Map.of("Status", status, "ExecutionDate", date, "ExecutionSummary", "reported"));
    }

    private static Response report(String account, String region, AssociationDescription association,
                                   String instance, String status, double date) {
        return SsmAgentRequests.call(account, region, "UpdateInstanceAssociationStatus",
                reportBody(association, instance, status, date));
    }

    private static AssociationDescription describe(SsmClient ssm, AssociationDescription association) {
        return ssm.describeAssociation(request -> request.associationId(association.associationId()))
                .associationDescription();
    }
}
