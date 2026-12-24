package io.floci.aws.services.batch;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.batch.model.BatchJob;
import io.floci.aws.services.batch.model.BatchJobDefinition;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.batch.BatchClient;
import software.amazon.awssdk.services.batch.model.ClientException;
import tools.jackson.core.type.TypeReference;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class BatchStoredTagsIntegrationTest {

    private static final String ACCOUNT = "741648910001";
    private static final String OTHER_ACCOUNT = "741648910002";

    @Inject
    StorageFactory storageFactory;

    @Inject
    BatchStoredResourceArns lookup;

    private AccountAwareStorageBackend<BatchJob> jobs;
    private final List<String> seededDefinitions = new ArrayList<>();
    private final List<BatchJob> seededJobs = new ArrayList<>();

    @BeforeEach
    void setUp() {
        jobs = storageFactory.create("batch", "batch-jobs.json", new TypeReference<Map<String, BatchJob>>() {});
    }

    @AfterEach
    void cleanUp() {
        seededJobs.forEach(job -> jobs.deleteForAccount(job.getAccountId(), job.getJobId()));
        AccountAwareStorageBackend<BatchJobDefinition> definitions = storageFactory.create(
                "batch", "batch-job-definitions.json", new TypeReference<Map<String, BatchJobDefinition>>() {});
        seededDefinitions.forEach(arn -> definitions.deleteForAccount(ACCOUNT, arn));
    }

    @Test
    void sdkRejectsAbsentArnScopesWithoutReadingOrChangingTheLocalJob() {
        BatchJob job = seed(ACCOUNT, Region.US_EAST_1, UUID.randomUUID().toString());
        try (BatchClient client = client()) {
            for (String missing : List.of(job.getJobArn().replace(ACCOUNT, OTHER_ACCOUNT),
                    job.getJobArn().replace("us-east-1", "eu-west-1"))) {
                assertEquals(Map.of(), lookup.storedTags(missing));
                assertEquals(400, assertThrows(ClientException.class,
                        () -> client.listTagsForResource(request -> request.resourceArn(missing))).statusCode());
                assertEquals(400, assertThrows(ClientException.class,
                        () -> client.tagResource(request -> request.resourceArn(missing)
                                .tags(Map.of("owner", "changed")))).statusCode());
                assertEquals(400, assertThrows(ClientException.class,
                        () -> client.untagResource(request -> request.resourceArn(missing)
                                .tagKeys("owner"))).statusCode());
                assertEquals(Map.of("owner", ACCOUNT), client.listTagsForResource(request ->
                        request.resourceArn(job.getJobArn())).tags());
            }
        }
    }

    @Test
    void sdkUpdatesOnlyTheJobNamedByTheFullArn() {
        String id = UUID.randomUUID().toString();
        BatchJob local = seed(ACCOUNT, Region.US_EAST_1, id);
        BatchJob foreign = seed(OTHER_ACCOUNT, Region.EU_WEST_1, id);
        try (BatchClient client = client()) {
            assertEquals(Map.of("owner", OTHER_ACCOUNT), lookup.storedTags(foreign.getJobArn()));
            client.tagResource(request -> request.resourceArn(foreign.getJobArn()).tags(Map.of("added", "value")));
            assertEquals(Map.of("owner", OTHER_ACCOUNT, "added", "value"), client.listTagsForResource(request ->
                    request.resourceArn(foreign.getJobArn())).tags());
            client.untagResource(request -> request.resourceArn(foreign.getJobArn()).tagKeys("owner"));
            assertEquals(Map.of("added", "value"), lookup.storedTags(foreign.getJobArn()));
            assertEquals(Map.of("owner", ACCOUNT), client.listTagsForResource(request ->
                    request.resourceArn(local.getJobArn())).tags());
            assertEquals(local.getJobArn(), jobs.getForAccount(ACCOUNT, id).orElseThrow().getJobArn());
        }
    }

    @Test
    void sdkRejectsForeignDefinitionTagsAndPreservesLatestAndInactiveRevisions() {
        try (BatchClient client = client()) {
            String name = "account-tags-" + UUID.randomUUID();
            String first = registerDefinition(client, name);
            String second = registerDefinition(client, name);
            client.deregisterJobDefinition(request -> request.jobDefinition(first));
            for (String reference : List.of(first, second)) {
                String foreign = reference.replace(ACCOUNT, OTHER_ACCOUNT);
                assertEquals(Map.of(), lookup.storedTags(foreign));
                assertEquals(400, assertThrows(ClientException.class,
                        () -> client.listTagsForResource(request -> request.resourceArn(foreign))).statusCode());
                assertEquals(400, assertThrows(ClientException.class,
                        () -> client.tagResource(request -> request.resourceArn(foreign)
                                .tags(Map.of("owner", "changed")))).statusCode());
                assertEquals(400, assertThrows(ClientException.class,
                        () -> client.untagResource(request -> request.resourceArn(foreign)
                                .tagKeys("owner"))).statusCode());
                assertEquals(Map.of("owner", ACCOUNT), client.listTagsForResource(request ->
                        request.resourceArn(reference)).tags());
            }
            client.tagResource(request -> request.resourceArn(first).tags(Map.of("revision", "inactive")));
            client.tagResource(request -> request.resourceArn(second).tags(Map.of("revision", "latest")));
            assertEquals("inactive", client.listTagsForResource(request -> request.resourceArn(first))
                    .tags().get("revision"));
            assertEquals("latest", client.listTagsForResource(request -> request.resourceArn(second))
                    .tags().get("revision"));
            String latest = second.substring(0, second.lastIndexOf(':'));
            assertEquals(400, assertThrows(ClientException.class,
                    () -> client.untagResource(request -> request.resourceArn(latest).tagKeys("revision"))).statusCode());

            client.untagResource(request -> request.resourceArn(second).tagKeys("revision"));
            assertEquals(Map.of("owner", ACCOUNT), client.listTagsForResource(request ->
                    request.resourceArn(second)).tags());
        }
    }

    private String registerDefinition(BatchClient client, String name) {
        String arn = client.registerJobDefinition(request -> request.jobDefinitionName(name).type("container")
                .containerProperties(properties -> properties.image("example/job").vcpus(1).memory(128))
                .tags(Map.of("owner", ACCOUNT))).jobDefinitionArn();
        seededDefinitions.add(arn);
        return arn;
    }

    private BatchJob seed(String account, Region region, String id) {
        BatchJob job = new BatchJob();
        job.setJobId(id);
        job.setJobArn(AwsArnUtils.Arn.of("batch", region.id(), account, "job/" + id).toString());
        job.setJobName("tag-scope-" + id);
        job.setStatus("SUCCEEDED");
        job.setRegion(region.id());
        job.setAccountId(account);
        job.setTags(Map.of("owner", account));
        seededJobs.add(job);
        jobs.putForAccount(account, id, job);
        return job;
    }

    private static BatchClient client() {
        return BatchClient.builder().endpointOverride(URI.create("http://localhost:" + RestAssured.port))
                .httpClientBuilder(UrlConnectionHttpClient.builder()).region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(ACCOUNT, "test")))
                .build();
    }
}
