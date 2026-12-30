package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.ChangeSet;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CloudFormationChangeSetCreationTest {

    @Test
    void updateRequiresParametersWhenStackCreationFinishesDuringPreview() {
        String name = "preview-while-creating";
        String region = "us-east-1";
        S3Service s3 = mock(S3Service.class);
        CloudFormationService service = CloudFormationServiceFixture.create(mock(CfnResourceDispatcher.class),
                s3, Clock.systemUTC(), new InMemoryStorageFactory("000000000000"));
        try {
            String createTemplate = """
                    Conditions:
                      Never: !Equals [a, b]
                    Resources:
                      Queue:
                        Type: AWS::SQS::Queue
                        Condition: Never
                    """;
            service.createChangeSetForRequest(name, "create", "CREATE", createTemplate, null, Map.of(),
                    List.of(), List.of(), Map.of(), region);
            Stack stack = service.describeStacks(name, region).getFirst();
            when(s3.getObject("templates", "resources.json")).thenAnswer(call -> {
                assertEquals("REVIEW_IN_PROGRESS", service.reportedStackStatus(stack));
                service.executeChangeSet(name, "create", region).get(10, TimeUnit.SECONDS);
                assertEquals("CREATE_COMPLETE", service.reportedStackStatus(stack));
                String resources = """
                        {"Queue": {"Type": "AWS::SQS::Queue"}}
                        """;
                return new S3Object("templates", "resources.json", resources.getBytes(StandardCharsets.UTF_8),
                        "application/json");
            });
            String updateTemplate = """
                    Parameters:
                      Required: {Type: String}
                    Resources:
                      Fn::Transform:
                        Name: AWS::Include
                        Parameters: {Location: 's3://templates/resources.json'}
                    """;

            AwsException error = assertThrows(AwsException.class, () -> service.createChangeSetForRequest(name,
                    "invalid-update", "UPDATE", updateTemplate, null, Map.of(), List.of(), List.of(), Map.of(), region));

            assertEquals("ValidationError", error.getErrorCode());
            assertEquals("Parameters: [Required] must have values", error.getMessage());
            assertFalse(stack.getChangeSets().containsKey("invalid-update"));
        } finally {
            service.stop();
        }
    }

    @Test
    void retriesWhenTheFirstStackSnapshotIsStale() {
        AtomicInteger attempts = new AtomicInteger();
        ChangeSet expected = new ChangeSet();
        ChangeSet created = CloudFormationService.createChangeSetAgainstCurrentStack("example",
                () -> attempts.incrementAndGet() == 1 ? null : expected);

        assertSame(expected, created);
        assertEquals(2, attempts.get());
    }

    @Test
    void returnsARetryableErrorAfterThreeStaleStackSnapshots() {
        AtomicInteger attempts = new AtomicInteger();
        AwsException error = assertThrows(AwsException.class, () ->
                CloudFormationService.createChangeSetAgainstCurrentStack("example",
                        () -> attempts.incrementAndGet() <= 3 ? null : new ChangeSet()));

        assertEquals("ServiceUnavailable", error.getErrorCode());
        assertEquals(503, error.getHttpStatus());
        assertEquals(3, attempts.get());
    }

    /** The change set decides which update launches another instance, whose volumes then go with the former one. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {"VolumeSize": 8, "DeleteOnTermination": false} | False
            {"VolumeSize": 8, "DeleteOnTermination": {"Ref": "Delete"}} | False
            {"VolumeSize": "8", "DeleteOnTermination": true} | False
            {"VolumeSize": 9, "DeleteOnTermination": true} | True
            {"VolumeSize": 8, "DeleteOnTermination": true, "KmsKeyId": {"Ref": "Delete"}} | True
            """)
    void anInstanceIsNotReplacedForDeleteOnTermination(String ebs, String replacement) throws Exception {
        CloudFormationService service = CloudFormationServiceFixture.create(new CfnResourceProvisioner() {
            @Override
            public Set<String> resourceTypes() {
                return Set.of("AWS::EC2::Instance");
            }

            @Override
            public void provision(StackResource resource, JsonNode properties, ProvisionContext ctx) {
                resource.setPhysicalId("i-1");
            }

            @Override
            public void delete(String resourceType, String physicalId, String region) {
            }
        });
        String other = "{\"DeviceName\": \"/dev/sdg\", \"Ebs\": {\"VolumeSize\": 1}}";
        String device = "{\"DeviceName\": \"/dev/sdf\", \"Ebs\": %s}";
        String template = """
                {"Parameters": {"Delete": {"Type": "String", "Default": "%s"}},
                 "Resources": {"Server": {"Type": "AWS::EC2::Instance", "Properties": {
                   "ImageId": "ami-12345678", "BlockDeviceMappings": [%s, %s]}}}}
                """;
        String before = device.formatted("{\"VolumeSize\": 8, \"DeleteOnTermination\": true}");
        try {
            CloudFormationServiceFixture.deploy(service, "devices", "CREATE",
                    template.formatted("true", before, other));
            ChangeSet update = service.createChangeSet("devices", "update", "UPDATE",
                    template.formatted("false", other, device.formatted(ebs)), null, Map.of(), List.of(), Map.of(),
                    "us-east-1", "000000000000");

            assertEquals(List.of(replacement), service.computeChangeSetChanges(update, "us-east-1").stream()
                    .map(CloudFormationService.ResourceChange::replacement).toList());
        } finally {
            service.stop();
        }
    }
}
