package io.floci.aws.services.glue.schemaregistry;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.glue.schemaregistry.model.RegistryId;
import io.floci.aws.services.glue.schemaregistry.model.SchemaId;
import io.floci.aws.services.glue.schemaregistry.model.SchemaVersion;
import io.floci.aws.testing.InMemoryStorageFactory;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Two accounts' schemas of one registry and schema name in one Region: each keeps its own versions. */
class GlueSchemaVersionsPerAccountTest {

    private static final String REGION = "us-east-1";
    private static final String DEFAULT_ACCOUNT = "000000000000";
    private static final String FIRST = "111111111111";
    private static final String SECOND = "222222222222";
    private static final SchemaId SCHEMA = new SchemaId("events", "users", null);
    private static final String V1 = schema("");
    private static final String V2 = schema(",{\"name\":\"mail\",\"type\":\"string\",\"default\":\"\"}");

    private final RequestContext request = new RequestContext();
    private final RegionResolver regions = new RegionResolver(REGION, DEFAULT_ACCOUNT) {
        @Override
        public String getAccountId() {
            return request.getAccountId();
        }
    };
    private InMemoryStorageFactory stores;
    private GlueSchemaRegistryService glue;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void twoAccountsCreateTheSameSchemaName() {
        Instance<RequestContext> requests = mock(Instance.class);
        when(requests.get()).thenReturn(request);
        stores = new InMemoryStorageFactory(DEFAULT_ACCOUNT, requests);
        glue = started();
        for (String account : List.of(FIRST, SECOND)) {
            as(account, () -> {
                glue.createRegistry("events", null, null, REGION);
                return glue.createSchema(new RegistryId("events", null), "users", "AVRO", "BACKWARD", null, V1,
                        null, REGION);
            });
        }
        as(FIRST, () -> glue.registerSchemaVersion(SCHEMA, V2, REGION));
    }

    @Test
    void anAccountFindsTheVersionsOfItsOwnSchemaOnly() {
        assertEachKeepsItsOwn();
    }

    @Test
    void everyAccountFindsItsVersionsAfterARestart() {
        glue = started();

        assertEachKeepsItsOwn();
    }

    @Test
    void deletingOneAccountsSchemaLeavesTheOthersVersions() {
        as(SECOND, () -> glue.deleteSchema(SCHEMA, REGION));

        assertEquals(List.of(1L, 2L), as(FIRST, this::versionNumbers));
    }

    private void assertEachKeepsItsOwn() {
        assertEquals(List.of(1L, 2L), as(FIRST, this::versionNumbers));
        assertEquals(List.of(1L), as(SECOND, this::versionNumbers));
        for (String account : List.of(FIRST, SECOND)) {
            SchemaVersion byNumber = as(account, () -> glue.getSchemaVersion(SCHEMA, null, 1L, false, REGION));
            assertEquals("arn:aws:glue:" + REGION + ":" + account + ":schema/events/users", byNumber.getSchemaArn());
            assertEquals(byNumber.getSchemaVersionId(), as(account, () ->
                    glue.getSchemaByDefinition(SCHEMA, V1, REGION)).getSchemaVersionId());
        }
    }

    private List<Long> versionNumbers() {
        return glue.listSchemaVersions(SCHEMA, REGION).stream().map(SchemaVersion::getVersionNumber).toList();
    }

    private GlueSchemaRegistryService started() {
        request.setAccountId(DEFAULT_ACCOUNT);
        GlueSchemaRegistryService service = new GlueSchemaRegistryService(stores, regions);
        service.afterCdiInit();
        return service;
    }

    private <T> T as(String account, Supplier<T> call) {
        request.setAccountId(account);
        return call.get();
    }

    private static String schema(String moreFields) {
        return "{\"type\":\"record\",\"name\":\"User\",\"namespace\":\"x\",\"fields\":[{\"name\":\"id\","
                + "\"type\":\"long\"}" + moreFields + "]}";
    }
}
