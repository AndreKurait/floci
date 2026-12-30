package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsEndpoints;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsNamespaces;
import io.floci.aws.core.common.AwsPartitions;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.XmlBuilder;
import io.floci.aws.core.common.XmlParser;
import io.floci.aws.services.cloudformation.CfnKnownProperties;
import io.floci.aws.services.cloudformation.model.StackEvent;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.FilterRule;
import io.floci.aws.services.s3.model.LambdaNotification;
import io.floci.aws.services.s3.model.NotificationConfiguration;
import io.floci.aws.services.s3.model.QueueNotification;
import io.floci.aws.services.s3.model.RedirectAllRequestsTo;
import io.floci.aws.services.s3.model.TopicNotification;
import io.floci.aws.services.s3.model.WebsiteConfiguration;
import io.floci.aws.services.s3.model.WebsiteRoutingRule;
import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Provisions {@code AWS::S3::Bucket} and {@code AWS::S3::BucketPolicy}.
 *
 * <p>A property this class covers is translated into the XML its own S3 API call takes and handed
 * to the same S3 service method used by a direct {@code PutBucket*} request. Ownership controls
 * are validated here before the service stores their XML. A property the template does not declare is left alone, except that
 * an update removing {@code NotificationConfiguration}, {@code LoggingConfiguration} or
 * {@code OwnershipControls} clears it, and one removing {@code AccessControl} puts the bucket's ACL back to private.
 *
 * <p>Covered on {@code AWS::S3::Bucket}: {@code BucketName}, {@code BucketNamePrefix} in the
 * {@code account-regional} {@code BucketNamespace}, {@code CorsConfiguration},
 * {@code VersioningConfiguration}, {@code PublicAccessBlockConfiguration},
 * {@code BucketEncryption}, {@code LifecycleConfiguration}, {@code LoggingConfiguration},
 * {@code OwnershipControls}, {@code AccessControl}, {@code NotificationConfiguration}, {@code ObjectLockEnabled},
 * {@code ObjectLockConfiguration} and {@code Tags}. {@code NotificationConfiguration} is the
 * exception to the XML translation: its service method takes the parsed model, so the provisioner
 * builds that model instead.
 *
 * <p>{@code WebsiteConfiguration} takes an index document, an error document or a redirect of every request;
 * {@code RoutingRules} redirect the requests they name on the website endpoint, as those of the S3 API do.
 * {@code AccelerateConfiguration} sets the acceleration status, and a removed one suspends it. Both go back to AWS's default when an update removes them.
 *
 * <p>{@code AccessControl} is the canned ACL. {@code BucketOwnerRead} and {@code BucketOwnerFullControl} are for
 * objects and act as {@code Private}. S3 refuses every value but these three while ACLs are disabled, so any other value
 * needs an {@code OwnershipControls} that enables them, and is refused without one. The ACL is written after the
 * ownership controls it depends on. A public value goes through Block Public Access, which refuses the write when it
 * blocks public ACLs.
 *
 * <p>{@code MetricsConfigurations} are stored for GetBucketMetricsConfiguration and
 * ListBucketMetricsConfigurations to answer, and no metrics are published from them. An update removes the
 * ones the previous template declared by an id the new one drops.
 *
 * <p>{@code AnalyticsConfigurations}, {@code IntelligentTieringConfigurations} and {@code InventoryConfigurations} are
 * stored for S3's own calls to answer; no report is written and no object is archived. An update handles the lists as
 * it does the metrics, and removes a dropped {@code ReplicationConfiguration}, by which S3 replicates objects.
 * {@code AbacStatus} goes back to {@code Disabled} when an update drops it.
 *
 * <p>{@code DefaultStorageClass} is the class S3 gives an object written without one: {@code STANDARD} or
 * {@code INTELLIGENT_TIERING}, as PutBucketDefaultStorageClass takes it. S3 has no call that removes it, so an update
 * that drops the property sets {@code STANDARD}, the class a bucket has without one. Objects already stored keep their
 * class.
 *
 * <p>{@code WebsiteURL} is reported whether or not website hosting is configured. That is not a
 * gap: the registry schema lists it under {@code readOnlyProperties} and AWS returns the URL for
 * every bucket, hosting or no hosting.
 */
@ApplicationScoped
public class S3CfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(S3CfnProvisioner.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private static final String BUCKET = "AWS::S3::Bucket";
    private static final String BUCKET_POLICY = "AWS::S3::BucketPolicy";
    private static final String PUT_BUCKET_ACL = "s3:PutBucketAcl";
    /**
     * What an update overwrote on a bucket, or a create on one that another resource of the stack has a policy for,
     * too: the bucket, the policy it had, null for none, whether that was of this resource ({@code own}), and the
     * digest of the policy this write put over it, with the claims this resource had before. The rollback puts that
     * back.
     */
    private static final String POLICY_TAKEOVER_ATTR = "__FlociBucketPolicyTakeover";
    /** Kept with a bucket whose put-back of another resource's policy failed, which a later cleanup makes again. */
    private static final String OWED_PUT_BACK_NOTE = "policyPutBack";
    /** The properties of a lifecycle rule that limit it to objects of a size, in the order S3 returns them. */
    private static final List<String> OBJECT_SIZES = List.of("ObjectSizeGreaterThan", "ObjectSizeLessThan");
    private static final String RETENTION_POINTER = "#/ObjectLockConfiguration/Rule/DefaultRetention";
    private static final String BUCKET_OWNER_ENFORCED_CONTROLS = new XmlBuilder()
            .start("OwnershipControls", AwsNamespaces.S3).start("Rule")
            .elem("ObjectOwnership", "BucketOwnerEnforced").end("Rule").end("OwnershipControls").build();
    private static final int BUCKET_NAME_MAX_LENGTH = 63;
    private static final String ACCOUNT_REGIONAL_NAMESPACE = "account-regional";
    private static final Pattern BUCKET_NAME_PREFIX_CHARS = Pattern.compile("[a-z0-9][a-z0-9.-]*");

    private final S3Service s3Service;

    public S3CfnProvisioner(S3Service s3Service) {
        this.s3Service = s3Service;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(BUCKET, BUCKET_POLICY);
    }

    @Override
    public Optional<String> existing(String resourceType, CfnKnownProperties properties, String region) {
        return BUCKET.equals(resourceType)
                ? properties.identifying(id -> s3Service.ownsBucket(id.getFirst())) : Optional.empty();
    }

    /** A bucket policy is named by its bucket. */
    @Override
    public boolean takesParentPhysicalId(String resourceType) {
        return BUCKET_POLICY.equals(resourceType);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        switch (r.getResourceType()) {
            case BUCKET -> provisionBucket(r, props, ctx);
            case BUCKET_POLICY -> provisionBucketPolicy(r, props, ctx);
            default -> throw new IllegalStateException(
                    "S3CfnProvisioner cannot provision " + r.getResourceType());
        }
    }

    /**
     * The name the template fixes: {@code BucketName}, or {@code BucketNamePrefix} expanded in the
     * account regional namespace to {@code <prefix>-<accountId>-<region>-an}. Null when it fixes none.
     */
    private static String templateBucketName(JsonNode props, ProvisionContext ctx) {
        String name = ctx.resolveOptional(props, "BucketName");
        String prefix = ctx.resolveOptional(props, "BucketNamePrefix");
        if (prefix == null || prefix.isBlank()) {
            return name;
        }
        if (name != null && !name.isBlank()) {
            throw new AwsException("ValidationError",
                    BUCKET + " cannot set both BucketName and BucketNamePrefix", 400);
        }
        if (!ACCOUNT_REGIONAL_NAMESPACE.equals(ctx.resolveOptional(props, "BucketNamespace"))) {
            throw new AwsException("ValidationError",
                    BUCKET + " BucketNamePrefix requires BucketNamespace " + ACCOUNT_REGIONAL_NAMESPACE, 400);
        }
        // AWS: "The name can only consist of lowercase letters, numbers, periods (.), and hyphens (-).
        // Bucket names must begin and end with a letter or number and cannot contain two adjacent periods."
        if (!BUCKET_NAME_PREFIX_CHARS.matcher(prefix).matches() || prefix.contains("..")) {
            throw new AwsException("ValidationError", BUCKET + " BucketNamePrefix " + prefix
                    + " must use only lowercase letters, numbers, periods and hyphens, start with a letter"
                    + " or number and not contain two adjacent periods", 400);
        }
        String derived = prefix + "-" + ctx.accountId() + "-" + ctx.region() + "-an";
        if (derived.length() > BUCKET_NAME_MAX_LENGTH) {
            throw new AwsException("ValidationError", BUCKET + " BucketNamePrefix " + prefix + " makes the name "
                    + derived + ", longer than " + BUCKET_NAME_MAX_LENGTH + " characters", 400);
        }
        return derived;
    }

    private void provisionBucket(StackResource r, JsonNode props, ProvisionContext ctx) {
        Map<String, String> attributesBefore = Map.copyOf(r.getAttributes());
        // The engine's change decides, as it does for the change set's Replacement: BucketName,
        // BucketNamePrefix and BucketNamespace are create-only in the registry. A bucket named in the
        // template cannot be replaced under that name; an unnamed one gets a fresh generated name.
        boolean updatesExisting = ctx.isUpdate() && ctx.priorPhysicalId() != null;
        boolean replaces = updatesExisting && ctx.changes(BUCKET, props).requiresReplacement();
        // An update that keeps the bucket does not decide its name, so a prefix it carries is not
        // derived or refused: one created before the prefix was read has a generated name.
        String explicitName = updatesExisting && !replaces
                ? ctx.resolveOptional(props, "BucketName")
                : templateBucketName(props, ctx);
        if (replaces && explicitName != null && explicitName.equals(ctx.priorPhysicalId())) {
            throw CfnExceptions.customNamedReplacement(explicitName);
        }
        String bucketName = replaces && (explicitName == null || explicitName.isBlank())
                ? ctx.generatePhysicalName(r.getLogicalId(), BUCKET_NAME_MAX_LENGTH, true)
                : ctx.stablePhysicalName(explicitName, r.getLogicalId(), BUCKET_NAME_MAX_LENGTH, true);
        // provision is also the update path. CreateBucket on a bucket this account already owns is
        // idempotent only in us-east-1; every other region answers BucketAlreadyOwnedByYou, as on
        // AWS. With the name now stable across updates, the second UpdateStack must skip the create
        // and only reconcile the bucket's configuration. A replacing update derives a different
        // name and still creates, hence reusesPriorEntity rather than isUpdate.
        boolean created = false;
        r.getAttributes().remove(CfnRollback.S3_BUCKET_UPDATE_SNAPSHOT_ATTR);
        try {
            // Built before anything is created, so a configuration that fails validation creates nothing.
            NotificationConfiguration notifications = notificationConfiguration(props, ctx);
            String ownershipControlsXml = ownershipControlsXml(props, ctx);
            String cannedAcl = accessControlCanned(props, ctx, ownershipControlsXml);
            String loggingXml = bucketLoggingXml(bucketName, props, ctx);
            Map<String, String> metricsConfigurations = bucketMetricsConfigurations(props, ctx);
            Map<String, String> analytics = configurations(declared(props, "AnalyticsConfigurations"),
                    "#/AnalyticsConfigurations", S3CfnConfigurationXml::analytics, ctx);
            Map<String, String> intelligentTiering = configurations(declared(props, "IntelligentTieringConfigurations"),
                    "#/IntelligentTieringConfigurations", S3CfnConfigurationXml::intelligentTiering, ctx);
            Map<String, String> inventories = configurations(declared(props, "InventoryConfigurations"),
                    "#/InventoryConfigurations", S3CfnConfigurationXml::inventory, ctx);
            JsonNode replicationNode = declared(props, "ReplicationConfiguration");
            JsonNode replication = replicationNode == null
                    ? null : ctx.engine().resolveNodeOmittingNoValue(replicationNode);
            String abacStatus = ctx.resolveOptional(props, "AbacStatus");
            boolean objectLockEnabledOnCreate = objectLockEnabled(props, ctx);
            requireAcl(r, bucketName, cannedAcl, props, ctx);
            // After an update of the tags alone the rollback puts back the tags, and leaves the rest as it is by then.
            if (ctx.reusesPriorEntity(bucketName) && !ctx.changesTagsAlone(r)) {
                r.getAttributes().put(CfnRollback.S3_BUCKET_UPDATE_SNAPSHOT_ATTR,
                        s3Service.snapshotBucketConfiguration(bucketName));
            }
            if (!ctx.reusesPriorEntity(bucketName)) {
                // In us-east-1 CreateBucket also answers for a bucket the account already owns. This
                // resource did not make that one, so it stays as it is.
                if (s3Service.ownsBucket(bucketName)) {
                    throw new AwsException("AlreadyExists", bucketName + " already exists", 400);
                }
                S3Service.requireUnreservedBucketName(bucketName);
                s3Service.createBucket(bucketName, ctx.region());
                created = true;
                if (objectLockEnabledOnCreate) {
                    s3Service.enableObjectLockOnCreate(bucketName);
                }
            }
            // CloudFormation changes only what the template changed. Any other setting stays as it is on the bucket,
            // though it was changed outside the stack: nobody was asked whether they may write that one.
            Predicate<String> left = property -> ctx.reusesPriorEntity(bucketName)
                    && ctx.leaves(BUCKET, props, property);
            BiConsumer<String, Runnable> settle = (property, write) -> {
                if (!left.test(property)) {
                    write.run();
                }
            };
            // Ahead of the other properties, so a destination S3 cannot validate fails the resource
            // before any of them has changed the bucket. An unchanged configuration is not put again:
            // each put sends a fresh s3:TestEvent to every queue and topic.
            if (notifications != null && !left.test("NotificationConfiguration")) {
                NotificationConfiguration current = s3Service.getBucketNotificationConfiguration(bucketName);
                if (!sameConfiguration(notifications, current)) {
                    s3Service.putBucketNotificationConfiguration(bucketName, notifications);
                }
            }
            settle.accept("CorsConfiguration", () -> applyBucketCorsConfiguration(bucketName, props, ctx));
            boolean replicates = replication != null && replication.isObject();
            // S3 refuses to suspend versioning while the bucket has a replication configuration, and to put one while
            // versioning is not enabled.
            if (!replicates && ctx.reusesPriorEntity(bucketName)
                    && ctx.previouslyDeclared("ReplicationConfiguration")) {
                s3Service.deleteBucketReplication(bucketName);
            }
            settle.accept("VersioningConfiguration",
                    () -> applyBucketVersioningConfiguration(bucketName, props, ctx));
            // One request sets both.
            if (!left.test("ObjectLockConfiguration") || !left.test("ObjectLockEnabled")) {
                applyObjectLockConfiguration(bucketName, props, ctx, objectLockEnabledOnCreate);
            }
            settle.accept("PublicAccessBlockConfiguration",
                    () -> applyPublicAccessBlockConfiguration(bucketName, props, ctx));
            settle.accept("BucketEncryption", () -> applyBucketEncryption(bucketName, props, ctx));
            settle.accept("LifecycleConfiguration", () -> applyLifecycleConfiguration(bucketName, props, ctx));
            settle.accept("Tags", () -> applyBucketTags(r, bucketName, props, ctx));
            // An ownership that brings the stored ACL back into effect does so with the private one of the template.
            boolean leavesAcl = left.test("AccessControl")
                    && (left.test("OwnershipControls") || !"private".equals(cannedAcl));
            boolean aclReset = !leavesAcl && resetBucketAccessControl(bucketName, cannedAcl, ctx);
            settle.accept("OwnershipControls",
                    () -> applyBucketOwnershipControls(bucketName, ownershipControlsXml, ctx));
            if (!aclReset && !leavesAcl) {
                applyBucketAccessControl(bucketName, cannedAcl, ctx);
            }
            settle.accept("WebsiteConfiguration", () -> applyBucketWebsiteConfiguration(bucketName, props, ctx));
            settle.accept("AccelerateConfiguration",
                    () -> applyBucketAccelerateConfiguration(bucketName, props, ctx));
            settle.accept("DefaultStorageClass", () -> applyBucketDefaultStorageClass(bucketName, props, ctx));
            settle.accept("LoggingConfiguration", () -> applyBucketLoggingConfiguration(bucketName, loggingXml, ctx));
            settle.accept("MetricsConfigurations",
                    () -> applyBucketMetricsConfigurations(bucketName, metricsConfigurations, ctx));
            settle.accept("AnalyticsConfigurations", () -> applyConfigurations(bucketName, "AnalyticsConfigurations",
                    analytics, s3Service::putBucketAnalyticsConfiguration,
                    s3Service::deleteBucketAnalyticsConfiguration, ctx));
            settle.accept("IntelligentTieringConfigurations", () -> applyConfigurations(bucketName,
                    "IntelligentTieringConfigurations", intelligentTiering,
                    s3Service::putBucketIntelligentTieringConfiguration,
                    s3Service::deleteBucketIntelligentTieringConfiguration, ctx));
            settle.accept("InventoryConfigurations", () -> applyConfigurations(bucketName, "InventoryConfigurations",
                    inventories, s3Service::putBucketInventoryConfiguration,
                    s3Service::deleteBucketInventoryConfiguration, ctx));
            if (replicates && !left.test("ReplicationConfiguration")) {
                s3Service.putBucketReplication(bucketName, S3CfnConfigurationXml.replication(replication));
            }
            if (isSet(abacStatus) && !left.test("AbacStatus")) {
                s3Service.putBucketAbac(bucketName, abacStatus);
            } else if (!isSet(abacStatus) && ctx.reusesPriorEntity(bucketName)
                    && ctx.previouslyDeclared("AbacStatus")) {
                s3Service.putBucketAbac(bucketName, "Disabled");
            }
        } catch (RuntimeException failure) {
            unwind(r, bucketName, created, ctx, failure);
            throw failure;
        }
        r.setPhysicalId(bucketName);
        r.getAttributes().put("Arn",
                AwsArnUtils.Arn.global(AwsRegions.partitionFor(ctx.region()), "s3", "", bucketName).toString());
        r.getAttributes().put("DomainName", AwsEndpoints.s3Host(bucketName, ctx.region()));
        r.getAttributes().put("RegionalDomainName", AwsEndpoints.s3RegionalHost(bucketName, ctx.region()));
        if (AwsPartitions.forRegionOrCommercial(ctx.region()).supportsS3DualStack(ctx.region())) {
            r.getAttributes().put("DualStackDomainName", AwsEndpoints.s3DualStackHost(bucketName, ctx.region()));
        } else {
            // An update arrives with the prior attributes already on the resource.
            r.getAttributes().remove("DualStackDomainName");
        }
        r.getAttributes().put("WebsiteURL", AwsEndpoints.s3WebsiteUrl(bucketName, ctx.region()));
        r.getAttributes().put("BucketName", bucketName);
        // A change to BucketName is create-only, so the engine replaces the resource: this update
        // created the bucket above, and the one the prior physical id named is left for the cleanup
        // once the update commits, or put back when a later resource fails the update.
        ReplacementCleanup.record(r, ctx, attributesBefore);
    }

    private void applyBucketCorsConfiguration(String bucketName, JsonNode props, ProvisionContext ctx) {
        JsonNode corsRules = null;
        if (props != null && props.has("CorsConfiguration") && !props.get("CorsConfiguration").isNull()) {
            corsRules = props.get("CorsConfiguration").get("CorsRules");
        }
        if (corsRules == null || !corsRules.isArray() || corsRules.isEmpty()) {
            s3Service.deleteBucketCors(bucketName);
            return;
        }
        XmlBuilder xml = new XmlBuilder().start("CORSConfiguration", AwsNamespaces.S3);
        for (JsonNode rule : corsRules) {
            xml.start("CORSRule");
            xml.elem("ID", ctx.resolveOptional(rule, "Id"));
            appendCorsRuleElements(xml, rule.get("AllowedHeaders"), "AllowedHeader", ctx);
            appendCorsRuleElements(xml, rule.get("AllowedMethods"), "AllowedMethod", ctx);
            appendCorsRuleElements(xml, rule.get("AllowedOrigins"), "AllowedOrigin", ctx);
            appendCorsRuleElements(xml, rule.get("ExposedHeaders"), "ExposeHeader", ctx);
            String maxAge = ctx.resolveOptional(rule, "MaxAge");
            if (maxAge != null && !maxAge.isBlank()) {
                xml.elem("MaxAgeSeconds", maxAge);
            }
            xml.end("CORSRule");
        }
        xml.end("CORSConfiguration");
        s3Service.putBucketCors(bucketName, xml.build());
    }

    private void appendCorsRuleElements(XmlBuilder xml, JsonNode values, String elementName,
                                        ProvisionContext ctx) {
        if (values == null || !values.isArray()) {
            return;
        }
        for (JsonNode value : values) {
            if (value != null && !value.isNull()) {
                String resolved = ctx.engine().resolve(value);
                if (resolved != null && !resolved.isBlank()) {
                    xml.elem(elementName, resolved);
                }
            }
        }
    }

    private void applyBucketVersioningConfiguration(String bucketName, JsonNode props,
                                                    ProvisionContext ctx) {
        if (props == null || !props.has("VersioningConfiguration")
                || props.get("VersioningConfiguration").isNull()) {
            // A versioned bucket never returns to unversioned: AWS suspends it. Object Lock keeps it enabled.
            if (ctx.reusesPriorEntity(bucketName) && ctx.previouslyDeclared("VersioningConfiguration")
                    && !s3Service.isObjectLockEnabled(bucketName)) {
                s3Service.putBucketVersioning(bucketName, "Suspended");
            }
            return;
        }
        String status = ctx.resolveOptional(props.get("VersioningConfiguration"), "Status");
        if (status != null && !status.isBlank()) {
            s3Service.putBucketVersioning(bucketName, status);
        }
    }

    /**
     * The template's {@code ObjectLockEnabled: true}, which {@code enableObjectLockOnCreate} applies
     * beside CreateBucket: it sets versioning {@code Enabled} and the lock in one step, as
     * {@code create-bucket --object-lock-enabled-for-bucket} does.
     */
    private static boolean objectLockEnabled(JsonNode props, ProvisionContext ctx) {
        return Boolean.parseBoolean(ctx.resolveOptional(props, "ObjectLockEnabled"));
    }

    /**
     * The Object Lock configuration the template declares, through the same
     * {@code PutObjectLockConfiguration} call the API takes. A create with
     * {@code ObjectLockEnabled: true} was already enabled beside CreateBucket, so only an update
     * that adds the lock to a bucket it reuses lands in the configuration-less arm, and S3's
     * 409 {@code InvalidBucketState} for one whose versioning is not {@code Enabled} propagates
     * rather than a stack that reports a configuration the bucket does not carry. A
     * {@code DefaultRetention} requires a {@code Mode} and one period, {@code Days} or {@code Years},
     * and takes neither both, so an incomplete one fails the resource instead of silently storing
     * a different configuration, and an update whose template declares no configuration leaves a
     * retention the lock already carries alone.
     */
    private void applyObjectLockConfiguration(String bucketName, JsonNode props, ProvisionContext ctx,
                                              boolean objectLockEnabledOnCreate) {
        JsonNode configuration = declared(props, "ObjectLockConfiguration");
        if (configuration == null) {
            // An update that adds only ObjectLockEnabled: true enables the lock on a bucket it
            // reuses; one already carrying the lock keeps its default retention, which a template
            // declaring no configuration has no business touching.
            if (objectLockEnabledOnCreate && ctx.reusesPriorEntity(bucketName)
                    && !s3Service.isObjectLockEnabled(bucketName)) {
                s3Service.putObjectLockConfiguration(bucketName, null, null, 0);
            }
            return;
        }
        if (!"Enabled".equals(ctx.resolveOptional(configuration, "ObjectLockEnabled"))) {
            return;
        }
        JsonNode retention = configuration.path("Rule").path("DefaultRetention");
        Integer days = ctx.resolveOptionalInt(retention, "Days");
        Integer years = ctx.resolveOptionalInt(retention, "Years");
        if (days != null && years != null) {
            throw CfnPropertyTypes.modelValidation(RETENTION_POINTER + ": Days and Years cannot both be specified)");
        }
        String mode = ctx.resolveOptional(retention, "Mode");
        if (mode == null || mode.isBlank()) {
            if (days != null || years != null) {
                throw CfnPropertyTypes.modelValidation(RETENTION_POINTER + ": required key [Mode] not found)");
            }
        } else if (days == null && years == null) {
            throw CfnPropertyTypes.modelValidation(RETENTION_POINTER + ": a period is required, Days or Years)");
        }
        if (days != null) {
            s3Service.putObjectLockConfiguration(bucketName, mode, "Days", days);
        } else if (years != null) {
            s3Service.putObjectLockConfiguration(bucketName, mode, "Years", years);
        } else {
            s3Service.putObjectLockConfiguration(bucketName, mode, null, 0);
        }
    }

    private void applyPublicAccessBlockConfiguration(String bucketName, JsonNode props, ProvisionContext ctx) {
        JsonNode pab = declared(props, "PublicAccessBlockConfiguration");
        if (pab == null) {
            return;
        }
        XmlBuilder xml = new XmlBuilder().start("PublicAccessBlockConfiguration", AwsNamespaces.S3);
        for (String flag : List.of("BlockPublicAcls", "IgnorePublicAcls", "BlockPublicPolicy",
                "RestrictPublicBuckets")) {
            appendResolved(xml, flag, pab, flag, ctx);
        }
        s3Service.putPublicAccessBlock(bucketName, xml.end("PublicAccessBlockConfiguration").build());
    }

    private void applyBucketEncryption(String bucketName, JsonNode props, ProvisionContext ctx) {
        JsonNode encryption = declared(props, "BucketEncryption");
        if (encryption == null) {
            // DeleteBucketEncryption resets the default to SSE-S3, the same as a bucket that never configured one.
            if (ctx.reusesPriorEntity(bucketName) && ctx.previouslyDeclared("BucketEncryption")) {
                s3Service.deleteBucketEncryption(bucketName);
            }
            return;
        }
        if (!encryption.has("ServerSideEncryptionConfiguration")) {
            return;
        }
        XmlBuilder xml = new XmlBuilder().start("ServerSideEncryptionConfiguration", AwsNamespaces.S3);
        for (JsonNode rule : encryption.get("ServerSideEncryptionConfiguration")) {
            xml.start("Rule");
            JsonNode byDefault = rule.get("ServerSideEncryptionByDefault");
            if (byDefault != null && !byDefault.isNull()) {
                xml.start("ApplyServerSideEncryptionByDefault");
                appendResolved(xml, "SSEAlgorithm", byDefault, "SSEAlgorithm", ctx);
                appendResolved(xml, "KMSMasterKeyID", byDefault, "KMSMasterKeyID", ctx);
                xml.end("ApplyServerSideEncryptionByDefault");
            }
            appendResolved(xml, "BucketKeyEnabled", rule, "BucketKeyEnabled", ctx);
            JsonNode blocked = declared(rule, "BlockedEncryptionTypes");
            if (blocked != null) {
                xml.start("BlockedEncryptionTypes");
                ctx.engine().resolveStringList(blocked.get("EncryptionType"))
                        .forEach(type -> xml.elem("EncryptionType", type));
                xml.end("BlockedEncryptionTypes");
            }
            xml.end("Rule");
        }
        s3Service.putBucketEncryption(bucketName, xml.end("ServerSideEncryptionConfiguration").build());
    }

    private void applyLifecycleConfiguration(String bucketName, JsonNode props, ProvisionContext ctx) {
        JsonNode lifecycle = declared(props, "LifecycleConfiguration");
        if (lifecycle == null) {
            // DeleteBucketLifecycle removes every rule, and with them the transition default minimum size.
            if (ctx.reusesPriorEntity(bucketName) && ctx.previouslyDeclared("LifecycleConfiguration")) {
                s3Service.deleteBucketLifecycle(bucketName);
            }
            return;
        }
        if (!lifecycle.has("Rules")) {
            return;
        }
        s3Service.putBucketLifecycle(bucketName, lifecycleXml(lifecycle.get("Rules"), ctx), null);
    }

    private String bucketLoggingXml(String bucketName, JsonNode props, ProvisionContext ctx) {
        JsonNode node = declared(props, "LoggingConfiguration");
        if (node == null) {
            return null;
        }
        JsonNode logging = ctx.engine().resolveNodeOmittingNoValue(node);
        if (logging == null || logging.isMissingNode() || logging.isNull()) {
            return null;
        }
        String path = "#/LoggingConfiguration";
        requireOnly(requireObject(logging, path), path,
                "DestinationBucketName", "LogFilePrefix", "TargetObjectKeyFormat");
        String destination = declared(logging, "DestinationBucketName") == null
                ? bucketName : required(logging, "DestinationBucketName", path);
        String prefix = declared(logging, "LogFilePrefix") == null ? "" : required(logging, "LogFilePrefix", path);
        XmlBuilder xml = new XmlBuilder().start("BucketLoggingStatus", AwsNamespaces.S3)
                .start("LoggingEnabled").elem("TargetBucket", destination).elem("TargetPrefix", prefix);
        appendLoggingKeyFormat(xml, declared(logging, "TargetObjectKeyFormat"), path + "/TargetObjectKeyFormat");
        return xml.end("LoggingEnabled").end("BucketLoggingStatus").build();
    }

    private static void appendLoggingKeyFormat(XmlBuilder xml, JsonNode format, String path) {
        if (format == null) {
            return;
        }
        requireOnly(requireObject(format, path), path, "SimplePrefix", "PartitionedPrefix");
        JsonNode simple = declared(format, "SimplePrefix");
        JsonNode partitioned = declared(format, "PartitionedPrefix");
        if (simple == null && partitioned == null) {
            throw loggingKeyFormatMismatch(path, 0);
        }
        if (simple != null && partitioned != null) {
            throw loggingKeyFormatMismatch(path, 2);
        }
        if (simple != null) {
            requireOnly(requireObject(simple, path + "/SimplePrefix"), path + "/SimplePrefix");
            xml.start("TargetObjectKeyFormat").start("SimplePrefix").end("SimplePrefix")
                    .end("TargetObjectKeyFormat");
        } else {
            String partitionPath = path + "/PartitionedPrefix";
            requireOnly(requireObject(partitioned, partitionPath), partitionPath, "PartitionDateSource");
            String dateSource = declared(partitioned, "PartitionDateSource") == null
                    ? "EventTime" : required(partitioned, "PartitionDateSource", partitionPath);
            if (!Set.of("EventTime", "DeliveryTime").contains(dateSource)) {
                throw loggingKeyFormatMismatch(path, 0);
            }
            xml.start("TargetObjectKeyFormat").start("PartitionedPrefix")
                    .elem("PartitionDateSource", dateSource).end("PartitionedPrefix")
                    .end("TargetObjectKeyFormat");
        }
    }

    private static AwsException loggingKeyFormatMismatch(String path, int matches) {
        return new AwsException("InvalidRequest",
                "Model validation failed (" + path + ": #: " + matches + " subschemas matched instead of one)", 400);
    }

    private void applyBucketWebsiteConfiguration(String bucketName, JsonNode props, ProvisionContext ctx) {
        JsonNode website = props != null ? props.get("WebsiteConfiguration") : null;
        if (website == null || website.isNull()) {
            if (ctx.reusesPriorEntity(bucketName) && ctx.previouslyDeclared("WebsiteConfiguration")) {
                s3Service.deleteBucketWebsite(bucketName);
            }
            return;
        }
        JsonNode rules = declared(website, "RoutingRules");
        try {
            s3Service.putBucketWebsite(bucketName, websiteConfiguration(website, rules, ctx));
        } catch (AwsException refused) {
            // An earlier version took rules for a stack that S3 does not, and redirected nothing by them. A stack that
            // goes back to them gets the website as it was served then.
            if (rules == null || !ctx.takesFormerValues()) {
                throw refused;
            }
            LOG.warnv("The website of bucket {0} goes back without the RoutingRules of stack {1}, which S3 does not "
                    + "take: {2}", bucketName, ctx.stackName(), refused.getMessage());
            s3Service.putBucketWebsite(bucketName, websiteConfiguration(website, null, ctx));
        }
    }

    private static WebsiteConfiguration websiteConfiguration(JsonNode website, JsonNode declaredRules,
                                                             ProvisionContext ctx) {
        JsonNode redirect = website.get("RedirectAllRequestsTo");
        List<WebsiteRoutingRule> rules = declaredRules == null
                ? null : routingRules(ctx.engine().resolveNodeOmittingNoValue(declaredRules));
        if (redirect != null && !redirect.isNull()) {
            if (rules != null) {
                throw new AwsException("ValidationError",
                        "WebsiteConfiguration RedirectAllRequestsTo cannot be combined with RoutingRules.", 400);
            }
            return new WebsiteConfiguration(new RedirectAllRequestsTo(
                    ctx.resolveOptional(redirect, "HostName"), ctx.resolveOptional(redirect, "Protocol")));
        }
        // CloudFormation gives both documents by name alone, unlike the S3 API's Suffix and Key.
        String suffix = ctx.resolveOptional(website, "IndexDocument");
        if (suffix == null || suffix.isBlank()) {
            throw new AwsException("ValidationError",
                    "WebsiteConfiguration needs an IndexDocument unless it redirects every request.", 400);
        }
        String errorKey = ctx.resolveOptional(website, "ErrorDocument");
        WebsiteConfiguration config = new WebsiteConfiguration(suffix, errorKey);
        config.setRoutingRules(rules);
        return config;
    }

    /** The rules of a template, which names their members otherwise than the S3 API. Null when it lists none. */
    private static List<WebsiteRoutingRule> routingRules(JsonNode rules) {
        String path = "#/WebsiteConfiguration/RoutingRules";
        if (rules == null || rules.isMissingNode() || rules.isNull()) {
            return null;
        }
        if (!rules.isArray()) {
            throw typeMismatch(path, "JSONArray", rules);
        }
        List<WebsiteRoutingRule> read = new ArrayList<>();
        for (JsonNode rule : rules) {
            read.add(routingRule(rule, path + "/" + read.size()));
        }
        return read.isEmpty() ? null : read;
    }

    private static WebsiteRoutingRule routingRule(JsonNode rule, String path) {
        requireOnly(requireObject(rule, path), path, "RedirectRule", "RoutingRuleCondition");
        String redirectPath = path + "/RedirectRule";
        JsonNode redirect = requireOnly(requireObject(requiredNode(rule, "RedirectRule", path), redirectPath),
                redirectPath, "HostName", "HttpRedirectCode", "Protocol", "ReplaceKeyPrefixWith", "ReplaceKeyWith");
        JsonNode condition = declared(rule, "RoutingRuleCondition");
        String conditionPath = path + "/RoutingRuleCondition";
        if (condition != null) {
            requireOnly(requireObject(condition, conditionPath), conditionPath,
                    "HttpErrorCodeReturnedEquals", "KeyPrefixEquals");
        }
        return new WebsiteRoutingRule(
                condition == null ? null : new WebsiteRoutingRule.Condition(
                        optionalText(condition, "KeyPrefixEquals", conditionPath),
                        statusCode(optionalText(condition, "HttpErrorCodeReturnedEquals", conditionPath))),
                new WebsiteRoutingRule.Redirect(optionalText(redirect, "Protocol", redirectPath),
                        optionalText(redirect, "HostName", redirectPath),
                        optionalText(redirect, "ReplaceKeyPrefixWith", redirectPath),
                        optionalText(redirect, "ReplaceKeyWith", redirectPath),
                        statusCode(optionalText(redirect, "HttpRedirectCode", redirectPath))));
    }

    private static String optionalText(JsonNode props, String name, String path) {
        return declared(props, name) == null ? null : required(props, name, path);
    }

    /** A status code, which the schema has as text. S3 reads an empty one as 0 and refuses what is no number. */
    private static Integer statusCode(String code) {
        try {
            return code == null ? null : code.isEmpty() ? Integer.valueOf(0) : Integer.valueOf(code);
        } catch (NumberFormatException expected) {
            throw new AwsException("MalformedXML", "The XML you provided was not well-formed or did not validate "
                    + "against our published schema", 400);
        }
    }

    private void applyBucketAccelerateConfiguration(String bucketName, JsonNode props, ProvisionContext ctx) {
        JsonNode accelerate = props != null ? props.get("AccelerateConfiguration") : null;
        String status = accelerate == null || accelerate.isNull()
                ? null : ctx.resolveOptional(accelerate, "AccelerationStatus");
        if (status == null || status.isBlank()) {
            if (!ctx.reusesPriorEntity(bucketName) || !ctx.previouslyDeclared("AccelerateConfiguration")) {
                return;
            }
            status = "Suspended";
        }
        s3Service.putBucketAccelerateConfiguration(bucketName, new XmlBuilder()
                .start("AccelerateConfiguration", AwsNamespaces.S3).elem("Status", status)
                .end("AccelerateConfiguration").build());
    }

    private void applyBucketDefaultStorageClass(String bucketName, JsonNode props, ProvisionContext ctx) {
        String storageClass = ctx.resolveOptional(props, "DefaultStorageClass");
        if (!isSet(storageClass)) {
            if (!ctx.reusesPriorEntity(bucketName) || !ctx.previouslyDeclared("DefaultStorageClass")) {
                return;
            }
            storageClass = "STANDARD";
        }
        s3Service.putBucketDefaultStorageClass(bucketName, new XmlBuilder()
                .start("DefaultStorageClassConfiguration", AwsNamespaces.S3)
                .elem("DefaultStorageClass", storageClass)
                .end("DefaultStorageClassConfiguration").build());
    }

    /**
     * The request metrics configurations the template declares, by id, each as the body a
     * {@code PutBucketMetricsConfiguration} request takes. {@code Prefix}, {@code AccessPointArn} and
     * {@code TagFilters} make the filter: a lone predicate stands alone and two or more are an {@code And}.
     */
    private Map<String, String> bucketMetricsConfigurations(JsonNode props, ProvisionContext ctx) {
        Map<String, String> bodies = new LinkedHashMap<>();
        JsonNode node = declared(props, "MetricsConfigurations");
        JsonNode list = node == null ? null : ctx.engine().resolveNodeOmittingNoValue(node);
        if (list == null || list.isMissingNode() || list.isNull()) {
            return bodies;
        }
        String path = "#/MetricsConfigurations";
        if (!list.isArray()) {
            throw typeMismatch(path, "JSONArray", list);
        }
        for (int index = 0; index < list.size(); index++) {
            String entryPath = path + "/" + index;
            JsonNode entry = requireOnly(requireObject(list.get(index), entryPath), entryPath,
                    "AccessPointArn", "Id", "Prefix", "TagFilters");
            String id = required(entry, "Id", entryPath);
            String accessPointArn = declared(entry, "AccessPointArn") == null
                    ? null : required(entry, "AccessPointArn", entryPath);
            String prefix = declared(entry, "Prefix") == null ? null : required(entry, "Prefix", entryPath);
            JsonNode tagFilters = declaredArray(entry, "TagFilters", entryPath);
            int predicates = (isSet(accessPointArn) ? 1 : 0) + (isSet(prefix) ? 1 : 0)
                    + (tagFilters == null ? 0 : tagFilters.size());
            XmlBuilder xml = new XmlBuilder().start("MetricsConfiguration", AwsNamespaces.S3).elem("Id", id);
            if (predicates > 0) {
                xml.start("Filter");
                if (predicates > 1) {
                    xml.start("And");
                }
                if (isSet(prefix)) {
                    xml.elem("Prefix", prefix);
                }
                for (int tagIndex = 0; tagFilters != null && tagIndex < tagFilters.size(); tagIndex++) {
                    String tagPath = entryPath + "/TagFilters/" + tagIndex;
                    JsonNode tag = requireOnly(requireObject(tagFilters.get(tagIndex), tagPath), tagPath,
                            "Key", "Value");
                    xml.start("Tag").elem("Key", required(tag, "Key", tagPath))
                            .elem("Value", required(tag, "Value", tagPath)).end("Tag");
                }
                if (isSet(accessPointArn)) {
                    xml.elem("AccessPointArn", accessPointArn);
                }
                if (predicates > 1) {
                    xml.end("And");
                }
                xml.end("Filter");
            }
            bodies.put(id, xml.end("MetricsConfiguration").build());
        }
        return bodies;
    }

    /**
     * Stores the declared configurations and, on an update, removes the ones the previous template
     * declared by an id this one no longer lists. A configuration put on the bucket outside the stack is
     * left alone.
     */
    private void applyBucketMetricsConfigurations(String bucketName, Map<String, String> bodies,
                                                  ProvisionContext ctx) {
        if (ctx.reusesPriorEntity(bucketName) && ctx.previouslyDeclared("MetricsConfigurations")) {
            JsonNode prior = ctx.priorEngine()
                    .resolveNodeOmittingNoValue(ctx.priorProperties().get("MetricsConfigurations"));
            for (int index = 0; prior != null && prior.isArray() && index < prior.size(); index++) {
                String id = JsonNodes.asText(prior.get(index).path("Id"));
                if (isSet(id) && !bodies.containsKey(id)) {
                    CfnDeletes.safeDelete("metrics configuration", id,
                            () -> s3Service.deleteBucketMetricsConfiguration(bucketName, id), "NoSuchConfiguration");
                }
            }
        }
        bodies.values().forEach(body -> s3Service.putBucketMetricsConfiguration(bucketName, body));
    }

    /** The configurations of a list whose items have an Id, by that Id, each as the body S3's put of one takes. */
    private static Map<String, String> configurations(JsonNode declared, String path, Function<JsonNode, String> body,
                                                      ProvisionContext ctx) {
        Map<String, String> bodies = new LinkedHashMap<>();
        JsonNode list = declared == null ? null : ctx.engine().resolveNodeOmittingNoValue(declared);
        if (list == null || list.isMissingNode() || list.isNull()) {
            return bodies;
        }
        if (!list.isArray()) {
            throw typeMismatch(path, "JSONArray", list);
        }
        for (int index = 0; index < list.size(); index++) {
            JsonNode entry = requireObject(list.get(index), path + "/" + index);
            bodies.put(required(entry, "Id", path + "/" + index), body.apply(entry));
        }
        return bodies;
    }

    /** Stores the declared configurations and removes those only the previous template declared, as for the metrics. */
    private static void applyConfigurations(String bucketName, String property, Map<String, String> bodies,
                                            BiConsumer<String, String> put, BiConsumer<String, String> delete,
                                            ProvisionContext ctx) {
        if (ctx.reusesPriorEntity(bucketName) && ctx.previouslyDeclared(property)) {
            for (JsonNode prior : ctx.priorEngine().resolveNodeOmittingNoValue(ctx.priorProperties().get(property))) {
                String id = JsonNodes.asText(prior.path("Id"));
                if (isSet(id) && !bodies.containsKey(id)) {
                    CfnDeletes.safeDelete(property, id, () -> delete.accept(bucketName, id), "NoSuchConfiguration");
                }
            }
        }
        bodies.values().forEach(body -> put.accept(bucketName, body));
    }

    private void applyBucketLoggingConfiguration(String bucketName, String loggingXml, ProvisionContext ctx) {
        if (loggingXml != null) {
            s3Service.putBucketLogging(bucketName, loggingXml);
        } else if (ctx.reusesPriorEntity(bucketName) && ctx.previouslyDeclared("LoggingConfiguration")) {
            s3Service.putBucketLogging(bucketName, new XmlBuilder()
                    .start("BucketLoggingStatus", AwsNamespaces.S3).end("BucketLoggingStatus").build());
        }
    }

    /**
     * The document the template declares, or null when it declares none. A key the registry schema
     * does not define, a value of the wrong type, a rule without {@code ObjectOwnership} or a rule
     * listed twice fails in the class's {@code Model validation failed} form. The repeat is checked
     * once every rule passes on its own, so a malformed rule fails for its own fault even when
     * repeated. The document then goes through S3's own check, which answers {@code MalformedXML}
     * for no rule, more than one, or an unknown mode.
     */
    private String ownershipControlsXml(JsonNode props, ProvisionContext ctx) {
        JsonNode declaredNode = declared(props, "OwnershipControls");
        if (declaredNode == null) {
            return null;
        }
        JsonNode controls = ctx.engine().resolveNodeOmittingNoValue(declaredNode);
        if (controls == null || controls.isMissingNode() || controls.isNull()) {
            return null;
        }
        String path = "#/OwnershipControls";
        requireOnly(requireObject(controls, path), path, "Rules");
        JsonNode rules = declaredArray(controls, "Rules", path);
        XmlBuilder xml = new XmlBuilder().start("OwnershipControls", AwsNamespaces.S3);
        for (int index = 0; rules != null && index < rules.size(); index++) {
            String rulePath = path + "/Rules/" + index;
            JsonNode rule = requireOnly(requireObject(rules.get(index), rulePath), rulePath, "ObjectOwnership");
            String ownership = required(rule, "ObjectOwnership", rulePath);
            xml.start("Rule");
            xml.elem("ObjectOwnership", ownership);
            xml.end("Rule");
        }
        requireDistinct(rules, path + "/Rules");
        String document = xml.end("OwnershipControls").build();
        S3Service.validateOwnershipControls(document);
        return document;
    }

    private void applyBucketOwnershipControls(String bucketName, String ownershipControlsXml,
                                              ProvisionContext ctx) {
        if (ownershipControlsXml != null) {
            s3Service.putBucketOwnershipControls(bucketName, ownershipControlsXml);
        } else if (ctx.reusesPriorEntity(bucketName) && ctx.previouslyDeclared("OwnershipControls")) {
            // The ownership S3 applies to a bucket with no setting: BucketOwnerEnforced, which turns ACLs off.
            s3Service.putBucketOwnershipControls(bucketName, BUCKET_OWNER_ENFORCED_CONTROLS);
        }
    }

    /**
     * The canned ACL the template declares, as the header value S3 takes, or null when it declares none. S3 refuses
     * every value but {@code private} while ACLs are disabled, so any other value needs an ownership that enables
     * them, and is refused here before anything is created or changed.
     */
    private String accessControlCanned(JsonNode props, ProvisionContext ctx, String ownershipControlsXml) {
        String declared = ctx.resolveOptional(props, "AccessControl");
        if (!isSet(declared)) {
            return null;
        }
        String canned = cannedAclHeader(declared);
        if (canned == null) {
            throw new AwsException("InvalidArgument", "Invalid AccessControl value: " + declared, 400);
        }
        if (!"private".equals(canned) && !aclsEnabledByOwnership(ownershipControlsXml)) {
            throw new AwsException("AccessControlListNotSupported",
                    "The bucket does not allow ACLs: AccessControl " + declared
                            + " needs OwnershipControls with ObjectOwnership ObjectWriter or BucketOwnerPreferred",
                    400);
        }
        return canned;
    }

    private static String cannedAclHeader(String accessControl) {
        return switch (accessControl) {
            case "AuthenticatedRead" -> "authenticated-read";
            case "AwsExecRead" -> "aws-exec-read";
            case "LogDeliveryWrite" -> "log-delivery-write";
            // S3 ignores the two canned ACLs for objects when it creates a bucket, which then has the private ACL.
            case "Private", "BucketOwnerRead", "BucketOwnerFullControl" -> "private";
            case "PublicRead" -> "public-read";
            case "PublicReadWrite" -> "public-read-write";
            default -> null;
        };
    }

    private static boolean aclsEnabledByOwnership(String ownershipControlsXml) {
        return ownershipControlsXml != null
                && (XmlParser.containsValue(ownershipControlsXml, "ObjectOwnership", "ObjectWriter")
                || XmlParser.containsValue(ownershipControlsXml, "ObjectOwnership", "BucketOwnerPreferred"));
    }

    /**
     * Requires s3:PutBucketAcl with the canned ACL the bucket gets, before anything is written. A new bucket is private
     * without it, and an update that leaves AccessControl as it is gives the bucket no other ACL.
     */
    private void requireAcl(StackResource r, String bucketName, String cannedAcl, JsonNode props,
                            ProvisionContext ctx) {
        boolean keeps = ctx.reusesPriorEntity(bucketName);
        String acl = cannedAcl == null && keeps && ctx.previouslyDeclared("AccessControl") ? "private" : cannedAcl;
        if (acl == null || (keeps ? ctx.leaves(BUCKET, props, "AccessControl") : "private".equals(acl))) {
            return;
        }
        ctx.requireUpdateCall(r, PUT_BUCKET_ACL, bucketAcl(bucketName, acl));
        if (keeps) {
            JsonNode earlier = ctx.previouslyDeclared("AccessControl")
                    ? ctx.deployedEngine().resolveNodeOmittingNoValue(ctx.priorProperties().get("AccessControl"))
                    : null;
            ctx.undoneBy(r, PUT_BUCKET_ACL, bucketAcl(bucketName,
                    earlier == null || !earlier.isString() ? "private" : cannedAclHeader(earlier.stringValue())));
        }
    }

    private static JsonNode bucketAcl(String bucketName, String acl) {
        return JsonNodeFactory.instance.objectNode().put("Bucket", bucketName).put("ACL", acl);
    }

    /**
     * Runs before the ownership controls change. An update that drops AccessControl, or declares it private, puts the
     * ACL back to private while ACLs still take effect: once ownership is enforced, S3 refuses ACL writes, so the
     * stored ACL could not be reset after that. A bucket whose templates never declared AccessControl is left alone.
     * Answers whether it wrote the ACL.
     */
    private boolean resetBucketAccessControl(String bucketName, String cannedAcl, ProvisionContext ctx) {
        boolean toPrivate = cannedAcl == null ? ctx.previouslyDeclared("AccessControl") : "private".equals(cannedAcl);
        if (!toPrivate || !ctx.reusesPriorEntity(bucketName) || !s3Service.bucketAclsEnabled(bucketName)) {
            return false;
        }
        putCannedAcl(bucketName, "private");
        return true;
    }

    /**
     * Runs after the ownership controls it needs and the public access block, which refuses a public ACL. A declared
     * private is written here when only this update enables ACLs, since that brings the stored ACL back into effect.
     */
    private void applyBucketAccessControl(String bucketName, String cannedAcl, ProvisionContext ctx) {
        if (cannedAcl == null) {
            return;
        }
        if (!"private".equals(cannedAcl)
                || ctx.reusesPriorEntity(bucketName) && s3Service.bucketAclsEnabled(bucketName)) {
            putCannedAcl(bucketName, cannedAcl);
        }
    }

    private void putCannedAcl(String bucketName, String cannedAcl) {
        s3Service.putBucketAcl(bucketName, "", cannedAcl, null, null, null, null, null);
    }
    private void applyBucketTags(StackResource r, String bucketName, JsonNode props, ProvisionContext ctx) {
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        if (ctx.reusesPriorEntity(bucketName)) {
            MovedTags.move(r, tags, ctx, bucketName, this::tagCalls);
        } else if (declared(props, "Tags") != null) {
            s3Service.putBucketTagging(bucketName, tags);
        }
    }

    private MovedTags.Calls tagCalls(String bucketName, String region) {
        return new MovedTags.Calls(() -> s3Service.getBucketTagging(bucketName),
                keys -> s3Service.removeBucketTagsForAccount(null, bucketName, keys),
                tags -> s3Service.mergeBucketTaggingForAccount(null, bucketName, tags));
    }

    /** Restores an in-place bucket update or removes a newly created bucket after a failed provision. */
    private void unwind(StackResource r, String bucketName, boolean created, ProvisionContext ctx,
                        RuntimeException failure) {
        if (created) {
            CfnRollback.removeCreated(r, ctx, bucketName, failure, () -> s3Service.deleteBucket(bucketName));
            return;
        }
        String before = r.getAttributes().get(CfnRollback.S3_BUCKET_UPDATE_SNAPSHOT_ATTR);
        try {
            // A bucket that still is as it was takes nothing to put back.
            if (before != null && (before.equals(s3Service.snapshotBucketConfiguration(bucketName))
                    || ctx.mayUndo(r))) {
                rollbackUpdate(r);
            }
        } catch (RuntimeException e) {
            LOG.warnv("Could not undo the failed provision of bucket {0}: {1}", bucketName, e.getMessage());
            failure.addSuppressed(e);
            if (ctx.isUpdate()) {
                r.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR,
                        "Could not restore bucket " + bucketName + ": " + e.getMessage());
            }
        }
    }

    @Override
    public Map<String, JsonNode> undoRecordsNow(StackResource resource) {
        return BUCKET.equals(resource.getResourceType())
                ? ChangedMembers.now(resource, CfnRollback.S3_BUCKET_UPDATE_SNAPSHOT_ATTR, before -> MAPPER.readTree(
                        s3Service.snapshotBucketConfiguration(resource.getPhysicalId()))) : Map.of();
    }

    @Override
    public boolean rollbackUpdate(StackResource resource, Consumer<StackEvent> progress, Collection<StackResource> peers) {
        return BUCKET_POLICY.equals(resource.getResourceType()) ? takeMovedPolicyBack(resource, peers)
                : rollbackUpdate(resource, progress);
    }

    /**
     * Takes the policy off the bucket a failed update moved it to, and points the resource back at its old bucket. A
     * bucket whose policy the update wrote over that of another resource of the stack gets the policy of that resource
     * back instead, while it still holds what the update wrote. So does the bucket of a resource that stayed where it
     * was. False when the stack is to write the previous policy then. True when another resource has a policy for the
     * bucket, too, and the bucket has what it had before the update: the previous policy can be an older one.
     *
     * <p>The bucket can have the policy of a resource whose own rollback failed. What that one wrote over is what this
     * update wrote, so it goes back to before that, too ({@link #isStillToUndo}).
     *
     * <p>A put-back that fails leaves the bucket owed to the next cleanup, which makes it again instead of taking the
     * policy off a bucket whose own resource never got it back, so a rollback that was skipped does not lose it.
     */
    private boolean takeMovedPolicyBack(StackResource resource, Collection<StackResource> peers) {
        JsonNode undone = CfnRollback.updateSnapshot(resource, POLICY_TAKEOVER_ATTR);
        try {
            ReplacementCleanup.rollback(resource, (type, bucketName, region) -> {
                if (!putBackPolicyOfAnotherResource(resource, bucketName, peers)) {
                    clearBucketPolicy(bucketName, peers);
                }
            });
        } catch (RuntimeException failure) {
            keepPutBackOwed(resource, peers);
            throw failure;
        }
        resource.getAttributes().remove(CfnWrittenPolicy.LEFT_CLAIMS_ATTR);
        if (undone != null && JsonNodes.asBoolean(undone.path("keptStable"), false)) {
            // Else an earlier update that is left as it failed kept it.
            resource.getAttributes().remove(CfnRollback.STABLE_BUCKET_POLICY_ATTR);
        }
        String bucketName = resource.getPhysicalId();
        JsonNode taken = CfnRollback.updateSnapshot(resource, POLICY_TAKEOVER_ATTR);
        boolean undoneHere = true;
        if (taken != null && isTakeoverOf(taken, bucketName)) {
            undoneHere = putBackPolicyOfAnotherResource(resource, bucketName, peers)
                    || !holdsPolicyOfTheCreate(bucketName, CfnRollback.snapshotText(taken, "wrote"));
            String claims = CfnRollback.snapshotText(taken, "claims");
            if (claims == null) {
                resource.getAttributes().remove(CfnWrittenPolicy.CLAIMS_ATTR);
            } else {
                resource.getAttributes().put(CfnWrittenPolicy.CLAIMS_ATTR, claims);
            }
        }
        List<Map<String, String>> others = CfnWrittenPolicy.attributesOf(peers);
        return undoneHere && CfnWrittenPolicy.isClaimed(others, bucketKey(bucketName))
                || policyWrittenSince(resource.getAttributes(), bucketName, others) != null;
    }

    /** A move leaves the policy on the bucket it was on. */
    @Override
    public boolean holdsWhatItWrote(StackResource resource) {
        return BUCKET_POLICY.equals(resource.getResourceType()) && holdsOwnPolicy(resource, resource.getPhysicalId());
    }

    /**
     * Names the failed put-back on the bucket the rollback could not leave, for the cleanup that comes after it. A
     * bucket that no other resource has a policy for only has one too many, which that cleanup takes off anyway.
     */
    private static void keepPutBackOwed(StackResource resource, Collection<StackResource> peers) {
        String bucketName = ReplacementCleanup.rollbackDeletes(resource);
        JsonNode taken = CfnRollback.updateSnapshot(resource, POLICY_TAKEOVER_ATTR);
        if (bucketName != null && taken != null && (CfnRollback.snapshotText(taken, "previous") != null
                || CfnWrittenPolicy.isClaimed(CfnWrittenPolicy.attributesOf(peers), bucketKey(bucketName)))) {
            ReplacementCleanup.note(resource, bucketName, OWED_PUT_BACK_NOTE, taken.toString());
            ReplacementCleanup.failRollback(resource);
        }
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (BUCKET_POLICY.equals(resource.getResourceType())) {
            return takeMovedPolicyBack(resource, List.of());
        }
        String snapshot = resource.getAttributes().get(CfnRollback.S3_BUCKET_UPDATE_SNAPSHOT_ATTR);
        if (snapshot != null) {
            s3Service.restoreBucketConfiguration(resource.getPhysicalId(), snapshot);
            MovedTags.restore(resource, this::tagCalls);
            resource.getAttributes().remove(CfnRollback.S3_BUCKET_UPDATE_SNAPSHOT_ATTR);
            return true;
        }
        return ReplacementCleanup.rollback(resource, this::delete) || MovedTags.restore(resource, this::tagCalls);
    }

    /**
     * The bucket a policy resource left keeps the policy of a peer that took it over in the same update, and the one
     * it has while a peer has another for it.
     */
    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource, Collection<StackResource> peers) {
        if (!BUCKET_POLICY.equals(resource.getResourceType())) {
            return completeUpdate(resource);
        }
        resource.getAttributes().remove(POLICY_TAKEOVER_ATTR);
        UpdateCleanupResult result = ReplacementCleanup.complete(resource, (type, bucketName, region) -> {
            if (!putBackOwedPolicy(resource, bucketName, peers)) {
                clearBucketPolicy(bucketName, peers);
            }
        });
        if (!result.applicable() || result.complete()) {
            resource.getAttributes().remove(CfnWrittenPolicy.LEFT_CLAIMS_ATTR);
        }
        return result;
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        if (BUCKET_POLICY.equals(resource.getResourceType())) {
            return completeUpdate(resource, List.of());
        }
        if (resource.getAttributes().containsKey(CfnRollback.S3_BUCKET_UPDATE_SNAPSHOT_ATTR)) {
            return new UpdateCleanupResult(true, true, null, 0, null);
        }
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(CfnRollback.S3_BUCKET_UPDATE_SNAPSHOT_ATTR);
        resource.getAttributes().remove(POLICY_TAKEOVER_ATTR);
        resource.getAttributes().remove(CfnWrittenPolicy.LEFT_CLAIMS_ATTR);
        resource.getAttributes().remove(CfnRollback.STABLE_BUCKET_POLICY_ATTR);
        ReplacementCleanup.clear(resource);
    }

    private static boolean sameConfiguration(NotificationConfiguration desired, NotificationConfiguration current) {
        return desired.getQueueConfigurations().equals(current.getQueueConfigurations())
                && desired.getTopicConfigurations().equals(current.getTopicConfigurations())
                && desired.getLambdaFunctionConfigurations().equals(current.getLambdaFunctionConfigurations())
                && desired.isEventBridgeEnabled() == current.isEventBridgeEnabled();
    }

    /**
     * The configuration to put on the bucket through the same service method as
     * {@code PutBucketNotificationConfiguration}, whose destination validation then fails the
     * resource for a queue, topic or function that does not exist. Empty when the template declares
     * an empty one, and when an update removes the property, both of which clear the bucket's, as
     * on AWS. Null when the stack never declared it: the bucket's own configuration, one put
     * outside the stack, is left alone, as AWS leaves it.
     *
     * <p>CloudFormation names one {@code Event} per entry where the API takes a list, and has no
     * {@code Id}. Each entry becomes one API configuration with a blank id, which is what the
     * service stores for an API request that omits {@code Id}.
     */
    private NotificationConfiguration notificationConfiguration(JsonNode props, ProvisionContext ctx) {
        JsonNode declaredNode = declared(props, "NotificationConfiguration");
        JsonNode notifications = declaredNode == null
                ? null : ctx.engine().resolveNodeOmittingNoValue(declaredNode);
        if (notifications == null || notifications.isMissingNode() || notifications.isNull()) {
            return ctx.previouslyDeclared("NotificationConfiguration") ? new NotificationConfiguration() : null;
        }
        String path = "#/NotificationConfiguration";
        requireObject(notifications, path);
        NotificationConfiguration config = new NotificationConfiguration();
        for (NotificationEntry entry : notificationEntries(notifications, "QueueConfigurations", "Queue", path)) {
            config.getQueueConfigurations().add(
                    new QueueNotification("", entry.arn(), List.of(entry.event()), entry.filterRules()));
        }
        for (NotificationEntry entry : notificationEntries(notifications, "TopicConfigurations", "Topic", path)) {
            config.getTopicConfigurations().add(
                    new TopicNotification("", entry.arn(), List.of(entry.event()), entry.filterRules()));
        }
        for (NotificationEntry entry : notificationEntries(notifications, "LambdaConfigurations", "Function", path)) {
            config.getLambdaFunctionConfigurations().add(
                    new LambdaNotification("", entry.arn(), List.of(entry.event()), entry.filterRules()));
        }
        JsonNode eventBridge = declared(notifications, "EventBridgeConfiguration");
        if (eventBridge != null) {
            String eventBridgePath = path + "/EventBridgeConfiguration";
            JsonNode enabledNode = requiredNode(eventBridge, "EventBridgeEnabled", eventBridgePath);
            String enabled = JsonNodes.asText(enabledNode);
            if (!"true".equalsIgnoreCase(enabled) && !"false".equalsIgnoreCase(enabled)) {
                throw typeMismatch(eventBridgePath + "/EventBridgeEnabled", "Boolean", enabledNode);
            }
            config.setEventBridgeEnabled(Boolean.parseBoolean(enabled));
        }
        return config;
    }

    private record NotificationEntry(String event, String arn, List<FilterRule> filterRules) {}

    private static List<NotificationEntry> notificationEntries(JsonNode notifications, String listName,
                                                               String arnProperty, String path) {
        JsonNode list = declaredArray(notifications, listName, path);
        List<NotificationEntry> entries = new ArrayList<>();
        if (list == null) {
            return entries;
        }
        for (int index = 0; index < list.size(); index++) {
            String entryPath = path + "/" + listName + "/" + index;
            JsonNode entry = requireObject(list.get(index), entryPath);
            String event = required(entry, "Event", entryPath);
            String arn = required(entry, arnProperty, entryPath);
            entries.add(new NotificationEntry(event, arn, filterRules(entry, entryPath)));
        }
        return entries;
    }

    private static List<FilterRule> filterRules(JsonNode entry, String entryPath) {
        JsonNode filter = declared(entry, "Filter");
        if (filter == null) {
            return List.of();
        }
        requireObject(filter, entryPath + "/Filter");
        JsonNode s3Key = requireObject(requiredNode(filter, "S3Key", entryPath + "/Filter"), entryPath + "/Filter/S3Key");
        requiredNode(s3Key, "Rules", entryPath + "/Filter/S3Key");
        JsonNode rules = declaredArray(s3Key, "Rules", entryPath + "/Filter/S3Key");
        List<FilterRule> filterRules = new ArrayList<>();
        for (int index = 0; index < rules.size(); index++) {
            String rulePath = entryPath + "/Filter/S3Key/Rules/" + index;
            JsonNode rule = requireObject(rules.get(index), rulePath);
            filterRules.add(new FilterRule(required(rule, "Name", rulePath), required(rule, "Value", rulePath)));
        }
        return filterRules;
    }

    /**
     * A string the registry schema marks required. Reads a configuration already resolved, so the
     * value is not resolved a second time.
     */
    private static String required(JsonNode props, String name, String path) {
        JsonNode value = requiredNode(props, name, path);
        if (value.isContainer()) {
            throw typeMismatch(path + "/" + name, "String", value);
        }
        return JsonNodes.asText(value);
    }

    /** A key the registry schema marks required, with its JSON pointer in the message. */
    private static JsonNode requiredNode(JsonNode props, String name, String path) {
        JsonNode value = declared(props, name);
        if (value == null) {
            throw new AwsException("InvalidRequest",
                    "Model validation failed (" + path + ": required key [" + name + "] not found)", 400);
        }
        return value;
    }

    /**
     * The named list, or null when it is not declared. Anything other than a list fails, as the
     * schema's array type does, rather than being read as an empty one: an empty rule list matches
     * every key.
     */
    private static JsonNode declaredArray(JsonNode props, String name, String path) {
        JsonNode value = declared(props, name);
        if (value != null && !value.isArray()) {
            throw typeMismatch(path + "/" + name, "JSONArray", value);
        }
        return value;
    }

    /** The value itself when it is an object. Anything else fails, rather than reading as an empty one. */
    private static JsonNode requireObject(JsonNode value, String pointer) {
        if (!value.isObject()) {
            throw typeMismatch(pointer, "JSONObject", value);
        }
        return value;
    }

    /**
     * The object itself when it holds no key besides {@code keys}. Any other key fails, as the
     * schema's {@code additionalProperties: false} does, rather than being dropped unread.
     */
    private static JsonNode requireOnly(JsonNode object, String pointer, String... keys) {
        Set<String> allowed = Set.of(keys);
        for (Iterator<String> names = object.propertyNames().iterator(); names.hasNext(); ) {
            String name = names.next();
            if (!allowed.contains(name)) {
                throw new AwsException("InvalidRequest", "Model validation failed (" + pointer
                        + ": extraneous key [" + name + "] is not permitted)", 400);
            }
        }
        return object;
    }

    /**
     * Fails when an item of the list repeats another, as the schema's {@code uniqueItems} does. A
     * list that is not declared, null here, has no repeat.
     */
    private static void requireDistinct(JsonNode items, String pointer) {
        if (items != null && !CfnPropertyTypes.allDistinct(items)) {
            throw new AwsException("InvalidRequest",
                    "Model validation failed (" + pointer + ": array items are not unique)", 400);
        }
    }

    private static AwsException typeMismatch(String pointer, String expected, JsonNode value) {
        return new AwsException("InvalidRequest", "Model validation failed (" + pointer
                + ": expected type: " + expected + ", found: " + schemaTypeName(value) + ")", 400);
    }

    private static String schemaTypeName(JsonNode value) {
        return switch (value.getNodeType()) {
            case OBJECT -> "JSONObject";
            case ARRAY -> "JSONArray";
            case BOOLEAN -> "Boolean";
            case NUMBER -> value.isIntegralNumber() ? "Integer" : "Double";
            default -> "String";
        };
    }

    /** Whether the bucket has lifecycle rules, and none of them is limited to objects of a size. */
    public boolean hasLifecycleRulesWithoutSizes(String bucketName) {
        return s3Service.findBucketLifecycle(bucketName).filter(stored ->
                OBJECT_SIZES.stream().noneMatch(size -> stored.contains("<" + size + ">"))).isPresent();
    }

    /** Whether the properties of a bucket limit a lifecycle rule to objects of a size. */
    public static boolean declaresLifecycleSizes(JsonNode properties) {
        return lifecycleRules(properties).valueStream().anyMatch(rule ->
                OBJECT_SIZES.stream().anyMatch(rule::hasNonNull));
    }

    /**
     * Gives the lifecycle rules of a bucket the object sizes that {@code properties} declare, and says whether it did:
     * only where the bucket still has the rules exactly as an earlier version wrote them for these properties. That
     * version left the sizes out, so that the rules applied to every object of their prefix.
     */
    public boolean restoreLifecycleSizes(String bucketName, JsonNode properties, ProvisionContext ctx) {
        String stored = s3Service.findBucketLifecycle(bucketName).orElse(null);
        // NoncurrentVersionExpirationInDays was once left out too. Such a rule gets its sizes and nothing more.
        for (List<String> alsoLeftOut : List.of(List.<String>of(), List.of("NoncurrentVersionExpirationInDays"))) {
            JsonNode rules = without(lifecycleRules(properties), alsoLeftOut);
            if (lifecycleXml(without(rules, OBJECT_SIZES), ctx).equals(stored)) {
                return s3Service.replaceBucketLifecycle(bucketName, stored, lifecycleXml(rules, ctx));
            }
        }
        return false;
    }

    private static JsonNode lifecycleRules(JsonNode properties) {
        return properties.path("LifecycleConfiguration").path("Rules");
    }

    private static JsonNode without(JsonNode rules, List<String> properties) {
        JsonNode copy = rules.deepCopy();
        copy.forEach(rule -> {
            if (rule instanceof ObjectNode declared) {
                declared.remove(properties);
            }
        });
        return copy;
    }

    /** CloudFormation's lifecycle rule property names, spelled as the S3 API's XML. */
    private String lifecycleXml(JsonNode rules, ProvisionContext ctx) {
        XmlBuilder xml = new XmlBuilder().start("LifecycleConfiguration", AwsNamespaces.S3);
        for (JsonNode rule : rules) {
            xml.start("Rule");
            appendResolved(xml, "ID", rule, "Id", ctx);
            appendResolved(xml, "Status", rule, "Status", ctx);

            appendLifecycleFilter(xml, rule, ctx);

            String expirationDays = ctx.resolveOptional(rule, "ExpirationInDays");
            String expirationDate = ctx.resolveOptional(rule, "ExpirationDate");
            String deleteMarker = ctx.resolveOptional(rule, "ExpiredObjectDeleteMarker");
            if (isSet(expirationDays) || isSet(expirationDate) || isSet(deleteMarker)) {
                xml.start("Expiration");
                if (isSet(expirationDays)) {
                    xml.elem("Days", expirationDays);
                }
                if (isSet(expirationDate)) {
                    xml.elem("Date", expirationDate);
                }
                if (isSet(deleteMarker)) {
                    xml.elem("ExpiredObjectDeleteMarker", deleteMarker);
                }
                xml.end("Expiration");
            }
            JsonNode noncurrent = rule.get("NoncurrentVersionExpiration");
            String noncurrentDays = ctx.resolveOptional(rule, "NoncurrentVersionExpirationInDays");
            if (noncurrent != null && !noncurrent.isNull()) {
                xml.start("NoncurrentVersionExpiration");
                appendResolved(xml, "NoncurrentDays", noncurrent, "NoncurrentDays", ctx);
                appendResolved(xml, "NewerNoncurrentVersions", noncurrent, "NewerNoncurrentVersions", ctx);
                xml.end("NoncurrentVersionExpiration");
            } else if (isSet(noncurrentDays)) {
                xml.start("NoncurrentVersionExpiration")
                        .elem("NoncurrentDays", noncurrentDays)
                        .end("NoncurrentVersionExpiration");
            }
            JsonNode abort = rule.get("AbortIncompleteMultipartUpload");
            if (abort != null && !abort.isNull()) {
                xml.start("AbortIncompleteMultipartUpload");
                appendResolved(xml, "DaysAfterInitiation", abort, "DaysAfterInitiation", ctx);
                xml.end("AbortIncompleteMultipartUpload");
            }
            appendLifecycleTransitions(xml, rule.get("Transitions"), "Transition", "Days", ctx);
            appendLifecycleTransitions(xml, rule.get("NoncurrentVersionTransitions"),
                    "NoncurrentVersionTransition", "NoncurrentDays", ctx);
            xml.end("Rule");
        }
        return xml.end("LifecycleConfiguration").build();
    }

    /**
     * What the rule applies to. S3 requires a Filter on every rule and takes more than one condition in an And only.
     * A rule without a condition applies to the whole bucket, which is an empty prefix, and one with an object size
     * alone reaches S3 as an And of an empty prefix and the size, as AWS's evaluation suite records it. A size or a
     * tag that is declared but resolves to nothing is written as it is: S3 then applies the rule to no object, where
     * leaving the condition out would apply it to every one.
     */
    private void appendLifecycleFilter(XmlBuilder xml, JsonNode rule, ProvisionContext ctx) {
        String prefix = Objects.requireNonNullElse(ctx.resolveOptional(rule, "Prefix"), "");
        JsonNode declared = rule.path("TagFilters");
        List<JsonNode> tags = declared.isArray() ? declared.valueStream().toList()
                : rule.hasNonNull("TagFilters") ? List.of(declared) : List.of();
        boolean sized = OBJECT_SIZES.stream().anyMatch(rule::hasNonNull);
        boolean and = sized || tags.size() > (prefix.isEmpty() ? 1 : 0);
        xml.start("Filter");
        if (and) {
            xml.start("And");
        }
        if (sized || tags.isEmpty() || !prefix.isEmpty()) {
            xml.elem("Prefix", prefix);
        }
        tags.forEach(tag -> appendLifecycleTag(xml, tag, ctx));
        for (String size : OBJECT_SIZES) {
            xml.elem(size, ctx.resolveOptional(rule, size));
        }
        if (and) {
            xml.end("And");
        }
        xml.end("Filter");
    }

    private void appendLifecycleTransitions(XmlBuilder xml, JsonNode transitions, String element,
                                            String daysElement, ProvisionContext ctx) {
        if (transitions == null || !transitions.isArray()) {
            return;
        }
        for (JsonNode transition : transitions) {
            xml.start(element);
            appendResolved(xml, daysElement, transition, "TransitionInDays", ctx);
            appendResolved(xml, "StorageClass", transition, "StorageClass", ctx);
            xml.end(element);
        }
    }

    private void appendLifecycleTag(XmlBuilder xml, JsonNode tag, ProvisionContext ctx) {
        xml.start("Tag");
        appendResolved(xml, "Key", tag, "Key", ctx);
        appendResolved(xml, "Value", tag, "Value", ctx);
        xml.end("Tag");
    }

    private void appendResolved(XmlBuilder xml, String element, JsonNode props, String property,
                                ProvisionContext ctx) {
        String value = ctx.resolveOptional(props, property);
        if (isSet(value)) {
            xml.elem(element, value);
        }
    }

    /** The named property when the template declares it with a value, null otherwise. */
    private static JsonNode declared(JsonNode props, String name) {
        if (props == null || !props.has(name) || props.get(name).isNull()) {
            return null;
        }
        return props.get(name);
    }

    private static boolean isSet(String value) {
        return value != null && !value.isBlank();
    }

    /**
     * Puts the declared document on the bucket. Before this the policy resource took a physical id
     * and stopped, so a stack reported CREATE_COMPLETE for a bucket that carried no policy at all.
     *
     * <p>The physical id is the bucket name, which is what the registry schema declares:
     * {@code primaryIdentifier} is {@code /properties/Bucket}, and {@code Bucket} is create-only,
     * so a template that repoints the policy replaces the resource and the id follows. The dispatcher
     * records the replacement, and the bucket it left loses the policy once the update commits. The type
     * has no {@code readOnlyProperties}, so it has no {@code Fn::GetAtt} and none is invented here.
     *
     * <p>It is set once the policy is written: a resource that failed does not name a policy it did not write.
     *
     * <p>Several resources of a stack can have a policy for one bucket. The one written last is the bucket's.
     */
    private void provisionBucketPolicy(StackResource r, JsonNode props, ProvisionContext ctx) {
        Map<String, String> found = new HashMap<>(r.getAttributes());
        try {
            writeBucketPolicy(r, props, ctx);
        } catch (RuntimeException failure) {
            if (ctx.isUpdate() && CfnWrittenPolicy.isClaimed(CfnWrittenPolicy.peersOf(ctx, r),
                    bucketKey(ctx.priorPhysicalId()))) {
                // The write is the last step that can fail, so there is nothing to undo. The rollback does not write
                // the previous policy: it would not know what the other resource wrote in this update.
                r.setAttributes(found);
                r.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR, "true");
            }
            throw failure;
        }
    }

    private void writeBucketPolicy(StackResource r, JsonNode props, ProvisionContext ctx) {
        r.getAttributes().remove(POLICY_TAKEOVER_ATTR);
        r.getAttributes().remove(CfnWrittenPolicy.LEFT_CLAIMS_ATTR);
        String claimsBefore = r.getAttributes().get(CfnWrittenPolicy.CLAIMS_ATTR);
        Map<String, String> before = claimsBefore == null ? Map.of()
                : Map.of(CfnWrittenPolicy.CLAIMS_ATTR, claimsBefore);
        String bucketName = ctx.resolveOptional(props, "Bucket");
        JsonNode document = declared(props, "PolicyDocument");
        if (bucketName == null || bucketName.isBlank()) {
            r.setPhysicalId(ctx.isUpdate() ? ctx.priorPhysicalId() : r.getLogicalId());
            CfnWrittenPolicy.claim(r.getAttributes(), List.of(), null);
            return;
        }
        s3Service.requireBucketOwnedByRequestAccount(bucketName, "PutBucketPolicy");
        boolean keepsBucket = ctx.isUpdate() && bucketName.equals(ctx.priorPhysicalId());
        Collection<Map<String, String>> peers = CfnWrittenPolicy.peersOf(ctx, r);
        String peerPolicy = keepsBucket ? policyWrittenSince(before, bucketName, peers)
                : policyTakenOver(r, bucketName, peers);
        if (document == null) {
            r.setPhysicalId(bucketName);
            CfnWrittenPolicy.claim(r.getAttributes(), List.of(), null);
            return;
        }
        String policy = ctx.engine().resolveJsonAttribute(document);
        boolean unchanged = keepsBucket && CfnWrittenPolicy.holdsClaimed(
                CfnWrittenPolicy.claimed(List.of(before), bucketKey(bucketName)), policy);
        boolean goesBack = keepsBucket && ctx.engine().goesBack();
        JsonNode stable = goesBack ? stableOfSeveral(r, bucketName, peers, ctx) : null;
        if (stable != null) {
            String found = CfnRollback.snapshotText(stable, "policy");
            if (found == null) {
                ctx.requireUpdateCall(r, "s3:DeleteBucketPolicy",
                        MAPPER.createObjectNode().put("Bucket", bucketName));
            }
            putBackPolicy(bucketName, found);
            r.setPhysicalId(bucketName);
            CfnWrittenPolicy.claim(r.getAttributes(), List.of(bucketKey(bucketName)), policy);
            return;
        }
        if (unchanged && peerPolicy != null
                || goesBack && leavesPolicyFromOutside(r, before, bucketName, peers, ctx)) {
            // this policy is as it was, so the one written over it since stays
            r.setPhysicalId(bucketName);
            CfnWrittenPolicy.claim(r.getAttributes(), List.of(bucketKey(bucketName)), policy);
            return;
        }
        boolean own = keepsBucket && peerPolicy == null;
        String previous = own ? currentBucketPolicy(bucketName) : peerPolicy;
        s3Service.putBucketPolicy(bucketName, policy);
        r.setPhysicalId(bucketName);
        boolean several = CfnWrittenPolicy.isClaimed(peers, bucketKey(bucketName));
        if (ctx.isUpdate() && !unchanged || several && !(unchanged && policy.equals(previous))) {
            boolean keptStable = keepStablePolicy(r, bucketName, previous, before, peers);
            r.getAttributes().put(POLICY_TAKEOVER_ATTR, MAPPER.createObjectNode().put("bucket", bucketName)
                    .put("previous", previous).put("own", own).put("wrote", CfnWrittenPolicy.digest(policy))
                    .put("claims", claimsBefore).put("keptStable", keptStable).toString());
        }
        if (ctx.isUpdate() && !keepsBucket && claimsBefore != null) {
            r.getAttributes().put(CfnWrittenPolicy.LEFT_CLAIMS_ATTR, claimsBefore);
        }
        CfnWrittenPolicy.claim(r.getAttributes(), List.of(bucketKey(bucketName)), policy);
    }

    /**
     * Keeps what the bucket had when the stack was last stable. The first write since then found it there, and any
     * later one has it from the resource that made that write. False where {@code r} has kept it since an earlier one.
     * What no resource of the stack wrote, {@code r} with the attributes {@code own} included, is "outside".
     */
    private static boolean keepStablePolicy(StackResource r, String bucketName, String found, Map<String, String> own,
                                            Collection<Map<String, String>> peers) {
        if (r.getAttributes().containsKey(CfnRollback.STABLE_BUCKET_POLICY_ATTR)) {
            return false;
        }
        boolean outside = isFromOutside(found, own, bucketName, peers);
        JsonNode stable = peers.stream().map(peer -> stablePolicy(peer, bucketName)).filter(Objects::nonNull)
                .findFirst().orElseGet(() -> MAPPER.createObjectNode().put("bucket", bucketName)
                        .put("policy", found).put("outside", outside));
        r.getAttributes().put(CfnRollback.STABLE_BUCKET_POLICY_ATTR, stable.toString());
        return true;
    }

    /** Whether neither the resource with the attributes {@code own} nor a peer wrote {@code policy}, null for none. */
    private static boolean isFromOutside(String policy, Map<String, String> own, String bucketName,
                                         Collection<Map<String, String>> peers) {
        String key = bucketKey(bucketName);
        return !CfnWrittenPolicy.holdsClaimed(CfnWrittenPolicy.claimed(peers, key), policy)
                && !CfnWrittenPolicy.holdsClaimed(CfnWrittenPolicy.claimed(List.of(own), key), policy);
    }

    /** What {@link #keepStablePolicy} kept with a resource for the bucket, otherwise null. */
    private static JsonNode stablePolicy(Map<String, String> attributes, String bucketName) {
        String kept = attributes.get(CfnRollback.STABLE_BUCKET_POLICY_ATTR);
        JsonNode stable = kept == null ? null : MAPPER.readTree(kept);
        return stable != null && bucketName.equals(CfnRollback.snapshotText(stable, "bucket")) ? stable : null;
    }

    /**
     * What the bucket gets again as RollbackStack takes {@code r} back to the last stable state, in place of the
     * policy of {@code r}, null where that is written: the policy of a peer, or what no resource of the stack wrote
     * where another one had a policy for the bucket then, too. Which of them was the last is not known in that case.
     */
    private static JsonNode stableOfSeveral(StackResource r, String bucketName, Collection<Map<String, String>> peers,
                                            ProvisionContext ctx) {
        JsonNode stable = stablePolicy(r.getAttributes(), bucketName);
        boolean outside = stable != null && JsonNodes.asBoolean(stable.path("outside"), false)
                && isOneOfSeveral(r, bucketName, ctx);
        return outside || stablePolicyOfPeer(r.getAttributes(), bucketName, peers) != null ? stable : null;
    }

    /**
     * Whether RollbackStack leaves the bucket as it is where it takes {@code r} back: no failed update wrote that
     * resource's policy to it, as nothing is kept of what was there, and it has what no resource of the stack wrote.
     */
    private boolean leavesPolicyFromOutside(StackResource r, Map<String, String> own, String bucketName,
                                            Collection<Map<String, String>> peers, ProvisionContext ctx) {
        return stablePolicy(r.getAttributes(), bucketName) == null && isOneOfSeveral(r, bucketName, ctx)
                && isFromOutside(currentBucketPolicy(bucketName), own, bucketName, peers);
    }

    /** Whether another resource that the template declares has a policy for the bucket, too. */
    private static boolean isOneOfSeveral(StackResource r, String bucketName, ProvisionContext ctx) {
        return !claimedHere(ctx.engine().attributesOfOthersDeclared(BUCKET_POLICY, r.getLogicalId()), bucketName)
                .isEmpty();
    }

    /**
     * The policy of a peer that the bucket had when the stack was last stable, which it gets again as RollbackStack
     * takes the resource with the attributes {@code own} back to that state. Null where the bucket had another policy,
     * or where a failed update gave the peer another, too, which then writes its own as it goes back.
     */
    private static String stablePolicyOfPeer(Map<String, String> own, String bucketName,
                                             Collection<Map<String, String>> peers) {
        JsonNode stable = stablePolicy(own, bucketName);
        String policy = stable == null ? null : CfnRollback.snapshotText(stable, "policy");
        return policy != null && CfnWrittenPolicy.holdsClaimed(claimedHere(peers, bucketName), policy) ? policy : null;
    }

    /** What the peers claim to have here, without what one had before it moved to another bucket. */
    private static Set<String> claimedHere(Collection<Map<String, String>> peers, String bucketName) {
        List<Map<String, String>> claims = peers.stream().map(peer -> peer.get(CfnWrittenPolicy.CLAIMS_ATTR))
                .filter(Objects::nonNull).map(claim -> Map.of(CfnWrittenPolicy.CLAIMS_ATTR, claim)).toList();
        return CfnWrittenPolicy.claimed(claims, bucketKey(bucketName));
    }

    /** Gives the bucket {@code policy} again, or none where that is null. */
    private void putBackPolicy(String bucketName, String policy) {
        if (policy == null) {
            s3Service.deleteBucketPolicy(bucketName);
        } else {
            s3Service.putBucketPolicy(bucketName, policy);
        }
    }

    /**
     * The policy that another resource of the stack wrote to the bucket of a resource with the attributes {@code own}
     * after that resource did, null when the bucket holds no such policy.
     */
    private String policyWrittenSince(Map<String, String> own, String bucketName,
                                      Collection<Map<String, String>> peers) {
        String key = bucketKey(bucketName);
        Set<String> claimed = CfnWrittenPolicy.claimed(peers, key);
        String held = claimed.isEmpty() ? null : currentBucketPolicy(bucketName);
        return held != null && CfnWrittenPolicy.holdsClaimed(claimed, held)
                && !CfnWrittenPolicy.holdsClaimed(CfnWrittenPolicy.claimed(List.of(own), key), held) ? held : null;
    }

    /**
     * The policy of another resource of the stack that a create overwrites, null for a bucket without one.
     *
     * <p>Any other policy on the bucket fails the create: "A create handler MUST return FAILED with an AlreadyExists
     * error code if the resource already existed before the create request."
     * (https://docs.aws.amazon.com/cloudformation-cli/latest/userguide/resource-type-test-contract.html)
     */
    private String policyTakenOver(StackResource r, String bucketName, Collection<Map<String, String>> peers) {
        String held = currentBucketPolicy(bucketName);
        if (held == null || CfnWrittenPolicy.holdsClaimed(
                CfnWrittenPolicy.claimed(peers, bucketKey(bucketName)), held)) {
            return held;
        }
        String owed = policyOwedBack(r, bucketName);
        if (owed == null) {
            throw new AwsException("AlreadyExists",
                    "The bucket policy already exists on bucket " + bucketName + ".", 400);
        }
        return owed;
    }

    /**
     * The policy of another resource that an earlier rollback of {@code r} could not put back on {@code bucketName},
     * while the bucket still holds what that update wrote, otherwise null. An update that takes the bucket again
     * records it as the policy to put back, so a rollback of that update does not take it off the bucket.
     */
    private String policyOwedBack(StackResource r, String bucketName) {
        String owed = ReplacementCleanup.noted(r, bucketName, OWED_PUT_BACK_NOTE);
        if (owed == null) {
            return null;
        }
        JsonNode taken = MAPPER.readTree(owed);
        return isTakeoverOf(taken, bucketName)
                && holdsPolicyOfTheCreate(bucketName, CfnRollback.snapshotText(taken, "wrote"))
                ? CfnRollback.snapshotText(taken, "previous") : null;
    }

    /**
     * Puts back the policy another resource of the stack had written to the bucket, when this resource's create
     * overwrote it and is now rolled back, so the delete that follows does not take that resource's policy off. A
     * bucket that holds something other than what the create wrote is left to that delete, as is one that is gone.
     * A restore that fails stays recorded for the retry. True: the policy is back and there is nothing to delete.
     * False: the resource is deleted.
     */
    @Override
    public boolean undoTakeover(StackResource resource, String region) {
        return undoTakeover(resource, region, List.of());
    }

    /**
     * As above. A create on a bucket of no other resource has no record. Its policy is taken off here only where one
     * that a peer wrote over it is on the bucket, as the delete that follows leaves the policy of a peer.
     */
    @Override
    public boolean undoTakeover(StackResource resource, String region, Collection<StackResource> peers) {
        String bucketName = resource.getPhysicalId();
        if (resource.getAttributes().containsKey(POLICY_TAKEOVER_ATTR)) {
            return putBackPolicyOfAnotherResource(resource, bucketName, peers);
        }
        boolean writtenOver = CfnWrittenPolicy.claimed(List.of(resource.getAttributes()), bucketKey(bucketName))
                .stream().anyMatch(wrote -> isWrittenOver(bucketName, wrote, peers));
        if (writtenOver) {
            s3Service.requireBucketOwnedByRequestAccount(bucketName, "DeleteBucketPolicy");
            s3Service.deleteBucketPolicy(bucketName);
        }
        return writtenOver;
    }

    /**
     * The bucket gets the policy it had when the stack was last stable, if a peer has that, over the one of any
     * resource of the stack. One from outside the stack stays.
     */
    @Override
    public boolean putBackStableState(StackResource resource, String region, Collection<StackResource> peers) {
        String bucketName = resource.getPhysicalId();
        List<Map<String, String>> others = CfnWrittenPolicy.attributesOf(peers);
        String stable = stablePolicyOfPeer(resource.getAttributes(), bucketName, others);
        if (stable == null) {
            return false;
        }
        s3Service.requireBucketOwnedByRequestAccount(bucketName, "PutBucketPolicy");
        Set<String> claimed = CfnWrittenPolicy.claimed(others, bucketKey(bucketName));
        claimed.addAll(CfnWrittenPolicy.claimed(List.of(resource.getAttributes()), bucketKey(bucketName)));
        boolean ofTheStack = claimed.stream().anyMatch(wrote -> holdsPolicyOfTheCreate(bucketName, wrote));
        if (ofTheStack) {
            s3Service.putBucketPolicy(bucketName, stable);
        }
        return ofTheStack;
    }

    @Override
    public String takeoverRecord() {
        return POLICY_TAKEOVER_ATTR;
    }

    /**
     * As {@link #undoTakeover}, for the bucket {@code bucketName} that the write took over. That is not the bucket the
     * resource names once an update that moved the resource to it is rolled back. A record of another bucket is not
     * this one's, and is left alone. One that could not be put back says so, for {@link #failedUndoOf}.
     */
    private boolean putBackPolicyOfAnotherResource(StackResource resource, String bucketName,
                                                   Collection<StackResource> peers) {
        JsonNode taken = CfnRollback.updateSnapshot(resource, POLICY_TAKEOVER_ATTR);
        if (taken == null || !isTakeoverOf(taken, bucketName)) {
            return false;
        }
        boolean restore;
        try {
            restore = putBackTakenPolicy(taken, bucketName, peers);
        } catch (RuntimeException failure) {
            resource.getAttributes().put(POLICY_TAKEOVER_ATTR, ((ObjectNode) taken).put("failed", true).toString());
            throw failure;
        }
        resource.getAttributes().remove(POLICY_TAKEOVER_ATTR);
        return restore;
    }

    /**
     * As {@link #putBackPolicyOfAnotherResource}, for the put-back an earlier rollback of {@code resource} could not
     * make and left with {@code bucketName}. A failure propagates, so the bucket stays owed and is not cleared.
     */
    private boolean putBackOwedPolicy(StackResource resource, String bucketName, Collection<StackResource> peers) {
        String owed = ReplacementCleanup.noted(resource, bucketName, OWED_PUT_BACK_NOTE);
        if (owed == null) {
            return false;
        }
        JsonNode taken = MAPPER.readTree(owed);
        return isTakeoverOf(taken, bucketName) && putBackTakenPolicy(taken, bucketName, peers);
    }

    /** A record of another bucket is not this one's. */
    private static boolean isTakeoverOf(JsonNode taken, String bucketName) {
        String recorded = CfnRollback.snapshotText(taken, "bucket");
        return recorded == null || recorded.equals(bucketName);
    }

    /** Puts back what {@code taken} names, true when it did: not where that is undone or no peer has the policy. */
    private boolean putBackTakenPolicy(JsonNode taken, String bucketName, Collection<StackResource> peers) {
        String previous = CfnRollback.snapshotText(taken, "previous");
        s3Service.requireBucketOwnedByRequestAccount(bucketName,
                previous == null ? "DeleteBucketPolicy" : "PutBucketPolicy");
        boolean restore = isStillToUndo(bucketName, CfnRollback.snapshotText(taken, "wrote"), peers)
                && (previous == null || JsonNodes.asBoolean(taken.path("own"), false)
                || isPolicyOfPeer(bucketName, previous, peers));
        if (restore) {
            putBackPolicy(bucketName, previous);
        }
        return restore;
    }

    /**
     * Whether the bucket has the policy with the digest {@code wrote}, or one that a peer wrote over it whose own
     * rollback failed ({@link #failedUndoOf}).
     */
    private boolean isStillToUndo(String bucketName, String wrote, Collection<StackResource> peers) {
        return holdsPolicyOfTheCreate(bucketName, wrote) || isWrittenOver(bucketName, wrote, peers);
    }

    private boolean isWrittenOver(String bucketName, String wrote, Collection<StackResource> peers) {
        for (StackResource peer : peers) {
            JsonNode taken = failedUndoOf(peer);
            String previous = taken == null || !bucketName.equals(CfnRollback.snapshotText(taken, "bucket")) ? null
                    : CfnRollback.snapshotText(taken, "previous");
            if (previous != null && CfnWrittenPolicy.digest(previous).equals(wrote)
                    && isStillToUndo(bucketName, CfnRollback.snapshotText(taken, "wrote"),
                    peers.stream().filter(other -> other != peer).toList())) {
                return true;
            }
        }
        return false;
    }

    /**
     * What the write of a peer that could not be rolled back replaced, otherwise null. Any other peer has the record of
     * a write that stands, which nothing is to be put back over. The stack does not put every peer in a failed state
     * at once: a new resource that RollbackStack could not delete is tried again first.
     */
    private static JsonNode failedUndoOf(StackResource peer) {
        JsonNode taken = CfnRollback.updateSnapshot(peer, POLICY_TAKEOVER_ATTR);
        boolean failed = taken != null && (peer.getStatus() != null && peer.getStatus().endsWith("_FAILED")
                || JsonNodes.asBoolean(taken.path("failed"), false));
        return failed ? taken : null;
    }

    /**
     * Whether a peer has {@code policy} for the bucket, or has it again once its own rollback is through. A policy that
     * was put back to an earlier one while this resource's rollback failed is not to come back with the retry.
     */
    private static boolean isPolicyOfPeer(String bucketName, String policy, Collection<StackResource> peers) {
        List<Map<String, String>> claims = new ArrayList<>(CfnWrittenPolicy.attributesOf(peers));
        for (StackResource peer : peers) {
            JsonNode taken = failedUndoOf(peer);
            String before = taken == null ? null : CfnRollback.snapshotText(taken, "claims");
            if (before != null) {
                claims.add(Map.of(CfnWrittenPolicy.CLAIMS_ATTR, before));
            }
        }
        return CfnWrittenPolicy.holdsClaimed(CfnWrittenPolicy.claimed(claims, bucketKey(bucketName)), policy);
    }

    /** Whether the bucket still holds what {@code resource} says it wrote to it. */
    private boolean holdsOwnPolicy(StackResource resource, String bucketName) {
        return CfnWrittenPolicy.claimed(List.of(resource.getAttributes()), bucketKey(bucketName)).stream()
                .anyMatch(wrote -> holdsPolicyOfTheCreate(bucketName, wrote));
    }

    /** Whether the bucket still holds the policy with the digest {@code wrote}. A bucket that is gone holds none. */
    private boolean holdsPolicyOfTheCreate(String bucketName, String wrote) {
        try {
            String held = currentBucketPolicy(bucketName);
            return held != null && CfnWrittenPolicy.digest(held).equals(wrote);
        } catch (AwsException e) {
            if (!"NoSuchBucket".equals(e.getErrorCode())) {
                throw e;
            }
            return false;
        }
    }

    /** The key a bucket policy resource claims a bucket by. */
    private static String bucketKey(String bucketName) {
        return "bucket:" + bucketName;
    }

    /**
     * A bucket policy clears the bucket unless another policy resource of the stack has one for it, too. A stack
     * update that moves a bucket to a new policy resource writes the new one first, and the delete of the old must not
     * take it off ({@link CfnWrittenPolicy#clearUnlessShared}).
     */
    @Override
    public void delete(StackResource resource, String region) {
        delete(resource, region, List.of());
    }

    @Override
    public void delete(StackResource resource, String region, Collection<StackResource> peers) {
        if (BUCKET_POLICY.equals(resource.getResourceType())) {
            clearBucketPolicy(resource.getPhysicalId(), resource.getAttributes(), peers);
            return;
        }
        delete(resource.getResourceType(), resource.getPhysicalId(), region);
    }

    /** The policy the bucket holds, null when it has none. */
    private String currentBucketPolicy(String bucketName) {
        try {
            return s3Service.getBucketPolicy(bucketName);
        } catch (AwsException e) {
            if (!"NoSuchBucketPolicy".equals(e.getErrorCode())) {
                throw e;
            }
            return null;
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (BUCKET.equals(resourceType)) {
            // Deleting a non-empty bucket raises BucketNotEmpty, which propagates so the stack
            // reports DELETE_FAILED as AWS does; a bucket already gone is treated as deleted, so a
            // cleanup the update committed reaches an already-removed bucket without failing.
            CfnDeletes.safeDelete("S3 bucket", physicalId,
                    () -> s3Service.deleteBucket(physicalId), "NoSuchBucket");
            return;
        }
        if (BUCKET_POLICY.equals(resourceType)) {
            clearBucketPolicy(physicalId, List.of());
        }
    }

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        return ReplacementCleanup.cleanupPhysicalId(resource);
    }

    /**
     * Clears the policy the stack put on the bucket, unless one of the peers claims it. AWS removes
     * it on stack delete unless the resource carries {@code DeletionPolicy: Retain}, and leaving it
     * behind is how a dropped policy resource reported DELETE_COMPLETE while the bucket kept its policy.
     *
     * <p>A bucket that is already gone is tolerated: the bucket resource in the same stack may be
     * deleted first, and there is then nothing left to clear.
     */
    private void clearBucketPolicy(String bucketName, Collection<StackResource> peers) {
        clearBucketPolicy(bucketName, Map.of(), peers);
    }

    /** As above, but refused when a peer claims the bucket and it holds what the resource with {@code own} wrote. */
    private void clearBucketPolicy(String bucketName, Map<String, String> own, Collection<StackResource> peers) {
        if (!isSet(bucketName)) {
            return;
        }
        s3Service.requireBucketOwnedByRequestAccount(bucketName, "DeleteBucketPolicy");
        CfnWrittenPolicy.clearUnlessShared("S3 bucket policy", bucketName, bucketKey(bucketName), own,
                CfnWrittenPolicy.attributesOf(peers), () -> currentBucketPolicy(bucketName),
                () -> s3Service.deleteBucketPolicy(bucketName), "NoSuchBucket");
    }
}
