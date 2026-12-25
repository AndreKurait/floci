package io.floci.aws.core.common;

import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RequestChecksFormTest {

    private static final String TOPIC = "arn:aws:sns:us-east-1:000000000000:topic";

    @Test
    void queryTagsHaveTheSameActionsResourcesAndContextsAsJsonTags() throws Exception {
        List<RequestChecks.Check> checks = checks("sns:CreateTopic", form("Name", "topic",
                "Tags.member.1.Key", "team", "Tags.member.1.Value", "ws"));

        assertEquals(json("sns:CreateTopic", """
                {"Name":"topic","Tags":[{"Key":"team","Value":"ws"}]}"""), checks);
        // Nothing says whether the topic is there, so each action is checked without its tags as the topic's and with.
        assertEquals(List.of("sns:CreateTopic", "sns:CreateTopic", "sns:TagResource", "sns:TagResource"),
                checks.stream().map(RequestChecks.Check::action).toList());
        assertEquals(List.of(List.of(), List.of("ws"), List.of(), List.of("ws")), checks.stream()
                .map(check -> check.context().getOrDefault("aws:ResourceTag/team", List.of())).toList());
        checks.forEach(check -> {
            assertEquals(TOPIC, check.resource());
            assertEquals(List.of("ws"), check.context().get("aws:RequestTag/team"));
            assertEquals(List.of("team"), check.context().get("aws:TagKeys"));
        });
    }

    @Test
    void repeatedParametersUseTheFirstValueWithoutChangingTheDispatchedForm() throws Exception {
        MultivaluedMap<String, String> request = form("Name", "topic", "Name", "other",
                "Tags.member.1.Key", "team", "Tags.member.1.Value", "ws", "Tags.member.1.Value", "other");

        assertEquals(json("sns:CreateTopic", """
                {"Name":"topic","Tags":[{"Key":"team","Value":"ws"}]}"""),
                checks("sns:CreateTopic", request));
        assertEquals(List.of("topic", "other"), request.get("Name"));
        assertEquals(List.of("ws", "other"), request.get("Tags.member.1.Value"));
    }

    @Test
    void aQueryWithNoTagsAddsNoTaggingAction() throws Exception {
        List<RequestChecks.Check> checks = checks("sns:CreateTopic", form("Name", "topic"));

        assertEquals(json("sns:CreateTopic", "{\"Name\":\"topic\"}"), checks);
        assertEquals(List.of(new RequestChecks.Check("sns:CreateTopic", TOPIC, Map.of())), checks);
    }

    @Test
    void aQueryNamingNoResourceUsesTheSameFallbackAsJson() throws Exception {
        assertEquals(json("sns:CreateTopic", "{}"), checks("sns:CreateTopic", form()));
    }

    @Test
    void aFormResourceArnIsTheSameResourceTheHandlerConsumes() throws Exception {
        MultivaluedMap<String, String> request = form("TopicArn", TOPIC, "Message", "hello");

        assertEquals(List.of(new RequestChecks.Check("sns:Publish", TOPIC, Map.of())),
                checks("sns:Publish", request));
        assertEquals(json("sns:Publish", "{\"TopicArn\":\"" + TOPIC + "\",\"Message\":\"hello\"}"),
                checks("sns:Publish", request));
    }

    @Test
    void generatedPassRoleMembersAreReadFromTheOriginalForm() throws Exception {
        String role = "arn:aws:iam::000000000000:role/monitor";
        List<RequestChecks.Check> checks = checks("rds:CreateDBInstance", form("MonitoringRoleArn", role));

        assertEquals(json("rds:CreateDBInstance", "{\"MonitoringRoleArn\":\"" + role + "\"}"), checks);
        assertTrue(checks.stream().anyMatch(check -> "iam:PassRole".equals(check.action())
                && role.equals(check.resource()) && check.context().containsKey("iam:PassedToService")));
    }

    @Test
    void ec2QueryTagSpecificationsKeepTheirResourceSpecificChecks() throws Exception {
        List<RequestChecks.Check> checks = checks("ec2:RunInstances", form("ImageId", "ami-12345678",
                "TagSpecification.1.ResourceType", "instance",
                "TagSpecification.1.Tag.1.Key", "team", "TagSpecification.1.Tag.1.Value", "instances",
                "TagSpecification.2.ResourceType", "volume",
                "TagSpecification.2.Tag.1.Key", "team", "TagSpecification.2.Tag.1.Value", "volumes"));

        assertEquals(List.of(
                new RequestChecks.Check("ec2:CreateTags", "arn:aws:ec2:us-east-1:000000000000:instance/*",
                        Map.of("aws:RequestTag/team", List.of("instances"), "aws:TagKeys", List.of("team"),
                                "ec2:CreateAction", List.of("RunInstances"))),
                new RequestChecks.Check("ec2:CreateTags", "arn:aws:ec2:us-east-1:000000000000:volume/*",
                        Map.of("aws:RequestTag/team", List.of("volumes"), "aws:TagKeys", List.of("team"),
                                "ec2:CreateAction", List.of("RunInstances")))),
                checks.stream().filter(check -> "ec2:CreateTags".equals(check.action())).toList());
        List<RequestChecks.Check> primary = checks.stream()
                .filter(check -> "ec2:RunInstances".equals(check.action())).toList();
        // The instance and the volume with their own tags, and the image, whose type takes none of them, without.
        assertEquals(List.of("image/ami-12345678 null", "instance/* [instances]", "volume/* [volumes]"),
                primary.stream().map(check -> check.resource().substring(check.resource().lastIndexOf(':') + 1) + " "
                        + check.context().get("aws:RequestTag/team")).toList());
    }

    /** AWS's reference: UpdateTagsForResource itself grants nothing, {@code AddTags} and {@code RemoveTags} do. */
    @Test
    void tagsAddedAndTagsRemovedAreEachCheckedAsTheActionThatGrantsThem() {
        String operation = "elasticbeanstalk:UpdateTagsForResource";
        String application = "arn:aws:elasticbeanstalk:us-east-1:000000000000:application/app";
        RequestChecks.Check adds = new RequestChecks.Check("elasticbeanstalk:AddTags", application,
                Map.of("aws:RequestTag/team", List.of("ws"), "aws:TagKeys", List.of("team")));
        RequestChecks.Check removes = new RequestChecks.Check("elasticbeanstalk:RemoveTags", application,
                Map.of("aws:TagKeys", List.of("owner")));

        assertEquals(List.of(adds, removes), checks(operation, form("ResourceArn", application,
                "TagsToAdd.member.1.Key", "team", "TagsToAdd.member.1.Value", "ws",
                "TagsToRemove.member.1", "owner")));
        assertEquals(List.of(adds), checks(operation, form("ResourceArn", application,
                "TagsToAdd.member.1.Key", "team", "TagsToAdd.member.1.Value", "ws")));
        assertEquals(List.of(removes), checks(operation, form("ResourceArn", application,
                "TagsToRemove.member.1", "owner")));
        assertEquals(List.of(new RequestChecks.Check(operation, application, Map.of())),
                checks(operation, form("ResourceArn", application)));
    }

    @Test
    void anOperationMissingFromTheGeneratedTablesProducesNoChecks() {
        assertEquals(List.of(), checks("sns:NoSuchOperation", form("Name", "topic")));
    }

    // An action the operation needs beside its own for a member the request sets is checked on a Query request too,
    // which sets a member where it names the parameter: an AssumeRole passing SourceIdentity needs
    // sts:SetSourceIdentity on the role, with the keys the request gives AssumeRole. One not passing it needs
    // nothing more.
    @Test
    void aQueryParameterCallsForTheActionItsMemberNeeds() throws Exception {
        String role = "arn:aws:iam::000000000000:role/deploy";
        List<RequestChecks.Check> checks = checks("sts:AssumeRole", form("RoleArn", role, "RoleSessionName", "s",
                "SourceIdentity", "alice"));

        assertEquals(json("sts:AssumeRole", """
                {"RoleArn":"%s","RoleSessionName":"s","SourceIdentity":"alice"}""".formatted(role)), checks);
        assertEquals(List.of("sts:AssumeRole", "sts:SetSourceIdentity"),
                checks.stream().map(RequestChecks.Check::action).toList());
        checks.forEach(check -> {
            assertEquals(role, check.resource());
            assertEquals(List.of("alice"), check.context().get("sts:SourceIdentity"));
        });
        assertEquals(List.of("sts:AssumeRole"),
                checks("sts:AssumeRole", form("RoleArn", role, "RoleSessionName", "s")).stream()
                        .map(RequestChecks.Check::action).toList());
    }

    // A Query form a service sends as a role is read as the same request made directly is: EC2's wire names give the
    // members the table reads, so what a ModifyVpcEndpoint adds and removes is each checked.
    @Test
    void anEc2FormIsReadByItsWireNames() throws Exception {
        String prefix = "arn:aws:ec2:us-east-1:000000000000:";
        List<String> resources = checks("ec2:ModifyVpcEndpoint", form("VpcEndpointId", "vpce-one",
                "AddSubnetId.1", "subnet-add", "RemoveSecurityGroupId.1", "sg-remove")).stream()
                .map(RequestChecks.Check::resource).toList();

        assertEquals(json("ec2:ModifyVpcEndpoint", """
                {"VpcEndpointId":"vpce-one","AddSubnetIds":["subnet-add"],"RemoveSecurityGroupIds":["sg-remove"]}""")
                .stream().map(RequestChecks.Check::resource).toList(), resources);
        assertEquals(Set.of(prefix + "vpc-endpoint/vpce-one", prefix + "subnet/subnet-add",
                prefix + "security-group/sg-remove"), Set.copyOf(resources));
    }

    // CloudWatch's handler reads a list past a gap and in either spelling, so each alarm a DeleteAlarms names is
    // checked, the one after a gap too.
    @Test
    void aCloudWatchFormsListIsReadPastAGap() {
        String alarm = "arn:aws:cloudwatch:us-east-1:000000000000:alarm:";

        assertEquals(List.of(alarm + "a", alarm + "c", alarm + "b"), checks("cloudwatch:DeleteAlarms",
                form("AlarmNames.member.3", "b", "AlarmNames.member.1", "a", "AlarmNames.2", "c")).stream()
                .map(RequestChecks.Check::resource).toList());
    }

    // A form carried as a SentRequest gets the checks the same form gets by its original parameters: its tags, the
    // role it passes, EC2's wire names and a list read past a gap.
    @Test
    void aFormCarriedAsASentRequestGetsTheChecksOfTheSameForm() {
        Map<String, MultivaluedMap<String, String>> requests = Map.of(
                "sns:CreateTopic", form("Name", "topic", "Tags.member.1.Key", "team", "Tags.member.1.Value", "ws",
                        "Attributes.entry.1.key", "HTTPSuccessFeedbackRoleArn",
                        "Attributes.entry.1.value", "arn:aws:iam::000000000000:role/feedback"),
                "ec2:ModifyVpcEndpoint", form("VpcEndpointId", "vpce-one", "AddSubnetId.1", "subnet-add"),
                "cloudwatch:DeleteAlarms", form("AlarmNames.member.3", "b", "AlarmNames.member.1", "a"),
                "sts:AssumeRole", form("RoleArn", "arn:aws:iam::000000000000:role/deploy", "RoleSessionName", "s",
                        "SourceIdentity", "alice"));

        requests.forEach((operation, request) -> {
            List<RequestChecks.Check> byParameters = checks(operation, request);
            List<RequestChecks.Check> carried = RequestChecks.of(operation, SentRequest.form(request), "aws",
                    "us-east-1", "000000000000", null, new PassedRoleLookups(null, List.of()));
            assertTrue(byParameters.size() > 1, operation);
            assertEquals(byParameters.size(), carried.size(), operation);
            assertEquals(Set.copyOf(byParameters), Set.copyOf(carried), operation);
        });
    }

    private static List<RequestChecks.Check> checks(String operation, MultivaluedMap<String, String> request) {
        return RequestChecks.ofForm(operation, request, "aws", "us-east-1", "000000000000", null,
        new PassedRoleLookups(null, List.of()), null);
    }

    private static List<RequestChecks.Check> json(String operation, String request) throws Exception {
        JsonNode body = JacksonConfig.jsonMapper().readTree(request);
        return RequestChecks.of(operation, body, "aws", "us-east-1", "000000000000", null,
        new PassedRoleLookups(null, List.of()));
    }

    private static MultivaluedMap<String, String> form(String... entries) {
        MultivaluedMap<String, String> form = new MultivaluedHashMap<>();
        for (int index = 0; index < entries.length; index += 2) {
            form.add(entries[index], entries[index + 1]);
        }
        return form;
    }
}
