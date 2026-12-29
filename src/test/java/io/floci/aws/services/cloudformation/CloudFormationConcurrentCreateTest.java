package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackEvent;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CloudFormationResourceRegistry;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext;
import io.floci.aws.services.cloudformation.provisioners.WaitConditionCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.WaitConditionHandleCfnProvisioner;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A stack's resources are created as AWS creates them: independent ones together, and cancelled when one fails. */
@Timeout(60)
class CloudFormationConcurrentCreateTest {
    private static final String REGION = "us-east-1";
    private static final String TYPE = "AWS::Test::Resource";
    private static final String CANCELLED = "Resource creation cancelled";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final WaitConditionSignals signals = new WaitConditionSignals();
    private final Map<String, Function<String, String>> creates = new ConcurrentHashMap<>();
    private final List<String> deleted = Collections.synchronizedList(new ArrayList<>());
    private CloudFormationService service;

    /** Creates each logical id as {@link #creates} says, its {@code Value} property its attribute of that name. */
    private final class TestProvisioner implements CfnResourceProvisioner {
        private final Set<String> types;

        private TestProvisioner(String... types) {
            this.types = Set.of(types);
        }

        @Override
        public Set<String> resourceTypes() {
            return types;
        }

        @Override
        public void provision(StackResource resource, JsonNode properties, ProvisionContext ctx) {
            String value = ctx.resolveOptional(properties, "Value");
            String result = creates.getOrDefault(resource.getLogicalId(), given -> given).apply(value);
            resource.setPhysicalId(resource.getLogicalId().toLowerCase());
            resource.getAttributes().put("Value", String.valueOf(result));
        }

        @Override
        public void delete(String resourceType, String physicalId, String region) {
            deleted.add(physicalId);
        }
    }

    private void start(int maxConcurrentResources) {
        ContainerReachableEndpoint endpoint = mock(ContainerReachableEndpoint.class);
        when(endpoint.customResourceResponseBaseUrl()).thenReturn("http://floci.test");
        WaitConditionCfnProvisioner waits = new WaitConditionCfnProvisioner(signals, endpoint, mapper);
        List<CfnResourceProvisioner> provisioners = List.of(
                new TestProvisioner(TYPE, "AWS::EC2::VPC", "AWS::EC2::Subnet", "AWS::EC2::InternetGateway",
                        "AWS::EC2::VPCGatewayAttachment", "AWS::EC2::NatGateway", "AWS::S3::Bucket",
                        "AWS::S3::BucketPolicy", "AWS::SQS::Queue", "AWS::SQS::QueuePolicy", "AWS::IAM::User",
                        "AWS::IAM::Policy"),
                new TestProvisioner("AWS::CloudFormation::CustomResource"),
                waits, new WaitConditionHandleCfnProvisioner(waits));
        service = CloudFormationServiceFixture.create(new CfnResourceDispatcher(mapper,
                new CloudFormationResourceRegistry(provisioners), null, null,
                CfnResourceAccesses.unchecked()), maxConcurrentResources, signals);
    }

    @AfterEach
    void stop() {
        service.stop();
    }

    private Stack create(String resources) throws Exception {
        Future<?> create = submit(resources);
        create.get(30, TimeUnit.SECONDS);
        return service.describeStacks("concurrent", REGION).getFirst();
    }

    private Future<?> submit(String resources) {
        service.createChangeSet("concurrent", "create", "CREATE", "{\"Resources\":{" + resources + "}}", null,
                Map.of(), List.of(), Map.of(), REGION);
        return service.executeChangeSet("concurrent", "create", REGION);
    }

    private static String resource(String id, String value, String... dependsOn) {
        return "\"%s\":{\"Type\":\"%s\",\"Properties\":{\"Value\":%s},\"DependsOn\":[%s]}".formatted(id, TYPE, value,
                String.join(",", List.of(dependsOn).stream().map(name -> '"' + name + '"').toList()));
    }

    @Test
    void independentResourcesAreCreatedTogetherAndADependentReadsThemAll() throws Exception {
        start(8);
        CountDownLatch together = new CountDownLatch(2);
        for (String id : List.of("First", "Second")) {
            creates.put(id, value -> {
                together.countDown();
                await(together);
                return value;
            });
        }

        Stack stack = create(String.join(",",
                resource("Both", "{\"Fn::Sub\":\"${First.Value}-${Second.Value}-${First}\"}"),
                resource("First", "\"one\""), resource("Second", "\"two\"")));

        assertEquals("CREATE_COMPLETE", stack.getStatus());
        assertEquals("one-two-first", stack.getResources().get("Both").getAttributes().get("Value"));
        List<String> events = events(stack);
        assertTrue(events.indexOf("Both CREATE_IN_PROGRESS") > events.indexOf("First CREATE_COMPLETE"));
        assertTrue(events.indexOf("Both CREATE_IN_PROGRESS") > events.indexOf("Second CREATE_COMPLETE"));
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 8})
    void aPublicNatGatewayWaitsForTheInternetGatewayOfItsVpc(int maxConcurrentResources) throws Exception {
        start(maxConcurrentResources);

        List<String> events = events(create(vpc("", "Third") + "," + chain()));

        assertTrue(events.contains("Attachment CREATE_COMPLETE"), events::toString);
        assertTrue(events.indexOf("Nat CREATE_IN_PROGRESS") > events.indexOf("Attachment CREATE_COMPLETE"), events::toString);
    }

    @Test
    void aPrivateNatGatewayNeedsNoInternetGateway() throws Exception {
        start(1);

        List<String> events = events(create(vpc("\"ConnectivityType\":\"private\",", "Third") + "," + chain()));

        assertTrue(events.contains("Nat CREATE_COMPLETE"), events::toString);
        assertTrue(events.indexOf("Attachment CREATE_IN_PROGRESS") > events.indexOf("Nat CREATE_COMPLETE"), events::toString);
    }

    @Test
    void anAttachmentThatDependsOnTheNatGatewayComesAfterIt() throws Exception {
        start(8);

        List<String> events = events(create(vpc("", "Nat")));

        assertTrue(events.contains("Nat CREATE_COMPLETE"), events::toString);
        assertTrue(events.indexOf("Attachment CREATE_IN_PROGRESS") > events.indexOf("Nat CREATE_COMPLETE"), events::toString);
    }

    // Catches: bucket policies for one bucket that are created together, so that none sees what the others wrote, and
    // policies that wait although the template shows two buckets.
    @Test
    void bucketPoliciesThatMayBeForOneBucketAreCreatedOneAfterAnother() throws Exception {
        start(8);
        CountDownLatch together = new CountDownLatch(2);
        for (String id : List.of("First", "Elsewhere")) {
            creates.put(id, value -> {
                together.countDown();
                await(together);
                pause();
                return value;
            });
        }

        List<String> events = events(create(String.join(",", "\"One\":{\"Type\":\"AWS::S3::Bucket\"}",
                "\"Two\":{\"Type\":\"AWS::S3::Bucket\"}", bucketPolicy("First", "{\"Ref\":\"One\"}"),
                bucketPolicy("Elsewhere", "{\"Ref\":\"Two\"}"), bucketPolicy("Second", "{\"Ref\":\"One\"}"),
                bucketPolicy("ByName", "\"one-or-another\""))));

        assertStartsAfter(events, "Second", "First");
        assertStartsAfter(events, "ByName", "Second");
        assertStartsAfter(events, "ByName", "Elsewhere");
    }

    // Catches: policies of several targets that are written at once although they have one in common, and ones that
    // wait for each other without.
    @Test
    void policiesThatMayHaveATargetInCommonAreCreatedOneAfterAnother() throws Exception {
        start(8);
        CountDownLatch together = new CountDownLatch(4);
        for (String id : List.of("First", "Elsewhere", "Reader", "OtherName")) {
            creates.put(id, value -> {
                together.countDown();
                await(together);
                pause();
                return value;
            });
        }

        List<String> events = events(create(String.join(",", "\"One\":{\"Type\":\"AWS::SQS::Queue\"}",
                "\"Two\":{\"Type\":\"AWS::SQS::Queue\"}", "\"User\":{\"Type\":\"AWS::IAM::User\"}",
                queuePolicy("First", "{\"Ref\":\"One\"}"), queuePolicy("Elsewhere", "{\"Ref\":\"Two\"}"),
                queuePolicy("Second", "\"https://sqs.us-east-1.amazonaws.com/000000000000/three\",{\"Ref\":\"One\"}"),
                userPolicy("Reader", "read"), userPolicy("OtherName", "write"), userPolicy("SameName", "read"))));

        assertStartsAfter(events, "Second", "First");
        assertStartsAfter(events, "SameName", "Reader");
    }

    // Catches: a policy that leaves a queue while a new one is being written there, so that it finds no other for the queue
    // and takes off what the new one wrote, and one that waits although it had another queue.
    @Test
    void aNewPolicyAndOneThatLeavesItsTargetAreNotWrittenAtOnce() throws Exception {
        start(8);
        String queues = String.join(",", "\"One\":{\"Type\":\"AWS::SQS::Queue\"}",
                "\"Two\":{\"Type\":\"AWS::SQS::Queue\"}", "\"Three\":{\"Type\":\"AWS::SQS::Queue\"}");
        assertEquals("CREATE_COMPLETE",
                create(queues + "," + queuePolicy("First", "{\"Ref\":\"One\"}")).getStatus());
        CountDownLatch together = new CountDownLatch(2);
        for (String id : List.of("First", "Elsewhere")) {
            creates.put(id, value -> {
                together.countDown();
                await(together);
                return value;
            });
        }
        creates.put("Second", value -> {
            pause();
            return value;
        });

        List<String> events = events(update(String.join(",", queues, queuePolicy("First", "{\"Ref\":\"Two\"}"),
                queuePolicy("Second", "{\"Ref\":\"One\"}"), queuePolicy("Elsewhere", "{\"Ref\":\"Three\"}"))));

        assertFollows(events, "First UPDATE_IN_PROGRESS", "Second CREATE_COMPLETE");
    }

    private static void assertStartsAfter(List<String> events, String later, String earlier) {
        assertFollows(events, later + " CREATE_IN_PROGRESS", earlier + " CREATE_COMPLETE");
    }

    private static void assertFollows(List<String> events, String later, String earlier) {
        assertTrue(events.contains(earlier), events::toString);
        assertTrue(events.indexOf(later) > events.indexOf(earlier), events::toString);
    }

    private static String bucketPolicy(String id, String bucket) {
        return "\"%s\":{\"Type\":\"AWS::S3::BucketPolicy\",\"Properties\":{\"Bucket\":%s}}".formatted(id, bucket);
    }

    private static String queuePolicy(String id, String queues) {
        return "\"%s\":{\"Type\":\"AWS::SQS::QueuePolicy\",\"Properties\":{\"Queues\":[%s]}}".formatted(id, queues);
    }

    private static String userPolicy(String id, String name) {
        return """
                "%s": {"Type": "AWS::IAM::Policy", "Properties": {"Users": [{"Ref": "User"}], "PolicyName": "%s"}}"""
                .formatted(id, name);
    }

    private static String chain() {
        return String.join(",", resource("First", "\"x\""), resource("Second", "\"x\"", "First"),
                resource("Third", "\"x\"", "Second"));
    }

    /** A NAT gateway in a VPC with an internet gateway, which the template does not connect with each other. */
    private static String vpc(String natGatewayProperties, String attachmentDependsOn) {
        return """
                "Nat": {"Type": "AWS::EC2::NatGateway", "Properties": {%s "SubnetId": {"Ref": "Subnet"}}},
                "Subnet": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"}, "CidrBlock": "10.0.0.0/24"}},
                "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.0.0.0/16"}},
                "Gateway": {"Type": "AWS::EC2::InternetGateway"},
                "Attachment": {"Type": "AWS::EC2::VPCGatewayAttachment", "DependsOn": "%s", "Properties": {
                  "VpcId": {"Fn::GetAtt": ["Vpc", "VpcId"]}, "InternetGatewayId": {"Ref": "Gateway"}}}
                """.formatted(natGatewayProperties, attachmentDependsOn);
    }

    @Test
    void aFailureCancelsWhatIsStillBeingCreatedAndRollsAllOfItBack() throws Exception {
        start(8);
        CountDownLatch creating = new CountDownLatch(1);
        CountDownLatch failed = new CountDownLatch(1);
        creates.put("Slow", value -> {
            creating.countDown();
            await(failed);
            // Ends well after the failure was reported, as a load balancer that was nearly ready does.
            pause();
            return value;
        });
        creates.put("Bad", value -> {
            await(creating);
            // Nothing starts after a failure, so the wait condition has to have started for it to be cancelled.
            awaitEvent("Wait CREATE_IN_PROGRESS");
            failed.countDown();
            throw new AwsException("ValidationError", "bad value", 400);
        });

        Stack stack = create(String.join(",", resource("Done", "\"x\""), resource("Slow", "\"x\"", "Done"),
                resource("Bad", "\"x\"", "Done"), resource("Later", "\"x\"", "Slow"),
                "\"Handle\":{\"Type\":\"AWS::CloudFormation::WaitConditionHandle\"}",
                "\"Wait\":{\"Type\":\"AWS::CloudFormation::WaitCondition\",\"Properties\":{\"Handle\":{\"Ref\":\"Handle\"},"
                        + "\"Timeout\":\"43200\"}}"));

        assertEquals("ROLLBACK_COMPLETE", stack.getStatus());
        assertEquals("bad value", reason(stack, "Bad"));
        assertEquals(CANCELLED, reason(stack, "Slow"));
        assertEquals(CANCELLED, reason(stack, "Wait"));
        assertFalse(events(stack).contains("Later CREATE_IN_PROGRESS"), "nothing starts after a failure");
        String summary = stack.getStatusReason();
        assertTrue(summary.startsWith("The following resource(s) failed to create: [Bad, "), summary);
        assertTrue(summary.contains("Slow") && summary.contains("Wait") && !summary.contains("Done"), summary);
        assertTrue(summary.endsWith("]. Rollback requested by user."), summary);
        assertEquals("bad value", CloudFormationService.failureCause(stack), "a cancelled resource is not the cause");
        assertEquals(Set.of("slow", "done"), Set.copyOf(deleted));
        assertTrue(deleted.indexOf("slow") < deleted.indexOf("done"), "dependents are deleted first");
    }

    @Test
    void withRollbackDisabledWhatWasStillBeingCreatedIsKept() throws Exception {
        start(8);
        CountDownLatch creating = new CountDownLatch(1);
        CountDownLatch failed = new CountDownLatch(1);
        creates.put("Slow", value -> {
            creating.countDown();
            await(failed);
            pause();
            return value;
        });
        creates.put("Bad", value -> {
            await(creating);
            failed.countDown();
            throw new AwsException("ValidationError", "bad value", 400);
        });
        service.createChangeSet("concurrent", "create", "CREATE", "{\"Resources\":{" + resource("Slow", "\"x\"") + ","
                + resource("Bad", "\"x\"") + "}}", null, Map.of(), List.of(), Map.of(), REGION);

        service.executeCreateChangeSet("concurrent", "create", REGION, true).get(30, TimeUnit.SECONDS);

        Stack stack = service.describeStacks("concurrent", REGION).getFirst();
        assertEquals("CREATE_FAILED", stack.getStatus());
        assertEquals("CREATE_COMPLETE", stack.getResources().get("Slow").getStatus());
        assertEquals("The following resource(s) failed to create: [Bad].", stack.getStatusReason());
        assertTrue(deleted.isEmpty());
    }

    @Test
    void aWaitConditionWaitsBesideTheResourceThatSignalsItWithOneSlotLeft() throws Exception {
        start(2);
        // The signaller names the handle only, as an instance's user data does; no order says it comes first.
        creates.put("Signaller", handle -> {
            signals.signal(WaitConditionSignals.tokenOf(handle).orElseThrow(),
                    mapper.createObjectNode().put("Status", "SUCCESS").put("UniqueId", "1").put("Data", "ready"));
            return handle;
        });

        Stack stack = create(String.join(",",
                "\"Handle\":{\"Type\":\"AWS::CloudFormation::WaitConditionHandle\"}",
                "\"Wait\":{\"Type\":\"AWS::CloudFormation::WaitCondition\",\"Properties\":{\"Handle\":{\"Ref\":\"Handle\"},"
                        + "\"Timeout\":\"60\"}}",
                resource("Busy", "\"x\""), resource("Signaller", "{\"Ref\":\"Handle\"}", "Busy")));

        assertEquals("CREATE_COMPLETE", stack.getStatus());
        assertEquals("{\"1\":\"ready\"}", stack.getResources().get("Wait").getAttributes().get("Data"));
    }

    // Catches: a stack that stands still for good, as its custom resource's function waits for the certificate beside it,
    // and two such functions that run at once although resources are made one at a time.
    @Test
    void aStackGoesOnWhileACustomResourcesFunctionRuns() throws Exception {
        start(1);
        creates.put("Validator", event -> {
            awaitEvent(event);
            return event;
        });
        creates.put("Second", event -> {
            assertTrue(events(service.describeStacks("concurrent", REGION).getFirst()).contains(event), event);
            return event;
        });

        assertEquals("CREATE_COMPLETE", create(validated("CREATE_COMPLETE")).getStatus());
        Stack stack = update(validated("UPDATE_COMPLETE"));

        assertEquals("UPDATE_COMPLETE", stack.getStatus());
        assertEquals("Certificate UPDATE_COMPLETE", stack.getResources().get("Validator").getAttributes().get("Value"));
        assertEquals("Validator UPDATE_COMPLETE", stack.getResources().get("Second").getAttributes().get("Value"));
    }

    /** The first custom resource's function waits for the certificate after it, the second one needs the first to have ended. */
    private static String validated(String status) {
        return """
                "Validator":{"Type":"Custom::Validator","Properties":{"Value":"Certificate %1$s"}},
                "Second":{"Type":"Custom::Validator","Properties":{"Value":"Validator %1$s"}},
                """.formatted(status) + resource("Certificate", '"' + status + '"');
    }

    // Catches: a wait condition that holds up the one which the resource that signals it waits for.
    @Test
    void waitConditionsWaitAtTheSameTime() throws Exception {
        start(1);
        for (String signaller : List.of("SignalsFirst", "SignalsSecond")) {
            creates.put(signaller, handle -> {
                signals.signal(WaitConditionSignals.tokenOf(handle).orElseThrow(),
                        mapper.createObjectNode().put("Status", "SUCCESS").put("UniqueId", "1").put("Data", "ready"));
                return handle;
            });
        }

        assertEquals("CREATE_COMPLETE", create(twoWaits("One")).getStatus());
        assertEquals("UPDATE_COMPLETE", update(twoWaits("Two")).getStatus());
    }

    private static String twoWaits(String version) {
        return """
                "First%1$s": {"Type": "AWS::CloudFormation::WaitConditionHandle"},
                "Second%1$s": {"Type": "AWS::CloudFormation::WaitConditionHandle"},
                "First": {"Type": "AWS::CloudFormation::WaitCondition", "Properties": {
                  "Handle": {"Ref": "First%1$s"}, "Timeout": "900"}},
                "Second": {"Type": "AWS::CloudFormation::WaitCondition", "Properties": {
                  "Handle": {"Ref": "Second%1$s"}, "Timeout": "900"}},
                """.formatted(version) + resource("SignalsFirst", "{\"Ref\":\"First" + version + "\"}", "Second") + ","
                + resource("SignalsSecond", "{\"Ref\":\"Second" + version + "\"}");
    }

    private Stack update(String resources) throws Exception {
        service.createChangeSet("concurrent", "update", "UPDATE", "{\"Resources\":{" + resources + "}}", null,
                Map.of(), List.of(), Map.of(), REGION);
        service.executeChangeSet("concurrent", "update", REGION).get(30, TimeUnit.SECONDS);
        return service.describeStacks("concurrent", REGION).getFirst();
    }

    @Test
    void aDeleteStopsTheCreateAndRemovesWhatItMade() throws Exception {
        start(8);
        CountDownLatch creating = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        creates.put("Slow", value -> {
            creating.countDown();
            await(release);
            return value;
        });
        Future<?> create = submit(resource("Slow", "\"x\"") + "," + resource("Later", "\"x\"", "Slow"));
        await(creating);
        Stack stack = service.describeStacks("concurrent", REGION).getFirst();

        Future<?> delete = service.deleteStackForRequest("concurrent", List.of(), REGION, "token");
        release.countDown();
        create.get(30, TimeUnit.SECONDS);
        delete.get(30, TimeUnit.SECONDS);

        assertEquals("DELETE_COMPLETE", service.reportedStackStatus(stack));
        assertEquals(List.of("slow"), deleted);
        assertFalse(events(stack).contains("Later CREATE_IN_PROGRESS"));
    }

    private static List<String> events(Stack stack) {
        return stack.eventsSnapshot().stream()
                .map(event -> event.getLogicalResourceId() + " " + event.getResourceStatus()).toList();
    }

    private static String reason(Stack stack, String logicalId) {
        return stack.eventsSnapshot().stream()
                .filter(event -> logicalId.equals(event.getLogicalResourceId())
                        && "CREATE_FAILED".equals(event.getResourceStatus()))
                .map(StackEvent::getResourceStatusReason).findFirst().orElse(null);
    }

    private void awaitEvent(String event) {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!events(service.describeStacks("concurrent", REGION).getFirst()).contains(event)) {
            assertTrue(System.nanoTime() < end, event);
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5));
        }
    }

    private static void pause() {
        try {
            TimeUnit.MILLISECONDS.sleep(200);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(20, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
