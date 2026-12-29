package io.floci.aws.services.cloudformation;

import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;
import tools.jackson.databind.JsonNode;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.StringReader;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The members DescribeStacks, ListStacks and the calls on a stack's resources return. */
class StackAnswersTest {

    private static final String REGION = "us-east-1";
    private static final String STACK = "answers";
    private static final String TEMPLATE = """
            Description: Two things
            Parameters:
              Stage:
                Type: String
                Default: beta
            Resources:
              First:
                Type: AWS::Test::Resource
            Outputs:
              Named:
                Description: The first thing
                Value: !Ref First
              Bare:
                Value: !Ref Stage
            """;
    private static final String UPDATED = TEMPLATE.replace("Two things", "Three things")
            .replace("Outputs:", "  Second:\n    Type: AWS::Test::Resource\nOutputs:");
    private static final String PLAIN = "Resources: {First: {Type: AWS::Test::Resource}}";

    private final CloudFormationService service = CloudFormationServiceFixture.create(new TestProvisioner());

    @AfterEach
    void stop() {
        service.stop();
    }

    @Test
    void aCreatedStackIsAnsweredWithWhatItsTemplateSaysAndWithoutAnUpdate() throws Exception {
        run("CreateStack", TEMPLATE, "CREATE_COMPLETE");

        Element stack = described();
        assertEquals("Two things", text(stack, "Description"));
        assertNotNull(text(stack, "CreationTime"));
        assertNull(text(stack, "LastUpdatedTime"));
        assertNull(text(stack, "ChangeSetId"));
        assertNull(text(stack, "ParentId"));
        assertNull(text(stack, "RootId"));
        assertEquals("NOT_CHECKED", text(child(stack, "DriftInformation"), "StackDriftStatus"));
        assertNull(text(child(stack, "DriftInformation"), "LastCheckTimestamp"));
        NodeList outputs = child(stack, "Outputs").getElementsByTagName("member");
        assertEquals("The first thing", text((Element) outputs.item(0), "Description"));
        assertNull(text((Element) outputs.item(1), "Description"));
        assertFalse(members(stack).contains("Capabilities"));
        assertTrue(members(stack).contains("Tags"));

        Element listed = member("ListStacks", Map.of());
        assertEquals("Two things", text(listed, "TemplateDescription"));
        assertNull(text(listed, "LastUpdatedTime"));
        assertEquals("NOT_CHECKED", text(child(listed, "DriftInformation"), "StackDriftStatus"));
    }

    @Test
    void aStackWithoutParametersOrOutputsHasNoMemberForThem() throws Exception {
        run("CreateStack", PLAIN, "CREATE_COMPLETE");

        Set<String> members = members(described());
        assertFalse(members.contains("Parameters"));
        assertFalse(members.contains("Outputs"));
        assertFalse(members.contains("Description"));
    }

    @Test
    void anUpdateIsTimedFromItsBeginning() throws Exception {
        run("CreateStack", TEMPLATE, "CREATE_COMPLETE");
        run("UpdateStack", UPDATED, "UPDATE_COMPLETE");

        Element stack = described();
        assertEquals("Three things", text(stack, "Description"));
        Instant began = CloudFormationServiceFixture.stack(service, STACK).eventsSnapshot().stream()
                .filter(event -> "UPDATE_IN_PROGRESS".equals(event.getResourceStatus())
                        && STACK.equals(event.getLogicalResourceId()))
                .findFirst().orElseThrow().getTimestamp();
        Instant updated = Instant.parse(text(stack, "LastUpdatedTime"));
        assertTrue(Duration.between(updated, began).abs().compareTo(Duration.ofMillis(50)) < 0,
                updated + " is not when the update began, " + began);
        assertEquals(text(stack, "LastUpdatedTime"), text(member("ListStacks", Map.of()), "LastUpdatedTime"));
        assertNull(text(stack, "ChangeSetId"));
    }

    @Test
    void aStackMadeByAChangeSetNamesItAndCountsAsUpdated() throws Exception {
        String id = text(root("CreateChangeSet", Map.of("StackName", STACK, "ChangeSetName", "made",
                "ChangeSetType", "CREATE", "TemplateBody", TEMPLATE)), "Id");
        assertNull(text(described(), "ChangeSetId"));

        service.executeChangeSetForRequest(STACK, "made", REGION).get();

        Element stack = described();
        assertEquals("CREATE_COMPLETE", text(stack, "StackStatus"));
        assertEquals(id, text(stack, "ChangeSetId"));
        assertNotNull(text(stack, "LastUpdatedTime"));
    }

    @Test
    void aResourceIsAnsweredWithItsDriftAndItsMetadata() throws Exception {
        run("CreateStack", PLAIN, "CREATE_COMPLETE");

        Element detail = child(root("DescribeStackResource",
                Map.of("StackName", STACK, "LogicalResourceId", "First")), "StackResourceDetail");
        assertEquals("{}", text(detail, "Metadata"));
        for (Element resource : new Element[] {detail, member("DescribeStackResources", Map.of("StackName", STACK)),
                member("ListStackResources", Map.of("StackName", STACK))}) {
            assertEquals("First", text(resource, "LogicalResourceId"));
            assertEquals("NOT_CHECKED", text(child(resource, "DriftInformation"), "StackResourceDriftStatus"));
        }
    }

    private void run(String action, String template, String status) throws Exception {
        root(action, Map.of("StackName", STACK, "TemplateBody", template));
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        Stack stack = CloudFormationServiceFixture.stack(service, STACK);
        while (!status.equals(stack.getStatus()) && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertEquals(status, stack.getStatus());
    }

    private Element described() throws Exception {
        return member("DescribeStacks", Map.of("StackName", STACK));
    }

    private Element member(String action, Map<String, String> params) throws Exception {
        return (Element) root(action, params).getElementsByTagName("member").item(0);
    }

    private Element root(String action, Map<String, String> params) throws Exception {
        Object answer = CloudFormationServiceFixture.query(service, action, params, REGION).getEntity();
        Element root = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(new InputSource(new StringReader(answer.toString()))).getDocumentElement();
        assertEquals(action + "Response", root.getTagName(), answer.toString());
        return child(root, action + "Result");
    }

    private static Element child(Element parent, String name) {
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (name.equals(node.getNodeName())) {
                return (Element) node;
            }
        }
        throw new AssertionError("No " + name + " in " + members(parent));
    }

    private static Set<String> members(Element parent) {
        Set<String> names = new LinkedHashSet<>();
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            names.add(node.getNodeName());
        }
        return names;
    }

    private static String text(Element parent, String name) {
        return members(parent).contains(name) ? child(parent, name).getTextContent() : null;
    }

    private static final class TestProvisioner implements CfnResourceProvisioner {
        @Override
        public Set<String> resourceTypes() {
            return Set.of("AWS::Test::Resource");
        }

        @Override
        public void provision(StackResource resource, JsonNode properties, ProvisionContext ctx) {
            resource.setPhysicalId("made-" + resource.getLogicalId());
        }

        @Override
        public void delete(String resourceType, String physicalId, String region) {
        }
    }
}
