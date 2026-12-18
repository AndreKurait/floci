package io.floci.aws.core.common;

import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;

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
        assertEquals(List.of("sns:CreateTopic", "sns:TagResource"),
                checks.stream().map(RequestChecks.Check::action).toList());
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
        assertEquals(4, primary.size());
        assertEquals(2, primary.stream().filter(check ->
                List.of("instances").equals(check.context().get("aws:RequestTag/team"))).count());
        assertEquals(2, primary.stream().filter(check ->
                List.of("volumes").equals(check.context().get("aws:RequestTag/team"))).count());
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

    private static List<RequestChecks.Check> checks(String operation, MultivaluedMap<String, String> request) {
        return RequestChecks.ofForm(operation, request, "aws", "us-east-1", "000000000000", null);
    }

    private static List<RequestChecks.Check> json(String operation, String request) throws Exception {
        JsonNode body = JacksonConfig.jsonMapper().readTree(request);
        return RequestChecks.of(operation, body, "aws", "us-east-1", "000000000000", null);
    }

    private static MultivaluedMap<String, String> form(String... entries) {
        MultivaluedMap<String, String> form = new MultivaluedHashMap<>();
        for (int index = 0; index < entries.length; index += 2) {
            form.add(entries[index], entries[index + 1]);
        }
        return form;
    }
}
