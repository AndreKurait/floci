package io.floci.aws.services.lakeformation;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.lakeformation.model.DataLakePrincipal;
import io.floci.aws.services.lakeformation.model.DataLakeSettings;
import io.floci.aws.services.lakeformation.model.PrincipalResourcePermissions;
import io.floci.aws.services.lakeformation.model.Resource;
import io.floci.aws.services.lakeformation.model.TableResource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A grant on a table is one grant however its database, table and catalog are spelled, as the table is one table: what
 * lets a principal read it in every spelling is taken away by a revoke in any.
 */
class LakeFormationGrantSpellingTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String ROLE = "arn:aws:iam::000000000000:role/Reader";

    private final AccountAwareStorageBackend<PrincipalResourcePermissions> grants =
            AccountAwareStorageBackend.inMemory(ACCOUNT);
    private MemoryLakeFormationStorage storage;
    private LakeFormationAuthorizer authorizer;

    @BeforeEach
    void setUp() {
        StorageFactory factory = mock(StorageFactory.class);
        when(factory.create(anyString(), anyString(), any()))
                .thenAnswer(call -> AccountAwareStorageBackend.inMemory(ACCOUNT));
        when(factory.create(anyString(), eq("lakeformation-permissions.json"), any())).thenAnswer(call -> grants);
        storage = new MemoryLakeFormationStorage(factory);
        authorizer = new LakeFormationAuthorizer(storage, new RegionResolver(REGION, ACCOUNT));
        DataLakeSettings settings = new DataLakeSettings();
        settings.setCreateTableDefaultPermissions(List.of());
        storage.putDataLakeSettings(REGION, ACCOUNT, settings);
    }

    @Test
    void aRevokeInAnotherSpellingTakesTheGrant() {
        storage.grantPermissions(REGION, ACCOUNT, select(null, "sales", "orders"));
        assertTrue(authorizer.canSelect(ACCOUNT, ROLE, "Sales", "Orders"));

        storage.revokePermissions(REGION, ACCOUNT, select(null, "Sales", "ORDERS"));
        assertFalse(authorizer.canSelect(ACCOUNT, ROLE, "sales", "orders"));
    }

    @Test
    void aRevokeNamingTheAccountsOwnCatalogTakesAGrantNamingNone() {
        storage.grantPermissions(REGION, ACCOUNT, select(null, "sales", "orders"));
        storage.revokePermissions(REGION, ACCOUNT, select(ACCOUNT, "sales", "orders"));
        assertFalse(authorizer.canSelect(ACCOUNT, ROLE, "sales", "orders"));

        storage.grantPermissions(REGION, ACCOUNT, select(ACCOUNT, "sales", "orders"));
        storage.revokePermissions(REGION, ACCOUNT, select(null, "sales", "orders"));
        assertFalse(authorizer.canSelect(ACCOUNT, ROLE, "sales", "orders"));
    }

    @Test
    void grantsInTwoSpellingsAreOne() {
        storage.grantPermissions(REGION, ACCOUNT, select(null, "sales", "orders"));
        storage.grantPermissions(REGION, ACCOUNT, select(null, "Sales", "Orders"));

        assertEquals(1, storage.listPermissions(REGION, ACCOUNT, null, select(null, "SALES", "orders").getResource(),
                null, false, null, null).size());
    }

    @Test
    void aRevokeTakesTheGrantsAnEarlierVersionKeptUnderEachSpelling() {
        String prefix = REGION + ":" + ACCOUNT + ":" + ROLE + ":";
        grants.put(prefix + "table:Sales:Orders", select(null, "Sales", "Orders"));
        grants.put(prefix + "catalog:" + ACCOUNT + ":table:sales:orders", select(ACCOUNT, "sales", "orders"));
        storage.grantPermissions(REGION, ACCOUNT, select(null, "sales", "orders"));

        storage.revokePermissions(REGION, ACCOUNT, select(null, "sales", "orders"));
        assertFalse(authorizer.canSelect(ACCOUNT, ROLE, "sales", "orders"));
        assertTrue(grants.keys().isEmpty());
    }

    @Test
    void aRevokeLeavesAnotherTablesAndAnotherCatalogsGrant() {
        storage.grantPermissions(REGION, ACCOUNT, select(null, "sales", "orders"));
        storage.grantPermissions(REGION, ACCOUNT, select("111122223333", "sales", "items"));

        storage.revokePermissions(REGION, ACCOUNT, select(null, "sales", "items"));
        assertTrue(authorizer.canSelect(ACCOUNT, ROLE, "sales", "orders"));
        assertEquals(2, grants.keys().size());
    }

    private static PrincipalResourcePermissions select(String catalogId, String database, String table) {
        TableResource named = new TableResource();
        named.setCatalogId(catalogId);
        named.setDatabaseName(database);
        named.setName(table);
        Resource resource = new Resource();
        resource.setTable(named);
        DataLakePrincipal principal = new DataLakePrincipal();
        principal.setDataLakePrincipalIdentifier(ROLE);
        PrincipalResourcePermissions permissions = new PrincipalResourcePermissions();
        permissions.setPrincipal(principal);
        permissions.setResource(resource);
        permissions.setPermissions(List.of("SELECT"));
        return permissions;
    }
}
