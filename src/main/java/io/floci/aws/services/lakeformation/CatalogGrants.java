package io.floci.aws.services.lakeformation;

import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.lakeformation.model.CatalogResource;
import io.floci.aws.services.lakeformation.model.ColumnWildcard;
import io.floci.aws.services.lakeformation.model.DataLakePrincipal;
import io.floci.aws.services.lakeformation.model.DataLakeSettings;
import io.floci.aws.services.lakeformation.model.DatabaseResource;
import io.floci.aws.services.lakeformation.model.PrincipalResourcePermissions;
import io.floci.aws.services.lakeformation.model.Resource;
import io.floci.aws.services.lakeformation.model.TableResource;
import io.floci.aws.services.lakeformation.model.TableWithColumnsResource;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * What a principal may do in a catalog of the Data Catalog other than the default one, such as
 * {@code s3tablescatalog/<bucket>}, by the grants Lake Formation holds: the named-resource grants to the principal, to
 * every principal of the account ({@code <account>:IAMPrincipals}), and what an administrator of the data lake may do
 * without one. The permissions are those of the AWS Lake Formation Developer Guide's
 * <a href="https://docs.aws.amazon.com/lake-formation/latest/dg/lf-permissions-reference.html">reference</a>. A grant
 * by LF-Tags, on some of a table's columns or on a data cells filter, which would have the answer or the data filtered,
 * or under a condition does not count.
 */
@ApplicationScoped
public class CatalogGrants {

    private static final String ALL = "ALL";
    private static final String SUPER_USER = "SUPER_USER";
    private static final String CREATE_DATABASE = "CREATE_DATABASE";
    private static final String DESCRIBE = "DESCRIBE";

    private final LakeFormationStorage storage;

    public CatalogGrants(LakeFormationStorage storage) {
        this.storage = storage;
    }

    /** An object of a catalog: a table, a database where {@code table} is null, or the catalog where both are. */
    public record CatalogObject(String database, String table) {

        public CatalogObject {
            database = database == null ? null : GlueService.normalizeName(database);
            table = table == null ? null : GlueService.normalizeName(table);
        }
    }

    /** {@code permissions} on {@code object}, whose table is null in a grant on every table of its database too. */
    private record Grant(CatalogObject object, boolean ofTables, List<String> permissions) {

        private boolean covers(CatalogObject other) {
            boolean table = other.table() != null;
            return table == ofTables
                    && (object.database() == null ? other.database() == null
                            : object.database().equals(other.database()))
                    && (!table || object.table() == null || object.table().equals(other.table()));
        }

        private boolean gives(String permission) {
            return permissions.contains(permission) || permissions.contains(ALL);
        }
    }

    /** What one principal may do in one catalog. */
    public static final class Held {

        private final boolean administrator;
        private final boolean superUser;
        private final List<Grant> grants;

        private Held(boolean administrator, List<Grant> grants) {
            this.administrator = administrator;
            this.superUser = grants.stream().anyMatch(grant -> grant.object().database() == null
                    && grant.permissions().contains(SUPER_USER));
            this.grants = grants;
        }

        /** Whether the principal holds {@code permission} on {@code object}, or one that includes it. */
        public boolean permits(String permission, CatalogObject object) {
            return DESCRIBE.equals(permission) && shows(object)
                    || superUser
                    || administrator && CREATE_DATABASE.equals(permission) && object.database() == null
                    || grants.stream().anyMatch(grant -> grant.covers(object) && grant.gives(permission));
        }

        /**
         * Whether the principal may see {@code object}: "If a user has other Lake Formation permissions on a database,
         * table, or resource link, DESCRIBE is implicitly granted", and "if you are granted at least one permission on
         * the table, you can also see the table's containing database". An administrator sees every resource, and
         * everyone what is left to IAM ({@link CatalogGrants#leftToIam}).
         */
        public boolean shows(CatalogObject object) {
            return administrator || superUser || grants.stream().filter(grant -> !grant.permissions().isEmpty())
                    .anyMatch(grant -> grant.covers(object) || object.table() == null && object.database() != null
                            && object.database().equals(grant.object().database()));
        }
    }

    /** What {@code principalArn}, a user's or a role's ARN, may do in {@code catalog}, the path below the account. */
    public Held of(String principalArn, String accountId, String region, String catalog) {
        List<Grant> grants = new ArrayList<>(grants(principalArn, accountId, region, catalog));
        grants.addAll(grants(accountId + ":IAMPrincipals", accountId, region, catalog));
        grants(LakeFormationAuthorizer.IAM_ALLOWED_PRINCIPALS, accountId, region, catalog).stream()
                .filter(grant -> grant.permissions().contains(ALL))
                .forEach(grant -> grants.add(new Grant(grant.object(), grant.ofTables(), List.of(DESCRIBE))));
        boolean administrator = storage.getDataLakeSettings(region, accountId).map(DataLakeSettings::getDataLakeAdmins)
                .orElse(List.of()).stream().map(DataLakePrincipal::getDataLakePrincipalIdentifier)
                .anyMatch(principalArn::equals);
        return new Held(administrator, List.copyOf(grants));
    }

    /**
     * Whether {@code object} is left to IAM: "When Super is granted to IAMAllowedPrincipals for a Data Catalog resource,
     * access to the resource is effectively controlled solely by IAM policies".
     */
    public boolean leftToIam(String accountId, String region, String catalog, CatalogObject object) {
        return grants(LakeFormationAuthorizer.IAM_ALLOWED_PRINCIPALS, accountId, region, catalog).stream()
                .anyMatch(grant -> grant.permissions().contains(ALL) && grant.covers(object));
    }

    /** The grants to {@code principal} on {@code catalog}, however the request that made each named the catalog. */
    private List<Grant> grants(String principal, String accountId, String region, String catalog) {
        DataLakePrincipal holder = new DataLakePrincipal();
        holder.setDataLakePrincipalIdentifier(principal);
        Set<String> requested = new LinkedHashSet<>(List.of(accountId, accountId + ":" + catalog, catalog));
        List<Grant> found = new ArrayList<>();
        for (String request : requested) {
            for (PrincipalResourcePermissions held : storage.listPermissions(region, request, holder, null, null, false,
                    null, null)) {
                grant(held, request, accountId, catalog).ifPresent(found::add);
            }
        }
        return found;
    }

    private static Optional<Grant> grant(PrincipalResourcePermissions held, String request, String accountId,
                                         String catalog) {
        Resource resource = held.getResource();
        List<String> permissions = held.getPermissions() == null ? List.of() : List.copyOf(held.getPermissions());
        if (resource == null || held.getCondition() != null) {
            return Optional.empty();
        }
        if (resource.getCatalog() != null) {
            return onCatalog(resource.getCatalog(), permissions, request, accountId, catalog);
        }
        if (resource.getDatabase() != null) {
            DatabaseResource database = resource.getDatabase();
            return within(database.getCatalogId(), database.getName(), request, accountId, catalog)
                    .map(name -> new Grant(new CatalogObject(name, null), false, permissions));
        }
        TableResource table = resource.getTable();
        if (table != null) {
            return within(table.getCatalogId(), table.getDatabaseName(), request, accountId, catalog)
                    .map(name -> new Grant(new CatalogObject(name,
                            table.getTableWildcard() != null ? null : table.getName()), true, permissions));
        }
        TableWithColumnsResource columns = resource.getTableWithColumns();
        ColumnWildcard every = columns == null ? null : columns.getColumnWildcard();
        if (every == null || every.getExcludedColumnNames() != null && !every.getExcludedColumnNames().isEmpty()
                || columns.getName() == null) {
            return Optional.empty();
        }
        return within(columns.getCatalogId(), columns.getDatabaseName(), request, accountId, catalog)
                .map(name -> new Grant(new CatalogObject(name, columns.getName()), true, permissions));
    }

    /**
     * A grant on a catalog. "Super user" on one holds for the catalogs within it too; no other permission on a catalog
     * reaches beyond it.
     */
    private static Optional<Grant> onCatalog(CatalogResource granted, List<String> permissions, String request,
                                             String accountId, String catalog) {
        String path = path(granted.getId() == null ? request : granted.getId(), accountId);
        CatalogObject itself = new CatalogObject(null, null);
        if (catalog.equals(path)) {
            return Optional.of(new Grant(itself, false, permissions));
        }
        return path != null && !path.isEmpty() && catalog.startsWith(path + "/") && permissions.contains(SUPER_USER)
                ? Optional.of(new Grant(itself, false, List.of(SUPER_USER))) : Optional.empty();
    }

    /**
     * The name in {@code catalog} of the database a grant names, empty for a database of another catalog. The guides
     * name one by its own name in the catalog {@code <account>:s3tablescatalog/<bucket>}, and by the catalog's path and
     * its name ({@code s3tablescatalog/<bucket>/<namespace>}) in the account's.
     */
    private static Optional<String> within(String catalogId, String databaseName, String request, String accountId,
                                           String catalog) {
        String path = path(catalogId == null ? request : catalogId, accountId);
        if (path == null || databaseName == null) {
            return Optional.empty();
        }
        String whole = path.isEmpty() ? databaseName : path + "/" + databaseName;
        return Optional.of(whole).filter(name -> name.startsWith(catalog + "/"))
                .map(name -> name.substring(catalog.length() + 1));
    }

    /** The path of a catalog below its account, empty for the account's default one, null for another account's. */
    private static String path(String catalogId, String accountId) {
        if (catalogId.equals(accountId)) {
            return "";
        }
        if (catalogId.startsWith(accountId + ":")) {
            return catalogId.substring(accountId.length() + 1);
        }
        return catalogId.matches("\\d{12}(:.*)?") ? null : catalogId;
    }
}
