package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.redshift.RedshiftDynamoDbZeroEtlConsumer;
import io.floci.aws.services.redshift.RedshiftKeyAccess;
import io.floci.aws.services.redshift.RedshiftService;
import io.floci.aws.services.redshift.model.Integration;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoField;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::Redshift::Integration} through Redshift's integration calls, so a DynamoDB zero-ETL
 * integration replicates and an S3 event integration feeds its COPY jobs as one made by CreateIntegration does.
 * {@code Ref} is the integration's ARN, and {@code IntegrationArn} and {@code CreateTime} are its attributes.
 * {@code SourceArn}, {@code TargetArn}, {@code KMSKeyId} and {@code AdditionalEncryptionContext} are create-only,
 * so a change to one makes a new integration and the old one is deleted once the update commits. A new
 * {@code IntegrationName} renames the integration through ModifyIntegration and {@code Tags} are added and
 * removed in place, as AWS's resource handler does: a template with no name gets a generated one, and one that
 * drops its name keeps the name the integration has. A rolled-back update puts the name and the tags back.
 */
@ApplicationScoped
public class RedshiftIntegrationCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String TYPE = "AWS::Redshift::Integration";
    private static final int NAME_MAX_LENGTH = 63;
    private static final DateTimeFormatter CREATE_TIME_SECONDS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    private final RedshiftService redshift;
    private final RedshiftDynamoDbZeroEtlConsumer zeroEtlConsumer;
    private final CfnOperationCaller operationCaller;
    private final RedshiftKeyAccess keyAccess;

    @Inject
    public RedshiftIntegrationCfnProvisioner(RedshiftService redshift,
                                             RedshiftDynamoDbZeroEtlConsumer zeroEtlConsumer,
                                             CfnOperationCaller operationCaller, RedshiftKeyAccess keyAccess) {
        this.redshift = redshift;
        this.zeroEtlConsumer = zeroEtlConsumer;
        this.operationCaller = operationCaller;
        this.keyAccess = keyAccess;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        // A stack from before this type had a provisioner holds the dispatcher's stub, which names no integration.
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(TYPE, props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        if (creates) {
            ctx.requireCreate(r, props);
        }
        // Read before anything changes, so a template that cannot be read changes nothing.
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        String name = text(values, "IntegrationName");
        if (creates) {
            keyAccess.requireForIntegration(operationCaller.caller(ctx.region()), text(values, "KMSKeyId"),
                    ctx.region());
            // The integration a replacement replaces is still there. One that keeps a name the template gives fails
            // as IntegrationAlreadyExistsFault, where a name the stack generated is a new one. One that keeps the
            // bucket and the target of an S3 event integration fails as IntegrationConflictOperationFault.
            Integration created = redshift.createIntegration(name != null ? name : generatedName(r, ctx),
                    text(values, "SourceArn"), text(values, "TargetArn"), text(values, "KMSKeyId"), null,
                    JsonNodes.asTextMap(values.path("AdditionalEncryptionContext")), tags, ctx.region());
            r.setPhysicalId(created.getIntegrationArn());
            r.getAttributes().put("IntegrationArn", created.getIntegrationArn());
            r.getAttributes().put("CreateTime", createTime(created.getCreateTime()));
            if (created.isPollingEnabled()) {
                zeroEtlConsumer.startPolling(created);
            }
        } else {
            String arn = r.getPhysicalId();
            change(r, arn, tags, ctx, () -> rename(arn, name));
        }
        settle(r, tags, digest);
        // replacement-policy.tsv gives this type to the engine, which records a replacement once this returns.
    }

    /** A name as AWS's resource handler makes one: the stack's generated name, lower case, with no run of hyphens. */
    private static String generatedName(StackResource r, ProvisionContext ctx) {
        return ctx.generatePhysicalName(r.getLogicalId(), NAME_MAX_LENGTH, true,
                name -> name.replaceAll("-{2,}", "-"));
    }

    private void rename(String arn, String name) {
        if (name != null && !name.equals(described(arn).getIntegrationName())) {
            redshift.modifyIntegration(arn, name, null);
        }
    }

    /** An integration deleted outside the stack fails here with IntegrationNotFoundFault, as on AWS. */
    private Integration described(String arn) {
        return redshift.describeIntegrations(arn, null, null, List.of()).integrations().getFirst();
    }

    /**
     * The creation time as AWS's resource handler writes it, with {@code SimpleDateFormat}'s
     * {@code yyyy-MM-dd'T'HH:mm:ss.SSSSSSXXX} in UTC. Its fraction is the millisecond count padded to six
     * digits, not microseconds, so 49 ms reads {@code .000049}.
     */
    static String createTime(String stored) {
        Instant created = Instant.parse(stored);
        return CREATE_TIME_SECONDS.format(created)
                + String.format(Locale.ROOT, ".%06dZ", created.get(ChronoField.MILLI_OF_SECOND));
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return Map.of("name", described(physicalId).getIntegrationName());
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        rename(physicalId, text(held, "name"));
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return redshift.storedTags(arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        redshift.createTags(arn, tags);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        redshift.deleteTags(arn, keys);
    }

    /** The poll stops for an integration that was already gone too, and runs on for one that could not be deleted. */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("Redshift integration", physicalId, () -> redshift.deleteIntegration(physicalId),
                "IntegrationNotFoundFault");
        zeroEtlConsumer.stopPolling(physicalId);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
