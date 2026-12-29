package io.floci.aws.services.lakeformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.lakeformation.model.Condition;
import io.floci.aws.services.lakeformation.model.DataLakePrincipal;
import io.floci.aws.services.lakeformation.model.DataLakeSettings;
import io.floci.aws.services.lakeformation.model.GrantPermissionsRequest;
import io.floci.aws.services.lakeformation.model.PrincipalResourcePermissions;
import io.floci.aws.services.lakeformation.model.Resource;
import io.floci.aws.services.lakeformation.model.RevokePermissionsRequest;
import io.floci.aws.services.lakeformation.model.TableResource;
import io.floci.aws.services.lakeformation.model.TableWildcard;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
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

    @Test
    void aRevokeOfTheWildcardTakesEveryWildcardGrantAndNoTablesGrant() {
        storage.grantPermissions(REGION, ACCOUNT, wildcard("sales", null));
        storage.grantPermissions(REGION, ACCOUNT, wildcard("Sales", "ALL_TABLES"));
        storage.grantPermissions(REGION, ACCOUNT, select(null, "sales", "null"));
        assertEquals(2, grants.keys().size());
        assertTrue(authorizer.canSelect(ACCOUNT, ROLE, "sales", "orders"));

        storage.revokePermissions(REGION, ACCOUNT, wildcard("sales", "ALL_TABLES"));
        assertFalse(authorizer.canSelect(ACCOUNT, ROLE, "sales", "orders"));
        assertTrue(authorizer.canSelect(ACCOUNT, ROLE, "sales", "null"));
    }

    @Test
    void aRevokeOfTheWildcardTakesAGrantAnEarlierVersionKeptUnderTheTablesNameBesideIt() {
        grants.put(REGION + ":" + ACCOUNT + ":" + ROLE + ":table:sales:orders", wildcard("sales", "orders"));
        assertTrue(authorizer.canSelect(ACCOUNT, ROLE, "sales", "items"));

        storage.revokePermissions(REGION, ACCOUNT, wildcard("sales", null));
        assertFalse(authorizer.canSelect(ACCOUNT, ROLE, "sales", "items"));
        assertTrue(grants.keys().isEmpty());
    }

    @Test
    void aGrantNamesOneTableOrEveryTableOfItsDatabase() {
        LakeFormationService service = new LakeFormationService(storage, new RegionResolver(REGION, ACCOUNT));
        assertEquals("InvalidInputException", assertThrows(AwsException.class,
                () -> service.grantPermissions(REGION, request(wildcard("sales", "orders")))).getErrorCode());
        assertEquals("InvalidInputException", assertThrows(AwsException.class,
                () -> service.grantPermissions(REGION, request(select(null, "sales", null)))).getErrorCode());
        assertTrue(grants.keys().isEmpty());

        service.grantPermissions(REGION, request(wildcard("sales", "ALL_TABLES")));
        assertTrue(authorizer.canSelect(ACCOUNT, ROLE, "sales", "orders"));
    }

    // Catches: a grant under a condition stored, listed or decided as one without, or merged into it.
    @Test
    void aGrantUnderAConditionIsOneOfItsOwnAndLetsNobodyRead() {
        LakeFormationService service = new LakeFormationService(storage, new RegionResolver(REGION, ACCOUNT));
        PrincipalResourcePermissions conditional = select(null, "sales", "orders");
        Condition condition = new Condition();
        condition.setExpression("context.iam.principalTags[\"team\"] == \"sales\"");
        conditional.setCondition(condition);
        service.grantPermissions(REGION, request(conditional));
        assertFalse(authorizer.canSelect(ACCOUNT, ROLE, "sales", "orders"));
        assertEquals(condition.getExpression(), storage.listPermissions(REGION, ACCOUNT, null, null, null, false, null,
                null).getFirst().getCondition().getExpression());

        service.grantPermissions(REGION, request(select(null, "sales", "orders")));
        assertEquals(2, grants.keys().size());
        assertTrue(authorizer.canSelect(ACCOUNT, ROLE, "sales", "orders"));

        RevokePermissionsRequest revoke = new RevokePermissionsRequest();
        revoke.setPrincipal(conditional.getPrincipal());
        revoke.setResource(conditional.getResource());
        revoke.setPermissions(conditional.getPermissions());
        service.revokePermissions(REGION, revoke);
        assertFalse(authorizer.canSelect(ACCOUNT, ROLE, "sales", "orders"));
        assertEquals(1, grants.keys().size());
        revoke.setCondition(condition);
        service.revokePermissions(REGION, revoke);
        assertTrue(grants.keys().isEmpty());
    }

    private static GrantPermissionsRequest request(PrincipalResourcePermissions permissions) {
        GrantPermissionsRequest request = new GrantPermissionsRequest();
        request.setPrincipal(permissions.getPrincipal());
        request.setResource(permissions.getResource());
        request.setPermissions(permissions.getPermissions());
        request.setCondition(permissions.getCondition());
        return request;
    }

    private static PrincipalResourcePermissions wildcard(String database, String nameBesideIt) {
        PrincipalResourcePermissions permissions = select(null, database, nameBesideIt);
        permissions.getResource().getTable().setTableWildcard(new TableWildcard());
        return permissions;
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
