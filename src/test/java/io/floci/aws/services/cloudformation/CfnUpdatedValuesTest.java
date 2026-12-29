package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnHandlerRequests.Grant;
import io.floci.aws.services.cloudformation.CfnHandlerRequests.Need;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CfnUpdatedValuesTest {

    private static final String REGION = "us-east-1";
    private static final String SHARE = "AWS::RAM::ResourceShare";
    private static final String ALARM = "AWS::CloudWatch::Alarm";

    /**
     * Each key of the table refuses the request of an update that changes what it reads, and none of one that leaves it
     * as it is. Where another request does as well, as an Auto Scaling group's target groups are attached by either of
     * two, that one is denied.
     */
    @TestFactory
    Stream<DynamicTest> aKeyRefusesTheUpdateThatChangesWhatItReads() throws IOException {
        JsonNode keys = json("aws/request-condition-keys.json");
        return json("aws/cfn-handler-requests.json").path("types").propertyNames().stream()
                .flatMap(type -> CfnHandlerRequests.changing(type).stream().flatMap(need -> need.changed().entrySet()
                        .stream().filter(read -> writes(type, read.getValue(), need))
                        .map(read -> DynamicTest.dynamicTest(type + " " + need.action() + " " + read.getKey(),
                                () -> refusesTheChange(keys, type, need, read.getKey(), read.getValue())))));
    }

    /** Whether the update of a property makes the request, which may be of another one alone and have it too. */
    private static boolean writes(String type, String property, Need need) {
        return writing(type, CfnPropertyValues.property(property), need).contains(need);
    }

    private static List<Need> writing(String type, String property, Need need) {
        Grant grant = grant(type, property, need.action());
        List<Need> granting = CfnHandlerRequests.needs(type, property, grant);
        return granting.isEmpty() ? CfnHandlerRequests.writing(type, property, grant) : granting;
    }

    private static Grant grant(String type, String property, String action) {
        return CfnHandlerRequests.entries(type, property, action) == Grant.DROP ? Grant.DROP : Grant.GIVE;
    }

    private static void refusesTheChange(JsonNode keys, String type, Need need, String member, String property) {
        String path = member.replace("[]", "");
        JsonNode inputs = keys.path("inputMembers").path(need.call());
        // A key read from the names of the request's own members is given by the one whose presence is its value.
        JsonNode present = keys.path("memberValues").path(need.call());
        List<String> reading = keys.path("members").path(need.call()).properties().stream()
                .filter(key -> key.getValue().valueStream().map(JsonNode::stringValue)
                        .map(wire -> inputs.path(wire).asString(wire).replace(".*", ""))
                        .anyMatch(wire -> wire.equals(path) || wire.startsWith(path + ".")
                                || path.endsWith("#") && wire.startsWith(path)
                                || wire.equals("*()") && present.path(key.getKey()).has(path)))
                .map(Map.Entry::getKey).toList();
        assertFalse(reading.isEmpty());
        String whole = CfnPropertyValues.property(property);
        Stream<String> others = writing(type, whole, need).stream().map(Need::action)
                .filter(action -> !action.equals(need.action()))
                .map(action -> "{\"Effect\": \"Deny\", \"Action\": \"" + action + "\", \"Resource\": \"*\"}");
        String deny = allowed() + "," + Stream.concat(others, reading.stream().map(key -> """
                        {"Effect": "Deny", "Action": "%s", "Resource": "*", "Condition": {"Null": {"%s": "false"}}}"""
                        .formatted(need.action(), key))).collect(Collectors.joining(","));
        boolean onOrOff = keys.path("memberTypes").path(need.call()).properties().stream()
                .anyMatch(wire -> inputs.path(wire.getKey()).asString(wire.getKey()).replace(".*", "").equals(path)
                        && "boolean".equals(wire.getValue().stringValue()));
        boolean arn = keys.path("keyTypes").path(reading.getFirst()).path(0).asString("").endsWith("ARN");
        JsonNode resource = keys.path("arnKeyResources").path(need.call()).path(reading.getFirst());
        String form = switch (member) {
            case "SubnetMappings" -> "[{\"SubnetId\": \"%s\"}]";
            case "TrafficSources" -> "[{\"Identifier\": \"%s\", \"Type\": \"elb\"}]";
            case "LaunchTemplate" -> "{\"LaunchTemplateId\": \"lt-1\", \"Version\": \"%s\"}";
            case "MixedInstancesPolicy" -> "{\"LaunchTemplate\": {\"Overrides\": [{\"InstanceType\": \"%s\"}]}}";
            case "Listeners" -> "[{\"Protocol\": \"%s\"}]";
            case "Targets" -> "[{\"Arn\": \"arn:aws:sqs:us-east-1:000000000000:%s\"}]";
            case "EventPattern#" -> "{\"source\": [\"%s\"]}";
            case "RuleDefinition#" -> "{\"LogGroupNames\": [\"%s\"], \"LogGroupARNs\": [\"%<s\"]}";
            case "taskDefinition" -> "\"arn:aws:ecs:us-east-1:000000000000:task-definition/a:%s\"";
            case "serviceConnectConfiguration.namespace" ->
                    "\"arn:aws:servicediscovery:us-east-1:000000000000:namespace/ns-%s\"";
            case "routingConfiguration[].stateMachineVersionArn" ->
                    "\"arn:aws:states:us-east-1:000000000000:stateMachine:a:%s\"";
            case "AddReplicaRegions" -> "[{\"Region\": \"us-west-%s\"}]";
            default -> resource.path("namespace").asString("").equals("kms")
                    ? "\"arn:aws:kms:us-east-1:000000000000:key/%s\""
                    : arn && !resource.has("each") ? "\"arn:aws:sns:us-east-1:000000000000:%s\"" : "\"%s\"";
        };
        String list = CfnHandlerRequests.whole(property);
        JsonNode one = tree(inEntry(property, form.formatted(onOrOff ? "false" : "1")));
        JsonNode other = tree(inEntry(property, form.formatted(onOrOff ? "true" : "2")));
        Grant grant = grant(type, whole, need.action());

        assertThrows(AwsException.class, () -> update(deny, type, whole, grant, only(list, one), only(list, other)),
                type + " " + need.action() + " " + member + " " + reading);
        assertDoesNotThrow(() -> update(deny, type, whole, grant, only(list, one), only(list, one)));
        assertDoesNotThrow(() -> update(deny, type, whole, grant, name -> null, name -> null));
    }

    /** The name of an API and the format of a log are one value with their commas; an endpoint's types are a list. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            RestApi | Name | {"Name": "orders, returns"} | ApiName | orders, returns | ' returns'
            RestApi | EndpointConfiguration | {"EndpointConfiguration": {"Types": "REGIONAL,PRIVATE"}} | EndpointType \
                | PRIVATE | EDGE
            Stage | AccessLogSetting | {"AccessLogSetting": {"Format": "$context.requestId,$context.status"}} \
                | AccessLoggingFormat | $context.requestId,$context.status | $context.status
            """)
    void aChangeByAPathHasTheWholeValueUnlessItIsAList(String type, String property, String properties,
                                                       String key, String held, String other) {
        String deny = allowed() + """
                ,{"Effect": "Deny", "Action": "apigateway:PATCH", "Resource": "*",
                 "Condition": {"ForAnyValue:StringEquals": {"apigateway:Request/%s": "%s"}}}""";
        Function<String, JsonNode> after = CfnPropertyValues.given(tree(properties), UnaryOperator.identity());

        assertThrows(AwsException.class, () -> update(deny.formatted(key, held), "AWS::ApiGateway::" + type, property,
                Grant.GIVE, name -> null, after));
        assertDoesNotThrow(() -> update(deny.formatted(key, other), "AWS::ApiGateway::" + type, property,
                Grant.GIVE, name -> null, after));
    }

    /** A request names the launch template whole, so the version that stays comes with the template that changes. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            LaunchTemplate | {"LaunchTemplateId": "%s", "Version": "%s"}
            MixedInstancesPolicy | {"LaunchTemplate": {"LaunchTemplateSpecification": {"LaunchTemplateId": "%s", \
                "Version": "%s"}}}
            """)
    void aGroupsNextLaunchTemplateIsCheckedWithItsVersion(String property, String value) {
        String numbered = """
                {"Effect": "Allow", "Action": "autoscaling:*", "Resource": "*",
                 "Condition": {"Bool": {"autoscaling:LaunchTemplateVersionSpecified": "true"}}}""";
        String type = "AWS::AutoScaling::AutoScalingGroup";
        for (String version : List.of("3", "$Latest", "$Default")) {
            Executable change = () -> update(numbered, type, property, Grant.GIVE,
                    only(property, tree(value.formatted("lt-1", version))),
                    only(property, tree(value.formatted("lt-2", version))));
            if ("3".equals(version)) {
                assertDoesNotThrow(change);
            } else {
                assertThrows(AwsException.class, change);
            }
        }
    }

    /** A request takes one attribute of an instance, so what may give it one may not give it another in one update. */
    @Test
    void eachAttributeIsARequestOfItsOwn() {
        String type = "AWS::EC2::Instance";
        String change = "ec2:ModifyInstanceAttribute";
        Function<String, JsonNode> before = Map.of("DisableApiTermination", text("true"), "EbsOptimized",
                text("true"))::get;
        Function<String, JsonNode> after = Map.of("DisableApiTermination", text("false"), "EbsOptimized",
                text("false"))::get;
        String mayOptimize = onlyWith("Allow", change, "StringEquals", "EbsOptimized");

        assertDoesNotThrow(() -> update(mayOptimize, type, "EbsOptimized", Grant.GIVE, before, after));
        assertThrows(AwsException.class,
                () -> update(mayOptimize, type, "DisableApiTermination", Grant.GIVE, before, after));
        assertDoesNotThrow(() -> update(mayOptimize + "," + onlyWith("Allow", change, "StringEquals",
                "DisableApiTermination"), type, "DisableApiTermination", Grant.GIVE, before, after));
        assertThrows(AwsException.class, () -> update(allowed() + "," + onlyWith("Deny", change, "StringNotEquals",
                "EbsOptimized"), type, "DisableApiTermination", Grant.GIVE, before, after));
    }

    /** The groups of an instance are an attribute too, and a property that is taken away gives a value not known. */
    @Test
    void anAttributeWithoutAKnownValueIsNoOther() {
        String type = "AWS::EC2::Instance";
        String change = "ec2:ModifyInstanceAttribute";
        String mayOptimize = onlyWith("Allow", change, "StringEquals", "EbsOptimized");
        Function<String, JsonNode> none = name -> null;

        assertThrows(AwsException.class, () -> update(mayOptimize, type, "SecurityGroupIds", Grant.GIVE,
                only("SecurityGroupIds", tree("[\"sg-1\"]")), only("SecurityGroupIds", tree("[\"sg-2\"]"))));
        assertDoesNotThrow(() -> update(mayOptimize, type, "EbsOptimized", Grant.TAKE,
                only("EbsOptimized", text("true")), none));
    }

    /** Each part of a property that gives several attributes is one. */
    @Test
    void eachPartThatIsAnAttributeIsARequestOfItsOwn() {
        String type = "AWS::EC2::Subnet";
        String options = "PrivateDnsNameOptionsOnLaunch";
        String change = "ec2:ModifySubnetAttribute";
        Function<String, JsonNode> after = Map.of(options + "/HostnameType", text("resource-name"),
                options + "/EnableResourceNameDnsARecord", text("true"))::get;
        String mayName = onlyWith("Allow", change, "StringEquals", "PrivateDnsHostnameTypeOnLaunch", "resource-name");

        assertDoesNotThrow(() -> update(mayName, type, options, Grant.GIVE, name -> null,
                only(options + "/HostnameType", text("resource-name"))));
        assertThrows(AwsException.class, () -> update(mayName, type, options, Grant.GIVE, name -> null, after));
    }

    private static String onlyWith(String effect, String action, String operator, String attribute) {
        return onlyWith(effect, action, operator, attribute, "false");
    }

    private static String onlyWith(String effect, String action, String operator, String attribute, String value) {
        return """
                {"Effect": "%s", "Action": "%s", "Resource": "*", "Condition": {"%s": {"ec2:Attribute/%s": "%s"}}}"""
                .formatted(effect, action, operator, attribute, value);
    }

    /**
     * The list that {@code property} is one of each entry of, as {@code Sources[]/Auth/Type} or, of a list further in,
     * {@code Tasks[]/Containers[]/Image}, or the value alone.
     */
    private static String inEntry(String property, String value) {
        String[] listed = property.split("\\[]/", 2);
        return listed.length == 1 ? value : "[" + at(listed[1], value) + "]";
    }

    private static String at(String place, String value) {
        String held = inEntry(place, value);
        for (String step : List.of(place.split("\\[]/", 2)[0].split("/")).reversed()) {
            held = "{\"" + step + "\": " + held + "}";
        }
        return held;
    }

    /** Principals are given and taken away one by one, and the actions of an alarm are put as a whole. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            AWS::RAM::ResourceShare | Principals   | ram:AssociateResourceShare    | ram:RequestedPrincipals | 1,2 | 1,2,3 | 3
            AWS::RAM::ResourceShare | Principals   | ram:DisassociateResourceShare | ram:RequestedPrincipals | 1,2 | 2,3   | 1
            AWS::CloudWatch::Alarm  | AlarmActions | cloudwatch:PutMetricAlarm     | cloudwatch:AlarmActions | 1,2 | 1,2,3 | 1,2,3
            AWS::CloudWatch::Alarm  | AlarmActions | cloudwatch:PutMetricAlarm     | cloudwatch:AlarmActions | 1,2 | 2     | 2
            """)
    void aKeyIsCheckedOnTheEntriesTheRequestIsAbout(String type, String property, String action, String key,
                                                    String before, String after, String checked) {
        Grant grant = grant(type, property, action);
        for (String entry : List.of("1", "2", "3")) {
            String deny = allowed() + """
                    ,{"Effect": "Deny", "Action": "%s", "Resource": "*",
                      "Condition": {"ForAnyValue:StringEquals": {"%s": "%s"}}}""".formatted(action, key, entry);
            Runnable update = () -> update(deny, type, property, grant, only(property, text(before)),
                    only(property, text(after)));
            if (List.of(checked.split(",")).contains(entry)) {
                assertThrows(AwsException.class, update::run, entry);
            } else {
                assertDoesNotThrow(update::run, entry);
            }
        }
    }

    /**
     * An update is checked on what it adds to a property or takes away, and not on what the property keeps: of three,
     * the resource had the first two and gets the last two, or the last where the property has one.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            EC2::VPCEndpoint | SubnetIds | GIVE | "%s" | subnet/%s | 1,3
            EC2::VPCEndpoint | SecurityGroupIds | GIVE | "%s" | security-group/%s | 1,3
            EC2::TransitGatewayAttachment | SubnetIds | GIVE | "%s" | subnet/%s | 1,3
            ElastiCache::ReplicationGroup | UserGroupIds | GIVE | "%s" | usergroup:%s | 3
            ElastiCache::UserGroup | UserIds | GIVE | "%s" | user:%s | 1,3
            MemoryDB::ACL | UserNames | GIVE | "%s" | user/%s | 1,3
            RAM::ResourceShare | PermissionArns | GIVE | "arn:aws:ram::aws:permission/%s" | permission/%s | 3
            EC2::Instance | Volumes | GIVE | {"VolumeId": "%s", "Device": "/dev/sdf"} | volume/%s | 3
            EC2::Instance | Volumes | DROP | {"VolumeId": "%s", "Device": "/dev/sdf"} | volume/%s | 1
            AccessAnalyzer::Analyzer | ArchiveRules | GIVE | {"RuleName": "%s"} | archive-rule/%s | 3
            AccessAnalyzer::Analyzer | ArchiveRules | DROP | {"RuleName": "%s"} | archive-rule/%s | 1
            SES::Tenant | ResourceAssociations | GIVE \
            | {"ResourceArn": "arn:aws:ses:us-east-1:000000000000:template/%s"} | template/%s | 3
            SES::Tenant | ResourceAssociations | DROP \
            | {"ResourceArn": "arn:aws:ses:us-east-1:000000000000:template/%s"} | template/%s | 1
            CodePipeline::Pipeline | DisableInboundStageTransitions | GIVE | {"StageName": "%s"} | :*/%s | 3
            CodePipeline::Pipeline | DisableInboundStageTransitions | DROP | {"StageName": "%s"} | :*/%s | 1
            Kinesis::Stream | StreamEncryption. | GIVE | {"EncryptionType": "KMS", "KeyId": "%s"} | key/%s | 3
            Kinesis::Stream | StreamEncryption. | DROP | {"EncryptionType": "KMS", "KeyId": "%s"} | key/%s | 1
            SES::ConfigurationSet | DeliveryOptions. | GIVE | {"SendingPoolName": "%s"} | dedicated-ip-pool/%s | 3
            SES::EmailIdentity | ConfigurationSetAttributes. | GIVE | {"ConfigurationSetName": "%s"} \
            | configuration-set/%s | 3
            """)
    void anUpdateIsCheckedOnWhatItAddsAndTakesAway(String type, String property, Grant grant, String entry,
                                                   String resource, String checked) {
        String name = property.replace(".", "");
        String several = "{\"" + name + "\": " + (name.equals(property) ? "[" + entry + ", " + entry + "]" : entry) + "}";
        Function<String, JsonNode> before = given(several.formatted("n1", "n2"));
        Function<String, JsonNode> after = given(name.equals(property) ? several.formatted("n2", "n3")
                : several.formatted("n3"));
        for (String each : List.of("1", "2", "3")) {
            String deny = allowed() + ",{\"Effect\": \"Deny\", \"Action\": \"*\", \"Resource\": \"arn:aws:*"
                    + resource.formatted("n" + each) + "\"}";
            Runnable update = () -> update(deny, "AWS::" + type, name, grant, before, after);
            if (List.of(checked.split(",")).contains(each)) {
                assertThrows(AwsException.class, update::run, each);
            } else {
                assertDoesNotThrow(update::run, each);
            }
        }
    }

    /** A volume on another device is attached again, and is not one that the update takes away. */
    @Test
    void anEntryWithAnotherValueIsAddedAndNotTaken() {
        String volume = "{\"Volumes\": [{\"VolumeId\": \"vol-1\", \"Device\": \"/dev/%s\"}]}";
        String deny = allowed() + """
                ,{"Effect": "Deny", "Action": "*", "Resource": "arn:aws:ec2:*:volume/vol-1"}""";
        String type = "AWS::EC2::Instance";

        assertThrows(AwsException.class, () -> update(deny, type, "Volumes", Grant.GIVE,
                given(volume.formatted("sdf")), given(volume.formatted("sdg"))));
        assertDoesNotThrow(() -> update(deny, type, "Volumes", Grant.DROP, given(volume.formatted("sdf")),
                given(volume.formatted("sdg"))));
    }

    /** The rollback attaches the volume that the update took away. */
    @Test
    void anUndoAddsWhatTheUpdateTook() {
        String type = "AWS::EC2::Instance";
        CfnUpdatedValues undone = CfnUpdatedValues.undoing(new CfnUpdatedValues(
                given("{\"Volumes\": [{\"VolumeId\": \"vol-1\"}]}"), given("{\"Volumes\": [{\"VolumeId\": \"vol-2\"}]}"),
                false).undo(type));
        String deny = allowed() + """
                ,{"Effect": "Deny", "Action": "ec2:%s", "Resource": "arn:aws:ec2:*:volume/%s"}""";

        assertTrue(undone.gives(type, "Volumes"));
        assertThrows(AwsException.class, () -> update(deny.formatted("AttachVolume", "vol-1"), type, "Volumes",
                Grant.GIVE, undone));
        assertDoesNotThrow(() -> update(deny.formatted("AttachVolume", "vol-2"), type, "Volumes", Grant.GIVE, undone));
        assertThrows(AwsException.class, () -> update(deny.formatted("DetachVolume", "vol-2"), type, "Volumes",
                Grant.DROP, undone));
    }

    /** A key that takes one entry of a list by its name is checked on the value that entry gets. */
    @Test
    void aKeyOfOneEntryIsCheckedWithItsNewValue() {
        String type = "AWS::CodeBuild::Project";
        String variables = "Environment/EnvironmentVariables";
        String deny = allowed() + """
                ,{"Effect": "Deny", "Action": "codebuild:UpdateProject", "Resource": "*",
                  "Condition": {"StringEquals": {"codebuild:environment.environmentVariables/MODE.value": "2"}}}""";
        String form = """
                [{"Name": "OTHER", "Value": "2"}, {"Name": "MODE", "Value": "%s"}]""";

        assertThrows(AwsException.class, () -> update(deny, type, "Environment", Grant.GIVE,
                only(variables, tree(form.formatted("1"))), only(variables, tree(form.formatted("2")))));
        assertDoesNotThrow(() -> update(deny, type, "Environment", Grant.GIVE,
                only(variables, tree(form.formatted("1"))), only(variables, tree(form.formatted("3")))));
        assertTrue(CfnUpdatedValues.undoing(new CfnUpdatedValues(only(variables, tree(form.formatted("2"))),
                only(variables, tree(form.formatted("1"))), false).undo(type)).gives(type, "Environment"));
    }

    @Test
    void aListInAnotherOrderAndASwitchGivenAsTextAreNoChange() {
        assertFalse(new CfnUpdatedValues(only("AlarmActions", text("1,2")), only("AlarmActions", tree("[\"2\", \"1\"]")),
                false).gives(ALARM, "AlarmActions"));
        assertFalse(new CfnUpdatedValues(only("AllowExternalPrincipals", tree("true")),
                only("AllowExternalPrincipals", text("true")), false).gives(SHARE, "AllowExternalPrincipals"));
        assertTrue(new CfnUpdatedValues(only("AllowExternalPrincipals", tree("false")),
                only("AllowExternalPrincipals", text("true")), false).gives(SHARE, "AllowExternalPrincipals"));
    }

    /** A resource provisioned again after a failed undo is given all it has, as nothing says what it is left with. */
    @Test
    void whatIsWrittenAgainIsGivenWithoutAChange() {
        CfnUpdatedValues again = new CfnUpdatedValues(only("Principals", text("1")), only("Principals", text("1")),
                true);

        assertTrue(again.gives(SHARE, "Principals"));
        assertTrue(CfnUpdatedValues.undoing(again.undo(SHARE)).gives(SHARE, "Principals"));
    }

    /** The rollback gives back what the update took away, and takes away what it gave. */
    @Test
    void anUndoGivesTheFormerValues() {
        assertTrue(undo("AuthType", "NONE", "AWS_IAM", "AWS::Lambda::Url"));
        assertTrue(undo("Principals", "1,2", "1", SHARE));
        assertFalse(undo("Principals", "1", "1,2", SHARE));
        assertFalse(undo("Principals", null, "1", SHARE));
        assertNull(new CfnUpdatedValues(name -> null, only("Principals", text("1")), false).undo(SHARE));
        assertNull(new CfnUpdatedValues(only("Name", text("a")), only("Name", text("b")), false).undo(SHARE));
        assertFalse(CfnUpdatedValues.undoing(null).gives(SHARE, "Principals"));
        assertEquals("{\"Principals\":{\"after\":\"1\",\"before\":\"2\"}}",
                new CfnUpdatedValues(only("Principals", text("1")), only("Principals", text("2")), false).undo(SHARE));
    }

    /** PutMethod without an authorizationType makes a method open; one an update leaves as it is may have any. */
    @Test
    void aTypeThatIsTakenAwayIsTheDefaultOne() {
        String deny = allowed() + """
                ,{"Effect": "Deny", "Action": "apigateway:*", "Resource": "*",
                 "Condition": {"StringEquals": {"apigateway:Request/RouteAuthorizationType": "NONE"}}}""";
        String type = "AWS::ApiGateway::Method";
        String property = "AuthorizationType";
        Function<String, JsonNode> signed = only(property, text("AWS_IAM"));
        Function<String, JsonNode> none = name -> null;

        assertThrows(AwsException.class, () -> update(deny, type, property, Grant.TAKE, signed, none));
        assertDoesNotThrow(() -> update(deny, type, property, Grant.GIVE, none, signed));
        assertDoesNotThrow(() -> update(deny, type, "ApiKeyRequired", Grant.GIVE, signed, signed));
        assertDoesNotThrow(() -> update(deny, type, "ApiKeyRequired", Grant.GIVE, none, none));

        CfnHandlerAccess access = new CfnHandlerAccess(CfnResourceAccesses.enforcing(
                "{\"Version\": \"2012-10-17\", \"Statement\": [" + deny + "]}"));
        Map<String, List<Grant>> written = Map.of(property, List.of(Grant.TAKE));
        CfnUpdatedValues undone = CfnUpdatedValues.undoing(new CfnUpdatedValues(none, signed, false).undo(type));
        assertThrows(AwsException.class, () -> access.requireWritten(type, written, null, UnaryOperator.identity(), "a",
                Map.of(), undone, REGION));
    }

    /** UpdateWebhook changes the webhook a project has, so the first is made with the keys of CreateWebhook. */
    @Test
    void theFirstWebhookOfAProjectIsMadeOnlyByWhoMayCreateOne() {
        String type = "AWS::CodeBuild::Project";
        String deny = allowed() + """
                ,{"Effect": "Deny", "Action": "codebuild:*", "Resource": "*",
                 "Condition": {"StringEquals": {"codebuild:scopeConfiguration.scope": "GITHUB_GLOBAL"}}}""";
        String mayUpdate = "{\"Effect\": \"Allow\", \"Action\": \"codebuild:UpdateWebhook\", \"Resource\": \"*\"}";
        Function<String, JsonNode> none = name -> null;
        Function<String, JsonNode> off = triggers("false", "BUILD");
        Function<String, JsonNode> on = triggers("true", "BUILD");
        Function<String, JsonNode> batch = triggers("true", "BUILD_BATCH");

        for (Function<String, JsonNode> before : List.of(none, off)) {
            assertThrows(AwsException.class, () -> update(deny, type, "Triggers", Grant.GIVE, before, on));
            assertThrows(AwsException.class, () -> update(mayUpdate, type, "Triggers", Grant.GIVE, before, on));
            assertDoesNotThrow(() -> update(allowed(), type, "Triggers", Grant.GIVE, before, on));
        }
        assertDoesNotThrow(() -> update(mayUpdate, type, "Triggers", Grant.GIVE, on, batch));
        assertDoesNotThrow(() -> update(mayUpdate, type, "Triggers", Grant.TAKE, off, none));
    }

    /** "The policy enforces the VPC requirement when creating or updating projects." */
    @Test
    void aProjectIsUpdatedOnlyWithTheSettingAPolicyAsksFor() {
        String inVpc = """
                {"Effect": "Allow", "Action": "codebuild:UpdateProject", "Resource": "*",
                 "Condition": {"Null": {"codebuild:vpcConfig.vpcId": "false"}}}""";
        String noBuildspec = allowed() + """
                ,{"Effect": "Deny", "Action": "codebuild:UpdateProject", "Resource": "*",
                 "Condition": {"Null": {"codebuild:source.buildspec": "false"}}}""";
        String vpc = "\"VpcConfig\": {\"VpcId\": \"vpc-1\"}";
        String plain = "\"Source\": {\"Type\": \"NO_SOURCE\"}";

        assertDoesNotThrow(() -> updateProject(inVpc, "VpcConfig", "{" + plain + "}", "{" + vpc + "}"));
        assertDoesNotThrow(() -> updateProject(inVpc, "Description", "{" + vpc + "}",
                "{\"Description\": \"d\", " + vpc + "}"));
        assertThrows(AwsException.class, () -> updateProject(inVpc, "VpcConfig", "{" + vpc + "}", "{" + plain + "}"));
        assertThrows(AwsException.class, () -> updateProject(inVpc, "Description", "{}", "{\"Description\": \"d\"}"));
        assertThrows(AwsException.class, () -> updateProject(noBuildspec, "Source", "{" + plain + "}",
                "{\"Source\": {\"Type\": \"NO_SOURCE\", \"BuildSpec\": \"b\"}}"));
        assertDoesNotThrow(() -> updateProject(noBuildspec, "Source",
                "{\"Source\": {\"Type\": \"NO_SOURCE\", \"BuildSpec\": \"b\"}}", "{" + plain + "}"));
    }

    /** Updates a project that has {@code before} of its template to {@code after}, which changes {@code property}. */
    private static void updateProject(String statements, String property, String before, String after) {
        CfnUpdatedValues updated = new CfnUpdatedValues(changed(property, before), changed(property, after), false);
        new CfnHandlerAccess(CfnResourceAccesses.enforcing(
                "{\"Version\": \"2012-10-17\", \"Statement\": [" + statements + "]}")).requireWritten(
                "AWS::CodeBuild::Project", Map.of(property, List.of(Grant.GIVE)), tree(after),
                UnaryOperator.identity(), "p", Map.of(), updated, REGION);
    }

    /** What an update is told of {@code properties}: nothing but of the one that changes. */
    private static Function<String, JsonNode> changed(String property, String properties) {
        Function<String, JsonNode> all = given(properties);
        return name -> CfnPropertyValues.property(name).equals(property) ? all.apply(name) : null;
    }

    /** The rollback of an update that took the webhook away makes it again with all it had. */
    @Test
    void aWebhookTakenAwayIsMadeAgainOnlyByWhoMayCreateIt() {
        String type = "AWS::CodeBuild::Project";
        String deny = allowed() + """
                ,{"Effect": "Deny", "Action": "codebuild:*", "Resource": "*",
                 "Condition": {"StringEquals": {"codebuild:scopeConfiguration.scope": "GITHUB_GLOBAL"}}}""";
        String mayUpdate = "{\"Effect\": \"Allow\", \"Action\": \"codebuild:UpdateWebhook\", \"Resource\": \"*\"}";
        Function<String, JsonNode> none = name -> null;
        Function<String, JsonNode> on = triggers("true", "BUILD");
        JsonNode bare = tree("{\"Webhook\": true}");

        for (Function<String, JsonNode> taken : List.of(none, triggers("false", "BUILD"))) {
            assertThrows(AwsException.class, () -> undo(deny, type, on, taken));
            assertThrows(AwsException.class, () -> undo(mayUpdate, type, on, taken));
            assertDoesNotThrow(() -> undo(allowed(), type, on, taken));
        }
        assertThrows(AwsException.class,
                () -> undo(mayUpdate, type, name -> CfnPropertyValues.part(name, bare).get(""), none));
        assertDoesNotThrow(() -> undo(mayUpdate, type, on, triggers("true", "BUILD_BATCH")));
    }

    /** Undoes the change of a project's triggers from {@code before} to {@code after}. */
    private static void undo(String statements, String type, Function<String, JsonNode> before,
                             Function<String, JsonNode> after) {
        CfnUpdatedValues undone = CfnUpdatedValues.undoing(new CfnUpdatedValues(before, after, false).undo(type));
        assertTrue(undone.gives(type, "Triggers"));
        new CfnHandlerAccess(CfnResourceAccesses.enforcing("{\"Version\": \"2012-10-17\", \"Statement\": ["
                + statements + "]}")).requireGrants(type, Map.of("Triggers", List.of(Grant.GIVE)), null,
                UnaryOperator.identity(), "a", Map.of(), undone, REGION);
    }

    private static Function<String, JsonNode> triggers(String webhook, String buildType) {
        JsonNode triggers = tree("""
                {"Webhook": %s, "BuildType": "%s",
                 "ScopeConfiguration": {"Name": "a", "Scope": "GITHUB_GLOBAL"}}""".formatted(webhook, buildType));
        return name -> CfnPropertyValues.part(name, triggers).get("");
    }

    /**
     * A request that changes another property has what the SDK's model requires of it all the same, and so has the one
     * that undoes the change. Without its value, as in a record that an earlier version kept, nothing is decided by it.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            ApiGateway::Method | ApiKeyRequired | AuthorizationType | apigateway:Request/RouteAuthorizationType | "NONE"
            ApiGateway::Method | ApiKeyRequired | AuthorizationType | apigateway:Request/RouteAuthorizationType \
              | "AWS_IAM"
            CodeBuild::SourceCredential | Username | ServerType | codebuild:serverType | "GITHUB"
            CodeBuild::SourceCredential | Username | AuthType | codebuild:authType | "BASIC_AUTH"
            ECS::Cluster | CapacityProviders | DefaultCapacityProviderStrategy | ecs:capacity-provider \
              | [{"CapacityProvider": "arn:aws:ecs:us-east-1:000000000000:capacity-provider/a"}]
            ECS::ClusterCapacityProviderAssociations | CapacityProviders | DefaultCapacityProviderStrategy \
              | ecs:capacity-provider | [{"CapacityProvider": "arn:aws:ecs:us-east-1:000000000000:capacity-provider/a"}]
            ElasticLoadBalancingV2::LoadBalancer | EnforceSecurityGroupInboundRulesOnPrivateLinkTraffic \
              | SecurityGroups | elasticloadbalancing:SecurityGroup | ["sg-1"]
            Oam::Link | LinkConfiguration | ResourceTypes | oam:ResourceTypes | ["AWS::Logs::LogGroup"]
            S3Tables::TableBucket | EncryptionConfiguration | EncryptionConfiguration/SSEAlgorithm \
              | s3tables:SSEAlgorithm | "aws:kms"
            SSM::ResourceDataSync | SyncSource | SyncType | ssm:SyncType | "SyncFromSource"
            WAFv2::LoggingConfiguration | RedactedFields | LogDestinationConfigs | wafv2:LogDestinationResource \
              | ["arn:aws:s3:::aws-waf-logs-a"]
            """)
    void aRequestHasWhatItRequiresThoughTheUpdateLeavesIt(String name, String changed, String left, String key,
                                                          String value) {
        String type = "AWS::" + name;
        JsonNode held = tree(value);
        JsonNode one = held.isArray() ? held.path(0) : held;
        String has = one.path("CapacityProvider").asString(one.asString(""));
        String deny = allowed() + """
                ,{"Effect": "Deny", "Action": "*", "Resource": "*",
                  "Condition": {"ForAnyValue:StringEquals": {"%s": "%s"}}}""";
        Function<String, JsonNode> none = property -> null;
        CfnUpdatedValues updated = new CfnUpdatedValues(none, none, only(left, held), false);

        assertFalse(updated.gives(type, left));
        for (CfnUpdatedValues each : List.of(updated, CfnUpdatedValues.undoing(updated.undo(type)))) {
            assertThrows(AwsException.class,
                    () -> update(deny.formatted(key, has), type, changed, Grant.GIVE, each));
            assertDoesNotThrow(() -> update(deny.formatted(key, "other"), type, changed, Grant.GIVE, each));
        }
        assertDoesNotThrow(() -> update(deny.formatted(key, has), type, changed, Grant.GIVE,
                new CfnUpdatedValues(none, none, false)));
    }

    /** What the model doesn't require of the request may be missing in one that changes another property. */
    @Test
    void aMemberThatTheRequestMayLeaveOutIsNotKnownOfWhatTheUpdateLeaves() {
        String deny = allowed() + """
                ,{"Effect": "Deny", "Action": "*", "Resource": "*",
                  "Condition": {"StringEquals": {"codebuild:username": "a"}}}""";
        Function<String, JsonNode> none = property -> null;
        CfnUpdatedValues updated = new CfnUpdatedValues(none, none, only("Username", text("a")), false);

        assertDoesNotThrow(() -> update(deny, "AWS::CodeBuild::SourceCredential", "Token", Grant.GIVE, updated));
    }

    @ParameterizedTest
    @CsvSource({"AWS::CodeBuild::SourceCredential, Token", "AWS::ElastiCache::ReplicationGroup, AuthToken"})
    void aSecretIsCheckedAndNotKept(String type, String property) {
        CfnUpdatedValues updated = new CfnUpdatedValues(only(property, text("former")), only(property, text("new")),
                false);

        assertTrue(updated.gives(type, property));
        assertNull(updated.undo(type));
    }

    private static boolean undo(String property, String before, String after, String type) {
        return CfnUpdatedValues.undoing(new CfnUpdatedValues(only(property, before == null ? null : text(before)),
                only(property, text(after)), false).undo(type)).gives(type, property);
    }

    private static void update(String statements, String type, String property, Grant grant,
                               Function<String, JsonNode> before, Function<String, JsonNode> after) {
        update(statements, type, property, grant, new CfnUpdatedValues(before, after, false));
    }

    private static void update(String statements, String type, String property, Grant grant, CfnUpdatedValues updated) {
        CfnHandlerAccess access = new CfnHandlerAccess(CfnResourceAccesses.enforcing(
                "{\"Version\": \"2012-10-17\", \"Statement\": [" + statements + "]}"));
        Map<String, List<Grant>> written = Map.of(property, List.of(grant));
        if (!CfnHandlerRequests.needs(type, property, grant).isEmpty()) {
            access.requireGrants(type, written, null, UnaryOperator.identity(), "a", Map.of(), updated, REGION);
        } else {
            access.requireWritten(type, written, null, UnaryOperator.identity(), "a", Map.of(), updated, REGION);
        }
    }

    private static String allowed() {
        return "{\"Effect\": \"Allow\", \"Action\": \"*\", \"Resource\": \"*\"}";
    }

    private static Function<String, JsonNode> only(String property, JsonNode value) {
        return name -> name.equals(property) ? value : null;
    }

    private static Function<String, JsonNode> given(String properties) {
        return CfnPropertyValues.given(tree(properties), UnaryOperator.identity());
    }

    private static JsonNode text(String value) {
        return JacksonConfig.jsonMapper().getNodeFactory().stringNode(value);
    }

    private static JsonNode tree(String json) {
        return JacksonConfig.jsonMapper().readTree(json);
    }

    private static JsonNode json(String resource) throws IOException {
        try (InputStream in = CfnUpdatedValuesTest.class.getClassLoader().getResourceAsStream(resource)) {
            return JacksonConfig.jsonMapper().readTree(in);
        }
    }
}
