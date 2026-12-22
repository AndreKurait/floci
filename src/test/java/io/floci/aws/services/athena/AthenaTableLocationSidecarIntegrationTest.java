package io.floci.aws.services.athena;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.services.athena.model.QueryExecution;
import io.floci.aws.services.athena.model.QueryExecutionContext;
import io.floci.aws.services.athena.model.QueryExecutionState;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.glue.model.Database;
import io.floci.aws.services.glue.model.StorageDescriptor;
import io.floci.aws.services.glue.model.Table;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.SidecarContainersProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.athena.AthenaSidecarQueryRunner.ACCOUNT;
import static io.floci.aws.services.athena.AthenaSidecarQueryRunner.REGION;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * floci-duck creates a query's views before it locks the request down, and DuckDB reads an Iceberg table's metadata
 * as it binds the view, so a {@code metadata_location} that is not an S3 location would be read from floci-duck's
 * network position with no egress check. Here the location is an {@code http://} URL of an object Floci's own S3
 * holds, so Floci sees any request made for it: none is, through the real sidecar.
 */
@QuarkusTest
@TestProfile(SidecarContainersProfile.class)
class AthenaTableLocationSidecarIntegrationTest {

    @Inject
    AthenaSidecarQueryRunner athena;

    @Inject
    GlueService glue;

    @Inject
    ContainerReachableEndpoint endpoint;

    @InjectSpy
    S3Service s3;

    private final String unread = "duck-unread-" + System.nanoTime();
    private String database;

    @BeforeAll
    static void requireDocker() {
        SidecarContainersProfile.requireDocker();
    }

    @BeforeEach
    void createTable() {
        String results = athena.createBucket("athena-location");
        s3.createBucket(unread, REGION);
        s3.putObject(unread, "metadata/v1.metadata.json", "{}".getBytes(StandardCharsets.UTF_8), "application/json",
                null);
        database = "lake_" + System.nanoTime();
        Database lake = new Database(database);
        lake.setLocationUri("s3://" + results + "/lake");
        StorageDescriptor descriptor = new StorageDescriptor();
        descriptor.setLocation("s3://" + results + "/lake/events");
        Table table = new Table();
        table.setName("events");
        table.setStorageDescriptor(descriptor);
        table.setParameters(Map.of("table_type", "ICEBERG",
                "metadata_location", endpoint.baseUrl() + "/" + unread + "/metadata/v1.metadata.json"));
        RequestScopes.runAs(ACCOUNT, REGION, () -> {
            glue.createDatabase(lake);
            glue.createTable(database, table);
        });
    }

    @AfterEach
    void dropTable() {
        RequestScopes.runAs(ACCOUNT, REGION, () -> {
            glue.deleteTable(database, "events");
            glue.deleteDatabase(database);
        });
        s3.deleteObject(unread, "metadata/v1.metadata.json");
        s3.deleteBucket(unread);
        athena.deleteBucket();
    }

    @Test
    void anIcebergMetadataLocationThatIsNotS3IsNeverRead() {
        Mockito.clearInvocations(s3);
        QueryExecutionContext context = new QueryExecutionContext();
        context.setDatabase(database);

        QueryExecution execution = athena.execute("SELECT * FROM events", context);

        assertEquals(QueryExecutionState.FAILED, execution.getStatus().getState(),
                execution.getStatus().getStateChangeReason());
        assertEquals(List.of(), Mockito.mockingDetails(s3).getInvocations().stream()
                .filter(call -> Arrays.asList(call.getArguments()).contains(unread))
                .map(call -> call.getMethod().getName()).toList());
    }
}
