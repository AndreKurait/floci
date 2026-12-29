package io.floci.aws.services.lakeformation;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.lakeformation.CatalogGrants.CatalogObject;
import io.floci.aws.services.lakeformation.model.CatalogResource;
import io.floci.aws.services.lakeformation.model.ColumnWildcard;
import io.floci.aws.services.lakeformation.model.Condition;
import io.floci.aws.services.lakeformation.model.DataLakePrincipal;
import io.floci.aws.services.lakeformation.model.DataLakeSettings;
import io.floci.aws.services.lakeformation.model.DatabaseResource;
import io.floci.aws.services.lakeformation.model.PrincipalResourcePermissions;
import io.floci.aws.services.lakeformation.model.Resource;
import io.floci.aws.services.lakeformation.model.TableResource;
import io.floci.aws.services.lakeformation.model.TableWildcard;
import io.floci.aws.services.lakeformation.model.TableWithColumnsResource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** What the grants Lake Formation holds let a principal do in the catalog of a table bucket. */
class CatalogGrantsTest {

    private static final String ACCOUNT = "111122223333";
    private static final String REGION = "us-east-1";
    private static final String CATALOG = "s3tablescatalog/lake";
    private static final String CATALOG_ID = ACCOUNT + ":" + CATALOG;
    private static final String ANALYST = "arn:aws:iam::" + ACCOUNT + ":role/analyst";
    private static final CatalogObject WHOLE = new CatalogObject(null, null);
    private static final CatalogObject SALES = new CatalogObject("sales", null);
    private static final CatalogObject ORDERS = new CatalogObject("sales", "orders");
    private static final CatalogObject RETURNS = new CatalogObject("sales", "returns");

    private MemoryLakeFormationStorage storage;
    private CatalogGrants grants;

    @BeforeEach
    void setUp() {
        StorageFactory factory = mock(StorageFactory.class);
        when(factory.create(anyString(), anyString(), any()))
                .thenAnswer(call -> AccountAwareStorageBackend.inMemory(ACCOUNT));
        storage = new MemoryLakeFormationStorage(factory);
        grants = new CatalogGrants(storage);
    }

    @Test
    void aPermissionHoldsOnWhatItIsGrantedOnAlone() {
        assertFalse(held().shows(SALES));
        grant(ANALYST, ACCOUNT, table(CATALOG_ID, "sales", "orders"), "DROP");
        assertTrue(held().permits("DROP", ORDERS));
        assertTrue(held().permits("DROP", new CatalogObject("Sales", "ORDERS")));
        assertFalse(held().permits("ALTER", ORDERS));
        assertFalse(held().permits("DROP", RETURNS));
        assertFalse(held().permits("DROP", SALES));
        assertFalse(held().permits("DROP", new CatalogObject("other", "orders")));
        // Whoever has a permission on a table sees it and its database.
        assertTrue(held().permits("DESCRIBE", ORDERS));
        assertTrue(held().shows(SALES));
        assertFalse(held().shows(RETURNS));
        assertFalse(held().shows(WHOLE));
        assertFalse(grants.of(ANALYST + "2", ACCOUNT, REGION, CATALOG).shows(ORDERS));
        assertFalse(grants.of(ANALYST, ACCOUNT, "eu-west-1", CATALOG).shows(ORDERS));
    }

    @Test
    void aDatabasesPermissionIsNoneOnItsTables() {
        grant(ANALYST, ACCOUNT, database(CATALOG_ID, "sales"), "ALL");
        assertTrue(held().permits("DROP", SALES));
        assertTrue(held().permits("CREATE_TABLE", SALES));
        assertFalse(held().permits("DROP", ORDERS));
        assertFalse(held().shows(ORDERS));
        assertFalse(held().permits("CREATE_DATABASE", WHOLE));
    }

    @Test
    void aGrantOnEveryTableHoldsForEachOfTheDatabase() {
        Resource everyTable = table(CATALOG_ID, "sales", "ALL_TABLES");
        everyTable.getTable().setTableWildcard(new TableWildcard());
        grant(ANALYST, ACCOUNT, everyTable, "ALTER");
        assertTrue(held().permits("ALTER", ORDERS));
        assertTrue(held().permits("ALTER", RETURNS));
        assertTrue(held().shows(SALES));
        assertFalse(held().permits("ALTER", SALES));
        assertFalse(held().permits("ALTER", new CatalogObject("other", "orders")));
    }

    // Catches: a grant missed for the spelling of its catalog, or one on the same names in another catalog counted.
    @Test
    void theCatalogIsFoundHoweverTheGrantNamesIt() {
        List<Runnable> ways = List.of(
                () -> grant(ANALYST, ACCOUNT, database(CATALOG_ID, "sales"), "DROP"),
                () -> grant(ANALYST, CATALOG_ID, database(CATALOG_ID, "sales"), "DROP"),
                () -> grant(ANALYST, CATALOG_ID, database(null, "sales"), "DROP"),
                () -> grant(ANALYST, CATALOG, database(null, "sales"), "DROP"),
                () -> grant(ANALYST, ACCOUNT, database(null, CATALOG + "/sales"), "DROP"),
                () -> grant(ANALYST, ACCOUNT, database(ACCOUNT, CATALOG + "/sales"), "DROP"));
        for (Runnable way : ways) {
            setUp();
            way.run();
            assertTrue(held().permits("DROP", SALES), "way " + ways.indexOf(way));
        }
        setUp();
        grant(ANALYST, ACCOUNT, database(null, "sales"), "ALL");
        grant(ANALYST, ACCOUNT, database(CATALOG_ID + "2", "sales"), "ALL");
        grant(ANALYST, ACCOUNT, database(ACCOUNT + ":s3tablescatalog", "lake2/sales"), "ALL");
        grant(ANALYST, ACCOUNT, database("444455556666:" + CATALOG, "sales"), "ALL");
        grant(ANALYST, ACCOUNT, database("444455556666", CATALOG + "/sales"), "ALL");
        assertFalse(held().shows(SALES));
    }

    @Test
    void superUserOfACatalogOrOneAboveItMayDoEverythingAndNoOtherPermissionReachesDown() {
        grant(ANALYST, ACCOUNT, catalog(CATALOG_ID), "CREATE_DATABASE");
        assertTrue(held().permits("CREATE_DATABASE", WHOLE));
        assertFalse(held().permits("DROP", ORDERS));
        assertFalse(held().shows(ORDERS));
        for (String above : List.of(ACCOUNT + ":s3tablescatalog", CATALOG_ID)) {
            setUp();
            grant(ANALYST, ACCOUNT, catalog(above), "ALL");
            assertFalse(held().permits("DROP", ORDERS), above);
            grant(ANALYST, ACCOUNT, catalog(above), "SUPER_USER");
            assertTrue(held().permits("DROP", ORDERS), above);
            assertTrue(held().permits("CREATE_DATABASE", WHOLE), above);
        }
        setUp();
        grant(ANALYST, ACCOUNT, catalog(CATALOG_ID + "2"), "SUPER_USER");
        grant(ANALYST, ACCOUNT, table(CATALOG_ID, "sales", "returns"), "SUPER_USER");
        assertFalse(held().permits("DROP", ORDERS));
    }

    @Test
    void anAdministratorSeesEverythingAndCreatesDatabasesButDropsNothing() {
        DataLakeSettings settings = new DataLakeSettings();
        settings.setDataLakeAdmins(List.of(principal(ANALYST)));
        storage.putDataLakeSettings(REGION, ACCOUNT, settings);
        assertTrue(held().permits("DESCRIBE", ORDERS));
        assertTrue(held().permits("CREATE_DATABASE", WHOLE));
        assertFalse(held().permits("CREATE_TABLE", SALES));
        assertFalse(held().permits("ALTER", ORDERS));
        assertFalse(held().permits("DROP", SALES));
        assertFalse(grants.of(ANALYST + "2", ACCOUNT, REGION, CATALOG).shows(ORDERS));
    }

    @Test
    void everyPrincipalOfTheAccountHoldsWhatIsGrantedToAllOfThem() {
        grant("444455556666:IAMPrincipals", ACCOUNT, table(CATALOG_ID, "sales", "orders"), "ALL");
        assertFalse(held().shows(ORDERS));
        grant(ACCOUNT + ":IAMPrincipals", ACCOUNT, table(CATALOG_ID, "sales", "orders"), "ALTER");
        assertTrue(held().permits("ALTER", ORDERS));
        assertFalse(held().permits("DROP", ORDERS));
    }

    @Test
    void superToIamAllowedPrincipalsLeavesWhatItIsOnToIam() {
        String group = "IAM_ALLOWED_PRINCIPALS";
        grant(group, ACCOUNT, table(CATALOG_ID, "sales", "orders"), "DESCRIBE");
        assertFalse(grants.leftToIam(ACCOUNT, REGION, CATALOG, ORDERS));
        assertFalse(held().shows(ORDERS));
        grant(group, ACCOUNT, table(CATALOG_ID, "sales", "orders"), "ALL");
        assertTrue(grants.leftToIam(ACCOUNT, REGION, CATALOG, ORDERS));
        assertFalse(grants.leftToIam(ACCOUNT, REGION, CATALOG, RETURNS));
        assertFalse(grants.leftToIam(ACCOUNT, REGION, CATALOG, SALES));
        assertTrue(held().shows(ORDERS));
        assertTrue(held().shows(SALES));
        assertFalse(held().permits("DROP", ORDERS));
    }

    // Catches: a grant on a part of a table, or under a condition, taken for one on the table.
    @Test
    void aGrantOnSomeColumnsOrUnderAConditionDoesNotCount() {
        TableWithColumnsResource columns = new TableWithColumnsResource();
        columns.setCatalogId(CATALOG_ID);
        columns.setDatabaseName("sales");
        columns.setName("orders");
        columns.setColumnNames(List.of("id"));
        Resource some = new Resource();
        some.setTableWithColumns(columns);
        grant(ANALYST, ACCOUNT, some, "SELECT");
        PrincipalResourcePermissions conditional = permissions(ANALYST, table(CATALOG_ID, "sales", "orders"), "DROP");
        conditional.setCondition(new Condition());
        storage.grantPermissions(REGION, ACCOUNT, conditional);
        assertFalse(held().shows(ORDERS));
        assertFalse(held().permits("DROP", ORDERS));

        TableWithColumnsResource every = new TableWithColumnsResource();
        every.setCatalogId(CATALOG_ID);
        every.setDatabaseName("sales");
        every.setName("orders");
        every.setColumnWildcard(new ColumnWildcard());
        Resource all = new Resource();
        all.setTableWithColumns(every);
        grant(ANALYST, ACCOUNT, all, "SELECT");
        assertTrue(held().permits("DESCRIBE", ORDERS));
        assertFalse(held().permits("DROP", ORDERS));
    }

    private CatalogGrants.Held held() {
        return grants.of(ANALYST, ACCOUNT, REGION, CATALOG);
    }

    private void grant(String principal, String catalogId, Resource resource, String permission) {
        storage.grantPermissions(REGION, catalogId, permissions(principal, resource, permission));
    }

    private static PrincipalResourcePermissions permissions(String principal, Resource resource, String permission) {
        PrincipalResourcePermissions permissions = new PrincipalResourcePermissions();
        permissions.setPrincipal(principal(principal));
        permissions.setResource(resource);
        permissions.setPermissions(List.of(permission));
        return permissions;
    }

    private static DataLakePrincipal principal(String identifier) {
        DataLakePrincipal principal = new DataLakePrincipal();
        principal.setDataLakePrincipalIdentifier(identifier);
        return principal;
    }

    private static Resource catalog(String id) {
        CatalogResource catalog = new CatalogResource();
        catalog.setId(id);
        Resource resource = new Resource();
        resource.setCatalog(catalog);
        return resource;
    }

    private static Resource database(String catalogId, String name) {
        DatabaseResource database = new DatabaseResource();
        database.setCatalogId(catalogId);
        database.setName(name);
        Resource resource = new Resource();
        resource.setDatabase(database);
        return resource;
    }

    private static Resource table(String catalogId, String database, String name) {
        TableResource table = new TableResource();
        table.setCatalogId(catalogId);
        table.setDatabaseName(database);
        table.setName(name);
        Resource resource = new Resource();
        resource.setTable(table);
        return resource;
    }
}
