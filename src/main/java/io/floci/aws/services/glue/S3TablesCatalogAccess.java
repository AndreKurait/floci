package io.floci.aws.services.glue;

import io.floci.aws.core.common.AccountResolver;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.auth.SigV4RequestValidator;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.lakeformation.CatalogGrants;
import io.floci.aws.services.lakeformation.CatalogGrants.CatalogObject;
import io.floci.aws.services.lakeformation.LakeFormationStorage;
import io.floci.aws.services.lakeformation.model.ResourceInfo;
import io.floci.aws.services.s3tables.S3TablesResourceType;
import io.floci.aws.services.s3tables.S3TablesService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.stream.Stream;

/**
 * Whether the caller of a request to the Data Catalog on a table bucket, a catalog federated from Amazon S3 Tables, may
 * have S3 Tables do what it asks for: "you need IAM permissions on both S3 Tables resources and Data Catalog objects to
 * access resources"
 * (<a href="https://docs.aws.amazon.com/glue/latest/dg/glue-federation-s3tables.html">Glue Developer Guide</a>). A
 * request signed for Glue is decided on Glue's actions before it gets here and needs those of S3 Tables here; of one
 * Athena makes for its caller both are decided here ({@link IamAuthorizedActions#catalogActions}). The caller is the
 * signer, or whom Athena asks for ({@link RequestContext#getForwardedVia}); no AWS page says how {@code aws:CalledVia}
 * names Glue. Nothing is checked with IAM enforcement off.
 *
 * <p>"When a registered role is configured and credential vending is enabled, S3 Tables IAM permissions are not required
 * for the principal, as AWS Lake Formation vends credentials on behalf of the principal using the registered role": a
 * request signed for Glue then needs {@code lakeformation:GetDataAccess} instead, as the Amazon S3 user guide's policy
 * for Glue's Iceberg REST endpoint has it
 * (<a href="https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-tables-integrating-glue-endpoint.html">user
 * guide</a>), and the role S3 Tables' permissions ({@link #registeredRole}). The Glue guide's page
 * has "AWS Lake Formation grants determine which catalog resources (databases, tables, columns, rows) the principal can
 * access" there, so the request needs the grant Lake Formation's reference has beside Glue's action too
 * ({@link IamAuthorizedActions#catalogGrant}).
 *
 * <p>Athena asks for the same there, with the caller's permissions of Glue beside, and reads a table's files with
 * credentials Lake Formation vends ({@link #reader}): "If the principal has access, Lake Formation vends temporary
 * credentials to Athena"
 * (<a href="https://docs.aws.amazon.com/athena/latest/ug/lf-athena-access.html">Athena user guide</a>). It has no such
 * credentials for a statement that changes a table: "DDL operations on Iceberg tables require the user to have direct
 * Amazon S3 access to the Iceberg table location"
 * (<a href="https://docs.aws.amazon.com/athena/latest/ug/lf-athena-limitations.html">Athena user guide</a>), and Lake
 * Formation "doesn't support managing permissions on write operations"
 * (<a href="https://docs.aws.amazon.com/lake-formation/latest/dg/athena-lf.html">Lake Formation guide</a>), so its
 * caller needs the permissions of S3 Tables too.
 */
@ApplicationScoped
public class S3TablesCatalogAccess {

    private static final String GLUE = "glue";
    private static final String LAKE_FORMATION = "lakeformation";
    private static final String TABLE = "table";
    private static final String DESCRIBE = "DESCRIBE";
    private static final String S3_TABLES = "s3tables:";
    /** Lake Formation's permissions on a table that let their holder read its data. */
    private static final List<String> DATA_PERMISSIONS = List.of("SELECT", "INSERT", "DELETE");
    private static final String NAMESPACE_KEY = "s3tables:namespace";
    private static final String TABLE_NAME_KEY = "s3tables:tableName";
    private static final String LOAD_TABLE = "GetTableMetadataLocation";
    private static final String COMMIT = "UpdateTableMetadataLocation";
    /** The operations that make, change or drop a table, which Athena has no vended credentials for. */
    private static final Set<String> TABLE_CHANGES = Set.of("CreateTable", COMMIT, "DeleteTable");

    private final IamEnforcementFilter enforcement;
    private final RequestContext requestContext;
    private final RegionResolver regionResolver;
    private final S3TablesService s3Tables;
    private final LakeFormationStorage lakeFormation;
    private final ServiceRoleAuthorizer serviceRoles;
    private final CatalogGrants grants;
    private final IamService iam;

    @Inject
    public S3TablesCatalogAccess(IamEnforcementFilter enforcement, RequestContext requestContext,
                                 RegionResolver regionResolver, S3TablesService s3Tables,
                                 LakeFormationStorage lakeFormation, ServiceRoleAuthorizer serviceRoles,
                                 CatalogGrants grants, IamService iam) {
        this.enforcement = enforcement;
        this.requestContext = requestContext;
        this.regionResolver = regionResolver;
        this.s3Tables = s3Tables;
        this.lakeFormation = lakeFormation;
        this.serviceRoles = serviceRoles;
        this.grants = grants;
        this.iam = iam;
    }

    /**
     * What a request that was let through is answered with: {@code shown}, whether it may list a namespace (with a null
     * table) or one of its tables; and {@code creator}, who has Lake Formation's permissions on what it creates, null
     * where Lake Formation doesn't decide.
     */
    public record Allowed(BiPredicate<String, String> shown, String creator) {

        /** Everything there is, for a request Lake Formation doesn't decide. */
        public static final Allowed EVERYTHING = new Allowed((namespace, table) -> true, null);
    }

    /**
     * Refuses {@code operation}, S3 Tables' name of what a request asks of {@code bucket}, to a caller who may not have
     * it done, on {@code namespace} and the table {@code name}, null for an operation that names none.
     */
    public Allowed require(GlueCatalogService.FederatedBucket bucket, String operation, String namespace, String name) {
        if (!enforcement.enforces()) {
            return Allowed.EVERYTHING;
        }
        String service = requestContext.getForwardedVia();
        boolean vends = registeredRole(bucket, operation, namespace, name).isPresent();
        for (IamAuthorizedActions.CatalogAction use : needed(service, operation, vends)) {
            Map<String, List<String>> keys = requestKeys(use.action(), namespace, name);
            try {
                enforcement.authorizeDelegatedResource(use.action(), arn(bucket, use.type(), namespace, name),
                        service == null ? IamEnforcementFilter.withUnnamedForwardedCall(keys)
                                : IamEnforcementFilter.withForwardedCall(keys, service));
            } catch (AwsException e) {
                throw refused(e.getMessage());
            }
        }
        return vends ? requireGrant(bucket, operation, namespace, name) : Allowed.EVERYTHING;
    }

    /**
     * The actions the caller needs for {@code operation}, asked by {@code service} or, where it is null, of Glue
     * itself. Where Lake Formation vends the credentials its own stands for those of S3 Tables, but for a change of a
     * table through a service.
     */
    private static List<IamAuthorizedActions.CatalogAction> needed(String service, String operation, boolean vends) {
        String asking = service == null ? GLUE : service.split("\\.", 2)[0];
        List<IamAuthorizedActions.CatalogAction> needed = IamAuthorizedActions.catalogActions(asking, operation);
        List<IamAuthorizedActions.CatalogAction> vending = vends
                ? IamAuthorizedActions.catalogActions(LAKE_FORMATION, operation) : List.of();
        if (needed.isEmpty() || vends && vending.isEmpty()) {
            throw refused("No action permits " + operation + " of S3 Tables through " + asking);
        }
        if (!vends) {
            return needed;
        }
        boolean direct = service != null && TABLE_CHANGES.contains(operation);
        return Stream.concat(vending.stream(),
                needed.stream().filter(use -> direct || !use.action().startsWith(S3_TABLES))).toList();
    }

    /**
     * Who reads the files of a table for a query: its caller, the role {@code roleArn} whose credentials Lake Formation
     * vends, or nobody.
     */
    public record Reader(boolean allowed, String roleArn) {

        public static final Reader CALLER = new Reader(true, null);
        public static final Reader NOBODY = new Reader(false, null);
    }

    /**
     * Who reads the files of the table {@code name} for the query of this request's caller. Under Lake Formation's
     * access control that is the registered role, for a caller with a permission on the table's data: whoever has
     * {@code SELECT} "can query the underlying data in Amazon S3 at the location specified by the table", and with
     * {@code INSERT} or {@code DELETE} "can insert, update, and read" it
     * (<a href="https://docs.aws.amazon.com/lake-formation/latest/dg/lf-permissions-reference.html">reference</a>).
     * Nobody does for a caller without. Anywhere else, and for the account's root, it is the caller.
     */
    public Reader reader(GlueCatalogService.FederatedBucket bucket, String namespace, String name) {
        if (!enforcement.enforces()) {
            return Reader.CALLER;
        }
        String role = registeredRole(bucket, LOAD_TABLE, namespace, name).orElse(null);
        Optional<IamService.CallerArns> caller = iam.resolveCallerArns(requestContext.getAccessKeyId());
        if (role == null || caller.isEmpty() || isRoot(caller.get())) {
            return Reader.CALLER;
        }
        String region = regionResolver.getRegion();
        String principal = caller.get().principalArn();
        CatalogGrants.Held held = grants.of(principal, regionResolver.getAccountId(), region, catalog(bucket));
        CatalogObject table = new CatalogObject(namespace, name);
        return DATA_PERMISSIONS.stream().anyMatch(permission -> held.permits(permission, table))
                || s3Tables.isCatalogCreator(bucket.bucketArn(), namespace, name, principal, region)
                ? new Reader(true, role) : Reader.NOBODY;
    }

    private static boolean isRoot(IamService.CallerArns caller) {
        return IamService.CallerArns.TYPE_ACCOUNT.equals(caller.principalType());
    }

    /**
     * Refuses {@code operation} to a caller Lake Formation grants no permission for it on what it names, the catalog,
     * the namespace or the table. Who created a namespace or a table through the catalog has every permission on it
     * (<a href="https://docs.aws.amazon.com/lake-formation/latest/dg/implicit-permissions.html">implicit
     * permissions</a>). That a table isn't there is answered to whoever sees its namespace. The account's root is no
     * principal Lake Formation grants to, and as anywhere under IAM enforcement it may do everything. A commit a service
     * makes for a query is a change of the table's data, not of its definition: whoever may see the table and has the
     * permissions of S3 Tables may make it, as Lake Formation manages none on such a write.
     */
    private Allowed requireGrant(GlueCatalogService.FederatedBucket bucket, String operation, String namespace,
                                 String name) {
        String key = requestContext.getAccessKeyId();
        Optional<IamService.CallerArns> caller = iam.resolveCallerArns(key);
        // Without a caller only the root's own key counts: any other is a service's, or has ended since the check above.
        if (caller.map(S3TablesCatalogAccess::isRoot).orElseGet(() -> isRootKey(key))) {
            return Allowed.EVERYTHING;
        }
        String region = regionResolver.getRegion();
        String account = regionResolver.getAccountId();
        String principal = caller.map(IamService.CallerArns::principalArn)
                .orElseThrow(() -> refused("Lake Formation grants the signer of the request no permission on "
                        + bucket.catalogId()));
        String catalog = catalog(bucket);
        CatalogGrants.Held held = grants.of(principal, account, region, catalog);
        BiPredicate<String, String> shown = (database, table) -> {
            CatalogObject object = new CatalogObject(database, table);
            return held.shows(object)
                    || s3Tables.isCatalogCreator(bucket.bucketArn(), database, table, principal, region)
                    || table == null
                            && s3Tables.isCatalogCreatorWithin(bucket.bucketArn(), database, principal, region);
        };
        boolean change = COMMIT.equals(operation) && requestContext.getForwardedVia() != null;
        IamAuthorizedActions.catalogGrant(change ? LOAD_TABLE : operation).ifPresent(needed -> {
            CatalogObject object = named(needed.on(), namespace, name);
            boolean missing = TABLE.equals(needed.on())
                    && s3Tables.tableArn(bucket.bucketArn(), namespace, name, region).isEmpty();
            boolean allowed = missing ? shown.test(namespace, null)
                    : held.permits(needed.permission(), object) || object.database() != null
                            && (DESCRIBE.equals(needed.permission()) ? shown.test(namespace, object.table())
                                    : s3Tables.isCatalogCreator(bucket.bucketArn(), namespace,
                                            object.table() == null ? null : name, principal, region));
            if (!allowed) {
                throw refused("Insufficient Lake Formation permission(s): " + needed.permission() + " on the "
                        + needed.on() + (TABLE.equals(needed.on()) ? " " + namespace + "." + name
                                : object.database() == null ? " " + bucket.catalogId() : " " + namespace)
                        + " is required");
            }
        });
        return new Allowed(shown, principal);
    }

    /** Whether {@code key} is an account's root's, the account's ID, or the legacy key, which acts as it. */
    private static boolean isRootKey(String key) {
        return AccountResolver.isAccountId(key) || SigV4RequestValidator.LEGACY_ACCESS_KEY_ID.equals(key);
    }

    /** The path of the table bucket's catalog below its account, {@code s3tablescatalog/<bucket>}. */
    private static String catalog(GlueCatalogService.FederatedBucket bucket) {
        return bucket.catalogId().split(":", 2)[1];
    }

    /** What a permission granted {@code on} a catalog, a database or a table has to be granted on for a request. */
    private static CatalogObject named(String on, String namespace, String name) {
        return switch (on) {
            case "catalog" -> new CatalogObject(null, null);
            case "database" -> new CatalogObject(namespace, null);
            case TABLE -> new CatalogObject(namespace, name);
            default -> throw new IllegalStateException("A request to an S3 Tables catalog names no " + on);
        };
    }

    /**
     * Whether Lake Formation vends the credentials {@code operation} on {@code bucket} needs: the catalog is set up for
     * it, the bucket or every bucket ({@code arn:aws:s3tables:<region>:<account>:bucket/*}) is registered as a federated
     * resource with a role, as the Lake Formation developer guide registers them
     * (<a href="https://docs.aws.amazon.com/lake-formation/latest/dg/enable-s3-tables-catalog-integration.html">
     * guide</a>), and not for hybrid access, where IAM's permissions decide for whoever has not opted in, and that role
     * is there, trusts Lake Formation and has the permissions of S3 Tables the operation needs. Where any of it is
     * missing, or where what the operation is on is left to IAM ({@link CatalogGrants#leftToIam}), the caller needs
     * them. A registration of the bucket itself decides before the one for every bucket.
     */
    private Optional<String> registeredRole(GlueCatalogService.FederatedBucket bucket, String operation,
                                            String namespace, String name) {
        if (!bucket.vendsCredentials()) {
            return Optional.empty();
        }
        String region = regionResolver.getRegion();
        List<ServiceRoleAuthorizer.Permission> needed = IamAuthorizedActions.catalogActions(GLUE, operation).stream()
                .map(use -> new ServiceRoleAuthorizer.Permission(use.action(), arn(bucket, use.type(), namespace, name),
                        region, requestKeys(use.action(), namespace, name)))
                .toList();
        CatalogObject object = IamAuthorizedActions.catalogGrant(operation)
                .map(grant -> named(grant.on(), namespace, name)).orElse(null);
        if (object != null && grants.leftToIam(regionResolver.getAccountId(), region, catalog(bucket), object)) {
            return Optional.empty();
        }
        if (needed.isEmpty()) {
            return Optional.empty();
        }
        String everyBucket = regionResolver.buildArn("s3tables", region, S3TablesResourceType.BUCKET.resource("*"));
        return lakeFormation.describeResource(region, bucket.bucketArn())
                .or(() -> lakeFormation.describeResource(region, everyBucket))
                .filter(registered -> registered.getRoleArn() != null
                        && Boolean.TRUE.equals(registered.getWithFederation())
                        && !Boolean.TRUE.equals(registered.getHybridAccessEnabled()))
                .map(ResourceInfo::getRoleArn)
                .filter(role -> serviceRoles.refusal(role, regionResolver.getAccountId(),
                        ServicePrincipals.of(LAKE_FORMATION), null, needed).isEmpty());
    }

    /** The condition keys of S3 Tables that {@code action} takes, of a request on {@code namespace} and {@code name}. */
    private static Map<String, List<String>> requestKeys(String action, String namespace, String name) {
        List<String> taken = IamConditionContextResolver.ownKeys(action);
        Map<String, List<String>> keys = new HashMap<>();
        if (namespace != null && taken.contains(NAMESPACE_KEY)) {
            keys.put(NAMESPACE_KEY, List.of(namespace));
        }
        if (name != null && taken.contains(TABLE_NAME_KEY)) {
            keys.put(TABLE_NAME_KEY, List.of(name));
        }
        return keys;
    }

    /**
     * The ARN of what a request on {@code bucket} names, as {@code type}: S3 Tables' table bucket or table, or Glue's
     * database or table, whose names the catalog's path is a part of
     * ({@code table/s3tablescatalog/<bucket>/<namespace>/<table>}); {@code *} for an action on no resource. A table the
     * bucket doesn't hold is any of its tables, as S3 Tables has not given it an ID yet.
     */
    private String arn(GlueCatalogService.FederatedBucket bucket, String type, String namespace, String name) {
        String region = regionResolver.getRegion();
        String catalogPath = catalog(bucket) + "/";
        return switch (type) {
            case "*" -> type;
            case "TableBucket" -> bucket.bucketArn();
            case "Table" -> s3Tables.tableArn(bucket.bucketArn(), namespace, name, region)
                    .orElse(bucket.bucketArn() + S3TablesResourceType.TABLE.prefix() + "*");
            case "database" -> regionResolver.buildArn(GLUE, region,
                    GlueResourceType.DATABASE.resource(catalogPath + GlueService.normalizeName(namespace)));
            case TABLE -> regionResolver.buildArn(GLUE, region, GlueResourceType.TABLE.resource(catalogPath
                    + GlueService.normalizeName(namespace) + "/" + GlueService.normalizeName(name)));
            default -> throw new IllegalStateException("A request to an S3 Tables catalog names no " + type);
        };
    }

    private static AwsException refused(String message) {
        return new AwsException("AccessDeniedException", message, 400);
    }
}
