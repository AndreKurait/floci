package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.ChangeSet;
import io.floci.aws.services.cloudformation.model.ResourceToImport;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackEvent;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A client waits for the status an import ends with, then reads the stack's events and reason: both are there. */
class CloudFormationImportEndTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String RULE = "AWS::EC2::SecurityGroupIngress";

    private final CfnResourceDispatcher dispatcher = mock(CfnResourceDispatcher.class);

    /** What a reader finds of a stack at the moment its status changes: the last event with the resource it is of. */
    private record Read(String status, String lastEvent, String reason) {
    }

    private static final class WatchedStack extends Stack {
        private final transient List<Read> reads = new ArrayList<>();

        @Override
        public void setStatus(String status) {
            super.setStatus(status);
            if (reads != null) {
                List<StackEvent> events = eventsSnapshot();
                reads.add(new Read(status, events.isEmpty() ? null : events.getLast().getLogicalResourceId() + " "
                        + events.getLast().getResourceStatus(), getStatusReason()));
            }
        }
    }

    @Test
    void anImportIsCompleteWithItsEvent() throws Exception {
        doAnswer(invocation -> {
            invocation.<StackResource>getArgument(0).setPhysicalId("sgr-1");
            return null;
        }).when(dispatcher).importResource(any(), any(), any(), any());

        assertEquals(new Read("IMPORT_COMPLETE", "adopting IMPORT_COMPLETE", null), endOfAnImport());
    }

    @Test
    void anImportIsRolledBackWithItsEventAndReason() throws Exception {
        doThrow(new AwsException("ValidationError", "The rule does not exist", 400))
                .when(dispatcher).importResource(any(), any(), any(), any());

        assertEquals(new Read("IMPORT_ROLLBACK_COMPLETE", "adopting IMPORT_ROLLBACK_COMPLETE",
                "The rule does not exist"), endOfAnImport());
    }

    /** Its template has every resource as it is, so no older one is compared with the next update. */
    @Test
    void anImportIntoAStackLeftFailedLeavesNothingOfTheFailedUpdate() throws Exception {
        doAnswer(invocation -> {
            invocation.<StackResource>getArgument(0).setPhysicalId("sgr-1");
            return null;
        }).when(dispatcher).importResource(any(), any(), any(), any());
        WatchedStack stack = stackWithAnImport("UPDATE_FAILED");
        stack.setDeployedTemplateBody("{\"Resources\":{}}");

        importInto(stack);

        assertEquals("IMPORT_COMPLETE", stack.getStatus());
        assertNull(stack.getDeployedTemplateBody());
    }

    private Read endOfAnImport() throws Exception {
        WatchedStack stack = stackWithAnImport("CREATE_COMPLETE");
        importInto(stack);
        return stack.reads.getLast();
    }

    private static WatchedStack stackWithAnImport(String status) {
        WatchedStack stack = new WatchedStack();
        stack.setStackName("adopting");
        stack.setStackId("arn:aws:cloudformation:us-east-1:000000000000:stack/adopting/id");
        stack.setAccountId(ACCOUNT);
        stack.setRegion(REGION);
        stack.setStatus(status);
        stack.setTemplateBody("{\"Resources\":{}}");
        stack.getChangeSets().put("adopt", importOfARule(stack));
        return stack;
    }

    private void importInto(Stack stack) throws Exception {
        when(dispatcher.importIdentifiers(RULE)).thenReturn(Set.of("Id"));
        InMemoryStorage<String, Stack> stacks = new InMemoryStorage<>();
        stacks.put(stack.getStackName() + ":" + REGION, stack);
        CloudFormationService service = CloudFormationServiceFixture.create(dispatcher, mock(S3Service.class),
                Clock.systemUTC(), new InMemoryStorageFactory(ACCOUNT).withStore("cloudformation-stacks.json", stacks));
        try {
            service.loadPersistedState();
            service.executeChangeSet(stack.getStackName(), "adopt", REGION).get(10, TimeUnit.SECONDS);
        } finally {
            service.stop();
        }
    }

    private static ChangeSet importOfARule(Stack stack) {
        ChangeSet changeSet = new ChangeSet();
        changeSet.setChangeSetId("arn:aws:cloudformation:us-east-1:000000000000:changeSet/adopt/id");
        changeSet.setChangeSetName("adopt");
        changeSet.setStackName(stack.getStackName());
        changeSet.setStackId(stack.getStackId());
        changeSet.setChangeSetType("IMPORT");
        changeSet.setTemplateBody("""
                {"Resources":{"Rule":{"Type":"%s","DeletionPolicy":"Retain","Properties":{"GroupId":"sg-1"}}}}
                """.formatted(RULE));
        changeSet.setResourcesToImport(List.of(new ResourceToImport(RULE, "Rule", Map.of("Id", "sgr-1"))));
        return changeSet;
    }
}
