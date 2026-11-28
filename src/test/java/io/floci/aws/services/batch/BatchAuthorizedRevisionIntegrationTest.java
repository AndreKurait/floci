package io.floci.aws.services.batch;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.batch.model.BatchJob;
import io.floci.aws.services.batch.model.BatchJobDefinition;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import io.restassured.RestAssured;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.batch.BatchClient;
import software.amazon.awssdk.services.batch.model.BatchException;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class BatchAuthorizedRevisionIntegrationTest {

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @InjectSpy
    BatchStoredResourceArns lookup;

    @Inject
    BatchService batch;

    @Inject
    ObjectMapper mapper;

    @Inject
    StorageFactory storage;

    @Test
    void signedSubmissionRunsTheAuthorizedRevisionWhenRegistrationIntervenes() throws Exception {
        String name = "authorized-revision-" + UUID.randomUUID().toString().substring(0, 8);
        URI endpoint = URI.create("http://localhost:" + RestAssured.port);
        List<String> definitions = Collections.synchronizedList(new ArrayList<>());
        List<String> jobs = new ArrayList<>();
        try (BatchClient admin = client(endpoint, "test", "test")) {
            String environment = admin.createComputeEnvironment(request -> request.computeEnvironmentName(name)
                    .type("UNMANAGED")).computeEnvironmentArn();
            cleanup.register(() -> {
                try (BatchClient owner = client(endpoint, "test", "test")) {
                    owner.updateComputeEnvironment(request -> request.computeEnvironment(environment).state("DISABLED"));
                    owner.deleteComputeEnvironment(request -> request.computeEnvironment(environment));
                    assertTrue(owner.describeComputeEnvironments(request -> request.computeEnvironments(environment))
                            .computeEnvironments().isEmpty());
                }
            });
            String queue = admin.createJobQueue(request -> request.jobQueueName(name).priority(1)
                    .computeEnvironmentOrder(order -> order.order(1).computeEnvironment(environment))).jobQueueArn();
            cleanup.register(() -> {
                try (BatchClient owner = client(endpoint, "test", "test")) {
                    owner.updateJobQueue(request -> request.jobQueue(queue).state("DISABLED"));
                    owner.deleteJobQueue(request -> request.jobQueue(queue));
                    assertTrue(owner.describeJobQueues(request -> request.jobQueues(queue)).jobQueues().isEmpty());
                }
            });
            cleanup.register(() -> {
                reset(lookup);
                for (String job : jobs) {
                    storage.create("batch", "batch-jobs.json", new TypeReference<Map<String, BatchJob>>() {})
                            .deleteForAccount("000000000000", job);
                }
                for (String definition : definitions) {
                    storage.create("batch", "batch-job-definitions.json",
                            new TypeReference<Map<String, BatchJobDefinition>>() {})
                            .deleteForAccount("000000000000", definition);
                }
            });
            String first = admin.registerJobDefinition(request -> request.jobDefinitionName(name)
                    .type("container").containerProperties(container -> container.image("example/job")))
                    .jobDefinitionArn();
            definitions.add(first);
            String policy = """
                    {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"batch:SubmitJob",
                    "Resource":["%s","%s","arn:aws:batch:us-east-1:000000000000:job/*"]}]}
                    """.formatted(queue, first);
            AtomicBoolean registered = new AtomicBoolean();
            doAnswer(invocation -> {
                Object selected = invocation.callRealMethod();
                if (registered.compareAndSet(false, true)) {
                    String next = batch.registerJobDefinition(mapper.readTree("""
                            {"jobDefinitionName":"%s","type":"container",
                             "containerProperties":{"image":"example/new-job"}}
                            """.formatted(name)), "us-east-1").path("jobDefinitionArn").asText();
                    definitions.add(next);
                }
                return selected;
            }).when(lookup).findByMembers(eq("job-definition-revision"), eq(List.of(name)), eq("us-east-1"));
            try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "batch-revision-", "submit", policy);
                 BatchClient caller = client(endpoint, user.accessKeyId(), user.secretAccessKey())) {
                String job = caller.submitJob(request -> request.jobName(name).jobQueue(queue)
                        .jobDefinition(name)).jobId();
                jobs.add(job);
                assertTrue(registered.get());
                assertEquals(2, definitions.size());
                assertEquals(first, admin.describeJobs(request -> request.jobs(job)).jobs().getFirst().jobDefinition());
                assertEquals(403, assertThrows(BatchException.class, () -> caller.submitJob(request ->
                        request.jobName(name).jobQueue(queue).jobDefinition(name))).statusCode());
                String explicit = caller.submitJob(request -> request.jobName(name).jobQueue(queue)
                        .jobDefinition(first)).jobId();
                jobs.add(explicit);
                assertEquals(first, admin.describeJobs(request -> request.jobs(explicit)).jobs().getFirst().jobDefinition());
            }
        }
    }

    private static BatchClient client(URI endpoint, String key, String secret) {
        return BatchClient.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(key, secret))).build();
    }
}
