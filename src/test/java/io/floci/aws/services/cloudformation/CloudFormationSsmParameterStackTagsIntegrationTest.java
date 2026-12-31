package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.ssm.SsmService;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.Tag;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The tags CloudFormation itself gives a parameter, beside those of its template. */
@QuarkusTest
class CloudFormationSsmParameterStackTagsIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-ssm-tags");

    @Inject
    CfnResourceDispatcher dispatcher;

    @Inject
    SsmService ssmService;

    @Test
    void aParameterCarriesTheTagsOfTheStackBesideThoseOfItsTemplate() {
        Map<String, String> stackTags = stackTags(stack.create(template("one", "\"team\": \"red\"")).stackId());

        assertEquals(withStackTags(stackTags, Map.of("team", "red")), tags(parameter()));
    }

    @Test
    void anUpdateKeepsTheTagsOfTheStackAndChangesOnlyThoseOfTheTemplate() {
        Map<String, String> stackTags = stackTags(stack.create(template("one", "\"team\": \"red\"")).stackId());

        stack.update(template("two", "\"team\": \"blue\", \"tier\": \"gold\""), "UPDATE_COMPLETE");
        assertEquals(withStackTags(stackTags, Map.of("team", "blue", "tier", "gold")), tags(parameter()));

        stack.update(template("three", "\"tier\": \"gold\""), "UPDATE_COMPLETE");
        assertEquals(withStackTags(stackTags, Map.of("tier", "gold")), tags(parameter()));

        stack.update(template("four", ""), "UPDATE_COMPLETE");
        assertEquals(stackTags, tags(parameter()));
    }

    @Test
    void anUpdatePutsBackTheTagsOfTheStackThatTheParameterLacks() {
        Map<String, String> stackTags = stackTags(stack.create(template("one", "\"team\": \"red\"")).stackId());
        // SSM's own API refuses a reserved tag key, so the parameter loses and gains its stack's tags in-process.
        RequestScopes.runAs(ACCOUNT, REGION, () -> {
            ssmService.removeTagsFromResource(parameter(), List.of("aws:cloudformation:logical-id"), REGION);
            ssmService.addTagsToResource(parameter(), Map.of("aws:cloudformation:stack-name", "another"), REGION);
        });

        stack.update(template("two", "\"team\": \"red\""), "UPDATE_COMPLETE");

        assertEquals(withStackTags(stackTags, Map.of("team", "red")), tags(parameter()));
    }

    @Test
    void aParameterThatAnUpdateReplacesHasTheTagsOfTheStackToo() {
        Map<String, String> stackTags = stackTags(stack.create(template("one", "\"team\": \"red\"")).stackId());
        String first = parameter();

        stack.update(template("one", "\"team\": \"red\"").replace(first, first + "-moved"), "UPDATE_COMPLETE");

        assertEquals(withStackTags(stackTags, Map.of("team", "red")), tags(first + "-moved"));
    }

    /** Cloud Control's CreateResource provisions a parameter this way. */
    @Test
    void aParameterMadeOutsideAStackHasOnlyItsOwnTags() {
        ObjectNode properties = JacksonConfig.jsonMapper().createObjectNode().put("Name", parameter())
                .put("Type", "String").put("Value", "one");
        properties.putObject("Tags").put("team", "red");

        RequestScopes.runAs(ACCOUNT, REGION, () -> dispatcher.provisionStandalone(
                "AWS::SSM::Parameter", properties, REGION, ACCOUNT, null));

        try {
            assertEquals(Map.of("team", "red"), tags(parameter()));
        } finally {
            stack.client(SsmClient.builder()).deleteParameter(request -> request.name(parameter()));
        }
    }

    private String parameter() {
        return stack.name() + "-parameter";
    }

    private Map<String, String> stackTags(String stackId) {
        return Map.of("aws:cloudformation:stack-name", stack.name(), "aws:cloudformation:stack-id", stackId,
                "aws:cloudformation:logical-id", "Setting");
    }

    private static Map<String, String> withStackTags(Map<String, String> stackTags, Map<String, String> own) {
        Map<String, String> all = new HashMap<>(own);
        all.putAll(stackTags);
        return all;
    }

    private Map<String, String> tags(String name) {
        return stack.client(SsmClient.builder())
                .listTagsForResource(request -> request.resourceType("Parameter").resourceId(name)).tagList().stream()
                .collect(Collectors.toMap(Tag::key, Tag::value));
    }

    /** One parameter with {@code value} and {@code tags}, the members of the template's Tags object. */
    private String template(String value, String tags) {
        return """
                {"Resources": {
                  "Setting": {"Type": "AWS::SSM::Parameter", "Properties": {
                    "Name": "%s", "Type": "String", "Value": "%s", "Tags": {%s}}}}}
                """.formatted(parameter(), value, tags);
    }
}
