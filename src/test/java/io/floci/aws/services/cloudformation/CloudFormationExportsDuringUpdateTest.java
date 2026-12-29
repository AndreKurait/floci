package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CloudFormationResourceRegistry;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.mock;

/**
 * Catches: an export that is missing while its stack is updated or rolls back, so that another stack's update that
 * imports it at that moment fails with "No export named ... found". On AWS an export stays until an update removes it.
 */
@Timeout(60)
class CloudFormationExportsDuringUpdateTest {

    private static final String TYPE = "AWS::Test::Resource";

    /** Runs {@link #atEachWrite} at every write to the stored exports, in the middle of the exporting stack's change. */
    private final class WatchedExports extends InMemoryStorage<String, String> {
        @Override
        public void put(String key, String value) {
            super.put(key, value);
            atEachWrite.run();
        }

        @Override
        public void delete(String key) {
            super.delete(key);
            atEachWrite.run();
        }
    }

    private static final class TestProvisioner implements CfnResourceProvisioner {
        @Override
        public Set<String> resourceTypes() {
            return Set.of(TYPE);
        }

        @Override
        public void provision(StackResource resource, JsonNode properties, ProvisionContext ctx) {
            String value = ctx.resolveOptional(properties, "Value");
            if ("refused".equals(value)) {
                throw new IllegalStateException("refused");
            }
            resource.setPhysicalId(resource.getLogicalId().toLowerCase());
        }

        @Override
        public void delete(String resourceType, String physicalId, String region) {
        }
    }

    private Runnable atEachWrite = () -> { };
    private final CloudFormationService service = CloudFormationServiceFixture.create(
            new CfnResourceDispatcher(JacksonConfig.jsonMapper(),
                    new CloudFormationResourceRegistry(List.of(new TestProvisioner())), null, null,
                    CfnResourceAccesses.unchecked()),
            mock(S3Service.class), Clock.systemUTC(),
            new InMemoryStorageFactory("000000000000").withStore("cloudformation-exports.json", new WatchedExports()));

    @AfterEach
    void stop() {
        service.stop();
    }

    @ParameterizedTest
    @CsvSource({"changed, UPDATE_COMPLETE", "refused, UPDATE_ROLLBACK_COMPLETE"})
    void anImportingStackFindsTheExportAtEveryMomentOfTheUpdate(String value, String ended) throws Exception {
        CloudFormationServiceFixture.deploy(service, "exporter", "CREATE", exporter("first", "second"));
        CloudFormationServiceFixture.deploy(service, "importer", "CREATE", importer(0));
        List<String> meanwhile = Collections.synchronizedList(new ArrayList<>());
        atEachWrite = () -> {
            try {
                CloudFormationServiceFixture.deploy(service, "importer", "UPDATE", importer(meanwhile.size() + 1));
                meanwhile.add(CloudFormationServiceFixture.stack(service, "importer").getStatus());
            } catch (Exception failure) {
                meanwhile.add(failure.toString());
            }
        };

        CloudFormationServiceFixture.deploy(service, "exporter", "UPDATE", exporter(value, "third"));

        assertEquals(ended, CloudFormationServiceFixture.stack(service, "exporter").getStatus());
        assertFalse(meanwhile.isEmpty());
        assertEquals(Set.of("UPDATE_COMPLETE"), Set.copyOf(meanwhile));
        assertEquals(value.equals("changed") ? Set.of("shared", "third")
                : Set.of("shared", "second"), service.listExports("us-east-1").keySet());
    }

    private static String exporter(String value, String other) {
        return """
                {"Resources": {"Owner": {"Type": "%s", "Properties": {"Value": "%s"}}},
                 "Outputs": {"Other": {"Value": "other", "Export": {"Name": "%s"}},
                             "Shared": {"Value": "same", "Export": {"Name": "shared"}}}}
                """.formatted(TYPE, value, other);
    }

    private static String importer(int turn) {
        return """
                {"Resources": {"User": {"Type": "%s", "Properties": {
                    "Turn": "%d", "Value": {"Fn::ImportValue": "shared"}}}}}
                """.formatted(TYPE, turn);
    }
}
