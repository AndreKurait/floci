package io.floci.aws.testing;

import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder;
import software.amazon.awssdk.awscore.client.builder.AwsSyncClientBuilder;
import software.amazon.awssdk.core.SdkClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Change;
import software.amazon.awssdk.services.cloudformation.model.DescribeChangeSetResponse;
import software.amazon.awssdk.services.cloudformation.model.ResourceChange;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.cloudformation.model.StackResource;
import software.amazon.awssdk.services.cloudformation.model.Tag;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A CloudFormation stack a test creates and updates through the SDK, and the SDK clients the test
 * reads its resources back through, all with the {@code test} credentials in {@code us-east-1}, or the
 * Region {@link #in} names. After each test the stack is deleted, once the test created it, and the clients are closed.
 *
 * <pre>{@code
 * @RegisterExtension
 * final CfnTestStack stack = new CfnTestStack("cfn-rds-db");
 * ...
 * Stack created = stack.create(template);
 * stack.client(RdsClient.builder()).describeDBInstances();
 * }</pre>
 */
public final class CfnTestStack implements AfterEachCallback {

    private static final String DEFAULT_ACCOUNT = "test";

    private final String name;
    private final String account;
    private final Map<Class<?>, SdkClient> clients = new LinkedHashMap<>();
    private Region region = Region.US_EAST_1;
    private boolean created;
    private String changeSet;

    /** A stack named {@code namePrefix} plus a suffix unique to the test. */
    public CfnTestStack(String namePrefix) {
        this(namePrefix, DEFAULT_ACCOUNT);
    }

    /** The same in {@code account}, whose root credentials the clients have. */
    public CfnTestStack(String namePrefix, String account) {
        this.name = namePrefix + "-" + Long.toString(System.nanoTime(), 36);
        this.account = account;
    }

    public String name() {
        return name;
    }

    /** Has the test's stack and clients in {@code region}; called before anything else. */
    public void in(Region region) {
        this.region = region;
    }

    /** Creates the stack from {@code template} and waits for CREATE_COMPLETE. */
    public Stack create(String template) {
        return create(template, "CREATE_COMPLETE");
    }

    /** Creates the stack from {@code template} and waits for {@code expectedStatus}. */
    public Stack create(String template, String expectedStatus) {
        created = true;
        return CfnStackWaits.createStack(client(CloudFormationClient.builder()), name, template, expectedStatus);
    }

    /** The same for a stack with {@code tags}. */
    public Stack create(String template, Map<String, String> tags) {
        created = true;
        CloudFormationClient client = client(CloudFormationClient.builder());
        client.createStack(request -> request.stackName(name).templateBody(template)
                .tags(sdkTags(tags)));
        return CfnStackWaits.awaitStatus(client, name, "CREATE_COMPLETE");
    }

    /** Updates the stack to {@code template} and to have {@code tags} alone, and waits for {@code expectedStatus}. */
    public Stack update(String template, Map<String, String> tags, String expectedStatus) {
        CloudFormationClient client = client(CloudFormationClient.builder());
        client.updateStack(request -> request.stackName(name).templateBody(template)
                .tags(sdkTags(tags)));
        return CfnStackWaits.awaitStatus(client, name, expectedStatus);
    }

    private static List<Tag> sdkTags(Map<String, String> tags) {
        return tags.entrySet().stream().map(tag -> Tag.builder().key(tag.getKey()).value(tag.getValue()).build())
                .toList();
    }

    /** Updates the stack to {@code template} and waits for {@code expectedStatus}. */
    public Stack update(String template, String expectedStatus) {
        return CfnStackWaits.updateStack(client(CloudFormationClient.builder()), name, template, expectedStatus);
    }

    /** The same with {@code value} for the template's {@code parameter}. */
    public Stack update(String template, String parameter, String value, String expectedStatus) {
        CloudFormationClient client = client(CloudFormationClient.builder());
        client.updateStack(request -> request.stackName(name).templateBody(template)
                .parameters(given -> given.parameterKey(parameter).parameterValue(value)));
        return CfnStackWaits.awaitStatus(client, name, expectedStatus);
    }

    /** The same with {@code DisableRollback}, so that a failed update stays as it is. */
    public Stack updateWithoutRollback(String template, String expectedStatus) {
        CloudFormationClient client = client(CloudFormationClient.builder());
        client.updateStack(request -> request.stackName(name).templateBody(template).disableRollback(true));
        return CfnStackWaits.awaitStatus(client, name, expectedStatus);
    }

    /** Takes the stack back from an update that failed without rollback. */
    public Stack rollBack() {
        CloudFormationClient client = client(CloudFormationClient.builder());
        client.rollbackStack(request -> request.stackName(name));
        return CfnStackWaits.awaitStatus(client, name, "UPDATE_ROLLBACK_COMPLETE");
    }

    /** What a change set that updates the stack to {@code template} does to the resource; {@link #execute} runs it. */
    public ResourceChange preview(String template, String logicalId) {
        CloudFormationClient client = client(CloudFormationClient.builder());
        changeSet = client.createChangeSet(request -> request.stackName(name).changeSetType("UPDATE")
                .changeSetName("preview-" + UUID.randomUUID()).templateBody(template)).id();
        DescribeChangeSetResponse preview = CfnStackWaits.awaitState(Duration.ofSeconds(10),
                () -> client.describeChangeSet(request -> request.changeSetName(changeSet)),
                read -> Set.of("CREATE_COMPLETE", "FAILED").contains(read.statusAsString()),
                read -> "Change set did not finish: " + changeSet);
        assertEquals("CREATE_COMPLETE", preview.statusAsString(), preview.statusReason());
        return preview.changes().stream().map(Change::resourceChange)
                .filter(change -> logicalId.equals(change.logicalResourceId())).findFirst().orElseThrow();
    }

    /** Runs the change set of the last {@link #preview} and waits for UPDATE_COMPLETE. */
    public Stack execute() {
        CloudFormationClient client = client(CloudFormationClient.builder());
        client.executeChangeSet(request -> request.changeSetName(changeSet));
        return CfnStackWaits.awaitStatus(client, name, "UPDATE_COMPLETE");
    }

    /** The value the stack's output {@code key} has now. */
    public String output(String key) {
        return CfnStackWaits.output(client(CloudFormationClient.builder())
                .describeStacks(request -> request.stackName(name)).stacks().getFirst(), key);
    }

    /** Deletes the stack before the test ends, for what that leaves. */
    public void delete() {
        if (account.equals(DEFAULT_ACCOUNT) && region.equals(Region.US_EAST_1)) {
            CfnStackWaits.deleteStack(name);
        } else {
            CfnStackWaits.deleteStack(client(CloudFormationClient.builder()), name);
        }
        created = false;
    }

    /** The physical IDs of the resources of this stack or one nested in it, by their logical IDs. */
    public Map<String, String> resources(String stackName) {
        return client(CloudFormationClient.builder()).describeStackResources(request -> request.stackName(stackName))
                .stackResources().stream()
                .collect(Collectors.toMap(StackResource::logicalResourceId, StackResource::physicalResourceId));
    }

    /** The tags the template gives a resource of the stack, with the three CloudFormation gives it itself. */
    public Map<String, String> withOwnTags(String logicalId, Map<String, String> template) {
        Map<String, String> tags = new LinkedHashMap<>(template);
        tags.put("aws:cloudformation:stack-name", name);
        tags.put("aws:cloudformation:stack-id", client(CloudFormationClient.builder())
                .describeStacks(request -> request.stackName(name)).stacks().getFirst().stackId());
        tags.put("aws:cloudformation:logical-id", logicalId);
        return tags;
    }

    /** Why the last update of the resource failed, as the events of its stack say, or null when none did. */
    public String reasonOf(String stackName, String logicalId) {
        return client(CloudFormationClient.builder()).describeStackEvents(request -> request.stackName(stackName))
                .stackEvents().stream()
                .filter(event -> logicalId.equals(event.logicalResourceId())
                        && "UPDATE_FAILED".equals(event.resourceStatusAsString()))
                .map(StackEvent::resourceStatusReason).findFirst().orElse(null);
    }

    /**
     * The client {@code builder} builds: made on the test's first call for that kind of builder and
     * handed back on every later one, whatever that builder sets, so a test asks for it where it uses
     * it. Closed after the test.
     */
    @SuppressWarnings("unchecked")
    public <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C extends SdkClient> C client(B builder) {
        return (C) clients.computeIfAbsent(builder.getClass(),
                type -> AwsTestClients.create(builder, account, region));
    }

    @Override
    public void afterEach(ExtensionContext context) {
        try {
            if (created) {
                delete();
            }
        } finally {
            clients.values().forEach(SdkClient::close);
            clients.clear();
            created = false;
        }
    }
}
