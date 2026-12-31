package io.floci.aws.services.dynamodb;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SigV4CredentialScope;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Api;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Call;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Reply;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Scope;
import io.floci.aws.services.dynamodb.backend.DynamoDbTableAccess;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Decision;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamAuthorizedActions.Forwarded;
import io.floci.aws.services.kms.KmsResourceType;
import io.floci.aws.services.kms.KmsService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Checks the AWS KMS permissions a DynamoDB caller needs for a table encrypted with a KMS key of an account, as the
 * DynamoDB developer guide gives them, before the engine serves the call. The generated table
 * ({@link IamAuthorizedActions#forwarded}) says which each operation needs:
 *
 * <ul>
 * <li>One choosing a table's key needs all the permissions DynamoDB requires on it: "DynamoDB gets permission to use the
 * KMS key on behalf of the principal who makes the selection. That principal, a user or role, must have the permissions
 * on the KMS key that DynamoDB requires". The key is stored by its ARN: "DynamoDB resolves the alias to the underlying
 * KMS key ID at the time you set it".</li>
 * <li>One accessing the table needs {@code kms:Decrypt}: "DynamoDB needs to decrypt the table key", and "The user is the
 * principal in your AWS account who is accessing the table". AWS asks KMS "once every 5 minutes per caller with active
 * traffic", and so does Floci with {@code floci.services.dynamodb.table-key-refresh-seconds} at 300: a permission taken
 * away stops the caller only then. At 0 it checks every call.</li>
 * </ul>
 *
 * <p>A key that is not enabled, or that KMS does not hold, refuses both, with IAM enforcement on or off: it "prevents all
 * users and the DynamoDB service from being able to encrypt or decrypt data and to perform read and write operations on
 * the table". DynamoDB's own work on a table, its streams, its expired items and its replicas, uses the grant it made
 * when the key was chosen and is not checked here.
 */
@ApplicationScoped
public class DynamoDbTableKeyAuthorizer {

    private static final String SERVICE = "dynamodb";
    private static final String SSE_TYPE_KMS = "KMS";
    private static final String SSE = "SSESpecification";
    private static final String SSE_OVERRIDE = "SSESpecificationOverride";
    private static final String REPLICAS = "ReplicaUpdates";
    private static final String KEY_MEMBER = "KMSMasterKeyId";
    private static final String CREATE_GRANT = "kms:CreateGrant";
    /** The AWS managed key of a table encrypted with KMS that names no key. */
    private static final String AWS_MANAGED_KEY = KmsResourceType.ALIAS.resource("aws/dynamodb");

    /** The most answers that are kept at once. One more is given without being kept. */
    static final int MOST_KEPT = 10_000;

    private final ForwardedRequestAuthorizer forwarded;
    private final KmsService kms;
    private final DynamoDbTableAccess tables;
    private final RegionResolver regionResolver;
    private final long refreshNanos;
    private final LongSupplier nanoTime;
    /** The callers who were allowed to use a table's key, each with the time from which it is checked again. */
    private final Map<Access, Long> allowed = new ConcurrentHashMap<>();

    @Inject
    public DynamoDbTableKeyAuthorizer(ForwardedRequestAuthorizer forwarded, KmsService kms, DynamoDbTableAccess tables,
                                      RegionResolver regionResolver, EmulatorConfig config) {
        this(forwarded, kms, tables, regionResolver, config.services().dynamodb().tableKeyRefreshSeconds(),
                System::nanoTime);
    }

    /** Checking every call, as with {@code table-key-refresh-seconds} at 0. */
    public DynamoDbTableKeyAuthorizer(ForwardedRequestAuthorizer forwarded, KmsService kms, DynamoDbTableAccess tables,
                                      RegionResolver regionResolver) {
        this(forwarded, kms, tables, regionResolver, 0, System::nanoTime);
    }

    DynamoDbTableKeyAuthorizer(ForwardedRequestAuthorizer forwarded, KmsService kms, DynamoDbTableAccess tables,
                               RegionResolver regionResolver, int refreshSeconds, LongSupplier nanoTime) {
        this.forwarded = forwarded;
        this.kms = kms;
        this.tables = tables;
        this.regionResolver = regionResolver;
        this.refreshNanos = TimeUnit.SECONDS.toNanos(refreshSeconds);
        this.nanoTime = nanoTime;
    }

    /** {@code operations} with each call checked for {@code caller} first. */
    DynamoDbOperations checking(DynamoDbOperations operations, Caller caller) {
        return call -> operations.execute(admit(operations, caller, call));
    }

    /**
     * {@code call} as the engine is to serve it, once {@code caller} may use the keys it needs: with the key it chooses
     * named by its ARN, so that the key checked is the one stored. A call the engine refuses for the table, the backup or
     * the setting it names passes unchecked, as it uses no key.
     *
     * @throws AwsException {@code AccessDeniedException} when a policy refuses the caller, or the key of a table can no
     *         longer be used; {@code ValidationException} for a chosen key that KMS does not hold in the table's Region,
     *         that is not enabled, or that is not a symmetric encryption key
     */
    Call admit(DynamoDbOperations operations, Caller caller, Call call) throws Exception {
        List<Forwarded> uses = IamAuthorizedActions.forwarded(SERVICE + ":" + call.action());
        JsonNode body = call.body();
        if (uses.isEmpty() || body == null || !body.isObject()) {
            return call;
        }
        return switch (call.action()) {
            case "CreateTable" -> choosing(caller, uses, call, text(body, "TableName"), SSE);
            case "ImportTable" -> choosing(caller, uses, call,
                    text(body.path("TableCreationParameters"), "TableName"), "TableCreationParameters", SSE);
            case "UpdateTable" -> updating(caller, uses, call);
            case "RestoreTableFromBackup" -> restoring(caller, uses, call,
                    backupKey(operations, call.scope(), text(body, "BackupArn")));
            case "RestoreTableToPointInTime" -> restoring(caller, uses, call, sourceTableKey(call.scope(), body));
            default -> {
                if (tables.keepsEncryption()) {
                    for (String table : tablesOf(body)) {
                        requireAccess(caller, uses, call.scope(), table);
                    }
                }
                yield call;
            }
        };
    }

    private void requireAccess(Caller caller, List<Forwarded> uses, Scope scope, String name) {
        TableDefinition table = table(scope, name).orElse(null);
        TableKey key = table == null ? null : TableKey.of(table).orElse(null);
        if (key == null) {
            return;
        }
        Access access = access(caller, uses, key, table.getTableId());
        if (!wasAllowed(access)) {
            switch (forwarded.decide(caller, uses, key.name(), key.tableArn())) {
                case Decision.Allowed now -> keep(access);
                case Decision.Refused refused -> throw accessDenied(refused.message());
                case Decision.NoSuchKey missing -> throw accessDenied(noSuchKey(missing.name()));
            }
        }
        requireUsable(key);
    }

    /**
     * What an answer is kept for, or null where every call is checked: for {@code caller} by the access key that signed
     * the request, which one user or one session of a role has, with the policies of that session. Another caller names
     * nothing that stands for its policies: a role made anew under the same ARN is another principal.
     */
    private Access access(Caller caller, List<Forwarded> uses, TableKey key, String tableId) {
        return refreshNanos <= 0 || !(caller instanceof Caller.Signer signer) ? null
                : SigV4CredentialScope.accessKeyId(signer.authorization())
                        .map(accessKeyId -> new Access(accessKeyId, uses, key, tableId)).orElse(null);
    }

    private boolean wasAllowed(Access access) {
        Long until = access == null ? null : allowed.get(access);
        return until != null && until - nanoTime.getAsLong() > 0;
    }

    private void keep(Access access) {
        if (access == null) {
            return;
        }
        long now = nanoTime.getAsLong();
        if (allowed.size() >= MOST_KEPT) {
            allowed.values().removeIf(until -> until - now <= 0);
        }
        if (allowed.size() < MOST_KEPT) {
            allowed.put(access, now + refreshNanos);
        }
    }

    /** "If you change the encryption key ... AWS will still need the original key to decrypt the data". */
    private Call updating(Caller caller, List<Forwarded> uses, Call call) {
        String name = text(call.body(), "TableName");
        boolean encryption = call.body().path(SSE).isObject();
        if (!encryption && call.body().path(REPLICAS).isEmpty()) {
            return call;
        }
        Optional<TableDefinition> table = table(call.scope(), name);
        if (table.isEmpty()) {
            return call;
        }
        if (!encryption) {
            return updatingHomeReplica(caller, uses, call, table.get());
        }
        TableKey.of(table.get()).ifPresent(this::requireUsable);
        return choosing(caller, uses, call, name, SSE);
    }

    /**
     * An {@code Update} of the table's home Region gives the table itself another key, which the caller chooses as with
     * an {@code SSESpecification}. The key of another replica encrypts nothing here: the table has one key.
     */
    private Call updatingHomeReplica(Caller caller, List<Forwarded> uses, Call call, TableDefinition table) {
        for (int i = 0; i < call.body().path(REPLICAS).size(); i++) {
            JsonNode update = call.body().path(REPLICAS).path(i).path("Update");
            String key = text(update, KEY_MEMBER);
            if (key != null && table.isSseEnabled()
                    && Objects.equals(table.getGlobalTableHomeRegion(), text(update, "RegionName"))) {
                TableKey.of(table).ifPresent(this::requireUsable);
                String chosen = chosen(caller, uses, key, table.getTableArn());
                ObjectNode body = (ObjectNode) call.body().deepCopy();
                ((ObjectNode) body.path(REPLICAS).path(i).path("Update")).put(KEY_MEMBER, chosen);
                return with(call, body);
            }
        }
        return call;
    }

    /**
     * A restore's table is encrypted with the key the request gives it, or else with the one its source was, which the
     * caller chooses for it either way. The source's own key has to be usable too: "You will need that same key to
     * restore those backups".
     */
    private Call restoring(Caller caller, List<Forwarded> uses, Call call, Optional<TableKey> source) {
        source.ifPresent(this::requireUsable);
        if (call.body().path(SSE_OVERRIDE).isObject()) {
            return choosing(caller, uses, call, text(call.body(), "TargetTableName"), SSE_OVERRIDE);
        }
        // Without an override the engine refuses a restore from another Region, whose key this Region has no use of.
        if (source.isEmpty() || !AwsArnUtils.parse(source.get().tableArn()).region().equals(call.scope().region())) {
            return call;
        }
        ObjectNode body = (ObjectNode) call.body().deepCopy();
        ObjectNode same = body.putObject(SSE_OVERRIDE).put("Enabled", true).put("SSEType", SSE_TYPE_KMS);
        if (!source.get().awsManaged()) {
            same.put(KEY_MEMBER, source.get().name());
        }
        return choosing(caller, uses, with(call, body), text(body, "TargetTableName"), SSE_OVERRIDE);
    }

    /** {@code call} with the key the specification at {@code path} chooses for the table {@code name}, checked. */
    private Call choosing(Caller caller, List<Forwarded> uses, Call call, String name, String... path) {
        JsonNode specification = at(call.body(), path);
        String type = text(specification, "SSEType");
        if (!specification.isObject() || !JsonNodes.asBoolean(specification.path("Enabled"), false)
                || type != null && !SSE_TYPE_KMS.equals(type)) {
            return call;
        }
        String tableArn = tableArn(call.scope(), name);
        if (tableArn == null) {
            return call;
        }
        String key = text(specification, KEY_MEMBER);
        String chosen = chosen(caller, uses, key, tableArn);
        if (Objects.equals(key, chosen)) {
            return call;
        }
        ObjectNode body = (ObjectNode) call.body().deepCopy();
        ((ObjectNode) at(body, path)).put(KEY_MEMBER, chosen);
        return with(call, body);
    }

    /** {@code key} as the table is to keep it, once {@code caller} may choose it: its ARN, or as sent for AWS's own. */
    private String chosen(Caller caller, List<Forwarded> uses, String key, String tableArn) {
        if (key == null || AWS_MANAGED_KEY.equals(key)) {
            requireChoosable(caller, uses.stream().filter(use -> CREATE_GRANT.equals(use.action())).toList(),
                    AWS_MANAGED_KEY, tableArn);
            return key;
        }
        requireChoosable(caller, uses, key, tableArn);
        return chosenArn(key, tableArn);
    }

    /**
     * Checks {@code caller} for choosing {@code key}. The guide's list is of "permissions on a customer managed key"; of
     * an AWS managed key it says that DynamoDB calls {@code kms:CreateGrant} "on behalf of the user who created the
     * encrypted table", from the key policy, "which allows account users to call CreateGrant on the KMS key only when
     * DynamoDB makes the request on an authorized user's behalf".
     */
    private void requireChoosable(Caller caller, List<Forwarded> uses, String key, String tableArn) {
        switch (forwarded.decide(caller, uses, key, tableArn)) {
            case Decision.Allowed allowed -> {
            }
            case Decision.Refused refused -> throw accessDenied(refused.message());
            case Decision.NoSuchKey missing -> throw invalidKey(noSuchKey(missing.name()));
        }
    }

    /** "DynamoDB uses a DescribeKey operation to determine whether the KMS key you selected exists in the ... region". */
    private String chosenArn(String key, String tableArn) {
        AwsArnUtils.Arn table = AwsArnUtils.parse(tableArn);
        if (AwsArnUtils.isArnFor(key, "kms") && !AwsArnUtils.parse(key).region().equals(table.region())) {
            throw invalidKey(noSuchKey(key));
        }
        kms.dataKeyRefusal(key, table.accountId(), table.region()).ifPresent(refusal -> {
            throw invalidKey(refusal.error().getMessage());
        });
        return kms.findKeyArnOfAccount(key, table.accountId(), table.region())
                .orElseThrow(() -> invalidKey(noSuchKey(key)));
    }

    private void requireUsable(TableKey key) {
        if (key.awsManaged()) {
            return;
        }
        AwsArnUtils.Arn table = AwsArnUtils.parse(key.tableArn());
        kms.dataKeyRefusal(key.name(), table.accountId(), table.region()).ifPresent(refusal -> {
            throw accessDenied(refusal.error().getMessage());
        });
    }

    /** The key a backup's table was encrypted with; empty where the engine holds no such backup, which it refuses. */
    private Optional<TableKey> backupKey(DynamoDbOperations operations, Scope scope, String backupArn) throws Exception {
        if (backupArn == null || !AwsArnUtils.isArn(backupArn)) {
            return Optional.empty();
        }
        String region = AwsArnUtils.parse(backupArn).region();
        if (region.isBlank()) {
            return Optional.empty();
        }
        Reply reply;
        try {
            reply = operations.execute(new Call(new Scope(scope.accountId(), region), Api.DYNAMODB, "DescribeBackup",
                    JsonNodeFactory.instance.objectNode().put("BackupArn", backupArn)));
        } catch (AwsException refused) {
            return Optional.empty();
        }
        JsonNode backup = reply.body() == null ? null : reply.body().path("BackupDescription");
        JsonNode encryption = backup == null ? null
                : backup.path("SourceTableFeatureDetails").path("SSEDescription");
        if (reply.status() >= 300 || encryption == null || !SSE_TYPE_KMS.equals(text(encryption, "SSEType"))) {
            return Optional.empty();
        }
        return Optional.of(TableKey.of(text(encryption, "KMSMasterKeyArn"),
                text(backup.path("SourceTableDetails"), "TableArn")));
    }

    private Optional<TableKey> sourceTableKey(Scope scope, JsonNode body) {
        String arn = text(body, "SourceTableArn");
        if (arn == null) {
            return table(scope, text(body, "SourceTableName")).flatMap(TableKey::of);
        }
        if (!AwsArnUtils.isArn(arn) || AwsArnUtils.parse(arn).region().isBlank()) {
            return Optional.empty();
        }
        return table(new Scope(scope.accountId(), AwsArnUtils.parse(arn).region()), arn).flatMap(TableKey::of);
    }

    /** The table the engine serves a call naming {@code name}; empty for a name it refuses or holds no table under. */
    private Optional<TableDefinition> table(Scope scope, String name) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        try {
            return tables.findTable(scope, name);
        } catch (AwsException refused) {
            return Optional.empty();
        }
    }

    /** The ARN of the table a call names; null for a name the engine refuses. */
    private String tableArn(Scope scope, String name) {
        try {
            return regionResolver.buildArn(SERVICE, scope.region(), scope.accountId(),
                    DynamoDbResourceType.TABLE.resource(DynamoDbTableNames.resolve(name)));
        } catch (AwsException refused) {
            return null;
        }
    }

    /** The tables the request of an item call, a statement, an export or a bulk write names. */
    static Set<String> tablesOf(JsonNode body) {
        Set<String> names = new LinkedHashSet<>();
        add(names, text(body, "TableName"));
        add(names, text(body, "TableArn"));
        names.addAll(body.path("RequestItems").propertyNames());
        for (JsonNode item : body.path("TransactItems")) {
            for (JsonNode request : item) {
                add(names, text(request, "TableName"));
            }
        }
        add(names, DynamoDbPartiQLParser.extractTable(text(body, "Statement")));
        for (String member : List.of("Statements", "TransactStatements")) {
            for (JsonNode statement : body.path(member)) {
                add(names, DynamoDbPartiQLParser.extractTable(text(statement, "Statement")));
            }
        }
        return names;
    }

    private static void add(Set<String> names, String name) {
        if (name != null) {
            names.add(name);
        }
    }

    private static JsonNode at(JsonNode body, String... path) {
        JsonNode found = body;
        for (String member : path) {
            found = found.path(member);
        }
        return found;
    }

    private static String text(JsonNode node, String member) {
        return JsonNodes.asText(node.path(member), null);
    }

    private static Call with(Call call, JsonNode body) {
        return new Call(call.scope(), call.api(), call.action(), body, call.caller());
    }

    private static String noSuchKey(String key) {
        return "Key '" + key + "' does not exist";
    }

    private static AwsException accessDenied(String message) {
        return new AwsException("AccessDeniedException", message, 400);
    }

    private static AwsException invalidKey(String message) {
        return new AwsException("ValidationException", "One or more parameter values were invalid: " + message, 400);
    }

    /**
     * The caller with {@code accessKeyId}, allowed the requests {@code uses} on the key of the table {@code tableId}.
     * A table created anew under the same name has a table key of its own, which AWS asks KMS for.
     */
    private record Access(String accessKeyId, List<Forwarded> uses, TableKey key, String tableId) {
    }

    /** The KMS key {@code name} names, as the table {@code tableArn} holds it. */
    private record TableKey(String name, String tableArn) {

        /** Empty for a table encrypted with a key AWS owns, which needs no permission. */
        static Optional<TableKey> of(TableDefinition table) {
            if (!table.isSseEnabled()
                    || table.getSseType() != null && !SSE_TYPE_KMS.equals(table.getSseType())) {
                return Optional.empty();
            }
            return Optional.of(of(table.getKmsMasterKeyArn(), table.getTableArn()));
        }

        static TableKey of(String keyArn, String tableArn) {
            return new TableKey(keyArn == null || keyArn.equals(
                    NativeDynamoDbTableService.defaultKmsMasterKeyArn(tableArn)) ? AWS_MANAGED_KEY : keyArn, tableArn);
        }

        boolean awsManaged() {
            return AWS_MANAGED_KEY.equals(name);
        }
    }
}
