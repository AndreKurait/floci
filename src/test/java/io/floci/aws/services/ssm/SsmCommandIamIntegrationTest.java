package io.floci.aws.services.ssm;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.SendCommandRequest;
import software.amazon.awssdk.services.ssm.model.SsmException;
import software.amazon.awssdk.services.ssm.model.Tag;
import software.amazon.awssdk.services.ssm.model.Target;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.IamTestPolicies.allowIf;
import static io.floci.aws.testing.IamTestPolicies.both;
import static io.floci.aws.testing.IamTestPolicies.equal;
import static io.floci.aws.testing.IamTestPolicies.on;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class SsmCommandIamIntegrationTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String SEND = "\"ssm:SendCommand\"";
    private static final String CONTENT = """
            {"schemaVersion":"2.2","mainSteps":[{"action":"aws:runShellScript","name":"check",
             "inputs":{"runCommand":["true"]}}]}""";

    @RegisterExtension
    final TestAccount account = new TestAccount();

    private final SsmClient admin = account.client(SsmClient.builder());
    private final String document = "arn:aws:ssm:us-east-1:" + account.id() + ":document/";
    private final String instance = "arn:aws:ec2:us-east-1:" + account.id() + ":instance/";

    @Inject
    SsmCommandService commands;

    @Test
    void scopedDocumentAndInstanceGrantCanSubmitCommand() {
        Fixture fixture = fixture();
        SsmClient actor = user(grant("Allow", document + fixture.name()),
                grant("Allow", instance + fixture.instance()));
        assertNotNull(assertDoesNotThrow(() -> send(actor, fixture.name(), fixture.instance())));
    }

    @Test
    void documentOnlyGrantDoesNotAuthorizeTheInstance() {
        Fixture fixture = fixture();
        SsmClient actor = user(grant("Allow", document + fixture.name()));
        denied(() -> send(actor, fixture.name(), fixture.instance()));
    }

    @Test
    void explicitDocumentDenyPreventsSubmission() {
        Fixture fixture = fixture();
        SsmClient actor = user(grant("Allow", "*"), grant("Deny", document + fixture.name()));
        denied(() -> send(actor, fixture.name(), fixture.instance()));
    }

    @Test
    void explicitInstanceDenyPreventsSubmission() {
        Fixture fixture = fixture();
        SsmClient actor = user(grant("Allow", "*"), grant("Deny", instance + fixture.instance()));
        denied(() -> send(actor, fixture.name(), fixture.instance()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"InstanceIds", "instanceids"})
    void everyNodeThatATargetNamesIsAuthorized(String key) {
        Fixture fixture = fixture();
        Fixture other = fixture();
        SsmClient actor = user(grant("Allow", document + fixture.name()), grant("Allow", instance + fixture.instance()),
                grant("Deny", instance + other.instance()));
        assertDoesNotThrow(() -> sendToTargets(actor, fixture, target(key, fixture.instance())));
        denied(() -> sendToTargets(actor, fixture, target(key, other.instance())));
        denied(() -> sendToTargets(actor, fixture, target(key, fixture.instance(), other.instance())));
        denied(() -> sendToTargets(actor, fixture, target(key, fixture.instance()), target(key, other.instance())));
    }

    @Test
    void aTargetThatNamesNoNodeReachesNone() {
        Fixture fixture = fixture();
        SsmClient actor = user(grant("Allow", document + fixture.name()),
                grant("Allow", instance + fixture.instance()));
        for (Target target : List.of(target("InstanceIds", "*"), target("tag:Name", "web"))) {
            assertAwsError("UnsupportedOperation", 400, () -> sendToTargets(actor, fixture, target));
        }
    }

    private static Target target(String key, String... instances) {
        return Target.builder().key(key).values(instances).build();
    }

    private static void sendToTargets(SsmClient actor, Fixture fixture, Target... targets) {
        actor.sendCommand(request -> request.documentName(fixture.name()).targets(targets));
    }

    @Test
    void documentTagsRoundTripWithoutAliasingAParameter() {
        Fixture fixture = fixture();
        admin.putParameter(request -> request.name(fixture.name()).type("String").value("parameter")
                .tags(tag -> tag.key("workflow").value("parameter-owner")));
        List<Tag> tags = assertDoesNotThrow(
                () -> admin.listTagsForResource(request ->
                        request.resourceType("Document").resourceId(fixture.name())).tagList());
        assertEquals(1, tags.size());
        assertEquals("workflow", tags.getFirst().key());
        assertEquals(fixture.name(), tags.getFirst().value());
        assertEquals(tags, admin.describeDocument(request -> request.name(fixture.name())).document().tags());
        admin.addTagsToResource(request -> request.resourceType("Document").resourceId(fixture.name())
                .tags(tag -> tag.key("workflow").value("updated")));
        admin.updateDocument(request -> request.name(fixture.name()).documentVersion("$LATEST")
                .content(CONTENT.replace("check", "recheck")));
        assertEquals("updated", admin.listTagsForResource(request ->
                request.resourceType("Document").resourceId(fixture.name())).tagList().getFirst().value());
        admin.removeTagsFromResource(request -> request.resourceType("Document").resourceId(fixture.name())
                .tagKeys("workflow"));
        assertEquals(List.of(), admin.listTagsForResource(request ->
                request.resourceType("Document").resourceId(fixture.name())).tagList());
        assertEquals("parameter-owner", admin.listTagsForResource(request ->
                request.resourceType("Parameter").resourceId(fixture.name())).tagList().getFirst().value());
    }

    @Test
    void scopedDocumentTagGrantCannotChangeAnotherDocument() {
        Fixture fixture = fixture();
        Fixture other = fixture();
        SsmClient actor = user(tagGrant("Allow", document + fixture.name()));
        assertDoesNotThrow(() -> actor.addTagsToResource(request ->
                request.resourceType("Document").resourceId(fixture.name())
                        .tags(tag -> tag.key("workflow").value("updated"))));
        assertEquals("updated", actor.listTagsForResource(request ->
                request.resourceType("Document").resourceId(fixture.name())).tagList().getFirst().value());
        actor.removeTagsFromResource(request -> request.resourceType("Document").resourceId(fixture.name())
                .tagKeys("workflow"));
        assertEquals(List.of(), actor.listTagsForResource(request ->
                request.resourceType("Document").resourceId(fixture.name())).tagList());
        denied(() -> actor.addTagsToResource(request -> request.resourceType("Document")
                .resourceId(other.name()).tags(tag -> tag.key("workflow").value("stolen"))));
        denied(() -> actor.listTagsForResource(request ->
                request.resourceType("Document").resourceId(other.name())));
        denied(() -> actor.removeTagsFromResource(request ->
                request.resourceType("Document").resourceId(other.name()).tagKeys("workflow")));
        assertEquals(other.name(), admin.listTagsForResource(request ->
                request.resourceType("Document").resourceId(other.name())).tagList().getFirst().value());
    }

    @Test
    void explicitDocumentTagDenyPreventsReadsAndChanges() {
        Fixture fixture = fixture();
        SsmClient actor = user(tagGrant("Allow", "*"), tagGrant("Deny", document + fixture.name()));
        denied(() -> actor.addTagsToResource(request -> request.resourceType("Document")
                .resourceId(fixture.name()).tags(tag -> tag.key("workflow").value("stolen"))));
        denied(() -> actor.listTagsForResource(request ->
                request.resourceType("Document").resourceId(fixture.name())));
        denied(() -> actor.removeTagsFromResource(request ->
                request.resourceType("Document").resourceId(fixture.name()).tagKeys("workflow")));
        assertEquals(fixture.name(), admin.listTagsForResource(request ->
                request.resourceType("Document").resourceId(fixture.name())).tagList().getFirst().value());
    }

    @ParameterizedTest
    @ValueSource(strings = {"AWS-RunShellScript", "AmazonInspector-ManageAWSAgent"})
    void aDocumentAwsOwnsIsAuthorizedOnItsArnWithoutAnAccount(String document) {
        Fixture fixture = fixture();
        SsmClient actor = user(grant("Allow", "arn:aws:ssm:us-east-1::document/" + document),
                grant("Allow", instance + fixture.instance()));
        assertNotNull(assertDoesNotThrow(() -> send(actor, document, fixture.instance())));
    }

    @ParameterizedTest
    @ValueSource(strings = {"not-an-instance-id", "i-not-an-instance-id"})
    void anIdThatNamesNoNodeIsRefusedAsAwsRefusesIt(String id) {
        Fixture fixture = fixture();
        register(id);
        SsmClient actor = user(grant("Allow", "*"), grant("Deny", instance + "*"));
        SsmException refused = assertThrows(SsmException.class, () -> send(actor, fixture.name(), id));
        assertEquals("ValidationException", refused.awsErrorDetails().errorCode());
        assertEquals("1 validation error detected: Value '[" + id + "]' at 'instanceIds' failed to satisfy"
                + " constraint: Member must satisfy constraint: [Member must have length less than or equal to 20,"
                + " Member must have length greater than or equal to 10, Member must satisfy regular expression"
                + " pattern: (^i-(\\w{8}|\\w{17})$)|(^mi-\\w{17}$), Member must not be null]",
                refused.awsErrorDetails().errorMessage());
        assertEquals(List.of(), admin.listCommands().commands().stream()
                .filter(command -> command.instanceIds().contains(id)).toList());
    }

    @Test
    void documentAndInstanceTagsEachAuthorizeTheirOwnResource() {
        Fixture fixture = fixture();
        SsmClient actor = account.userClient(SsmClient.builder(), both(
                on(document + "*", allowIf(equal("aws:ResourceTag/workflow", fixture.name()), SEND)),
                on(instance + "*", allowIf(equal("ssm:resourceTag/workflow", fixture.name()), SEND))));
        assertNotNull(assertDoesNotThrow(() -> send(actor, fixture.name(), fixture.instance())));
        Fixture other = fixture();
        denied(() -> send(actor, fixture.name(), other.instance()));
        denied(() -> send(actor, other.name(), fixture.instance()));
        denied(() -> send(actor, fixture.name(), fixture.instance(), other.instance()));
    }

    private Fixture fixture() {
        String name = "command-iam-" + UUID.randomUUID();
        String node = account.client(Ec2Client.builder()).runInstances(request -> request
                .imageId("ami-0abcdef1234567890").instanceType("t3.micro").minCount(1).maxCount(1)
                .tagSpecifications(spec -> spec.resourceType("instance")
                        .tags(tag -> tag.key("workflow").value(name)))).instances().getFirst().instanceId();
        register(node);
        admin.createDocument(request -> request.name(name).documentType("Command").content(CONTENT)
                .tags(tag -> tag.key("workflow").value(name)));
        return new Fixture(name, node);
    }

    /** The agent's heartbeat, which under enforcement only the instance's own IMDS session may send. */
    private void register(String node) {
        RequestScopes.runAs(account.id(), "us-east-1", () -> commands.updateInstanceInformation(
                MAPPER.createObjectNode().put("InstanceId", node).put("AgentName", "amazon-ssm-agent")
                        .put("AgentVersion", "3.3.5700.0").put("PlatformType", "Linux"), "us-east-1"));
    }

    private static String send(SsmClient actor, String document, String... instances) {
        SendCommandRequest.Builder request = SendCommandRequest.builder().documentName(document).instanceIds(instances);
        if ("AWS-RunShellScript".equals(document)) {
            request.parameters(Map.of("commands", List.of("true")));
        }
        return actor.sendCommand(request.build()).command().commandId();
    }

    /** A client of a user with the statements alone. */
    private SsmClient user(String... statements) {
        return account.userClient(SsmClient.builder(), policyOf(String.join(",", statements)));
    }

    private static String grant(String effect, String resource) {
        return statement(effect, "ssm:SendCommand", resource);
    }

    private static String tagGrant(String effect, String resource) {
        return statement(effect, List.of("ssm:AddTagsToResource", "ssm:ListTagsForResource",
                "ssm:RemoveTagsFromResource"), resource);
    }

    private static void denied(Executable operation) {
        assertAwsError("AccessDeniedException", 400, operation);
    }

    private record Fixture(String name, String instance) {
    }
}
