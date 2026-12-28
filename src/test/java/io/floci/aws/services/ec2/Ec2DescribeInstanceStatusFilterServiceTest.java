package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.Tag;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.AbstractMap.SimpleEntry;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.floci.aws.testing.Ec2ServiceFixtures.mockModeService;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DescribeInstanceStatus and DescribeIamInstanceProfileAssociations refuse a filter name the API reference does not
 * list, answer the names they document from what Floci stores, and match nothing for a documented name Floci holds no
 * value for or a filter without values, instead of leaving the filter out of the match.
 */
class Ec2DescribeInstanceStatusFilterServiceTest {

    private static final String REGION = "us-east-1";
    // The Filter.N list of the API reference for DescribeInstanceStatus.
    private static final Set<String> DOCUMENTED_STATUS = Set.of(
            "application-status.status", "attached-ebs-status.status", "availability-zone", "availability-zone-id",
            "event.code", "event.description", "event.instance-event-id", "event.not-after", "event.not-before",
            "event.not-before-deadline", "instance-state-code", "instance-state-name", "instance-status.reachability",
            "instance-status.status", "operator.managed", "operator.principal", "system-status.reachability",
            "system-status.status");

    private final Ec2Service service = mockModeService();

    private static List<Map.Entry<String, List<String>>> filter(String name, String... values) {
        return List.of(new SimpleEntry<>(name, List.of(values)));
    }

    private Instance launch() {
        return service.runInstances(REGION, "ami-test", "t3.micro", 1, 1, null, List.of(), null, null,
                List.of(new Tag("env", "dev")), null, null).getInstances().getFirst();
    }

    private List<String> status(List<Map.Entry<String, List<String>>> filters) {
        return service.describeInstanceStatus(REGION, List.of(), true, filters).stream()
                .map(Instance::getInstanceId).toList();
    }

    @Test
    void everyDocumentedInstanceStatusNameIsAccepted() {
        launch();
        for (String name : DOCUMENTED_STATUS) {
            service.describeInstanceStatus(REGION, List.of(), true, filter(name, "x"));
        }
        assertEquals(DOCUMENTED_STATUS, Ec2Service.DESCRIBE_INSTANCE_STATUS_FILTER_NAMES);
    }

    @Test
    void anInstanceStatusFilterNameTheApiDoesNotListIsRefused() {
        launch();
        for (String name : List.of("instance-id", "tag:env", "tag-key", "vpc-id", "no-such-filter")) {
            AwsException error = assertThrows(AwsException.class,
                    () -> service.describeInstanceStatus(REGION, List.of(), true, filter(name, "x")));
            assertEquals("InvalidParameterValue", error.getErrorCode());
            assertTrue(error.getMessage().contains(name), error.getMessage());
        }
    }

    @Test
    void theStatusChecksAnswerOkAndPassedAndNothingElse() {
        Instance instance = launch();
        for (String name : List.of("instance-status.status", "system-status.status")) {
            assertEquals(List.of(instance.getInstanceId()), status(filter(name, "ok")));
            assertEquals(List.of(), status(filter(name, "impaired", "initializing")));
        }
        for (String name : List.of("instance-status.reachability", "system-status.reachability")) {
            assertEquals(List.of(instance.getInstanceId()), status(filter(name, "passed")));
            assertEquals(List.of(), status(filter(name, "failed")));
        }
    }

    @Test
    void theInstanceStatusOfAnInstanceThatFailsItsCheckIsImpairedAndFailed() {
        Instance instance = launch();
        launch();
        List<String> own = List.of(instance.getInstanceId());

        service.statusChecks.checked(Set.of(instance.getInstanceId()), false, Instant.EPOCH);

        assertEquals(own, status(filter("instance-status.status", "impaired")));
        assertEquals(own, status(filter("instance-status.reachability", "failed")));
        assertEquals(List.of(), status(filter("system-status.status", "impaired")));
        assertEquals(1, status(filter("instance-status.status", "ok")).size());
        assertEquals(1, status(filter("instance-status.reachability", "passed")).size());
        assertEquals(2, status(filter("system-status.reachability", "passed")).size());
    }

    @Test
    void aDocumentedNameFlociReportsNoValueForMatchesNothing() {
        launch();
        for (String name : List.of("application-status.status", "attached-ebs-status.status", "event.code",
                "event.description", "event.instance-event-id", "event.not-after", "event.not-before",
                "event.not-before-deadline")) {
            assertEquals(List.of(), status(filter(name, "*")), name);
        }
    }

    @Test
    void theStoredInstanceNamesNarrowTheList() {
        Instance instance = launch();
        String zone = service.describeInstances(REGION, List.of(instance.getInstanceId()), Map.of())
                .getFirst().getInstances().getFirst().getPlacement().getAvailabilityZone();
        List<String> own = List.of(instance.getInstanceId());

        assertEquals(own, status(filter("availability-zone", zone)));
        assertEquals(List.of(), status(filter("availability-zone", "eu-west-1a")));
        assertEquals(own, status(filter("instance-state-name", "run*")));
        assertEquals(List.of(), status(filter("instance-state-name", "stopped")));
        assertEquals(own, status(filter("instance-state-code", "16")));
        assertEquals(List.of(), status(filter("instance-state-code", "80")));
        assertEquals(own, status(filter("operator.managed", "false")));
        assertEquals(List.of(), status(filter("operator.managed", "true")));
    }

    @Test
    void aFilterWithoutValuesMatchesNothingAndEveryFilterMustAdmit() {
        Instance instance = launch();
        for (String name : List.of("instance-state-name", "instance-status.status", "operator.managed")) {
            assertEquals(List.of(), status(filter(name)), name);
        }
        assertEquals(List.of(instance.getInstanceId()), status(List.of(
                new SimpleEntry<>("instance-state-name", List.of("running")),
                new SimpleEntry<>("instance-status.status", List.of("ok")))));
        assertEquals(List.of(), status(List.of(
                new SimpleEntry<>("instance-state-name", List.of("running")),
                new SimpleEntry<>("instance-status.status", List.of("impaired")))));
    }

    @Test
    void everyDocumentedAssociationNameIsAcceptedAndAnyOtherRefused() {
        Set<String> documented = Ec2Service.DESCRIBE_IAM_INSTANCE_PROFILE_ASSOCIATIONS_FILTER_NAMES;
        assertEquals(Set.of("instance-id", "state"), documented);
        for (String name : documented) {
            assertEquals(List.of(),
                    service.describeIamInstanceProfileAssociations(REGION, List.of(), filter(name, "x")));
        }
        for (String name : List.of("association-id", "iam-instance-profile.arn", "tag:env", "vpc-id")) {
            AwsException error = assertThrows(AwsException.class,
                    () -> service.describeIamInstanceProfileAssociations(REGION, List.of(), filter(name, "x")));
            assertEquals("InvalidParameterValue", error.getErrorCode());
            assertTrue(error.getMessage().contains(name), error.getMessage());
        }
    }
}
