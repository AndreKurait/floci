package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnHandlerPermissions.TagForm;
import io.floci.aws.services.cloudformation.CfnHandlerPermissions.Tags;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.PropertyChanges;
import io.floci.aws.services.cloudformation.provisioners.PropertyChanges.Kind;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CfnStackTagsTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String TOPIC = "AWS::SNS::Topic";
    private static final String KEY_PAIR = "AWS::EC2::KeyPair";
    private static final Map<String, String> TEAM = Map.of("Team", "blue");

    private final CloudFormationTemplateEngine engine = new CloudFormationTemplateEngine("000000000000", "us-east-1",
            "stack", "stack-id", Map.of("Key", "Team"), Map.of(), Map.of(), Map.of(),
            Map.of("Tags", MAPPER.readTree("{\"of\": {\"all\": [{\"Key\": \"Team\", \"Value\": \"green\"}]}}")), MAPPER,
            name -> null, value -> value);

    /**
     * Every type is given the tags of its stack or stands with the reason why it is not. Who adds a type has nothing to
     * do here: what its schema says of tags decides. A type that must not be given them needs a reason in
     * {@link CfnStackTags#LEFT_OUT}, and one that has it no longer needs it once it could be given them.
     */
    @Test
    void everyTypeIsGivenTheTagsOrSaysWhyNot() throws IOException {
        Map<String, String> without = new TreeMap<>(CfnStackTags.LEFT_OUT);
        Set<String> given = new TreeSet<>();
        for (String line : Files.readAllLines(
                Path.of("src/test/resources/cloudformation/supported-resource-types.tsv"))) {
            String type = line.split("\t")[0];
            Optional<Tags> tags = CfnHandlerPermissions.tags(type);
            if (tags.isEmpty()) {
                assertNull(without.put(type, "its schema names no property that has the tags of one"), type);
            } else if (!without.containsKey(type)) {
                assertFalse(tags.get().form() == TagForm.OTHER, "How " + type + " has tags is not known");
                assertEquals(tags.get().property(), "/properties" + CfnHandlerRequests.tagPointer(type),
                        "The right to tag is asked for another property of " + type);
                given.add(type);
            }
            assertEquals(given.contains(type), CfnStackTags.reaches(type), type);
        }
        assertEquals(Set.of("AWS::AppConfig::Deployment", "AWS::CloudFormation::Stack", "AWS::SSM::Association",
                "AWS::SSM::Document"), CfnStackTags.LEFT_OUT.keySet());
        assertEquals(Set.of(), new TreeSet<>(CfnStackTags.LEFT_OUT.keySet().stream()
                .filter(type -> CfnHandlerPermissions.tags(type).isEmpty()).toList()), "Types with a reason too many");
        assertTrue(given.containsAll(Set.of(TOPIC, KEY_PAIR, "AWS::S3::Bucket", "AWS::Lambda::Function")));
        assertTrue(without.keySet().containsAll(Set.of("AWS::SNS::Subscription", "AWS::IAM::AccessKey",
                "AWS::IAM::Policy", "AWS::Lambda::Permission", "AWS::CloudFormation::WaitConditionHandle")));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            AWS::SNS::Topic                    | {"TopicName": "t"} | {"TopicName": "t", "Tags": [{"Key": "Team", "Value": "blue"}]}
            AWS::SNS::Topic                    | {"Tags": [{"Key": "A", "Value": {"Ref": "B"}}]} | {"Tags": [{"Key": "Team", "Value": "blue"}, {"Key": "A", "Value": {"Ref": "B"}}]}
            AWS::SNS::Topic                    | {"Tags": [{"Key": "Team", "Value": "red"}]} | {"Tags": [{"Key": "Team", "Value": "red"}]}
            AWS::SNS::Topic                    | {"Tags": [{"Key": {"Ref": "Key"}, "Value": "red"}]} | {"Tags": [{"Key": {"Ref": "Key"}, "Value": "red"}]}
            AWS::SNS::Topic                    | {"Tags": {"Fn::FindInMap": ["Tags", "of", "all"]}} | {"Tags": [{"Key": "Team", "Value": "green"}]}
            AWS::SSM::Parameter                | {} | {"Tags": {"Team": "blue"}}
            AWS::SSM::Parameter                | {"Tags": {"A": "b"}} | {"Tags": {"Team": "blue", "A": "b"}}
            AWS::SSM::Parameter                | {"Tags": {"Team": "red"}} | {"Tags": {"Team": "red"}}
            AWS::AutoScaling::AutoScalingGroup | {} | {"Tags": [{"Key": "Team", "Value": "blue", "PropagateAtLaunch": true}]}
            AWS::Cognito::UserPool             | {} | {"UserPoolTags": {"Team": "blue"}}
            AWS::EC2::CapacityReservation      | {} | {"TagSpecifications": [{"ResourceType": "capacity-reservation", "Tags": [{"Key": "Team", "Value": "blue"}]}]}
            AWS::EC2::ClientVpnEndpoint        | {"TagSpecifications": [{"ResourceType": "client-vpn-endpoint", "Tags": [{"Key": "A", "Value": "b"}]}]} | {"TagSpecifications": [{"ResourceType": "client-vpn-endpoint", "Tags": [{"Key": "Team", "Value": "blue"}, {"Key": "A", "Value": "b"}]}]}
            AWS::EC2::ClientVpnEndpoint        | {"TagSpecifications": [{"ResourceType": "client-vpn-endpoint"}]} | {"TagSpecifications": [{"ResourceType": "client-vpn-endpoint"}]}
            AWS::EC2::CapacityReservationFleet | {"TagSpecifications": [{"ResourceType": "capacity-reservation-fleet"}]} | {"TagSpecifications": [{"ResourceType": "capacity-reservation-fleet", "Tags": [{"Key": "Team", "Value": "blue"}]}]}
            AWS::EC2::CapacityReservation      | {"TagSpecifications": [{"ResourceType": "capacity-reservation"}]} | {"TagSpecifications": [{"ResourceType": "capacity-reservation", "Tags": [{"Key": "Team", "Value": "blue"}]}]}
            AWS::SNS::Topic                    | {"Tags": {"Ref": "AWS::NoValue"}} | {"Tags": [{"Key": "Team", "Value": "blue"}]}
            AWS::SNS::Topic                    | {"Tags": [null]} | {"Tags": [{"Key": "Team", "Value": "blue"}, null]}
            AWS::SNS::Topic                    | {"Tags": "none"} | {"Tags": "none"}
            AWS::SNS::Topic                    | {"Tags": {"Ref": "Key"}} | {"Tags": {"Ref": "Key"}}
            AWS::SSM::Parameter                | {"Tags": {"Ref": "AWS::NoValue"}} | {"Tags": {"Team": "blue"}}
            AWS::EC2::CapacityReservation      | {"TagSpecifications": "none"} | {"TagSpecifications": "none"}
            AWS::SNS::Subscription             | {"Protocol": "sqs"} | {"Protocol": "sqs"}
            AWS::SSM::Document                 | {"Name": "d"} | {"Name": "d"}
            """)
    void theTagsJoinThoseOfTheTemplate(String type, String template, String merged) {
        JsonNode properties = MAPPER.readTree(template);

        assertEquals(MAPPER.readTree(merged), CfnStackTags.merged(type, properties, TEAM, engine));
        assertEquals(MAPPER.readTree(template), properties, "The node of the template is another one now");
    }

    @ParameterizedTest
    @CsvSource({TOPIC + ", true", "AWS::SQS::Queue, false", "AWS::SSM::Parameter, false",
            "AWS::AppConfig::Deployment, false", "AWS::SNS::Subscription, false"})
    void theSchemaOfATypeSaysWhetherItGetsTheTagsOfCloudFormationItself(String type, boolean given) {
        Map<String, String> own = Map.of("aws:cloudformation:stack-name", "stack");

        assertEquals(given ? own : Map.of(), CfnStackTags.own(type, own));
    }

    @Test
    void anUndoMayWriteEveryTagThatCloudFormationGives() {
        CloudFormationTemplateEngine ofAStack = new CloudFormationTemplateEngine("000000000000", "us-east-1", "stack",
                "arn:aws:cloudformation:us-east-1:000000000000:stack/stack/1", Map.of(), Map.of(), Map.of(), Map.of(),
                Map.of(), MAPPER, name -> null, value -> value);
        StackResource topic = new StackResource();
        topic.setLogicalId("Topic");
        ProvisionContext context = new ProvisionContext(ofAStack, "us-east-1", "000000000000", "stack", null);

        assertEquals(context.stackOwnTags(topic).keySet(), CfnStackTags.ownKeys(TOPIC));
        assertEquals(CfnStackTags.ownKeys(TOPIC), CfnStackTags.ownKeys("AWS::SSM::Parameter"));
        assertEquals(Set.of(), CfnStackTags.ownKeys("AWS::SQS::Queue"));
    }

    @Test
    void aResourceWithoutPropertiesGetsThemAndAStackWithoutTagsChangesNothing() {
        assertEquals(MAPPER.readTree("{\"Tags\": [{\"Key\": \"Team\", \"Value\": \"blue\"}]}"),
                CfnStackTags.merged(TOPIC, null, TEAM, engine));
        assertNull(CfnStackTags.merged(TOPIC, null, Map.of(), engine));
        JsonNode properties = MAPPER.readTree("{\"Tags\": {\"Ref\": \"Other\"}}");
        assertSame(properties, CfnStackTags.merged(TOPIC, properties, Map.of(), engine));
    }

    /** The engine would put a secret in the place of the first three, and call the two after them. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            Team                      | {{resolve:secretsmanager:db}}
            {{resolve:ssm:/key}}      | blue
            Team                      | of {{resolve:ssm-secure:/key:1}}
            Ref                       | Password
            Fn::Sub                   | ${Password}
            aws:cloudformation:stack  | other
            AWS:team                  | blue
            floci:override-id         | one-id
            _custom_id_               | one-id
            """)
    void aTagThatIsNoPlainTextInATemplateIsNotPassedOn(String key, String value) {
        assertEquals(Map.of("Cost", "1"), CfnStackTags.of(TOPIC, Map.of(key, value, "Cost", "1"), null));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '\0', value = {
            TOPIC + "|{\"Tags\": [{\"Key\": \"team\", \"Value\": \"x\"}, {\"Key\": \"aws:team\", \"Value\": \"x\"}]}",
            TOPIC + "|{\"Tags\": {\"Fn::If\": [\"Yes\", [{\"Key\": {\"Fn::Join\": [\"\", [\"AWS\", \":team\"]]}}], []]}}",
            "AWS::SSM::Parameter|{\"Tags\": {\"aws:cloudformation:stack-name\": \"other\"}}",
            "AWS::EC2::CapacityReservation|{\"TagSpecifications\": [{\"ResourceType\": \"capacity-reservation\", "
                    + "\"Tags\": [{\"Key\": \"aws:team\", \"Value\": \"x\"}]}]}"})
    void aTemplateCannotGiveATagOnlyAwsMayGive(String type, String properties) {
        CloudFormationTemplateEngine yes = new CloudFormationTemplateEngine("000000000000", "us-east-1", "stack",
                "stack-id", Map.of(), Map.of(), Map.of(), Map.of("Yes", true), Map.of(), MAPPER, name -> null,
                value -> value);

        assertEquals("aws: prefixed tag key names are not allowed for external use.", assertThrows(AwsException.class,
                () -> CfnStackTags.requireTemplateTags(type, MAPPER.readTree(properties), yes)).getMessage());
    }

    @Test
    void anyOtherTagOfATemplateIsLeftToTheService() {
        for (String properties : List.of("{}", "{\"Tags\": null}", "{\"Tags\": []}",
                "{\"Tags\": [{\"Key\": \"team\", \"Value\": \"aws:x\"}, {\"Value\": \"aws:x\"}, \"aws:x\"]}",
                "{\"DisplayName\": \"aws:x\"}")) {
            CfnStackTags.requireTemplateTags(TOPIC, MAPPER.readTree(properties), engine);
        }
        CfnStackTags.requireTemplateTags(TOPIC, null, engine);
        CfnStackTags.requireTemplateTags("AWS::SNS::Subscription", MAPPER.readTree("{\"Tags\": {\"aws:x\": \"\"}}"),
                engine);
    }

    @Test
    void aResourceKeepsWhichTagsItWasGiven() {
        StackResource resource = resource(TOPIC);
        assertEquals(Map.of(), CfnStackTags.given(resource));
        assertTrue(changes(resource, TEAM, "{}"), "A resource of before gets the tags");

        CfnStackTags.remember(resource, CfnStackTags.of(TOPIC, TEAM, resource));

        assertEquals(TEAM, CfnStackTags.given(resource));
        assertFalse(changes(resource, TEAM, "{}"));
        assertTrue(changes(resource, Map.of("Team", "red"), "{}"));
        assertTrue(changes(resource, Map.of(), "{}"));

        CfnStackTags.remember(resource, Map.of());

        assertFalse(resource.getAttributes().containsKey(CfnStackTags.GIVEN_ATTR));
    }

    @Test
    void aResourceMayHaveWhatAFailedUpdateAddedUntilTheNextOneGivesItsTags() {
        StackResource resource = resource(TOPIC);
        CfnStackTags.remember(resource, TEAM);

        CfnStackTags.tried(resource, Map.of("Team", "red", "Zone", "a"));

        assertEquals(TEAM, CfnStackTags.given(resource));
        assertEquals(Map.of("Team", "blue", "Zone", "a"), CfnStackTags.held(TOPIC, resource));

        CfnStackTags.remember(resource, TEAM);

        assertEquals(TEAM, CfnStackTags.held(TOPIC, resource));
    }

    @Test
    void aSecondFailedUpdateForgetsNothingThatTheFirstAdded() {
        StackResource resource = resource(TOPIC);
        CfnStackTags.remember(resource, TEAM);

        CfnStackTags.tried(resource, Map.of("Team", "red", "Zone", "a", "Stage", "one"));
        CfnStackTags.tried(resource, Map.of("Stage", "two"));

        assertEquals(TEAM, CfnStackTags.given(resource));
        // The second one was to take the tag that was given, so its undo has to give it again.
        assertEquals(Map.of("Zone", "a", "Stage", "two"), CfnStackTags.attempted(resource));
        assertEquals(Map.of("Team", "blue", "Zone", "a", "Stage", "two"), CfnStackTags.held(TOPIC, resource));

        CfnStackTags.tried(resource, TEAM);

        assertEquals(Map.of("Team", "blue", "Zone", "a", "Stage", "two"), CfnStackTags.held(TOPIC, resource));
    }

    @Test
    void aResourceThatOnlyGetsTagsWhenItIsMadeHasNoneOfAFailedUpdate() {
        StackResource resource = resource(KEY_PAIR);
        CfnStackTags.remember(resource, TEAM);

        CfnStackTags.tried(resource, Map.of("Zone", "a"));

        assertEquals(TEAM, CfnStackTags.held(KEY_PAIR, resource));
    }

    @Test
    void aResourceThatOnlyGetsTagsWhenItIsMadeKeepsThoseItHas() {
        StackResource resource = resource(KEY_PAIR);
        CfnStackTags.remember(resource, TEAM);

        assertFalse(changes(resource, Map.of("Team", "red"), "{}"));
        assertEquals(TEAM, CfnStackTags.of(KEY_PAIR, Map.of("Team", "red"), resource));
        assertEquals(Map.of("Team", "red"), CfnStackTags.of(KEY_PAIR, Map.of("Team", "red"), null));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            AWS::SNS::Topic               | {"Tags": [{"Key": "Team", "Value": "own"}]} | false
            AWS::SNS::Topic               | {"Tags": [{"Key": {"Ref": "Key"}, "Value": "own"}]} | false
            AWS::SNS::Topic               | {"Tags": {"Fn::FindInMap": ["Tags", "of", "all"]}} | false
            AWS::SNS::Topic               | {"Tags": [{"Key": "A", "Value": "own"}]} | true
            AWS::SNS::Topic               | {"Tags": [{"Fn::If": ["No", {"Key": "Team", "Value": "own"}, {"Ref": "AWS::NoValue"}]}]} | true
            AWS::SSM::Parameter           | {"Tags": {"Team": "own"}} | false
            AWS::EC2::CapacityReservation | {"TagSpecifications": [{"ResourceType": "capacity-reservation", "Tags": [{"Key": "Team", "Value": "own"}]}]} | false
            """)
    void aTagOfTheTemplateHidesTheChangeOfTheOneOfTheStack(String type, String properties, boolean changes) {
        StackResource resource = resource(type);
        CfnStackTags.remember(resource, TEAM);
        JsonNode template = MAPPER.readTree(properties);

        assertEquals(changes, CfnStackTags.changes(resource, Map.of("Team", "red"), template, engine));
        assertTrue(CfnStackTags.changes(resource, Map.of("Team", "red", "New", "1"), template, engine));

        JsonNode before = CfnStackTags.merged(type, template, TEAM, engine);
        JsonNode now = CfnStackTags.merged(type, template, Map.of("Team", "red"), engine);
        PropertyChanges unchanged = PropertyChanges.between(type, true, before, now, template, template, false);
        assertEquals(changes, !CfnStackTags.withMoved(unchanged, type, TEAM, Map.of("Team", "red")).changed()
                .isEmpty());
    }

    @Test
    void onlyOtherTagsOfTheStackMoveAPropertyTheTemplateLeavesAsItIs() {
        JsonNode template = MAPPER.readTree("{\"TopicName\": \"t\", \"Tags\": [{\"Key\": \"A\", \"Value\": \"b\"}]}");
        JsonNode before = CfnStackTags.merged(TOPIC, template, TEAM, engine);
        JsonNode now = CfnStackTags.merged(TOPIC, template, Map.of("Team", "red"), engine);
        PropertyChanges changes = PropertyChanges.between(TOPIC, true, before, now, template, template, false);
        assertEquals(Set.of("TopicName", "Tags"), changes.unchanged());

        assertSame(changes, CfnStackTags.withMoved(changes, TOPIC, TEAM, TEAM));
        PropertyChanges moved = CfnStackTags.withMoved(changes, TOPIC, TEAM, Map.of("Team", "red"));

        assertEquals(List.of(Kind.UNCHANGED, Kind.CHANGED), List.of(moved.kindOf("TopicName"), moved.kindOf("Tags")));
        assertFalse(moved.requiresReplacement());
    }

    private boolean changes(StackResource resource, Map<String, String> stackTags, String properties) {
        return CfnStackTags.changes(resource, stackTags, MAPPER.readTree(properties), engine);
    }

    private static StackResource resource(String type) {
        StackResource resource = new StackResource();
        resource.setResourceType(type);
        return resource;
    }
}
