package io.floci.aws.services.redshift;

import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.glue.model.Column;
import io.floci.aws.services.glue.model.Database;
import io.floci.aws.services.glue.model.StorageDescriptor;
import io.floci.aws.services.glue.model.Table;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.redshift.spectrum.BackendSql;
import io.floci.aws.services.redshift.spectrum.SpectrumQueryPreparation;
import io.floci.aws.services.redshift.spectrum.SpectrumSession;
import io.floci.aws.services.redshift.spectrum.SpectrumSqlException;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * With IAM enforcement on, Redshift Spectrum reads and changes the Glue catalog as the external schema's role: each
 * call needs the role's own permission on the catalog, the database and the table, named as Glue stores them, and is
 * refused before Glue answers. The statements run on a backend that only records its SQL, so no container is needed: a
 * query the role's Glue permissions allow goes on to the role's S3 permissions, which it has none of.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class RedshiftSpectrumGlueAccessIamEnforcementIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String GLUE_ARN = "arn:aws:glue:us-east-1:" + ACCOUNT + ":";
    private static final String TRUST_POLICY = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
            "Principal":{"Service":"redshift.amazonaws.com"},"Action":"sts:AssumeRole"}]}""";

    @Inject
    SpectrumQueryPreparation preparation;

    @Inject
    GlueService glue;

    @Inject
    IamService iam;

    private final RecordingBackend backend = new RecordingBackend();
    private String role;
    private String roleArn;
    private String database;
    private SpectrumSession session;

    @BeforeEach
    void setUp() {
        role = uniqueName("SpectrumGlueRole");
        roleArn = iam.createRole(role, "/", TRUST_POLICY, null, 0, null).getArn();
        String unique = uniqueName("spectrum_glue_").replace('-', '_');
        // Glue stores the name in lower case, which the ARNs of the policies below spell too.
        database = "Lake_" + unique;
        Database created = new Database();
        created.setName(database);
        glue.createDatabase(created);
        glue.createTable(database, table("events", List.of()));
        glue.createTable(database, table("daily", List.of(new Column("day", "string"))));
        session = new SpectrumSession(ACCOUNT, ACCOUNT + ":" + unique, "dev", List.of(roleArn), false);
    }

    @AfterEach
    void cleanUp() {
        preparation.prepare("DROP SCHEMA IF EXISTS lake CASCADE", session, backend);
        glue.deleteDatabase(database);
        iam.listRolePolicies(role).forEach(policy -> iam.deleteRolePolicy(role, policy));
        iam.deleteRole(role);
    }

    @Test
    void anExternalSchemaNeedsGetDatabaseAndARefusalDoesNotTellWhetherTheDatabaseExists() {
        assertRefused(createSchema(database), "glue:GetDatabase");
        assertRefused(createSchema("no_such_database"), "glue:GetDatabase");

        allow(databaseStatement("glue:GetDatabase"));
        assertTrue(preparation.prepare(createSchema(database), session, backend));
    }

    @Test
    void aRoleTheClusterIsNotAssociatedWithReadsNoCatalog() {
        allow(statement("Allow", "glue:*", "*"));
        SpectrumSession other = new SpectrumSession(ACCOUNT, session.clusterKey(), "dev", List.of(), false);

        SpectrumSqlException refused = assertThrows(SpectrumSqlException.class,
                () -> preparation.prepare(createSchema(database), other, backend));

        assertEquals("42501", refused.sqlState());
        assertThat(refused.getMessage(), containsString("not associated"));
    }

    @Test
    void aQueryNeedsGetTableOnTheTableItReadsAndARevokeStopsTheNextOne() {
        allow(databaseStatement("glue:GetDatabase"));
        preparation.prepare(createSchema(database), session, backend);
        assertRefused("SELECT id FROM lake.events", "glue:GetTable");
        assertRefused("SELECT id FROM lake.no_such_table", "glue:GetTable");

        allow(databaseStatement("glue:GetDatabase"), tableStatement("glue:GetTable", "daily"));
        assertRefused("SELECT id FROM lake.events", "glue:GetTable");

        allow(databaseStatement("glue:GetDatabase"), tableStatement("glue:GetTable", "*"));
        assertRefused("SELECT id FROM lake.events", "s3:ListBucket");
        SpectrumSqlException missing = assertThrows(SpectrumSqlException.class,
                () -> preparation.prepare("SELECT id FROM lake.no_such_table", session, backend));
        assertEquals("42P01", missing.sqlState());

        allow(databaseStatement("glue:GetDatabase"));
        assertRefused("SELECT id FROM lake.events", "glue:GetTable");
    }

    @Test
    void aQueryOnAPartitionedTableNeedsGetPartitionsToo() {
        allow(databaseStatement("glue:GetDatabase"), tableStatement("glue:GetTable", "*"));
        preparation.prepare(createSchema(database), session, backend);

        assertRefused("SELECT id FROM lake.daily", "glue:GetPartitions");
    }

    @Test
    void theCatalogViewsHoldOnlyWhatTheRoleMayList() {
        allow(databaseStatement("glue:GetDatabase"));
        preparation.prepare(createSchema(database), session, backend);
        assertThat(backend.mirrored(), not(containsString("events")));
        preparation.prepare("DROP SCHEMA lake CASCADE", session, backend);

        allow(databaseStatement("glue:GetDatabase"), databaseStatement("glue:GetTables"));
        preparation.prepare(createSchema(database), session, backend);
        assertThat(backend.mirrored(), containsString("events"));
    }

    @Test
    void eachChangeOfTheCatalogNeedsItsOwnPermission() {
        allow(databaseStatement("glue:GetDatabase"));
        preparation.prepare(createSchema(database), session, backend);
        String createTable = "CREATE EXTERNAL TABLE lake.added (id INT) STORED AS TEXTFILE "
                + "LOCATION 's3://spectrum-glue-access/added/'";
        String addPartition = "ALTER TABLE lake.daily ADD PARTITION (day='1') "
                + "LOCATION 's3://spectrum-glue-access/daily/1/'";
        String dropTable = "DROP TABLE lake.events";

        assertRefused(createTable, "glue:CreateTable");
        assertRefused(addPartition, "glue:GetTable");
        assertRefused(dropTable, "glue:DeleteTable");
        assertRefused("DROP TABLE IF EXISTS lake.no_such_table", "glue:DeleteTable");
        assertRefused("DROP SCHEMA lake RESTRICT", "glue:GetTables");
        allow(tableStatement("glue:GetTable", "daily"));
        assertRefused(addPartition, "glue:BatchCreatePartition");
        assertEquals(List.of("daily", "events"),
                glue.getTables(database).stream().map(Table::getName).sorted().toList());
        assertTrue(glue.getPartitions(database, "daily").isEmpty());

        allow(tableStatement("glue:CreateTable", "added"), tableStatement("glue:DeleteTable", "events"),
                tableStatement("glue:GetTable", "daily"), tableStatement("glue:BatchCreatePartition", "daily"));
        assertTrue(preparation.prepare(createTable, session, backend));
        assertTrue(preparation.prepare(addPartition, session, backend));
        assertTrue(preparation.prepare(dropTable, session, backend));
        assertEquals(List.of("added", "daily"),
                glue.getTables(database).stream().map(Table::getName).sorted().toList());
        assertEquals(1, glue.getPartitions(database, "daily").size());
    }

    @Test
    void creatingTheDatabaseWithTheSchemaNeedsCreateDatabase() {
        glue.deleteDatabase(database);
        String create = createSchema(database) + " CREATE EXTERNAL DATABASE IF NOT EXISTS";
        allow(databaseStatement("glue:GetDatabase"));
        assertRefused(create, "glue:CreateDatabase");

        allow(databaseStatement("glue:GetDatabase"), databaseStatement("glue:CreateDatabase"));
        assertTrue(preparation.prepare(create, session, backend));
        assertEquals(database.toLowerCase(Locale.ROOT), glue.getDatabase(database).getName());
    }

    private void assertRefused(String sql, String action) {
        SpectrumSqlException refused = assertThrows(SpectrumSqlException.class,
                () -> preparation.prepare(sql, session, backend));
        assertEquals("42501", refused.sqlState(), refused.getMessage());
        assertThat(refused.getMessage(), containsString(action + " on"));
    }

    private void allow(String... statements) {
        iam.putRolePolicy(role, "Access", policyOf(String.join(",", statements)));
    }

    private String createSchema(String glueDatabase) {
        return "CREATE EXTERNAL SCHEMA lake FROM DATA CATALOG DATABASE '" + glueDatabase + "' IAM_ROLE '" + roleArn + "'";
    }

    private String databaseStatement(String action) {
        return allowOn(action, "catalog", "database/" + database.toLowerCase(Locale.ROOT));
    }

    private String tableStatement(String action, String table) {
        String stored = database.toLowerCase(Locale.ROOT);
        return allowOn(action, "catalog", "database/" + stored, "table/" + stored + "/" + table);
    }

    private static String allowOn(String action, String... resources) {
        return "{\"Effect\":\"Allow\",\"Action\":\"" + action + "\",\"Resource\":["
                + Stream.of(resources).map(resource -> "\"" + GLUE_ARN + resource + "\"")
                        .collect(Collectors.joining(",")) + "]}";
    }

    private static Table table(String name, List<Column> partitionKeys) {
        StorageDescriptor descriptor = new StorageDescriptor();
        descriptor.setLocation("s3://spectrum-glue-access/" + name + "/");
        descriptor.setInputFormat("org.apache.hadoop.mapred.TextInputFormat");
        descriptor.setColumns(List.of(new Column("id", "int")));
        Table table = new Table();
        table.setName(name);
        table.setStorageDescriptor(descriptor);
        table.setPartitionKeys(partitionKeys);
        return table;
    }

    private static final class RecordingBackend implements BackendSql {

        private final List<String> statements = new ArrayList<>();

        @Override
        public void execute(String sql) {
            statements.add(sql);
        }

        @Override
        public long copyIn(String copySql, InputStream data) {
            throw new AssertionError("No row is loaded without S3 permissions");
        }

        /** What the last statement that filled the external catalog views put in them. */
        private String mirrored() {
            return statements.stream().filter(sql -> sql.contains("refresh_external_catalog")).toList().getLast();
        }
    }
}
