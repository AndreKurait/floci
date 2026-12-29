package io.floci.aws.services.athena;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.services.floci.duck.FlociDuckClient;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.glue.S3TablesCatalogAccess;
import io.floci.aws.services.glue.iceberg.GlueIcebergCatalog;
import io.floci.aws.services.glue.iceberg.GlueIcebergTokens;
import io.floci.aws.services.glue.iceberg.IcebergRestException;
import io.floci.aws.services.glue.model.Column;
import io.floci.aws.services.glue.model.StorageDescriptor;
import io.floci.aws.services.glue.model.Table;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.testing.InlineMocks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Which statements write an Iceberg table and how they are pointed at the attached catalog, which Iceberg tables
 * {@code CREATE TABLE} accepts, and which snapshots and files {@code VACUUM} keeps.
 */
class AthenaIcebergStatementsTest {

    private static final long NOW = 1_000_000_000L;
    private static final long DAY = Duration.ofDays(1).toMillis();

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private GlueIcebergCatalog catalog;
    private GlueService glue;
    private S3Service s3;
    private GlueIcebergTokens tokens;
    private FlociDuckClient duck;
    private AthenaIcebergStatements statements;

    @BeforeEach
    void setUp() {
        catalog = Mockito.mock(GlueIcebergCatalog.class);
        when(catalog.tableReader(anyString(), anyString(), anyString()))
                .thenReturn(S3TablesCatalogAccess.Reader.CALLER);
        glue = Mockito.mock(GlueService.class);
        s3 = Mockito.mock(S3Service.class);
        tokens = Mockito.mock(GlueIcebergTokens.class);
        duck = Mockito.mock(FlociDuckClient.class);
        ContainerReachableEndpoint endpoint = Mockito.mock(ContainerReachableEndpoint.class);
        when(endpoint.baseUrl()).thenReturn("http://floci:4566");
        statements = new AthenaIcebergStatements(catalog, glue, s3, tokens, endpoint, duck,
                new RegionResolver("eu-west-1", "111122223333"), mapper,
                Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC));
    }

    private void glueTable(String database, String name, boolean iceberg) {
        Table table = new Table();
        table.setName(name);
        Map<String, String> parameters = new HashMap<>();
        if (iceberg) {
            parameters.put("table_type", "ICEBERG");
            parameters.put("metadata_location", "s3://lake/" + name + "/metadata/00000-a.metadata.json");
        }
        table.setParameters(parameters);
        when(glue.getTable(database, name)).thenReturn(table);
    }

    // ─── Writes ──────────────────────────────────────────────────────────────────

    @Test
    void theTargetOfEachWritingStatementIsFoundPastCommentsAndQuoting() {
        String insert = "-- load\n/* batch */ insert into Lake . \"Ev\"\"ents\" (a) SELECT 1";
        AthenaIcebergStatements.Target target = AthenaIcebergStatements.target(insert);
        assertEquals("lake", target.database());
        assertEquals("ev\"ents", target.table());
        assertEquals("Lake . \"Ev\"\"ents\"", insert.substring(target.start(), target.end()));

        assertEquals(new AthenaIcebergStatements.Target(null, "events", false, 12, 18),
                AthenaIcebergStatements.target("DELETE FROM events WHERE id = 1"));
        AthenaIcebergStatements.Target merge = AthenaIcebergStatements.target(
                "MERGE INTO awsdatacatalog.lake.events AS t USING src s ON t.id = s.id WHEN MATCHED THEN DELETE");
        assertEquals("lake", merge.database());
        assertEquals("events", merge.table());
        assertTrue(merge.catalogNamed());
        assertEquals("events", AthenaIcebergStatements.target("UPDATE events SET a = 1").table());

        assertNull(AthenaIcebergStatements.target("UPDATE other_catalog.lake.events SET a = 1"));
        assertNull(AthenaIcebergStatements.target("SELECT * FROM events"));
        assertNull(AthenaIcebergStatements.target("INSERT INTO"));
        assertNull(AthenaIcebergStatements.target("INSERT INTO \"events VALUES (1)"));
    }

    @Test
    void aWriteToAnIcebergTableGoesThroughTheAttachedCatalogWithATokenForTheCallingAccount() {
        glueTable("lake", "events", true);
        when(tokens.mint(eq("111122223333"), eq("eu-west-1"), any(), eq("AKIACALLER"))).thenReturn("tok'en");

        AthenaIcebergStatements.IcebergWrite write = statements.write(
                "INSERT INTO events SELECT * FROM staging", "AwsDataCatalog", "lake", "AKIACALLER");

        assertEquals("INSERT INTO glue_iceberg.\"lake\".\"events\" SELECT * FROM staging", write.query());
        assertEquals("""
                INSTALL iceberg; LOAD iceberg;
                ATTACH '111122223333' AS glue_iceberg (TYPE iceberg, ENDPOINT 'http://floci:4566/iceberg', \
                AUTHORIZATION_TYPE 'oauth2', TOKEN 'tok''en', ACCESS_DELEGATION_MODE 'none');
                """, write.setupSql());
        statements.finished(write);
        verify(tokens).revoke("tok'en");
    }

    /**
     * In an S3 Tables context catalog, a write naming the default catalog goes through Glue's attachment, and one
     * naming no catalog is the context's, which the S3 Tables attachment serves.
     */
    @Test
    void inAnS3TablesContextOnlyAWriteNamingTheDefaultCatalogGoesThroughGlue() {
        glueTable("lake", "events", true);
        when(tokens.mint(eq("111122223333"), eq("eu-west-1"), any(), any())).thenReturn("tok");

        assertNull(statements.write("INSERT INTO events VALUES (1)", "s3tablescatalog/bucket", "lake", null));
        assertNull(statements.write("INSERT INTO lake.events VALUES (1)", "s3tablescatalog/bucket", "sales", null));
        verify(tokens, never()).mint(anyString(), anyString(), any(), any());
        AthenaIcebergStatements.IcebergWrite write = statements.write(
                "INSERT INTO awsdatacatalog.lake.events SELECT * FROM orders", "s3tablescatalog/bucket", "sales", null);
        assertEquals("INSERT INTO glue_iceberg.\"lake\".\"events\" SELECT * FROM orders", write.query());
        statements.finished(write);
    }

    @Test
    void aWriteToAHiveTableOrAMissingOneIsLeftAlone() {
        glueTable("lake", "hive_events", false);
        when(glue.getTable("lake", "missing")).thenThrow(new AwsException("EntityNotFoundException", "missing", 400));

        assertNull(statements.write("INSERT INTO lake.hive_events VALUES (1)", "default"));
        assertNull(statements.write("INSERT INTO missing VALUES (1)", "lake"));
        assertNull(statements.write("SELECT 1", "lake"));
        verify(tokens, never()).mint(anyString(), anyString(), any(), any());
    }

    @Test
    void anS3TablesCatalogIsAttachedUnderItsOwnNameAndIsTheSearchPathAsTheContext() {
        when(tokens.mint(eq("111122223333"), eq("eu-west-1"), any(), any())).thenReturn("tok");
        assertEquals("lake", AthenaIcebergStatements.s3TablesBucket("S3TablesCatalog/lake"));
        assertNull(AthenaIcebergStatements.s3TablesBucket("AwsDataCatalog"));
        assertNull(statements.s3TablesAttachment("SELECT 1", "AwsDataCatalog", "default", null));

        AthenaIcebergStatements.S3TablesAttachment attachment = statements.s3TablesAttachment(
                "INSERT INTO \"s3tablescatalog/other\".ns.t SELECT * FROM orders", "s3tablescatalog/lake", "sales",
                "AKIACALLER");

        assertEquals("INSTALL iceberg; LOAD iceberg;\n"
                + "ATTACH '111122223333:s3tablescatalog/lake' AS \"s3tablescatalog/lake\" (TYPE iceberg, ENDPOINT "
                + "'http://floci:4566/iceberg', AUTHORIZATION_TYPE 'oauth2', TOKEN 'tok', ACCESS_DELEGATION_MODE 'none');\n"
                + "ATTACH '111122223333:s3tablescatalog/other' AS \"s3tablescatalog/other\" (TYPE iceberg, ENDPOINT "
                + "'http://floci:4566/iceberg', AUTHORIZATION_TYPE 'oauth2', TOKEN 'tok', ACCESS_DELEGATION_MODE 'none');\n",
                attachment.attachSql());
        assertEquals("SET search_path = '\"s3tablescatalog/lake\".\"sales\",memory.main';\n", attachment.searchPathSql());
        statements.finished(attachment);
        verify(tokens).revoke("tok");
    }

    /**
     * A catalog only a comment or a string literal names is not attached, and a context namespace the bucket does
     * not have (Athena's {@code default} for a query naming none) is not the search path, which the engine would
     * refuse.
     */
    @Test
    void anS3TablesCatalogNamedOnlyInACommentOrLiteralIsNotAttachedNorAMissingNamespaceSearched() {
        when(tokens.mint(eq("111122223333"), eq("eu-west-1"), any(), any())).thenReturn("tok");
        assertNull(statements.s3TablesAttachment("SELECT '\"s3tablescatalog/a\".ns.t' -- \"s3tablescatalog/b\".ns.t\n"
                + "/* \"s3tablescatalog/c\".ns.t */ FROM dual", "AwsDataCatalog", "default", null));

        IcebergRestException missing = InlineMocks.inlineMock(IcebergRestException.class);
        when(missing.type()).thenReturn("NoSuchNamespaceException");
        when(catalog.loadNamespace("s3tablescatalog:lake", "default")).thenThrow(missing);
        AthenaIcebergStatements.S3TablesAttachment attachment = statements.s3TablesAttachment(
                "SELECT * FROM \"s3tablescatalog/lake\".sales.orders", "s3tablescatalog/lake", "default", null);
        assertTrue(attachment.attachSql().contains("AS \"s3tablescatalog/lake\""), attachment.attachSql());
        assertEquals("", attachment.searchPathSql());
    }

    /**
     * The engine lists a placeholder column for an Iceberg table no statement has bound, so a query reading
     * {@code information_schema.columns} describes every table of each catalog it attaches first, leaving out what
     * the catalog cannot list or load: the engine would stop at a statement that fails.
     */
    @Test
    void aQueryReadingInformationSchemaColumnsDescribesEveryTableOfItsS3TablesCatalogs() {
        when(tokens.mint(eq("111122223333"), eq("eu-west-1"), any(), any())).thenReturn("tok");
        when(catalog.listTables("s3tablescatalog:lake", "ops")).thenReturn(tables("ops"));
        IcebergRestException missing = InlineMocks.inlineMock(IcebergRestException.class);
        when(catalog.listNamespaces("s3tablescatalog:gone", null)).thenThrow(missing);
        when(catalog.listNamespaces("s3tablescatalog:lake", null)).thenReturn(namespaces("dropped", "sales", "ops"));
        when(catalog.listTables("s3tablescatalog:lake", "dropped")).thenThrow(missing);
        when(catalog.listTables("s3tablescatalog:lake", "sales"))
                .thenReturn(tables("sales", "orders", "unreadable", "a\"b"));
        when(catalog.loadTable("s3tablescatalog:lake", "sales", "unreadable", null)).thenThrow(missing);

        AthenaIcebergStatements.S3TablesAttachment attachment = statements.s3TablesAttachment(
                "SELECT column_name FROM Information_Schema.Columns c JOIN \"s3tablescatalog/gone\".ns.t ON true",
                "s3tablescatalog/lake", "sales", null);

        assertTrue(attachment.attachSql().endsWith("ACCESS_DELEGATION_MODE 'none');\n"
                + "DESCRIBE \"s3tablescatalog/lake\".\"sales\".\"orders\";\n"
                + "DESCRIBE \"s3tablescatalog/lake\".\"sales\".\"a\"\"b\";\n"), attachment.attachSql());
        assertEquals(2, attachment.attachSql().split("DESCRIBE ", -1).length - 1, attachment.attachSql());
        for (String split : List.of("information_schema./* c */columns", "information_schema /* c */ .columns",
                "information_schema -- c\n.columns")) {
            assertTrue(statements.s3TablesAttachment("SELECT * FROM " + split, "s3tablescatalog/lake", "sales", null)
                    .attachSql().contains("DESCRIBE "), split);
        }
    }

    /**
     * The caller's session has to reach the files of the tables a query may name in S3 Tables catalogs, and to write
     * those of the one it changes: by its full name, or, in a context catalog, by its namespace or without it.
     */
    @Test
    void anAttachmentSaysWhereTheTablesAQueryNamesAreAndTheOneItChanges() {
        when(tokens.mint(eq("111122223333"), eq("eu-west-1"), any(), any())).thenReturn("tok");
        when(catalog.tableLocation(anyString(), anyString(), anyString())).thenReturn(Optional.empty());
        s3Table("lake", "sales", "orders");
        s3Table("lake", "ops", "runs");
        s3Table("other", "ns", "t");

        AthenaIcebergStatements.S3TablesAttachment merge = attachment("MERGE INTO orders USING ops.runs r "
                + "ON orders.id = r.id WHEN MATCHED THEN DELETE");
        assertEquals(List.of("s3://sales-orders", "s3://ops-runs"), merge.locations());
        assertEquals("s3://sales-orders", merge.written());
        AthenaIcebergStatements.S3TablesAttachment insert = attachment("INSERT INTO \"s3tablescatalog/other\".ns.t "
                + "SELECT * FROM \"orders$files\"");
        assertEquals(Set.of("s3://ns-t", "s3://sales-orders"), Set.copyOf(insert.locations()));
        assertEquals("s3://ns-t", insert.written());
        assertEquals("s3://ops-runs", attachment("DELETE FROM Ops.Runs").written());
        AthenaIcebergStatements.S3TablesAttachment select = attachment("SELECT * FROM ops.runs");
        assertEquals(List.of("s3://ops-runs"), select.locations());
        assertNull(select.written());
        AthenaIcebergStatements.S3TablesAttachment glueWrite = attachment(
                "INSERT INTO awsdatacatalog.sales.orders SELECT * FROM ops.runs");
        assertEquals(List.of("s3://ops-runs"), glueWrite.locations());
        assertNull(glueWrite.written());

        AthenaIcebergStatements.S3TablesAttachment unchecked = statements.s3TablesAttachment("DELETE FROM orders",
                "s3tablescatalog/lake", "sales", null);
        assertEquals(List.of(), unchecked.locations());
        assertNull(unchecked.written());
    }

    /** The catalog is asked before the token is made, so that a query it refuses leaves none for the engine. */
    @Test
    void aCatalogThatRefusesTheCallerLeavesNoToken() {
        IcebergRestException refused = InlineMocks.inlineMock(IcebergRestException.class);
        when(refused.type()).thenReturn("AccessDeniedException");
        when(catalog.loadNamespace("s3tablescatalog:lake", "sales")).thenThrow(refused);

        assertThrows(IcebergRestException.class, () -> attachment("SELECT * FROM orders"));

        verify(tokens, never()).mint(anyString(), anyString(), any(), any());
    }

    /**
     * Under Lake Formation's access control the registered role reads a table for a caller with a permission on its
     * data, and nobody for one without. The table a statement changes is its caller's to read and write.
     */
    @Test
    void anAttachmentSaysWhichTablesTheRegisteredRoleReads() {
        when(tokens.mint(eq("111122223333"), eq("eu-west-1"), any(), any())).thenReturn("tok");
        when(catalog.tableLocation(anyString(), anyString(), anyString())).thenReturn(Optional.empty());
        s3Table("lake", "sales", "orders");
        s3Table("lake", "sales", "secret");
        s3Table("lake", "ops", "runs");
        String role = "arn:aws:iam::111122223333:role/vends";
        when(catalog.tableReader("s3tablescatalog:lake", "ops", "runs"))
                .thenReturn(new S3TablesCatalogAccess.Reader(true, role));
        when(catalog.tableReader("s3tablescatalog:lake", "sales", "secret"))
                .thenReturn(S3TablesCatalogAccess.Reader.NOBODY);

        AthenaIcebergStatements.S3TablesAttachment read = attachment("SELECT * FROM orders, ops.runs, secret");
        assertEquals(Set.of("s3://sales-orders", "s3://ops-runs"), Set.copyOf(read.locations()));
        assertEquals(Map.of("s3://ops-runs", role), read.vended());
        AthenaIcebergStatements.S3TablesAttachment write = attachment("INSERT INTO secret SELECT * FROM ops.runs");
        assertEquals(Set.of("s3://sales-secret", "s3://ops-runs"), Set.copyOf(write.locations()));
        assertEquals(Map.of("s3://ops-runs", role), write.vended());
        assertEquals("s3://sales-secret", write.written());
        assertEquals(Map.of(), attachment("INSERT INTO ops.runs SELECT * FROM ops.runs").vended());
    }

    private AthenaIcebergStatements.S3TablesAttachment attachment(String query) {
        return statements.s3TablesAttachment(query, "s3tablescatalog/lake", "sales", "AKIACALLER");
    }

    private void s3Table(String bucket, String namespace, String name) {
        when(catalog.tableLocation("s3tablescatalog:" + bucket, namespace, name))
                .thenReturn(Optional.of("s3://" + namespace + "-" + name));
    }

    @Test
    void aQueryThatDoesNotReadInformationSchemaColumnsDescribesNoTable() {
        when(tokens.mint(eq("111122223333"), eq("eu-west-1"), any(), any())).thenReturn("tok");
        for (String query : List.of("SELECT * FROM orders", "SELECT table_name FROM information_schema.tables",
                "SELECT 'information_schema.columns' FROM orders -- information_schema.columns",
                "SELECT columns FROM orders", "SELECT information_schema, columns FROM orders",
                "SELECT information_schema /* c */ columns FROM orders")) {
            assertFalse(statements.s3TablesAttachment(query, "s3tablescatalog/lake", "sales", null).attachSql()
                    .contains("DESCRIBE"), query);
        }
        verify(catalog, never()).listNamespaces(anyString(), any());
    }

    private ObjectNode namespaces(String... names) {
        ObjectNode listed = mapper.createObjectNode();
        for (String name : names) {
            listed.withArray("namespaces").addArray().add(name);
        }
        return listed;
    }

    private ObjectNode tables(String namespace, String... names) {
        ObjectNode listed = mapper.createObjectNode();
        listed.putArray("identifiers");
        for (String name : names) {
            ObjectNode identifier = listed.withArray("identifiers").addObject();
            identifier.putArray("namespace").add(namespace);
            identifier.put("name", name);
        }
        return listed;
    }

    // ─── CREATE TABLE ─────────────────────────────────────────────────────────────

    private static AthenaHiveDdl.CreateIcebergTable create(boolean ifNotExists, Map<String, String> properties) {
        return new AthenaHiveDdl.CreateIcebergTable(new AthenaHiveDdl.TableRef(null, "events"), ifNotExists,
                List.of(new Column("id", "bigint")), List.of(), "s3://lake/events/", properties);
    }

    @Test
    void createTableAsksTheCatalogForAVersion2TableWithItsProperties() {
        when(glue.getTable("lake", "events")).thenThrow(new AwsException("EntityNotFoundException", "missing", 400));

        statements.createTable("lake", create(false, Map.of("Format", "parquet",
                "vacuum_max_snapshot_age_seconds", "60")), null);

        ArgumentCaptor<JsonNode> request = ArgumentCaptor.forClass(JsonNode.class);
        verify(catalog).createTable(eq(":"), eq("lake"), request.capture());
        assertEquals("events", request.getValue().path("name").asString());
        assertEquals("s3://lake/events/", request.getValue().path("location").asString());
        assertEquals(Map.of("format", "parquet", "vacuum_max_snapshot_age_seconds", "60", "format-version", "2"),
                mapper.convertValue(request.getValue().path("properties"), Map.class));
    }

    @Test
    void createTableRefusesPropertiesAthenaDoesNotAllowAndFormatsFlociCannotWrite() {
        AwsException unknown = assertThrows(AwsException.class,
                () -> statements.createTable("lake", create(false, Map.of("write.format.default", "parquet")), null));
        assertTrue(unknown.getMessage().contains("write.format.default"), unknown.getMessage());

        AwsException orc = assertThrows(AwsException.class,
                () -> statements.createTable("lake", create(false, Map.of("format", "orc")), null));
        assertEquals("InvalidRequestException", orc.getErrorCode());
        verify(catalog, never()).createTable(anyString(), anyString(), any());
    }

    @Test
    void createTableIfNotExistsLeavesAnExistingTableAlone() {
        glueTable("lake", "events", true);

        statements.createTable("lake", create(true, Map.of()), null);

        verify(catalog, never()).createTable(anyString(), anyString(), any());
    }

    // ─── VACUUM ───────────────────────────────────────────────────────────────────

    private static String snapshot(long id, Long parent, long timestamp) {
        return "{\"snapshot-id\":" + id + (parent == null ? "" : ",\"parent-snapshot-id\":" + parent)
                + ",\"timestamp-ms\":" + timestamp + ",\"manifest-list\":\"s3://lake/events/metadata/snap-" + id
                + ".avro\"}";
    }

    @Test
    void vacuumKeepsTagsTheNewestSnapshotsOfEachBranchAndAnythingNewerThanTheCutoff() throws Exception {
        JsonNode metadata = mapper.readTree("{\"snapshots\":[" + String.join(",",
                snapshot(1, null, 100), snapshot(2, 1L, 200), snapshot(3, 2L, 300), snapshot(4, null, 50),
                snapshot(5, null, 400)) + "],\"refs\":{\"main\":{\"snapshot-id\":3,\"type\":\"branch\"},"
                + "\"v1\":{\"snapshot-id\":1,\"type\":\"tag\"}}}");

        assertEquals(Set.of(3L, 1L, 5L), AthenaIcebergStatements.retainedSnapshots(metadata, 250, 1));
        assertEquals(Set.of(3L, 2L, 1L, 5L), AthenaIcebergStatements.retainedSnapshots(metadata, 250, 2));
        assertEquals(Set.of(1L, 2L, 3L, 4L, 5L), AthenaIcebergStatements.retainedSnapshots(metadata, 0, 1));
    }

    @Test
    void vacuumExpiresOldSnapshotsAndDeletesOnlyFilesNothingRetainedReferences() throws Exception {
        glueTable("lake", "events", true);
        long old = NOW - 10 * DAY;
        String base = "s3://lake/events/metadata/";
        ObjectNode before = (ObjectNode) mapper.readTree("{\"table-uuid\":\"u\",\"location\":\"s3://lake/events\","
                + "\"properties\":{},\"snapshots\":[" + snapshot(1, null, old) + "," + snapshot(2, 1L, old + 1)
                + "],\"refs\":{\"main\":{\"snapshot-id\":2,\"type\":\"branch\"}},\"metadata-log\":[]}");
        ObjectNode after = before.deepCopy();
        after.withArray("snapshots").remove(0);
        // A retained manifest list and a statistics file named with the other S3 schemes are still referenced.
        ((ObjectNode) after.withArray("snapshots").get(0)).put("manifest-list",
                "s3a://lake/events/metadata/snap-2.avro");
        after.withArray("statistics").addObject().put("snapshot-id", 2)
                .put("statistics-path", "s3n://lake/events/metadata/stats-2.puffin");
        after.withArray("metadata-log").addObject().put("metadata-file", base + "00001-b.metadata.json");
        when(catalog.loadTable(":", "lake", "events", null)).thenReturn(loaded(base + "00001-b.metadata.json",
                before));
        when(catalog.commitTable(eq(":"), eq("lake"), eq("events"), any()))
                .thenReturn(loaded(base + "00002-c.metadata.json", after));
        when(s3.getBucketOwnerAccountId("lake")).thenReturn("111122223333");
        when(duck.query(anyString(), anyString(), eq("111122223333"))).thenReturn(List.of(Map.of(
                "manifest_path", "s3a://lake/events/metadata/m2.avro",
                "file_path", "s3://lake/events/data/kept.parquet")));
        when(s3.listObjectsWithPrefixes(eq("lake"), eq("events/"), isNull(), anyInt(), isNull(), isNull()))
                .thenReturn(new S3Service.ListObjectsResult(List.of(
                        object("events/metadata/00000-a.metadata.json", old),
                        object("events/metadata/00001-b.metadata.json", old),
                        object("events/metadata/00002-c.metadata.json", NOW),
                        object("events/metadata/snap-1.avro", old),
                        object("events/metadata/snap-2.avro", old),
                        object("events/metadata/stats-2.puffin", old),
                        object("events/metadata/m1.avro", old),
                        object("events/metadata/m2.avro", old),
                        object("events/data/expired.parquet", old),
                        object("events/data/kept.parquet", old),
                        object("events/data/in-flight.parquet", NOW - 1000)), List.of(), false, null));

        statements.vacuum(new AthenaHiveDdl.TableRef("lake", "events"), "default");

        ArgumentCaptor<JsonNode> commit = ArgumentCaptor.forClass(JsonNode.class);
        verify(catalog).commitTable(eq(":"), eq("lake"), eq("events"), commit.capture());
        assertEquals(mapper.readTree("""
                {"requirements":[{"type":"assert-table-uuid","uuid":"u"},
                  {"type":"assert-ref-snapshot-id","ref":"main","snapshot-id":2}],
                 "updates":[{"action":"remove-snapshots","snapshot-ids":[1]}]}
                """), mapper.readTree(commit.getValue().toString()));
        ArgumentCaptor<String> deleted = ArgumentCaptor.forClass(String.class);
        verify(s3, Mockito.atLeastOnce()).deleteObject(eq("lake"), deleted.capture());
        assertEquals(Set.of("events/metadata/00000-a.metadata.json", "events/metadata/snap-1.avro",
                "events/metadata/m1.avro", "events/data/expired.parquet"), Set.copyOf(deleted.getAllValues()));
    }

    /**
     * Under IAM enforcement VACUUM reads and deletes as its caller: the engine reads the metadata through the caller's
     * access, never as the account, and a file the caller may not delete stays, as Athena's VACUUM leaves it; a caller
     * who may not list the table's folder gets nothing deleted.
     */
    @Test
    void vacuumAsItsCallerReadsThroughTheCallersAccessAndDeletesOnlyWhatItMay() throws Exception {
        glueTable("lake", "events", true);
        long old = NOW - 10 * DAY;
        String base = "s3://lake/events/metadata/";
        ObjectNode metadata = (ObjectNode) mapper.readTree("{\"table-uuid\":\"u\",\"location\":\"s3://lake/events\","
                + "\"properties\":{},\"snapshots\":[" + snapshot(2, null, NOW) + "],"
                + "\"refs\":{\"main\":{\"snapshot-id\":2,\"type\":\"branch\"}},\"metadata-log\":[]}");
        when(catalog.loadTable(":", "lake", "events", null)).thenReturn(loaded(base + "00001-b.metadata.json",
                metadata));
        when(s3.getBucketOwnerAccountId("lake")).thenReturn("111122223333");
        when(s3.listObjectsWithPrefixes(eq("lake"), eq("events/"), isNull(), anyInt(), isNull(), isNull()))
                .thenReturn(new S3Service.ListObjectsResult(List.of(
                        object("events/data/orphan-a.parquet", old),
                        object("events/data/orphan-b.parquet", old)), List.of(), false, null));
        List<String> reads = new ArrayList<>();
        Set<String> deletable = Set.of("events/data/orphan-a.parquet");
        boolean[] mayList = {true};
        AthenaIcebergStatements.CallerAccess access = new AthenaIcebergStatements.CallerAccess() {
            @Override
            public <T> T asCaller(Supplier<T> call) {
                return call.get();
            }

            @Override
            public List<Map<String, Object>> query(String sql, String setup, String location) {
                reads.add(location);
                return List.of();
            }

            @Override
            public boolean mayList(String bucket, String prefix) {
                return mayList[0];
            }

            @Override
            public boolean mayDelete(String bucket, String key) {
                return deletable.contains(key);
            }
        };

        statements.vacuum(new AthenaHiveDdl.TableRef("lake", "events"), "default", access);

        assertEquals(List.of("s3://lake/events"), reads);
        verify(duck, never()).query(anyString(), anyString(), anyString());
        verify(s3).deleteObject("lake", "events/data/orphan-a.parquet");
        verify(s3, never()).deleteObject("lake", "events/data/orphan-b.parquet");

        mayList[0] = false;
        Mockito.clearInvocations(s3);
        statements.vacuum(new AthenaHiveDdl.TableRef("lake", "events"), "default", access);

        verify(s3, never()).deleteObject(anyString(), anyString());
    }

    /**
     * VACUUM has floci-duck read the table's metadata to learn which files it keeps. A metadata location floci-duck
     * may not read fails the VACUUM before floci-duck is asked and before anything is deleted.
     */
    @Test
    void vacuumOfATableWhoseMetadataLocationIsNotS3ReadsAndDeletesNothing() throws Exception {
        glueTable("lake", "events", true);
        String elsewhere = "https://example.com/events/metadata/00001-b.metadata.json";
        ObjectNode metadata = (ObjectNode) mapper.readTree("{\"table-uuid\":\"u\",\"location\":\"s3://lake/events\","
                + "\"properties\":{},\"snapshots\":[" + snapshot(1, null, NOW) + "],"
                + "\"refs\":{\"main\":{\"snapshot-id\":1,\"type\":\"branch\"}},\"metadata-log\":[]}");
        when(catalog.loadTable(":", "lake", "events", null)).thenReturn(loaded(elsewhere, metadata));
        when(catalog.commitTable(eq(":"), eq("lake"), eq("events"), any())).thenReturn(loaded(elsewhere, metadata));
        when(s3.getBucketOwnerAccountId("lake")).thenReturn("111122223333");

        AwsException refused = assertThrows(AwsException.class,
                () -> statements.vacuum(new AthenaHiveDdl.TableRef("lake", "events"), "default"));

        assertEquals("InvalidRequestException", refused.getErrorCode());
        verify(duck, never()).query(anyString(), anyString(), anyString());
        verify(s3, never()).deleteObject(anyString(), anyString());
    }

    @Test
    void aDroppedIcebergTablesFilesAreDeletedOnlyFromTheCallingAccountsBucket() {
        when(s3.getBucketOwnerAccountId("ours")).thenReturn("111122223333");
        when(s3.getBucketOwnerAccountId("theirs")).thenReturn("999988887777");
        when(s3.listObjectsWithPrefixes(eq("ours"), eq("events/"), isNull(), anyInt(), isNull(), isNull()))
                .thenReturn(new S3Service.ListObjectsResult(List.of(object("events/data/a.parquet", NOW)), List.of(),
                        false, null));

        statements.purge(tableAt("s3://ours/events"));
        statements.purge(tableAt("s3://theirs/events/"));

        verify(s3).deleteObject("ours", "events/data/a.parquet");
        verify(s3, never()).listObjectsWithPrefixes(eq("theirs"), any(), any(), anyInt(), any(), any());
    }

    /**
     * A DROP TABLE of an Iceberg table purges its files as its caller under IAM enforcement: a caller who may not list
     * the table's folder has nothing deleted, and a file the caller may not delete stays.
     */
    @Test
    void aDroppedIcebergTableKeepsTheFilesItsCallerMayNotListOrDelete() {
        when(s3.getBucketOwnerAccountId("ours")).thenReturn("111122223333");
        when(s3.listObjectsWithPrefixes(eq("ours"), eq("events/"), isNull(), anyInt(), isNull(), isNull()))
                .thenReturn(new S3Service.ListObjectsResult(List.of(object("events/data/a.parquet", NOW),
                        object("events/data/b.parquet", NOW)), List.of(), false, null));
        List<String> listed = new ArrayList<>();
        boolean[] mayList = {true};
        AthenaIcebergStatements.CallerAccess access = new AthenaIcebergStatements.CallerAccess() {
            @Override
            public <T> T asCaller(Supplier<T> call) {
                return call.get();
            }

            @Override
            public List<Map<String, Object>> query(String sql, String setup, String location) {
                return List.of();
            }

            @Override
            public boolean mayList(String bucket, String prefix) {
                listed.add(bucket + "/" + prefix);
                return mayList[0];
            }

            @Override
            public boolean mayDelete(String bucket, String key) {
                return key.equals("events/data/a.parquet");
            }
        };

        statements.purge(tableAt("s3://ours/events"), access);

        assertEquals(List.of("ours/events/"), listed);
        verify(s3).deleteObject("ours", "events/data/a.parquet");
        verify(s3, never()).deleteObject("ours", "events/data/b.parquet");

        mayList[0] = false;
        Mockito.clearInvocations(s3);
        statements.purge(tableAt("s3://ours/events"), access);

        verify(s3, never()).listObjectsWithPrefixes(anyString(), any(), any(), anyInt(), any(), any());
        verify(s3, never()).deleteObject(anyString(), anyString());
    }

    /**
     * A CREATE TABLE writes the table's metadata file, and a VACUUM reads it and writes the next one, through Glue's
     * Iceberg catalog, which asks S3 for them as whoever calls it: under IAM enforcement the statement's caller.
     */
    @Test
    void aCreateTableAndAVacuumCallTheCatalogAsTheirCaller() throws Exception {
        boolean[] calling = {false};
        List<String> calls = new ArrayList<>();
        AthenaIcebergStatements.CallerAccess access = new AthenaIcebergStatements.CallerAccess() {
            @Override
            public <T> T asCaller(Supplier<T> call) {
                calling[0] = true;
                try {
                    return call.get();
                } finally {
                    calling[0] = false;
                }
            }

            @Override
            public List<Map<String, Object>> query(String sql, String setup, String location) {
                return List.of();
            }

            @Override
            public boolean mayList(String bucket, String prefix) {
                return false;
            }

            @Override
            public boolean mayDelete(String bucket, String key) {
                return false;
            }
        };
        long old = NOW - 10 * DAY;
        ObjectNode metadata = (ObjectNode) mapper.readTree("{\"table-uuid\":\"u\",\"location\":\"s3://lake/events\","
                + "\"properties\":{},\"snapshots\":[" + snapshot(1, null, old) + "," + snapshot(2, 1L, NOW) + "],"
                + "\"refs\":{\"main\":{\"snapshot-id\":2,\"type\":\"branch\"}},\"metadata-log\":[]}");
        ObjectNode loaded = loaded("s3://lake/events/metadata/00001-b.metadata.json", metadata);
        when(catalog.createTable(eq(":"), eq("lake"), any())).thenAnswer(call -> called(calls, "create", calling));
        when(catalog.loadTable(":", "lake", "events", null)).thenAnswer(call -> {
            called(calls, "load", calling);
            return loaded;
        });
        when(catalog.commitTable(eq(":"), eq("lake"), eq("events"), any())).thenAnswer(call -> {
            called(calls, "commit", calling);
            return loaded;
        });

        statements.createTable("lake", create(false, Map.of()), access);
        glueTable("lake", "events", true);
        statements.vacuum(new AthenaHiveDdl.TableRef("lake", "events"), "default", access);

        assertEquals(List.of("create as the caller", "load as the caller", "commit as the caller"), calls);
    }

    private static ObjectNode called(List<String> calls, String operation, boolean[] calling) {
        calls.add(operation + (calling[0] ? " as the caller" : " as the account"));
        return null;
    }

    private static Table tableAt(String location) {
        Table table = new Table();
        StorageDescriptor descriptor = new StorageDescriptor();
        descriptor.setLocation(location);
        table.setStorageDescriptor(descriptor);
        return table;
    }

    @Test
    void whileFlocisOwnWriteToTheTableRunsVacuumLeavesItsFilesForTheNextRun() throws Exception {
        glueTable("lake", "events", true);
        when(tokens.mint(anyString(), anyString(), any(), any())).thenReturn("t");
        ObjectNode metadata = (ObjectNode) mapper.readTree("{\"table-uuid\":\"u\",\"location\":\"s3://lake/events\","
                + "\"properties\":{},\"snapshots\":[],\"refs\":{},\"metadata-log\":[]}");
        when(catalog.loadTable(":", "lake", "events", null)).thenReturn(loaded(
                "s3://lake/events/metadata/00000-a.metadata.json", metadata));
        when(s3.getBucketOwnerAccountId("lake")).thenReturn("111122223333");
        when(s3.listObjectsWithPrefixes(eq("lake"), eq("events/"), isNull(), anyInt(), isNull(), isNull()))
                .thenReturn(new S3Service.ListObjectsResult(List.of(
                        object("events/data/staged.parquet", NOW - 10 * DAY)), List.of(), false, null));

        AthenaIcebergStatements.IcebergWrite write = statements.write("INSERT INTO events VALUES (1)", "lake");
        statements.vacuum(new AthenaHiveDdl.TableRef("lake", "events"), "default");
        verify(s3, never()).deleteObject(anyString(), anyString());

        statements.finished(write);
        statements.vacuum(new AthenaHiveDdl.TableRef("lake", "events"), "default");
        verify(s3).deleteObject("lake", "events/data/staged.parquet");
    }

    @Test
    void vacuumOfAHiveTableIsRefused() {
        glueTable("lake", "hive_events", false);

        AwsException e = assertThrows(AwsException.class,
                () -> statements.vacuum(new AthenaHiveDdl.TableRef(null, "hive_events"), "lake"));

        assertTrue(e.getMessage().contains("only for Apache Iceberg tables"), e.getMessage());
    }

    private ObjectNode loaded(String metadataLocation, JsonNode metadata) {
        ObjectNode result = mapper.createObjectNode();
        result.put("metadata-location", metadataLocation);
        result.set("metadata", metadata);
        return result;
    }

    private static S3Object object(String key, long lastModified) {
        S3Object object = new S3Object();
        object.setKey(key);
        object.setLastModified(Instant.ofEpochMilli(lastModified));
        return object;
    }
}
