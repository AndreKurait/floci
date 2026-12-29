package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ChangedMembersTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String RECORD = "__FlociTestRecord";

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            {"policy": 1, "enabled": 1}      | {"policy": 2, "enabled": 1} | {"policy": 2, "enabled": 3}   | {"policy": 1, "enabled": 3}
            {"policy": 1, "enabled": 1}      | {"policy": 2, "enabled": 1} | {"policy": 4, "enabled": 1}   | {"policy": 1, "enabled": 1}
            {"policy": 1}                    | {"policy": 1, "enabled": 2} | {"policy": 3, "enabled": 2}   | {"policy": 3}
            {"policy": 1, "enabled": 2}      | {"policy": 1}               | {"policy": 1, "other": 5}     | {"policy": 1, "enabled": 2, "other": 5}
            {"held": {"policy": 1, "other": 1}} | {"held": {"policy": 2, "other": 1}} | {"held": {"policy": 2, "enabled": 4}} | {"held": {"policy": 1, "enabled": 4}}
            {"held": {"policy": 1, "other": 1}} | {"held": {"policy": 2, "other": 1}} | {}                       | {"held": {"policy": 1, "other": 1}}
            {"held": {"policy": 1}}             | {"held": null}                 | {"held": {"policy": 3}, "enabled": 2} | {"held": {"policy": 1}, "enabled": 2}
            {"policy": [1, 2]}               | {"policy": [1, 2, 3]}       | {"policy": [3, 4], "other": 5} | {"policy": [1, 2], "other": 5}
            {"policy": 1}                    | {"policy": 1}               | {"policy": 2}                 | {"policy": 2}
            {"policy": 1}                    | null                        | {"policy": 2}                 | {"policy": 1}
            null                             | {"policy": 1}               | {"policy": 2}                 | null
            """)
    void aRollbackPutsBackWhatTheUpdateChangedAndLeavesTheRest(String before, String after, String now, String undone) {
        StackResource resource = resource(before, Map.of());

        ChangedMembers.note(resource, saying(record -> MAPPER.readTree(after)), Map.of());
        ChangedMembers.leaveTheRest(resource, saying(record -> MAPPER.readTree(now)));

        assertEquals(MAPPER.readTree(undone), record(resource));
    }

    /** What one request writes goes back together: values such as a size and its limits only fit together. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            {"rotation": 1, "rotationPeriod": 1, "policy": 1} | {"rotation": 2, "rotationPeriod": 1, "policy": 1} | {"rotation": 2, "rotationPeriod": 3, "policy": 3} | {"rotation": 1, "rotationPeriod": 1, "policy": 3}
            {"description": 1, "other": 1, "policy": 1}       | {"description": 2, "other": 1, "policy": 1}       | {"description": 2, "other": 3, "policy": 3}       | {"description": 1, "other": 1, "policy": 3}
            {"description": 1, "policy": 1}                   | {"description": 2, "policy": 1}                   | {"description": 2, "policy": 3, "other": 3}       | {"description": 1, "policy": 3}
            {"held": {"other": 1, "a": {"b": 1}, "policy": 1}} | {"held": {"other": 2, "a": {"b": 1}, "policy": 1}} | {"held": {"other": 2, "a": {"b": 3}, "policy": 3}} | {"held": {"other": 1, "a": {"b": 1}, "policy": 3}}
            {"other": 1, "held": {"a": 1, "policy": 1}}       | {"other": 2, "held": {"a": 1, "policy": 1}}       | {"other": 2, "held": {"a": 3, "policy": 3}}       | {"other": 1, "held": {"a": 1, "policy": 3}}
            {"other": 1, "tags": {"a": 1, "b": 1}}            | {"other": 1, "tags": {"a": 2, "b": 1}}            | {"other": 3, "tags": {"a": 2, "b": 3}}            | {"other": 3, "tags": {"a": 1, "b": 3}}
            {"other": 1, "status": 1}                         | {"other": 1, "status": 2}                         | {"other": 3, "status": 3}                         | {"other": 3, "status": 1}
            """)
    void aRollbackPutsBackTheOtherSettingsOfTheSameRequest(String before, String after, String now, String undone) {
        aRollbackPutsBackWhatTheUpdateChangedAndLeavesTheRest(before, after, now, undone);
    }

    /**
     * A name says which request writes a setting only where the settings of the type lie: not in one of them, where it
     * may be a user's, nor for what they lie in.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            AWS::RedshiftServerless::Namespace | {"state": {"namespace": {"password": 1, "arn": null}, "secret": null}} | {"state": {"namespace": {"password": 2, "arn": null}, "secret": null}} | {"state": {"namespace": {"password": 3, "arn": 3}, "secret": 3}, "snapshotCopies": 3} | {"state": {"namespace": {"password": 1, "arn": null}, "secret": null}, "snapshotCopies": 3}
            AWS::RedshiftServerless::Namespace | {"state": {"namespace": {"iamRoles": 1, "status": 1}}} | {"state": {"namespace": {"iamRoles": 1, "status": 2}}} | {"state": {"namespace": {"iamRoles": 3, "status": 2}}} | {"state": {"namespace": {"iamRoles": 3, "status": 1}}}
            AWS::AutoScaling::AutoScalingGroup | {"mixed": {"template": {"id": "a", "version": 1}}} | {"mixed": {"template": {"id": "a", "version": 2}}} | {"mixed": {"template": {"id": "b", "version": 5}}} | {"mixed": {"template": {"id": "a", "version": 1}}}
            AWS::AutoScaling::AutoScalingGroup | {"mixed": {"template": {"id": "a", "version": 1}}} | {"mixed": {"template": {"id": "b", "version": 1}}} | {"mixed": {"template": {"id": "b", "version": 5}}} | {"mixed": {"template": {"id": "a", "version": 1}}}
            AWS::ApiGatewayV2::Stage | {"stage": {"variables": {"a": 1, "version": 1, "tags": 1}, "tags": {"b": 1}}} | {"stage": {"variables": {"a": 2, "version": 1, "tags": 1}, "tags": {"b": 1}}} | {"stage": {"variables": {"a": 2, "version": 3, "tags": 3}, "tags": {"b": 3}}} | {"stage": {"variables": {"a": 1, "version": 1, "tags": 1}, "tags": {"b": 3}}}
            AWS::ServiceDiscovery::Instance | {"held": {"color": 1, "status": 1}} | {"held": {"color": 2, "status": 1}} | {"held": {"color": 2, "status": 3}} | {"held": {"color": 1, "status": 1}}
            AWS::Glue::Trigger | {"held": {"actions": 1, "state": {"a": 1}}} | {"held": {"actions": 2, "state": {"a": 1}}} | {"held": {"actions": 2, "state": {"a": 3}}} | {"held": {"actions": 1, "state": {"a": 1}}}
            AWS::AmplifyGen3::App | {"settings": 1, "environments": {"preview": {"settings": 1, "variables": 1}}} | {"settings": 2, "environments": {"preview": {"settings": 1, "variables": 1}}} | {"settings": 2, "environments": {"preview": {"settings": 3, "variables": 3}}} | {"settings": 1, "environments": {"preview": {"settings": 3, "variables": 3}}}
            AWS::AmplifyGen3::App | {"settings": 1, "environments": {"preview": {"settings": 1, "variables": 1}}} | {"settings": 1, "environments": {"preview": {"settings": 1, "variables": 2}}} | {"settings": 3, "environments": {"preview": {"settings": 3, "variables": 2}}} | {"settings": 3, "environments": {"preview": {"settings": 3, "variables": 1}}}
            AWS::AmplifyGen3::App | {"settings": {"Web": 1, "SourceConfig": 1}} | {"settings": {"Web": 2, "SourceConfig": 1}} | {"settings": {"Web": 2, "SourceConfig": 3, "Backend": 3}} | {"settings": {"Web": 1, "SourceConfig": 1, "Backend": 3}}
            AWS::Organizations::Policy | {"name": 1, "description": 1, "content": 1} | {"name": 1, "description": 2, "content": 1} | {"name": 3, "description": 2, "content": 3} | {"name": 1, "description": 1, "content": 3}
            AWS::ECR::RepositoryCreationTemplate | {"request": {"appliedFor": 1, "description": 1, "repositoryPolicy": 1}} | {"request": {"appliedFor": 2, "description": 1, "repositoryPolicy": 1}} | {"request": {"appliedFor": 2, "description": 3, "repositoryPolicy": 3}} | {"request": {"appliedFor": 1, "description": 1, "repositoryPolicy": 3}}
            AWS::ACMPCA::CertificateAuthorityActivation | {"chain": 1, "Status": 1} | {"chain": 2, "Status": 1} | {"chain": 2, "Status": 3} | {"chain": 1, "Status": 3}
            AWS::KMS::Key | {"policy": 1, "description": {"policy": 1}} | {"policy": 2, "description": {"policy": 1}} | {"policy": 2, "description": {"policy": 3}} | {"policy": 1, "description": {"policy": 3}}
            """)
    void aNameCountsOnlyWhereTheSettingsOfTheTypeLie(String type, String before, String after, String now,
                                                     String undone) {
        StackResource resource = resource(before, Map.of());
        resource.setResourceType(type);

        ChangedMembers.note(resource, saying(record -> MAPPER.readTree(after)), Map.of());
        ChangedMembers.leaveTheRest(resource, saying(record -> MAPPER.readTree(now)));

        assertEquals(MAPPER.readTree(undone), record(resource));
    }

    @Test
    void anUndoThatIsTriedAgainStillPutsBackWhatTheUpdateChanged() {
        StackResource resource = resource("{\"policy\": 1, \"enabled\": 1}", Map.of());
        ChangedMembers.note(resource, saying(record -> record.put("policy", 2)), Map.of());

        ChangedMembers.leaveTheRest(resource, saying(record -> record.put("policy", 2).put("enabled", 3)));
        ChangedMembers.leaveTheRest(resource, saying(record -> record.put("policy", 1).put("enabled", 4)));

        assertEquals(MAPPER.readTree("{\"policy\": 1, \"enabled\": 4}"), record(resource));
    }

    @Test
    void aNumberIsTheSameAfterItWasWritten() {
        assertEquals(List.of(), ChangedMembers.between(MAPPER.readTree("{\"size\": 5}"),
                MAPPER.createObjectNode().put("size", 5L)));
    }

    @Test
    void aRecordThatDoesNotSayWhatChangedIsPutBackWhole() {
        StackResource resource = resource("{\"a\": 1}", Map.of());

        ChangedMembers.leaveTheRest(resource, saying(record -> record.put("a", 2)));

        assertEquals(MAPPER.readTree("{\"a\": 1}"), record(resource));
    }

    @Test
    void theRecordOfAnEarlierUpdateIsPutBackWhole() {
        StackResource resource = resource("{\"a\": 1}", Map.of());

        ChangedMembers.note(resource, saying(record -> record), new HashMap<>(resource.getAttributes()));
        ChangedMembers.leaveTheRest(resource, saying(record -> record.put("a", 2)));

        assertEquals(MAPPER.readTree("{\"a\": 1}"), record(resource));
    }

    @Test
    void aResourceThatIsGoneIsLeftToItsUndo() {
        StackResource resource = resource("{\"a\": 1}", Map.of());
        ChangedMembers.note(resource, saying(record -> record), Map.of());

        ChangedMembers.leaveTheRest(resource, saying(record -> {
            throw new NoSuchElementException("gone");
        }));

        assertEquals(MAPPER.readTree("{\"a\": 1}"), record(resource));
    }

    @Test
    void theLastPasswordsAreTheOnesHeld() {
        StackResource left = resource(definition("first").toString(), Map.of());
        StackResource changed = resource(definition("first").toString(), Map.of());
        StackResource outside = resource(definition("first").toString(), Map.of());
        ChangedMembers.note(left, saying(record -> definition("first")), Map.of());
        ChangedMembers.note(changed, saying(record -> definition("second")), Map.of());
        ChangedMembers.note(outside, saying(record -> definition("first")), Map.of());
        JsonNode dropped = record(outside);

        ChangedMembers.leaveTheRest(left, saying(record -> definition("first")));
        ChangedMembers.leaveTheRest(changed, saying(record -> definition("second")));
        ChangedMembers.leaveTheRest(outside, saying(record -> definition("now")));

        assertEquals("first", password(record(left)));
        assertEquals("first", password(record(changed)));
        assertEquals("now", password(record(outside)));
        assertThrows(RuntimeException.class, () -> password(dropped));
    }

    private static StackResource resource(String record, Map<String, String> attributes) {
        StackResource resource = new StackResource();
        resource.setLogicalId("Thing");
        resource.setResourceType("AWS::KMS::Key");
        resource.setAttributes(new HashMap<>(attributes));
        resource.getAttributes().put(RECORD, record);
        return resource;
    }

    private static JsonNode record(StackResource resource) {
        return MAPPER.readTree(resource.getAttributes().get(RECORD));
    }

    /** A provisioner whose record says now what {@code now} makes of it. */
    private static CfnResourceProvisioner saying(Function<ObjectNode, JsonNode> now) {
        return new CfnResourceProvisioner() {
            @Override
            public Set<String> resourceTypes() {
                return Set.of("AWS::Test::Thing");
            }

            @Override
            public void provision(StackResource resource, JsonNode properties, ProvisionContext ctx) {
            }

            @Override
            public void delete(String resourceType, String physicalId, String region) {
            }

            @Override
            public Map<String, JsonNode> undoRecordsNow(StackResource resource) {
                JsonNode record = record(resource);
                return Map.of(RECORD, now.apply(record instanceof ObjectNode object ? object
                        : MAPPER.createObjectNode()));
            }
        };
    }

    /** As a snapshot has it, where the definition is under the name that a record of passwords uses for its id. */
    private static ObjectNode definition(String password) {
        ObjectNode definition = MAPPER.createObjectNode();
        definition.putObject("held").set("passwords", HeldPasswords.hold(Map.of("Password", password)));
        return definition;
    }

    private static String password(JsonNode definition) {
        return HeldPasswords.of(definition.path("held").path("passwords"), name -> null, "it").get("Password");
    }
}
