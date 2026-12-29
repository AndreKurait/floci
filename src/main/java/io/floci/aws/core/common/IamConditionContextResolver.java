package io.floci.aws.core.common;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.IamGlobalConditionKeys.EndpointValue;
import io.floci.aws.core.common.IamGlobalConditionKeys.ValueSource;
import io.floci.aws.services.acmpca.AcmPcaService;
import io.floci.aws.services.apigateway.ApiGatewayDocumentationIamConditions;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2JsonHandler;
import io.floci.aws.services.athena.AthenaBatchQueryService;
import io.floci.aws.services.athena.AthenaPreparedStatementService;
import io.floci.aws.services.batch.BatchSchedulingPolicyService;
import io.floci.aws.services.batch.BatchSchedulingPolicyTarget;
import io.floci.aws.services.cloudformation.CloudFormationDriftService;
import io.floci.aws.services.cloudformation.CloudFormationDriftSnapshot;
import io.floci.aws.services.cloudfront.CloudFrontFunctionTestRoute;
import io.floci.aws.services.cloudfront.CloudFrontFunctionTesting;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsAnomalyDetectorService;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsDeliveryService;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsResourceType;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.cloudwatch.logs.LogGroupTagTarget;
import io.floci.aws.services.cloudwatch.logs.LogTransformerTarget;
import io.floci.aws.services.dynamodb.DynamoDbConditionKeys;
import io.floci.aws.services.dynamodb.DynamoDbFacade;
import io.floci.aws.services.dynamodb.DynamoDbResourceType;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Scope;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.services.ec2.Ec2PlacementGroupService;
import io.floci.aws.services.ec2.Ec2ResourceType;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Ec2PlacementGroup;
import io.floci.aws.services.ec2.model.LaunchTemplate;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ecr.EcrService;
import io.floci.aws.services.eks.EksAccessEntryUpdateConditions;
import io.floci.aws.services.elbv2.ElbV2ConditionKeys;
import io.floci.aws.services.iam.IamActionRegistry;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ResourceArnBuilder;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.IamUser;
import io.floci.aws.services.kinesis.KinesisService;
import io.floci.aws.services.kms.KmsGrantConditions;
import io.floci.aws.services.kms.KmsResourceType;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.kms.model.KmsAlias;
import io.floci.aws.services.lambda.LambdaResourceType;
import io.floci.aws.services.lambda.LambdaRuntimeManagementService;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambdaweb.LambdaWebService;
import io.floci.aws.services.lambdaweb.model.WebFunctionEndpoint;
import io.floci.aws.services.memorydb.MemoryDbGroupService;
import io.floci.aws.services.memorydb.MemoryDbParameterGroupTarget;
import io.floci.aws.services.s3.S3ControlTagConditionKeys;
import io.floci.aws.services.s3.S3ObjectActions;
import io.floci.aws.services.s3.S3ObjectKeys;
import io.floci.aws.services.s3.S3ResourceArns;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.S3SignatureConditions;
import io.floci.aws.services.ssm.SsmResourceType;
import io.floci.aws.services.ssm.SsmService;
import io.floci.aws.services.stepfunctions.StepFunctionsResourceType;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.apache.james.mime4j.dom.address.Mailbox;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * Builds the IAM request context: the condition keys a policy's Condition block can match,
 * for the request currently being enforced.
 *
 * <p>Two keys are generic across services and populated the same way wherever they apply:
 * <ul>
 *   <li>{@code aws:RequestTag/<key>}, a tag the caller asks to attach, read from the request
 *       before the operation is applied: the tag-on-create table's ({@link TagOnCreate}), which the
 *       filter adds to each context here, S3 Control's generated keys and S3's {@code PutBucketTagging}.</li>
 *   <li>{@code aws:ResourceTag/<key>}, a tag already on the target resource, read from current
 *       state. {@link #resolve} carries the first target's tags and
 *       {@link #resolveRemainingTargets} one context per further target, so the filter can
 *       require the policy to hold for every resource the request names, as AWS does.</li>
 * </ul>
 */
@ApplicationScoped
public class IamConditionContextResolver {

    /**
     * The OpenID Connect provider a role is assumed through: "present in the role-session of a role that was assumed
     * using OpenID Connect (OIDC) provider, and in the role-trust policy when an OIDC provider is used to call
     * AssumeRoleWithWebIdentity"
     * (https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_policies_condition-keys.html).
     */
    public static final String FEDERATED_PROVIDER_KEY = "aws:FederatedProvider";
    /**
     * Who issued the identity a role is assumed with, which the same page has "present when AWS STS evaluates the role
     * trust policy" for a SAML assertion or an OIDC token: the token's {@code iss} without {@code https://}, or "the
     * lowercase hexadecimal SHA-384 hash of the DER-encoded public key" the assertion was verified with. A session
     * carries it with trusted identity propagation alone.
     */
    public static final String ORIGIN_ISSUER_KEY = "aws:OriginIdentity/Issuer";
    private static final Logger LOG = Logger.getLogger(IamConditionContextResolver.class);
    /** Reads the JSON document a request member holds as a string (an EventBridge rule's event pattern). */
    private static final ObjectMapper DOCUMENT_MAPPER = JacksonConfig.jsonMapper();
    /** The service taking API Gateway v2's calls by their {@code X-Amz-Target}, named as its botocore model is. */
    private static final String API_GATEWAY_V2 = "apigatewayv2";
    private static final BiFunction<String, String, JsonNode> JSON_DOCUMENTS = (member, text) -> jsonDocument(text);
    /** A member's place in a format of members the request condition key table gives ({@code {VPC.VPCId}}). */
    private static final Pattern MEMBER_PLACE = Pattern.compile("\\{([^}]+)}");
    /** The variable in a key's name, which each value the table reads for it fills: {@code ${EncryptionContextKey}}. */
    private static final Pattern KEY_VARIABLE = Pattern.compile("\\$\\{[^}]+}");
    /**
     * A step of a member path into the elements of a list whose field holds a path at or under the one given
     * ({@code patchOperations[path=/policy]}), with {@code /*} after the path of a list
     * ({@code patchOperations[path=/endpointConfiguration/types/*]}).
     */
    private static final Pattern MATCHING_STEP =
            Pattern.compile("([A-Za-z][A-Za-z0-9]*)\\[([A-Za-z][A-Za-z0-9]*)=(/[^]*]*?)(/\\*)?]");
    /** The member of a patch operation holding the value it gives what its path names. */
    private static final String PATCH_VALUE = "value";
    /** The member of a patch operation saying what it does to what its path names, and the one that takes it away. */
    private static final String PATCH_OP = "op";
    private static final String PATCH_REMOVE = "remove";
    /** A step of a member of the table whose entry or element fills a key's variable ({@code *()}, {@code *(name)}). */
    static final String FILLING_STEP = "*(";

    /**
     * The last step of a member path of the request condition key table that holds how many structures a list has
     * ({@code NodeGroupConfiguration.NodeGroupConfiguration.count()}, the node groups a CreateReplicationGroup
     * configures).
     */
    private static final String COUNT_STEP = "count()";

    /**
     * The last step of a path that holds how many different values a list has
     * ({@code PreferredAvailabilityZones.PreferredAvailabilityZone.distinct()}, the zones a CreateCacheCluster spreads
     * its nodes over).
     */
    private static final String DISTINCT_STEP = "distinct()";

    /**
     * The last step of a member path of a JSON body that holds whether the request gives what is there, {@code true}
     * or nothing ({@code buildspecOverride.given()}): a structure or a list even without anything in it, and a value
     * that is not blank.
     */
    private static final String GIVEN_STEP = "given()";
    /** A step into each entry of a list that names the key by a member of the entry. */
    private static final Pattern NAMED_STEP = Pattern.compile("\\*\\([^)]*\\)");
    private static final String GIVEN = Boolean.TRUE.toString();

    /** A step of a member path to the one element of a list at a place in it ({@code tagList.at(0)}, the first tag). */
    private static final Pattern ELEMENT_STEP = Pattern.compile("at\\((\\d+)\\)");

    /** What a boolean key holds where the request leaves open which of the two it is: IAM reads it as each. */
    private static final List<String> EITHER = List.of("true", "false");

    /** The keys of a KMS request's encryption context: each pair's value under its key, and the keys. */
    private static final String ENCRYPTION_CONTEXT_PREFIX = "kms:EncryptionContext:";
    private static final String ENCRYPTION_CONTEXT_KEYS = "kms:EncryptionContextKeys";
    /** Reads no key holding a variable: a Query form, an XML body or a URL's parameters carry none. */
    private static final Function<String, Map<String, List<String>>> NOTHING_FILLED = member -> Map.of();
    /**
     * Names no resource a key holding an ARN is the ARN of: the requests read from a Query form or a URL's parameters
     * alone (STS's trust forms, EC2 Instance Connect's tunnels, Session Manager's channels) are of no action the table
     * gives such a resource ({@link RequestConditionKeys#arnResource}).
     */
    private static final Function<RequestResourceMembers.Resource, List<String>> NAMING_NOTHING =
            resource -> List.of();
    /**
     * Gives no ARN for a value naming a resource otherwise, for the same requests as {@link #NAMING_NOTHING}: finds no
     * resource of another service, and keeps an ID as it is.
     */
    private static final ValueArns FINDING_NOTHING = new ValueArns((resource, value) -> Optional.empty(),
            (resource, id) -> null);

    /** Set by {@code ResourceArnBuilder.readJsonBody}, which runs earlier in the same filter pass. */
    static final String BUFFERED_JSON_BODY = "floci.bufferedJsonBody";
    private static final String BUFFERED_FORM_BODY = "floci.bufferedFormBody";
    /** Members IAM reads as the request's own that the request names another way, see {@link #deriveSecurityGroupTarget}. */
    private static final String DERIVED_FORM_MEMBERS = "floci.derivedFormMembers";
    /**
     * The operations that accept a security group named by {@code GroupName} alone, in the default VPC ("[Default VPC]
     * The name of the security group" in the EC2 API Reference), RevokeSecurityGroupIngress among them.
     */
    private static final Set<String> SECURITY_GROUP_BY_NAME_OPERATIONS = Set.of("ec2:AuthorizeSecurityGroupIngress",
            "ec2:RevokeSecurityGroupIngress", "ec2:DeleteSecurityGroup",
            "ec2:UpdateSecurityGroupRuleDescriptionsIngress", "ec2:UpdateSecurityGroupRuleDescriptionsEgress");
    /** Set on a request that carries none of its operation's members, see {@link #readNoMembers}. */
    private static final String NO_MEMBERS = "floci.noRequestMembers";
    /** Set on a request whose body is no JSON or CBOR document, see {@link #readNoJsonBody}. */
    private static final String NO_JSON_BODY = "floci.noJsonBody";
    /** Prefixes the action whose numbered EC2 targets {@link #heldTargets} looked up for the request. */
    private static final String HELD_TARGETS = "floci.heldTargets.";
    private static final String ENTRY_CONDITIONS = "floci.entryConditions.";
    /** What an import and a reimport of an API are authorized as, beside what its resource policy or its tags need. */
    private static final Set<String> IMPORT_ACTIONS = Set.of("apigateway:POST", "apigateway:PUT");
    private static final String INHERITANCE = "floci.inheritance.";
    private static final String ROUTED = "floci.routed.";
    /**
     * The entry of a request context that names the Region its action is invoked in, where that is another than the one
     * the request is sent to ({@link #invokedIn}). It is no condition key: it has no colon, so no key a request carries
     * can be it.
     */
    private static final String INVOKED_IN = "floci-invoked-in";
    /**
     * The entry of a request context that names the keys of whose something is ({@link
     * RequestConditionKeys#callerUserKeys}) of a request for what the caller's own session owns alone. It is no
     * condition key, as {@link #INVOKED_IN} is none.
     */
    private static final String OWN_SESSION = "floci-own-session";
    /** The entry that names those of a request that names the thing itself, whether or not it has an owner. */
    private static final String NAMED_OWNER = "floci-named-owner";
    private static final String REQUEST_TAG_PREFIX = IamGlobalConditionKeys.tagKeyPrefix(ValueSource.REQUEST_TAG);
    private static final String RESOURCE_TAG_PREFIX = IamGlobalConditionKeys.tagKeyPrefix(ValueSource.RESOURCE_TAG);
    /*
     * The Object Lock keys of an object's creation (its headers) and of a change of its retention or legal hold (its
     * body). Upstream (its change 12253) reads none of them, as no AWS source names the member each holds. This
     * differs from it on purpose and has to survive a merge: without them a Deny on a mode or a retention period no
     * longer holds.
     */
    public static final String OBJECT_LOCK_MODE = "s3:object-lock-mode";
    public static final String OBJECT_LOCK_RETAIN_UNTIL_DATE = "s3:object-lock-retain-until-date";
    public static final String OBJECT_LOCK_REMAINING_RETENTION_DAYS = "s3:object-lock-remaining-retention-days";
    public static final String OBJECT_LOCK_LEGAL_HOLD = "s3:object-lock-legal-hold";

    @Inject
    Instance<AcmPcaService> privateAuthorities;

    @Inject
    Instance<ApiGatewayDocumentationIamConditions> documentationConditions;

    /** What the definition of an import says, read by each service that imports one. */
    @Inject
    Instance<ImportConditions> importConditions;

    @Inject
    Instance<CloudFormationDriftService> driftService;

    /** Resolved lazily: a Resource Groups Tagging API write is checked with the tags its store keeps too. */
    @Inject
    Instance<TaggingStoreTags> taggingStore;

    /** Resolved lazily: KMS's own condition keys need the aliases of the key a request names. */
    @Inject
    Instance<KmsService> kmsService;

    private final Instance<DynamoDbFacade> dynamoDbFacade;
    private final Instance<Ec2Service> ec2Service;
    /** Lazy to keep the existing IAM construction graph independent of EC2 storage creation. */
    @Inject
    Instance<Ec2PlacementGroupService> placementGroupService;
    private final Instance<EcrService> ecrService;
    private final Instance<S3Service> s3Service;
    private final Instance<IamService> iamService;
    private final Instance<LambdaWebService> lambdaWebService;
    private final Instance<RequestConditionSpelling> requestConditionSpellings;
    private final StoredResourceArnsByNamespace storedResourceArns;
    private final RequestContext requestContext;
    private final RegionResolver regionResolver;
    private final Instance<LambdaService> lambdaService;
    private final Instance<KinesisService> kinesisService;
    private final Instance<LambdaRuntimeManagementService> runtimeManagement;
    private final Instance<SsmService> ssmService;
    private final Instance<ElbV2ConditionKeys> elbV2ConditionKeys;
    private final Instance<AthenaPreparedStatementService> athenaPreparedStatements;
    private final EmulatorConfig config;
    private final CurrentVertxRequest currentVertxRequest;
    private final Clock clock;
    private final Instance<AthenaBatchQueryService> athenaBatchQueryService;
    private final Instance<EksAccessEntryUpdateConditions> eksAccessEntryUpdates;
    private final Instance<CloudFrontFunctionTesting> cloudFrontFunctionTesting;
    private final ResolvedServiceCatalog serviceCatalog;
    private final Instance<BatchSchedulingPolicyService> batchSchedulingPolicies;

    private final Instance<MemoryDbGroupService> memoryDbGroups;

    private final Instance<CloudWatchLogsService> logsService;

    @Inject
    public IamConditionContextResolver(Instance<DynamoDbFacade> dynamoDbFacade,
            Instance<Ec2Service> ec2Service,
            Instance<S3Service> s3Service,
            Instance<CloudWatchLogsService> logsService,
            Instance<IamService> iamService,
            Instance<LambdaWebService> lambdaWebService,
            RequestContext requestContext,
            EmulatorConfig config,
            CurrentVertxRequest currentVertxRequest,
            ResolvedServiceCatalog serviceCatalog,
            Instance<SsmService> ssmService,
            Instance<ElbV2ConditionKeys> elbV2ConditionKeys,
            Instance<LambdaService> lambdaService,
            Instance<AthenaPreparedStatementService> athenaPreparedStatements,
            Instance<KinesisService> kinesisService,
            Instance<AthenaBatchQueryService> athenaBatchQueryService,
            Instance<EksAccessEntryUpdateConditions> eksAccessEntryUpdates,
            Instance<LambdaRuntimeManagementService> runtimeManagement,
            Instance<EcrService> ecrService,
            Instance<CloudFrontFunctionTesting> cloudFrontFunctionTesting,
            Instance<MemoryDbGroupService> memoryDbGroups,
            Instance<BatchSchedulingPolicyService> batchSchedulingPolicies,
            Instance<RequestConditionSpelling> requestConditionSpellings,
            Instance<StoredResourceArns> storedResourceArns,
            RegionResolver regionResolver) {
        this(dynamoDbFacade, ec2Service, s3Service, logsService, iamService, lambdaWebService, requestContext,
                config, currentVertxRequest, serviceCatalog, ssmService, elbV2ConditionKeys,
                lambdaService, athenaPreparedStatements, kinesisService, athenaBatchQueryService,
                eksAccessEntryUpdates, runtimeManagement, ecrService, cloudFrontFunctionTesting,
                memoryDbGroups, batchSchedulingPolicies, requestConditionSpellings, storedResourceArns,
                regionResolver, Clock.systemUTC());
    }

    public IamConditionContextResolver(Instance<DynamoDbFacade> dynamoDbFacade,
            Instance<Ec2Service> ec2Service,
            Instance<S3Service> s3Service,
            Instance<IamService> iamService,
            Instance<LambdaWebService> lambdaWebService,
            Instance<RequestConditionSpelling> requestConditionSpellings,
            Instance<StoredResourceArns> storedResourceArns,
            RequestContext requestContext,
            RegionResolver regionResolver,
            EmulatorConfig config,
            CurrentVertxRequest currentVertxRequest,
            ResolvedServiceCatalog serviceCatalog) {
        this(dynamoDbFacade, ec2Service, s3Service, null, iamService, lambdaWebService, requestContext, config,
                currentVertxRequest, serviceCatalog, null, null, null, null, null, null, null, null, null,
                null, null, null, requestConditionSpellings, storedResourceArns, regionResolver,
                Clock.systemUTC());
    }

    IamConditionContextResolver(Instance<DynamoDbFacade> dynamoDbFacade,
            Instance<Ec2Service> ec2Service,
            Instance<S3Service> s3Service,
            Instance<IamService> iamService,
            Instance<LambdaWebService> lambdaWebService,
            Instance<RequestConditionSpelling> requestConditionSpellings,
            Instance<StoredResourceArns> storedResourceArns,
            RequestContext requestContext,
            RegionResolver regionResolver,
            EmulatorConfig config,
            CurrentVertxRequest currentVertxRequest,
            ResolvedServiceCatalog serviceCatalog,
            Clock clock) {
        this(dynamoDbFacade, ec2Service, s3Service, null, iamService, lambdaWebService, requestContext, config,
                currentVertxRequest, serviceCatalog, null, null, null, null, null, null, null, null, null,
                null, null, null, requestConditionSpellings, storedResourceArns, regionResolver, clock);
    }

    public IamConditionContextResolver(Instance<DynamoDbFacade> dynamoDbFacade,
            Instance<Ec2Service> ec2Service,
            Instance<S3Service> s3Service,
            Instance<CloudWatchLogsService> logsService,
            Instance<IamService> iamService,
            Instance<LambdaWebService> lambdaWebService,
            RequestContext requestContext,
            EmulatorConfig config,
            CurrentVertxRequest currentVertxRequest,
            ResolvedServiceCatalog serviceCatalog,
            Instance<SsmService> ssmService,
            Instance<ElbV2ConditionKeys> elbV2ConditionKeys,
            Instance<LambdaService> lambdaService,
            Instance<AthenaPreparedStatementService> athenaPreparedStatements,
            Instance<KinesisService> kinesisService,
            Instance<AthenaBatchQueryService> athenaBatchQueryService,
            Instance<EksAccessEntryUpdateConditions> eksAccessEntryUpdates,
            Instance<LambdaRuntimeManagementService> runtimeManagement,
            Instance<EcrService> ecrService,
            Instance<CloudFrontFunctionTesting> cloudFrontFunctionTesting,
            Instance<MemoryDbGroupService> memoryDbGroups,
            Instance<BatchSchedulingPolicyService> batchSchedulingPolicies) {
        this(dynamoDbFacade, ec2Service, s3Service, logsService, iamService, lambdaWebService, requestContext,
                config, currentVertxRequest, serviceCatalog, ssmService, elbV2ConditionKeys,
                lambdaService, athenaPreparedStatements, kinesisService, athenaBatchQueryService,
                eksAccessEntryUpdates, runtimeManagement, ecrService, cloudFrontFunctionTesting,
                memoryDbGroups, batchSchedulingPolicies, null, null, null, Clock.systemUTC());
    }

    public IamConditionContextResolver(Instance<DynamoDbFacade> dynamoDbFacade,
            Instance<Ec2Service> ec2Service,
            Instance<S3Service> s3Service,
            Instance<CloudWatchLogsService> logsService,
            Instance<IamService> iamService,
            Instance<LambdaWebService> lambdaWebService,
            RequestContext requestContext,
            EmulatorConfig config,
            CurrentVertxRequest currentVertxRequest,
            ResolvedServiceCatalog serviceCatalog,
            Instance<SsmService> ssmService,
            Instance<ElbV2ConditionKeys> elbV2ConditionKeys) {
        this(dynamoDbFacade, ec2Service, s3Service, logsService, iamService, lambdaWebService, requestContext,
                config, currentVertxRequest, serviceCatalog, ssmService, elbV2ConditionKeys, null, null,
                null, null, null, null, null, null, null, null, null, null, null, Clock.systemUTC());
    }

    public IamConditionContextResolver(Instance<DynamoDbFacade> dynamoDbFacade,
            Instance<Ec2Service> ec2Service,
            Instance<S3Service> s3Service,
            Instance<CloudWatchLogsService> logsService,
            Instance<IamService> iamService,
            Instance<LambdaWebService> lambdaWebService,
            RequestContext requestContext,
            EmulatorConfig config,
            CurrentVertxRequest currentVertxRequest,
            ResolvedServiceCatalog serviceCatalog) {
        this(dynamoDbFacade, ec2Service, s3Service, logsService, iamService, lambdaWebService, requestContext,
                config, currentVertxRequest, serviceCatalog, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, Clock.systemUTC());
    }

    IamConditionContextResolver(Instance<DynamoDbFacade> dynamoDbFacade,
            Instance<Ec2Service> ec2Service,
            Instance<S3Service> s3Service,
            Instance<CloudWatchLogsService> logsService,
            Instance<IamService> iamService,
            Instance<LambdaWebService> lambdaWebService,
            RequestContext requestContext,
            EmulatorConfig config,
            CurrentVertxRequest currentVertxRequest,
            ResolvedServiceCatalog serviceCatalog,
            Clock clock) {
        this(dynamoDbFacade, ec2Service, s3Service, logsService, iamService, lambdaWebService, requestContext,
                config, currentVertxRequest, serviceCatalog, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, clock);
    }

    private IamConditionContextResolver(Instance<DynamoDbFacade> dynamoDbFacade,
            Instance<Ec2Service> ec2Service,
            Instance<S3Service> s3Service,
            Instance<CloudWatchLogsService> logsService,
            Instance<IamService> iamService,
            Instance<LambdaWebService> lambdaWebService,
            RequestContext requestContext,
            EmulatorConfig config,
            CurrentVertxRequest currentVertxRequest,
            ResolvedServiceCatalog serviceCatalog,
            Clock clock,
            Instance<SsmService> ssmService,
            Instance<ElbV2ConditionKeys> elbV2ConditionKeys,
            Instance<LambdaService> lambdaService,
            Instance<AthenaPreparedStatementService> athenaPreparedStatements,
            Instance<KinesisService> kinesisService,
            Instance<AthenaBatchQueryService> athenaBatchQueryService,
            Instance<EksAccessEntryUpdateConditions> eksAccessEntryUpdates,
            Instance<LambdaRuntimeManagementService> runtimeManagement,
            Instance<EcrService> ecrService,
            Instance<CloudFrontFunctionTesting> cloudFrontFunctionTesting,
            Instance<MemoryDbGroupService> memoryDbGroups,
            Instance<BatchSchedulingPolicyService> batchSchedulingPolicies) {
        this(dynamoDbFacade, ec2Service, s3Service, logsService, iamService, lambdaWebService, requestContext,
                config, currentVertxRequest, serviceCatalog, ssmService, elbV2ConditionKeys,
                lambdaService, athenaPreparedStatements, kinesisService, athenaBatchQueryService,
                eksAccessEntryUpdates, runtimeManagement, ecrService, cloudFrontFunctionTesting,
                memoryDbGroups, batchSchedulingPolicies, null, null, null, clock);
    }

    private IamConditionContextResolver(Instance<DynamoDbFacade> dynamoDbFacade,
            Instance<Ec2Service> ec2Service,
            Instance<S3Service> s3Service,
            Instance<CloudWatchLogsService> logsService,
            Instance<IamService> iamService,
            Instance<LambdaWebService> lambdaWebService,
            RequestContext requestContext,
            EmulatorConfig config,
            CurrentVertxRequest currentVertxRequest,
            ResolvedServiceCatalog serviceCatalog,
            Instance<SsmService> ssmService,
            Instance<ElbV2ConditionKeys> elbV2ConditionKeys,
            Instance<LambdaService> lambdaService,
            Instance<AthenaPreparedStatementService> athenaPreparedStatements,
            Instance<KinesisService> kinesisService,
            Instance<AthenaBatchQueryService> athenaBatchQueryService,
            Instance<EksAccessEntryUpdateConditions> eksAccessEntryUpdates,
            Instance<LambdaRuntimeManagementService> runtimeManagement,
            Instance<EcrService> ecrService,
            Instance<CloudFrontFunctionTesting> cloudFrontFunctionTesting,
            Instance<MemoryDbGroupService> memoryDbGroups,
            Instance<BatchSchedulingPolicyService> batchSchedulingPolicies,
            Instance<RequestConditionSpelling> requestConditionSpellings,
            Instance<StoredResourceArns> storedResourceArns,
            RegionResolver regionResolver,
            Clock clock) {
        this.dynamoDbFacade = dynamoDbFacade;
        this.ec2Service = ec2Service;
        this.s3Service = s3Service;
        this.logsService = logsService;
        this.iamService = iamService;
        this.lambdaWebService = lambdaWebService;
        this.requestContext = requestContext;
        this.config = config;
        this.currentVertxRequest = currentVertxRequest;
        this.serviceCatalog = serviceCatalog;
        this.ssmService = ssmService;
        this.elbV2ConditionKeys = elbV2ConditionKeys;
        this.lambdaService = lambdaService;
        this.athenaPreparedStatements = athenaPreparedStatements;
        this.kinesisService = kinesisService;
        this.athenaBatchQueryService = athenaBatchQueryService;
        this.eksAccessEntryUpdates = eksAccessEntryUpdates;
        this.runtimeManagement = runtimeManagement;
        this.ecrService = ecrService;
        this.cloudFrontFunctionTesting = cloudFrontFunctionTesting;
        this.memoryDbGroups = memoryDbGroups;
        this.batchSchedulingPolicies = batchSchedulingPolicies;
        this.requestConditionSpellings = requestConditionSpellings;
        this.storedResourceArns = new StoredResourceArnsByNamespace(storedResourceArns);
        this.regionResolver = regionResolver != null ? regionResolver
                : new RegionResolver(config.defaultRegion(), config.defaultAccountId(),
                        config.partitions() == null ? AwsRegions.partitionFor(config.defaultRegion())
                                : RegionResolver.effectivePartition(config.defaultRegion(), config.partitions().id()));
        this.clock = clock;
    }

    private Map<String, List<String>> athenaPreparedStatementConditions(String action, ContainerRequestContext ctx) {
        if (!AthenaPreparedStatementService.supportsAction(action)
                || athenaPreparedStatements == null || !athenaPreparedStatements.isResolvable()) {
            return null;
        }
        JsonNode body = bufferedJsonBody(ctx);
        if (body == null || !body.path("WorkGroup").isString()) {
            return null;
        }
        String region = requestContext.getRegion() == null ? config.defaultRegion() : requestContext.getRegion();
        try {
            return athenaPreparedStatements.get().resourceTagConditions(region, body.path("WorkGroup").stringValue());
        } catch (AwsException expected) {
            // The handler validates the same selector; an absent workgroup has no resource tags.
            return null;
        }
    }

    private Map<String, List<String>> kinesisConditionContext(String action, ContainerRequestContext ctx) {
        if (kinesisService == null || !kinesisService.isResolvable() || !Set.of("kinesis:GetResourcePolicy",
                "kinesis:PutResourcePolicy", "kinesis:DeleteResourcePolicy").contains(action)) {
            return null;
        }
        JsonNode body = bufferedJsonBody(ctx);
        if (body == null || !body.path("ResourceARN").isString()) {
            return null;
        }
        String region = requestContext.getRegion() == null ? config.defaultRegion() : requestContext.getRegion();
        Map<String, List<String>> context = new LinkedHashMap<>();
        try {
            StoredResourceArns.withEmptyValues(
                    kinesisService.get().tagsInArnAccount(body.path("ResourceARN").stringValue(), region))
                    .forEach((key, value) -> context.put(RESOURCE_TAG_PREFIX + key, List.of(value)));
        } catch (AwsException expected) {
            // A resource missing in the account its ARN names provides no tags; the handler returns its resource
            // error if authorized. A stream of another account is read there, so a Deny on its tags holds.
        }
        return context;
    }

    private Map<String, List<String>> cloudFrontTestConditionContext(String action, ContainerRequestContext ctx) {
        if (!"cloudfront:TestFunction".equals(action) || cloudFrontFunctionTesting == null
                || !cloudFrontFunctionTesting.isResolvable()) {
            return null;
        }
        Map<String, List<String>> conditions = new LinkedHashMap<>();
        cloudFrontFunctionTesting.get().currentTags(CloudFrontFunctionTestRoute.name(ctx))
                .forEach((key, value) -> conditions.put(RESOURCE_TAG_PREFIX + key, List.of(value)));
        return conditions.isEmpty() ? null : conditions;
    }

    /**
     * The condition keys the tags of the resource {@code resource} names give: each resource-tag key the
     * request-resources table gives the ARN's type ({@code aws:ResourceTag/<key>},
     * {@code secretsmanager:ResourceTag/<key>}) for each tag the service of the ARN's namespace holds on it
     * ({@link StoredResourceArns#storedTags}), whatever the namespace; null when the table gives the type no such keys or
     * the service holds no tags there. Tag keys differing only in case are one condition key, as IAM's keys are,
     * holding every value, so a set operator sees each. Read for each ARN on its own, never borrowed from another
     * target in the same request; {@link #withResourceTags} puts them in that ARN's context. A resource the table
     * gives a tag parent ({@code tagParents}) has its parent's tags too, under its own (an API Gateway method has its
     * REST API's), and a key the table names after a type the resource lies in has that resource's tags
     * ({@link #containerTagKeys}).
     */
    public Map<String, List<String>> resourceTags(String resource) {
        return resourceTags(null, resource);
    }

    /**
     * The condition keys {@link #resourceTags(String)} gives the resource {@code resource} names, as a request for
     * {@code action} reads them: without the keys the generated IAM condition-key table does not read for the action
     * (it reads no resource tag for {@code iam:PassRole}). Null when none is left. The tags of another service's
     * resource are read under the keys the action's own service gives its type: an instance's under
     * {@code ssm:resourceTag/} for {@code ssm:SendCommand}, under {@code ec2:ResourceTag/} for EC2's own actions.
     */
    public Map<String, List<String>> resourceTags(String action, String resource) {
        if (!AwsArnUtils.isArn(resource)) {
            return null;
        }
        List<StoredResourceArns> stored = storedResourceArns(AwsArnUtils.parse(resource).service());
        return resourceTags(action, resource, storedTags(resource, stored), stored);
    }

    /** As {@link #resourceTags(String, String)}, with {@code own} for the tags of the resource itself. */
    private Map<String, List<String>> resourceTags(String action, String resource, Map<String, String> own,
                                                   List<StoredResourceArns> stored) {
        Map<String, String> tags = withInheritedTags(resource, own, inherited -> storedTags(inherited, stored));
        List<String> prefixes = resourceTagPrefixes(action, resource);
        Map<String, List<String>> conditions = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        tags.forEach((key, value) -> prefixes.forEach(prefix ->
                conditions.computeIfAbsent(prefix + key, ignored -> new ArrayList<>()).add(value)));
        Map<String, List<String>> containerConditions = containerTagKeys(resource,
                container -> storedTags(container, stored));
        if (containerConditions != null) {
            conditions.putAll(containerConditions);
        }
        if (conditions.isEmpty()) {
            return null;
        }
        Set<String> unread = IamConditionKeys.unreadTagPrefixes(action);
        if (unread.isEmpty()) {
            return conditions;
        }
        Map<String, List<String>> read = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        conditions.forEach((key, values) -> {
            if (unread.stream().noneMatch(prefix -> key.regionMatches(true, 0, prefix, 0, prefix.length()))) {
                read.put(key, values);
            }
        });
        return read.isEmpty() ? null : read;
    }

    /**
     * {@link #resourceTags(String)} with the tags {@code tagsOf} gives each resource, for a service deciding its own
     * resource's policy with the tags it holds, as S3 decides an access point's.
     */
    public static Map<String, List<String>> resourceTags(String resource,
                                                         Function<String, Map<String, String>> tagsOf) {
        return withResourceTags(resourceTagKeys(resource, withInheritedTags(resource, tagsOf.apply(resource), tagsOf)),
                containerTagKeys(resource, tagsOf));
    }

    /**
     * The condition keys each resource-tag key the request-resources table names after another type gives the
     * resource {@code resource} names ({@code containerTagKeys}): the tags {@code tagsOf} gives the resource of that
     * type it lies in, under the key, as an S3 Tables table's {@code s3tables:TableBucketTag/<key>} holds its table
     * bucket's tags while its {@code aws:ResourceTag/<key>} holds its own. Null when there are none.
     */
    public static Map<String, List<String>> containerTagKeys(String resource,
                                                             Function<String, Map<String, String>> tagsOf) {
        Map<String, List<String>> conditions = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        RequestResourceMembers.table().containerTagKeys(resource).forEach((prefix, container) ->
                tagsOf.apply(container).forEach((key, value) ->
                        conditions.computeIfAbsent(prefix + key, ignored -> new ArrayList<>()).add(value)));
        return conditions.isEmpty() ? null : conditions;
    }

    private Map<String, String> storedTags(String resource, List<StoredResourceArns> readers) {
        return inArnScope(resource, () -> {
            Map<String, String> tags = new LinkedHashMap<>();
            for (StoredResourceArns reader : readers) {
                tags.putAll(StoredResourceArns.withEmptyValues(reader.storedTags(resource)));
            }
            return tags;
        });
    }

    /**
     * Runs {@code read}, a read of what a service holds for {@code resource}, as the account and in the Region the ARN
     * names, as {@link StoredResourceArns} promises its readers: a request of one account on a resource of another (a
     * resource policy lets it in) is decided on the resource's own tags and record, not on those of a resource of the
     * same name in the caller's account, which a reader that follows the request's scope would otherwise read. A
     * resource of the request's own account and Region is read as the request stands, and an ARN with no account or no
     * Region (a bucket, a global resource) leaves that part of the scope alone.
     */
    private <T> T inArnScope(String resource, Supplier<T> read) {
        if (!AwsArnUtils.isArn(resource)) {
            return read.get();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(resource);
        String account = parsed.accountId().isBlank() || parsed.accountId().equals(regionResolver.getAccountId())
                ? null : parsed.accountId();
        String region = parsed.region().isBlank() || parsed.region().equals(regionResolver.getRegion())
                ? null : parsed.region();
        return account == null && region == null ? read.get() : RequestScopes.callAs(account, region, read);
    }

    /** The resource's own tags override those inherited from its generated tag parent. */
    private static Map<String, String> withInheritedTags(String resource, Map<String, String> own,
                                                         Function<String, Map<String, String>> tagsOf) {
        Optional<String> parent = RequestResourceMembers.table().tagParent(resource);
        if (parent.isEmpty()) {
            return own;
        }
        Map<String, String> tags = new LinkedHashMap<>(tagsOf.apply(parent.get()));
        tags.putAll(own);
        return tags;
    }

    /**
     * The condition keys {@code tags}, the tags of the resource {@code resource} names, give it: each resource-tag key
     * the request-resources table gives the ARN's type for each tag, as {@link #resourceTags} gives them for the tags a
     * service holds, for a caller that holds the resource itself (the role a trust policy belongs to). Null when the
     * table gives the type no such keys or there are no tags.
     */
    public static Map<String, List<String>> resourceTagKeys(String resource, Map<String, String> tags) {
        if (!AwsArnUtils.isArn(resource) || tags == null || tags.isEmpty()) {
            return null;
        }
        String namespace = AwsArnUtils.parse(resource).service();
        Map<String, List<String>> types = RequestResourceMembers.table().resourceTagKeys()
                .getOrDefault(namespace, Map.of());
        List<String> prefixes = types.isEmpty() ? List.of() : resourceTagPrefixes(namespace, resource, types);
        if (prefixes.isEmpty()) {
            return null;
        }
        Map<String, List<String>> conditions = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        tags.forEach((key, value) -> prefixes.forEach(prefix ->
                conditions.computeIfAbsent(prefix + key, ignored -> new ArrayList<>()).add(value)));
        return conditions;
    }

    /**
     * The condition keys the tables read from the record of the resource {@code resource} names for
     * {@code action}: what the service holding that resource keeps in the member a table asks for, by key, the IAM
     * condition key table's for the action ({@link StoredResourceArns#recorded}) and the request-resource table's for
     * the resource's type, each value of a list ({@link StoredResourceArns#recordedValues}), and the request condition
     * key table's keys holding the time since a date of the record, of the resource's namespace
     * ({@link ElapsedConditionKeys}), those holding the ARN of what the resource is associated with
     * ({@link RequestConditionKeys#associatedKeys}: the function of an event source mapping) or what it has where the
     * request sets none or before the call ({@link RequestConditionKeys#recordKeys}: a function URL's auth type, the
     * endpoint types of the REST API an update is on), and each key the request-resource table gives the resource's
     * type as the ARN of the resource of another type it lies in, read from its ARN ({@link #containerKeys}: an Elastic
     * Beanstalk environment's {@code elasticbeanstalk:InApplication}). Null when the action takes none, the ARN is of
     * no type a table gives such a key, or the record holds nothing there, which is every resource a request names
     * before the value is set on it. Read for each ARN on its own, as the stored tags are, and
     * {@link #withResourceTags} puts them in that ARN's context.
     */
    public Map<String, List<String>> resourceKeys(String action, String resource) {
        if (!AwsArnUtils.isArn(resource)) {
            return null;
        }
        String namespace = AwsArnUtils.parse(resource).service();
        Map<String, IamConditionKeys.Resource> keys = IamConditionKeys.resources(action);
        Map<String, String> recordKeys = new LinkedHashMap<>();
        Map<String, String> unset = new HashMap<>();
        recordKeys(namespace, resource).forEach((key, spec) -> {
            recordKeys.put(key, spec.member());
            if (spec.unset() != null) {
                unset.put(key, spec.unset());
            }
        });
        List<ElapsedConditionKeys.Elapsed> elapsed = ElapsedConditionKeys.of(action).stream()
                .filter(key -> key.key().startsWith(namespace + ":")).toList();
        recordKeys.keySet().removeAll(EksAccessEntryUpdateConditions.requestOnlyKeys(action));
        Map<String, List<String>> own = new LinkedHashMap<>();
        inArnScope(resource, () -> containerKeys(resource)).forEach((key, container) ->
                own.put(key, List.of(container)));
        if (action.startsWith(namespace + ":")) {
            RequestConditionKeys.associatedKeys(action).forEach((key, associated) -> {
                if (associated.own()) {
                    own.put(key, List.of(resource));
                } else if (associated.recordMember() != null
                        && isOfType(namespace, associated.recordType(), resource)) {
                    recordKeys.put(key, associated.recordMember());
                }
            });
            RequestConditionKeys.recordKeys(action).forEach((key, held) -> held.stream()
                    .filter(each -> each.arn().matcher(resource).matches())
                    .findFirst()
                    .ifPresent(each -> recordKeys.put(key, each.member())));
        }
        List<StoredResourceArns> stored = keys.isEmpty() && recordKeys.isEmpty() && elapsed.isEmpty()
                ? List.of() : storedResourceArns(namespace);
        Map<String, List<String>> recorded = stored.isEmpty() ? null
                : inArnScope(resource, () -> recordConditions(resource, keys, recordKeys, unset, elapsed, stored));
        if (recorded != null) {
            own.putAll(recorded);
        }
        return own.isEmpty() ? null : own;
    }

    private static boolean isOfType(String namespace, String type, String resource) {
        return RequestResourceMembers.table().formats().get(namespace).get(type).pattern().matcher(resource).matches();
    }

    private Map<String, List<String>> recordConditions(String resource, Map<String, IamConditionKeys.Resource> keys,
                                                       Map<String, String> recordKeys, Map<String, String> unset,
                                                       List<ElapsedConditionKeys.Elapsed> elapsed,
                                                       List<StoredResourceArns> stored) {
        Map<String, List<String>> conditions = new LinkedHashMap<>();
        keys.forEach((key, held) -> {
            if (held.arn().matcher(resource).matches()) {
                for (StoredResourceArns reader : stored) {
                    Optional<String> value = reader.recorded(resource, held.member());
                    if (value.isPresent()) {
                        conditions.put(key, List.of(value.get()));
                        break;
                    }
                }
            }
        });
        Map<String, List<String>> recorded = recordKeys.isEmpty() ? Map.of()
                : recordedValues(resource, new LinkedHashSet<>(recordKeys.values()), stored);
        recordKeys.forEach((key, member) -> {
            List<String> values = recorded.getOrDefault(member, List.of());
            if (!values.isEmpty()) {
                conditions.put(key, values);
            } else if (unset.containsKey(key) && !recorded.isEmpty()) {
                conditions.put(key, List.of(unset.get(key)));
            }
        });
        for (ElapsedConditionKeys.Elapsed key : elapsed) {
            String value = key.value(recordedValues(resource, key.members(), stored), clock.instant());
            if (value != null) {
                conditions.put(key.key(), List.of(value));
            }
        }
        return conditions.isEmpty() ? null : conditions;
    }

    /** The values each of {@code members} has in the record of {@code resource}, from the first reader holding any. */
    private static Map<String, List<String>> recordedValues(String resource, Collection<String> members,
                                                            List<StoredResourceArns> stored) {
        Map<String, List<String>> recorded = new LinkedHashMap<>();
        for (StoredResourceArns reader : stored) {
            reader.recordedValues(resource, members).forEach((member, values) -> {
                if (!values.isEmpty()) {
                    recorded.putIfAbsent(member, List.copyOf(values));
                }
            });
        }
        return recorded;
    }

    /**
     * Whether identity policies alone, not the resource's own policy, read a key, lowercased, of a request on
     * {@code resource}, so that a resource policy is evaluated without it: one the request-resource table reads from
     * the record of a resource of its type for identity policies alone ({@code kms:ResourceAliases}, which the KMS
     * developer guide gives "IAM policies only"), or one of its type's stored tags the table gives identity policies
     * alone (a KMS key's {@code aws:ResourceTag/}, "IAM policy only"). None on a resource of no such type.
     */
    public static Predicate<String> identityPolicyKeys(String resource) {
        if (resource == null || !AwsArnUtils.isArn(resource)) {
            return key -> false;
        }
        String namespace = AwsArnUtils.parse(resource).service();
        Map<String, IdentityPolicyKeys> types = IdentityPolicyKeys.BY_NAMESPACE.get(namespace);
        if (types == null) {
            return key -> false;
        }
        Map<String, RequestResourceMembers.ArnFormat> formats =
                RequestResourceMembers.table().formats().getOrDefault(namespace, Map.of());
        List<IdentityPolicyKeys> fitting = types.entrySet().stream()
                .filter(type -> formats.containsKey(type.getKey())
                        && formats.get(type.getKey()).pattern().matcher(resource).matches())
                .map(Map.Entry::getValue)
                .toList();
        return key -> fitting.stream().anyMatch(keys -> keys.reads(key));
    }

    /**
     * The keys, lowercased, identity policies alone read on a resource of one type: those read from its record, and
     * the prefixes of its stored tags.
     */
    private record IdentityPolicyKeys(Set<String> keys, List<String> prefixes) {
        static final Map<String, Map<String, IdentityPolicyKeys>> BY_NAMESPACE =
                byNamespace(RequestResourceMembers.table());

        boolean reads(String key) {
            return keys.contains(key) || prefixes.stream().anyMatch(key::startsWith);
        }

        private static Map<String, Map<String, IdentityPolicyKeys>> byNamespace(RequestResourceMembers.Table table) {
            Map<String, Map<String, Set<String>>> keys = new LinkedHashMap<>();
            table.resourceKeys().forEach((namespace, types) -> types.forEach((type, typeKeys) ->
                    typeKeys.forEach((key, spec) -> {
                        if (spec.identityPoliciesOnly()) {
                            keys.computeIfAbsent(namespace, ignored -> new LinkedHashMap<>())
                                    .computeIfAbsent(type, ignored -> new LinkedHashSet<>())
                                    .add(key.toLowerCase(Locale.ROOT));
                        }
                    })));
            Map<String, Map<String, List<String>>> prefixes = table.identityPolicyTagKeys();
            Set<String> namespaces = new LinkedHashSet<>(keys.keySet());
            namespaces.addAll(prefixes.keySet());
            Map<String, Map<String, IdentityPolicyKeys>> result = new LinkedHashMap<>();
            for (String namespace : namespaces) {
                Set<String> types = new LinkedHashSet<>(keys.getOrDefault(namespace, Map.of()).keySet());
                types.addAll(prefixes.getOrDefault(namespace, Map.of()).keySet());
                Map<String, IdentityPolicyKeys> byType = new LinkedHashMap<>();
                for (String type : types) {
                    byType.put(type, new IdentityPolicyKeys(
                            Set.copyOf(keys.getOrDefault(namespace, Map.of()).getOrDefault(type, Set.of())),
                            prefixes.getOrDefault(namespace, Map.of()).getOrDefault(type, List.of()).stream()
                                    .map(prefix -> prefix.toLowerCase(Locale.ROOT)).toList()));
                }
                result.put(namespace, Map.copyOf(byType));
            }
            return Map.copyOf(result);
        }
    }

    /**
     * The keys the request-resource table reads from the record of a resource of the type whose format the ARN
     * {@code resource} fits, each with the member it takes its value from as it stands (an EKS access entry's
     * {@code eks:username}, its {@code username}); not one the ARN of another type gives, which EC2's own reading
     * builds.
     */
    private static Map<String, RequestResourceMembers.ResourceKey> recordKeys(String namespace, String resource) {
        String partition = AwsArnUtils.parse(resource).partition();
        Map<String, RequestResourceMembers.ResourceKey> keys = new LinkedHashMap<>();
        typeKeys(namespace, resource).forEach((key, spec) -> {
            if (spec.member() != null && spec.arn() == null && spec.fill().isEmpty() && spec.readIn(partition)) {
                keys.put(key, spec);
            }
        });
        return keys;
    }

    /**
     * The keys the request-resource table reads from what a service holds of {@code resource}, but for those a request
     * for {@code action} gives itself: one the resource holds nothing for, a request for the action does not have.
     */
    public static List<String> heldKeys(String action, String resource) {
        if (!AwsArnUtils.isArn(resource)) {
            return List.of();
        }
        Set<String> requested = EksAccessEntryUpdateConditions.requestOnlyKeys(action);
        return typeKeys(AwsArnUtils.parse(resource).service(), resource).entrySet().stream()
                .filter(key -> key.getValue().member() != null && !key.getValue().asked().containsKey(action))
                .map(Map.Entry::getKey)
                .filter(key -> !requested.contains(key) && !RequestConditionKeys.takes(action, key))
                .toList();
    }

    /**
     * The condition keys of its own service that a request for {@code action} may have: those the Service Reference
     * lists for it or names for the service without listing them for any action, one whose name holds a placeholder up
     * to it with a {@code *}, and those the request condition key table reads from its request. {@code <service>:*} for
     * an action the reference does not have.
     */
    public static List<String> ownKeys(String action) {
        List<String> listed = RequestResourceMembers.table().actionConditionKeys().get(action);
        return listed == null ? List.of(action.substring(0, action.indexOf(':') + 1) + "*")
                : Stream.concat(listed.stream(), RequestConditionKeys.requestKeys(action).stream()).distinct().toList();
    }

    /**
     * The condition keys of its own service that a request for {@code operation} with the JSON {@code body} has no
     * value for, each as {@link #ownKeys} names it. That of a switch is not among them: one left out is off either way.
     */
    public static List<String> keysWithoutValue(String operation, JsonNode body) {
        return RequestConditionKeys.requestKeys(operation).stream()
                .filter(key -> RequestConditionKeys.members(operation, key).stream().allMatch(member ->
                        (member.endsWith(GIVEN_STEP) || !"boolean".equals(RequestConditionKeys.type(operation, member)))
                                && bodyValues(NAMED_STEP.matcher(member).replaceAll("*"), body).isEmpty()))
                .map(key -> key.contains("${") ? key.substring(0, key.indexOf("${")) + "*" : key).distinct().toList();
    }

    /** The keys the request-resource table gives the types whose format the ARN {@code resource} fits. */
    private static Map<String, RequestResourceMembers.ResourceKey> typeKeys(String namespace, String resource) {
        RequestResourceMembers.Table table = RequestResourceMembers.table();
        Map<String, RequestResourceMembers.ArnFormat> formats = table.formats().getOrDefault(namespace, Map.of());
        Map<String, RequestResourceMembers.ResourceKey> keys = new LinkedHashMap<>();
        table.resourceKeys().getOrDefault(namespace, Map.of()).forEach((type, typeKeys) -> {
            RequestResourceMembers.ArnFormat format = formats.get(type);
            if (format != null && format.pattern().matcher(resource).matches()) {
                keys.putAll(typeKeys);
            }
        });
        return keys;
    }

    /**
     * {@code context} without the keys AWS does not offer in the partition of {@code resource}, which a request may
     * give too: a CreateDocument in another partition carries no {@code ssm:DocumentType}.
     */
    private static Map<String, List<String>> withoutKeysOfOtherPartitions(Map<String, List<String>> context,
                                                                          String resource) {
        if (context == null || !AwsArnUtils.isArn(resource)) {
            return context;
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(resource);
        List<String> unread = typeKeys(arn.service(), resource).entrySet().stream()
                .filter(key -> !key.getValue().readIn(arn.partition()))
                .map(Map.Entry::getKey).toList();
        if (unread.isEmpty()) {
            return context;
        }
        Map<String, List<String>> read = new LinkedHashMap<>(context);
        read.keySet().removeIf(key -> unread.stream().anyMatch(key::equalsIgnoreCase));
        return read;
    }

    /**
     * {@code context} with the condition keys the resource {@code resource} names gives a request for
     * {@code action}, as each resource a request names is checked: its stored tags
     * ({@link #resourceTags(String, String)}), then its record ({@link #resourceKeys}), and without the keys AWS does
     * not offer in its partition. A key holding what the resource is associated with keeps the value the request gives
     * it, the record's being the one of a context of its own ({@link #perAssociated}), and so does one the table reads
     * from the request first ({@link RequestResourceMembers.ResourceKey#requestFirst}). A key holding the ARN of a
     * resource the request names by members with one of its variables left open is filled from {@code resource}'s
     * ({@link #withVariablesOf}).
     */
    public Map<String, List<String>> withResourceContext(Map<String, List<String>> context, String action,
                                                         String resource) {
        Map<String, List<String>> tagged = withResourceTags(withoutKeysOfOtherPartitions(
                withVariablesOf(context, action, resource), resource), resourceTags(action, resource));
        return withResourceTags(tagged, withoutKeysTheRequestGives(
                notRequested(context, action, resourceKeys(action, resource)), tagged, resource));
    }

    /**
     * What a request is decided as where the object it names is data another service keeps there: {@code action}, that
     * service's own, on {@code holder}, its resource, whose {@code keys} the request has. A null {@code action} says
     * that none of that service's permits the request, so nothing does. {@code kmsKey} is the ARN of the KMS key that
     * resource has its data encrypted with, null for one without.
     */
    public record HeldData(String action, String holder, Map<String, String> keys, String kmsKey) {
    }

    /**
     * What a request taking {@code action} on {@code arn} is decided as where {@code arn} is an object another service
     * keeps its data in ({@link StoredResourceArns#dataHolder}, {@link IamAuthorizedActions#heldDataActions}):
     * {@code s3tables:GetTableData} on the table for {@code s3:GetObject} on an object of its warehouse. Empty for any
     * other resource, whose own service's action decides.
     */
    public Optional<HeldData> heldData(String action, String arn) {
        if (!AwsArnUtils.isArn(arn)) {
            return Optional.empty();
        }
        for (Map.Entry<String, Map<String, String>> service : IamAuthorizedActions.heldDataActions().entrySet()) {
            StoredResourceArns stored = storedResourceFinder(service.getKey());
            Optional<StoredResourceArns.DataHolder> holder = stored == null ? Optional.empty()
                    : stored.dataHolder(arn);
            if (holder.isPresent()) {
                return Optional.of(new HeldData(service.getValue().get(action), holder.get().arn(),
                        holder.get().keys(), holder.get().kmsKey()));
            }
        }
        return Optional.empty();
    }

    /**
     * {@code context}, the keys of a request taking {@code action} on an object that is data another service keeps
     * there, for the check {@code held} gives in its place ({@link #heldData}): with the keys of that service's
     * resource, and without those of {@code action}'s own service and the tags of the object's bucket, which say
     * nothing of it.
     */
    public Map<String, List<String>> withDataHolder(Map<String, List<String>> context, String action, HeldData held) {
        Map<String, List<String>> kept = context == null ? new LinkedHashMap<>() : new LinkedHashMap<>(context);
        String own = action.substring(0, action.indexOf(':') + 1);
        kept.keySet().removeIf(key -> key.regionMatches(true, 0, own, 0, own.length())
                || key.regionMatches(true, 0, RESOURCE_TAG_PREFIX, 0, RESOURCE_TAG_PREFIX.length()));
        held.keys().forEach((key, value) -> kept.put(key, List.of(value)));
        return withResourceContext(kept, held.action(), held.holder());
    }

    /**
     * The value of each key the request resources table gives the type of the resource {@code resource} names as the
     * ARN of the resource of another type it lies in ({@link RequestResourceMembers.Table#containerKeysOf}), by key:
     * that type's format filled with the values the ARN gives its variables, settled where a variable that may hold a
     * {@code /} lets the ARN give them several ways ({@link #settled}: an Elastic Beanstalk application version's
     * {@code applicationversion/a/b/c} lies in application {@code a} or {@code a/b}, whichever Elastic Beanstalk holds
     * it in or, for one not made yet, holds). None for a key whose values the ARN leaves open ({@code *}) or the
     * service does not settle.
     */
    private Map<String, String> containerKeys(String resource) {
        RequestResourceMembers.Contained contained = RequestResourceMembers.table().containerKeysOf(resource)
                .orElse(null);
        if (contained == null) {
            return Map.of();
        }
        Map<String, String> found = new LinkedHashMap<>();
        contained.keys().forEach((key, container) -> settled(contained.type(), contained.format(), resource,
                RequestResourceMembers.variableNames(container.arn()), container.type())
                .filter(values -> !values.containsValue("*"))
                .ifPresent(values -> found.put(key, RequestResourceMembers.filled(container.arn(), values))));
        return found;
    }

    /**
     * The values {@code arn}, an ARN of {@code type} and its {@code format}, gives the variables {@code wanted}: those
     * every way it fills the format's variables gives alike ({@link RequestResourceMembers#splits}) or, where a
     * variable that may hold a {@code /} lets those ways differ, those of the ways naming a resource the service holds
     * ({@link StoredResourceArns#holds}), else, with {@code outer} given, of the ways whose values of {@code wanted}
     * name a resource of {@code outer} it holds (an application version not made yet, in the application it is made
     * in). Empty where no one set of values remains.
     */
    private Optional<Map<String, String>> settled(String type, String format, String arn, Set<String> wanted,
                                                  String outer) {
        List<Map<String, String>> splits = RequestResourceMembers.splits(format, arn);
        Optional<Map<String, String>> alike = alike(splits, wanted);
        if (alike.isPresent() || splits.size() < 2) {
            return alike;
        }
        List<StoredResourceArns> stored = storedResourceArns(AwsArnUtils.parse(arn).service());
        if (stored.isEmpty()) {
            return Optional.empty();
        }
        Optional<Map<String, String>> held = alike(splits.stream()
                .filter(split -> stored.stream().anyMatch(reader -> reader.holds(type, split))).toList(), wanted);
        if (held.isPresent() || outer == null) {
            return held;
        }
        return alike(splits.stream().filter(split -> stored.stream()
                .anyMatch(reader -> reader.holds(outer, only(split, wanted)))).toList(), wanted);
    }

    /** The values of {@code wanted} every one of {@code splits} gives alike; empty for none, or where they differ. */
    private static Optional<Map<String, String>> alike(List<Map<String, String>> splits, Set<String> wanted) {
        Set<Map<String, String>> given = splits.stream().map(split -> only(split, wanted)).collect(Collectors.toSet());
        return given.size() == 1 ? Optional.of(given.iterator().next()) : Optional.empty();
    }

    private static Map<String, String> only(Map<String, String> split, Set<String> wanted) {
        Map<String, String> kept = new LinkedHashMap<>(split);
        kept.keySet().retainAll(wanted);
        return kept;
    }

    /**
     * {@code context} with each value of a key the request condition key table gives the ARN of a resource the request
     * names by members ({@link RequestConditionKeys#arnResource}) that leaves a variable open ({@code *}, the request
     * leaving its member out) holding there the value the ARN of {@code resource}, the resource checked, gives that
     * variable, where each type of its namespace whose format that ARN fits gives it one value ({@link #settled}):
     * UpdateEnvironment's {@code elasticbeanstalk:FromApplicationVersion} is a version of the application of the
     * environment it updates, which a request naming the environment by its name alone does not name. The context as
     * it is for a key of no such resource or a value leaving no variable open.
     */
    private Map<String, List<String>> withVariablesOf(Map<String, List<String>> context, String action,
                                                      String resource) {
        if (context == null || context.isEmpty() || !AwsArnUtils.isArn(resource)) {
            return context;
        }
        Map<String, RequestResourceMembers.ArnFormat> formats = RequestResourceMembers.table().formats()
                .getOrDefault(AwsArnUtils.parse(resource).service(), Map.of());
        Map<String, List<String>> result = null;
        for (Map.Entry<String, List<String>> key : context.entrySet()) {
            RequestResourceMembers.Resource named = RequestConditionKeys.arnResource(action, key.getKey());
            RequestResourceMembers.ArnFormat format = named == null ? null : formats.get(named.types().getFirst());
            if (format == null) {
                continue;
            }
            List<String> filled = key.getValue().stream()
                    .map(value -> filledFrom(format.format(), value, formats, resource)).toList();
            if (!filled.equals(key.getValue())) {
                if (result == null) {
                    result = new LinkedHashMap<>(context);
                }
                result.put(key.getKey(), filled);
            }
        }
        return result == null ? context : result;
    }

    /**
     * {@code value}, an ARN of {@code format} that fills it one way leaving a variable open, with each variable it
     * leaves open holding the one value the ARN {@code resource} gives a variable of that name in each type of
     * {@code formats} it fits ({@link #settled}); {@code value} as it is where it leaves none open or
     * {@code resource} gives no one such value.
     */
    private String filledFrom(String format, String value, Map<String, RequestResourceMembers.ArnFormat> formats,
                              String resource) {
        List<Map<String, String>> open = RequestResourceMembers.splits(format, value).stream()
                .filter(split -> split.containsValue("*")).toList();
        if (open.size() != 1) {
            return value;
        }
        Map<String, String> filled = new LinkedHashMap<>(open.getFirst());
        open.getFirst().forEach((variable, given) -> {
            if (!"*".equals(given)) {
                return;
            }
            Set<String> held = new HashSet<>();
            formats.forEach((type, other) -> settled(type, other.format(), resource, Set.of(variable), null)
                    .map(values -> values.get(variable)).ifPresent(held::add));
            if (held.size() == 1 && !held.contains("*")) {
                filled.put(variable, held.iterator().next());
            }
        });
        return RequestResourceMembers.filled(format, filled);
    }

    /** A resource record's keys, without those the table reads from the request first that {@code given} holds. */
    private static Map<String, List<String>> withoutKeysTheRequestGives(Map<String, List<String>> recorded,
                                                                        Map<String, List<String>> given,
                                                                        String resource) {
        // A request checked on "*" names no resource, whose record gives no key.
        if (recorded == null || recorded.isEmpty() || given == null) {
            return recorded;
        }
        Map<String, RequestResourceMembers.ResourceKey> specs =
                typeKeys(AwsArnUtils.parse(resource).service(), resource);
        Map<String, List<String>> kept = new LinkedHashMap<>(recorded);
        kept.keySet().removeIf(key -> specs.containsKey(key) && specs.get(key).requestFirst()
                && given.keySet().stream().anyMatch(key::equalsIgnoreCase));
        return kept;
    }

    /** {@code keys} without each key of {@code action} on what its resource is associated with that a request gives. */
    private static Map<String, List<String>> notRequested(Map<String, List<String>> context, String action,
                                                          Map<String, List<String>> keys) {
        if (keys == null || context == null) {
            return keys;
        }
        Set<String> given = new HashSet<>(RequestConditionKeys.associatedKeys(action).keySet());
        given.removeIf(key -> context.getOrDefault(key, List.of()).isEmpty());
        if (given.isEmpty()) {
            return keys;
        }
        Map<String, List<String>> kept = new LinkedHashMap<>(keys);
        kept.keySet().removeAll(given);
        return kept;
    }

    /**
     * The contexts {@code action} is checked with in place of {@code contexts}, every one of which has to allow it,
     * where a key holds the ARN of what its resource is associated with ({@link RequestConditionKeys#associatedKeys}):
     * one for each value the request gives, and one without it, which {@link #withResourceContext} gives the value of
     * the resource's record, where the action changes one. An UpdateEventSourceMapping moving a mapping from one
     * function to another is checked on both. A condition on a list of both would match on either one alone.
     */
    public static List<Map<String, List<String>>> perAssociated(String action,
                                                                List<Map<String, List<String>>> contexts) {
        List<Map<String, List<String>>> each = contexts;
        for (Map.Entry<String, RequestConditionKeys.AssociatedKey> associated
                : RequestConditionKeys.associatedKeys(action).entrySet()) {
            String key = associated.getKey();
            Set<Map<String, List<String>>> apart = new LinkedHashSet<>();
            for (Map<String, List<String>> context : each) {
                if (context == null || context.getOrDefault(key, List.of()).isEmpty()) {
                    apart.add(context);
                    continue;
                }
                for (String value : context.get(key)) {
                    Map<String, List<String>> named = new LinkedHashMap<>(context);
                    named.put(key, List.of(value));
                    apart.add(named);
                }
                if (associated.getValue().recordMember() != null) {
                    Map<String, List<String>> held = new LinkedHashMap<>(context);
                    held.remove(key);
                    apart.add(held);
                }
            }
            each = new ArrayList<>(apart);
        }
        return each;
    }

    /**
     * As {@link #withResourceContext}, for a resource a Resource Groups Tagging API write names, whose tags may be in
     * that API's own store ({@link TaggingStoreTags}): each set of condition keys the policies must allow the write
     * with, so that a Deny on a tag refuses it wherever the tag is kept. Where the service that owns the resource says
     * it does not hold it ({@link StoredResourceArns#holds}), the store's tags are the resource's, and one set has
     * them. Otherwise the first set has the service's own tags alone and the next the store's beside them. The store
     * takes the tags of a resource whose service has no part in the tagging API, but its copy may also be left from
     * before the resource was made, so a tag the service does not have can refuse the write and never grants it. A
     * service that keeps its resources' tags in that store, as Glue does, has them, so they are in the first set too
     * and can grant. The service's value of a tag both have is the resource's where the service holds it, as
     * GetResources returns it, and not where it cannot tell.
     *
     * <p>A service answers for the caller's own account and Region: for an ARN of another its answer counts as unknown,
     * and the tags the store keeps under the ARN's account and Region are read beside those it keeps under
     * {@code accountId} and {@code region}.
     */
    public List<Map<String, List<String>>> withTaggingApiResourceContext(Map<String, List<String>> context,
                                                                         String action, String resource,
                                                                         String region, String accountId) {
        Map<String, List<String>> own = withResourceContext(context, action, resource);
        if (!AwsArnUtils.isArn(resource) || taggingStore == null || !taggingStore.isResolvable()) {
            return List.of(own);
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(resource);
        String arnAccount = arn.accountId().isBlank() ? accountId : arn.accountId();
        String arnRegion = arn.region().isBlank() ? region : arn.region();
        boolean elsewhere = !Objects.equals(arnAccount, accountId) || !Objects.equals(arnRegion, region);
        TaggingStoreTags store = taggingStore.get();
        List<Map<String, String>> copies = new ArrayList<>();
        copies.add(StoredResourceArns.withEmptyValues(store.storedTags(accountId, region, resource)));
        if (elsewhere) {
            copies.add(StoredResourceArns.withEmptyValues(store.storedTags(arnAccount, arnRegion, resource)));
        }
        copies.removeIf(Map::isEmpty);
        if (copies.isEmpty()) {
            return List.of(own);
        }
        List<StoredResourceArns> readers = storedResourceArns(arn.service());
        Optional<Boolean> held = elsewhere ? Optional.empty() : held(resource, readers);
        // A set, as a service that keeps its own tags in the tagging store gives the same keys twice.
        Set<Map<String, List<String>>> contexts = new LinkedHashSet<>();
        if (held.orElse(true)) {
            contexts.add(own);
        }
        Map<String, String> ownTags = storedTags(resource, readers);
        for (Map<String, String> copy : copies) {
            Map<String, String> tags = new LinkedHashMap<>(ownTags);
            copy.forEach(held.orElse(false) ? tags::putIfAbsent : tags::put);
            contexts.add(withResourceTags(withResourceTags(context, resourceTags(action, resource, tags, readers)),
                    resourceKeys(action, resource)));
        }
        return List.copyOf(contexts);
    }

    /** Whether the service {@code resource} names is known to hold it, so that a tag it does not have is absent. */
    public boolean holds(String resource) {
        return held(resource).orElse(false);
    }

    /** Whether the service {@code resource} names holds it, unknown where the service can't tell. */
    public Optional<Boolean> held(String resource) {
        return AwsArnUtils.isArn(resource)
                ? held(resource, storedResourceArns(AwsArnUtils.parse(resource).service())) : Optional.empty();
    }

    /**
     * Whether the service {@code readers} are of holds {@code resource}: it does where one of them says so, does not
     * where every one says so, and is unknown otherwise, for a service without a reader too.
     */
    private Optional<Boolean> held(String resource, List<StoredResourceArns> readers) {
        List<Optional<Boolean>> answers = inArnScope(resource,
                () -> readers.stream().map(reader -> reader.holds(resource)).toList());
        if (answers.contains(Optional.of(true))) {
            return Optional.of(true);
        }
        return answers.isEmpty() || answers.contains(Optional.<Boolean>empty()) ? Optional.empty() : Optional.of(false);
    }

    /**
     * {@code context} without each key the request gives that the Service Reference lists for {@code action} on other
     * resource types than {@code resource}'s alone ({@link RequestConditionKeys#keyResourceTypes}), "Pay close
     * attention to whether the key is in the same row as a specific resource type": a check on a security group
     * ModifyInstanceAttribute names holds none of the {@code ec2:Attribute} keys of its instance. A resource of no type
     * of the action's namespace the request resources table knows, of a type the reference gives the action no row for
     * ({@link RequestConditionKeys#actionResourceTypes}: the method a PutMethod puts, under {@code apigateway:PUT}), or
     * {@code *}, keeps every key; {@code context} itself when none goes.
     */
    public static Map<String, List<String>> withoutKeysOfOtherTypes(Map<String, List<String>> context, String action,
                                                                    String resource) {
        int colon = action == null ? -1 : action.indexOf(':');
        Map<String, List<String>> listed = colon < 0 ? Map.of() : RequestConditionKeys.keyResourceTypes(action);
        String type = listed.isEmpty() || context == null ? null : resourceType(action.substring(0, colon), resource);
        if (type == null || !RequestConditionKeys.actionResourceTypes(action).contains(type)) {
            return context;
        }
        Map<String, List<String>> result = new LinkedHashMap<>(context);
        listed.forEach((key, types) -> {
            if (!types.contains(type)) {
                result.keySet().removeIf(key::equalsIgnoreCase);
            }
        });
        return result.size() == context.size() ? context : result;
    }

    /**
     * {@code context} with the condition keys read from a resource itself, its stored tags through
     * {@link #resourceTags} or its record through {@link #resourceKeys}, each in place of
     * any key of the same name, case aside, the context held; {@code context} itself when there are none.
     */
    public static Map<String, List<String>> withResourceTags(Map<String, List<String>> context,
                                                             Map<String, List<String>> resourceTags) {
        if (resourceTags == null || resourceTags.isEmpty()) {
            return context;
        }
        Map<String, List<String>> result = context == null ? new LinkedHashMap<>() : new LinkedHashMap<>(context);
        resourceTags.forEach((key, values) -> {
            result.keySet().removeIf(key::equalsIgnoreCase);
            result.put(key, List.copyOf(values));
        });
        return result;
    }

    /**
     * The prefixes of the condition keys that a request for {@code action}, or null for none, reads the tags of {@code
     * resource} under: those the action's own service gives its type, or else those of the resource's service.
     */
    public List<String> resourceTagPrefixes(String action, String resource) {
        Map<String, Map<String, List<String>>> keys = RequestResourceMembers.table().resourceTagKeys();
        String namespace = AwsArnUtils.parse(resource).service();
        String asking = action == null || !action.contains(":") ? namespace : action.substring(0, action.indexOf(':'));
        List<String> prefixes = resourceTagPrefixes(asking, resource, keys.getOrDefault(asking, Map.of()));
        return !prefixes.isEmpty() || asking.equals(namespace) ? prefixes
                : resourceTagPrefixes(namespace, resource, keys.getOrDefault(namespace, Map.of()));
    }

    /**
     * The resource-tag key prefixes {@code types} gives the namespace's type whose ARN format {@code resource} fits,
     * the longest format where several do (a type whose ARN extends another's is its own); none when it fits none.
     */
    private static List<String> resourceTagPrefixes(String namespace, String resource,
                                                    Map<String, List<String>> types) {
        String type = fittedType(namespace, resource, types.keySet());
        return type == null ? List.of() : types.get(type);
    }

    /**
     * The resource type of {@code namespace} whose ARN format {@code resource} fits, the longest format where several
     * do (a type whose ARN extends another's is its own); null when it fits none.
     */
    public static String resourceType(String namespace, String resource) {
        return namespace == null || resource == null ? null : fittedType(namespace, resource,
                RequestResourceMembers.table().formats().getOrDefault(namespace, Map.of()).keySet());
    }

    /**
     * The resource type of {@code resource}, which a request for {@code operation} acts on or makes: that of its
     * namespace ({@link #resourceType(String, String)}) where that is one of {@code made}. Otherwise the one it fits
     * among these and those the operation is checked on, that with the most of its ARN fixed, or null. An ARN can fit
     * the format of another type of its namespace too: a backup vault's that of a recovery point, which leaves all but
     * the Region and the account open, and a thing group's that of a dynamic thing group, which is the same.
     */
    static String resourceType(String operation, Collection<String> made, String resource) {
        String namespace = operation.substring(0, operation.indexOf(':'));
        String type = resourceType(namespace, resource);
        if (type == null || made.contains(type)) {
            return type;
        }
        Set<String> types = new LinkedHashSet<>(made);
        types.addAll(RequestResourceMembers.table().types().getOrDefault(operation, List.of()));
        return fittedType(namespace, resource, types, RequestResourceMembers.ArnFormat::fixedLength);
    }

    /** The type among {@code types} of {@code namespace} whose ARN format {@code resource} fits, the longest. */
    private static String fittedType(String namespace, String resource, Collection<String> types) {
        return fittedType(namespace, resource, types, format -> format.format().length());
    }

    /** The type among {@code types} whose ARN format {@code resource} fits, the first of the most {@code length}. */
    private static String fittedType(String namespace, String resource, Collection<String> types,
                                     ToIntFunction<RequestResourceMembers.ArnFormat> length) {
        Map<String, RequestResourceMembers.ArnFormat> formats = RequestResourceMembers.table().formats()
                .getOrDefault(namespace, Map.of());
        RequestResourceMembers.ArnFormat fitted = null;
        String fittedType = null;
        for (String type : types) {
            RequestResourceMembers.ArnFormat format = formats.get(type);
            if (format != null && format.pattern().matcher(resource).matches()
                    && (fitted == null || length.applyAsInt(format) > length.applyAsInt(fitted))) {
                fitted = format;
                fittedType = type;
            }
        }
        return fittedType;
    }

    /** All registered readers for the namespace's resource types. */
    /** The namespace's ARN finder, matching ResourceArnBuilder's service-owned lookup. */
    private StoredResourceArns storedResourceFinder(String namespace) {
        return storedResourceArns(namespace).stream().findFirst().orElse(null);
    }

    private List<StoredResourceArns> storedResourceArns(String namespace) {
        return storedResourceArns.of(namespace);
    }

    /**
     * The condition keys a request for {@code action} carries: those its namespace's own reader gives, where it has
     * one, and each other key the request condition key table reads from its members, for the operation
     * {@code IamEnforcementFilter} resolved the request to.
     */
    public Map<String, List<String>> resolve(String credentialScope, String action,
                                             ContainerRequestContext ctx) {
        return resolve(credentialScope, action,
                ctx.getProperty(IamEnforcementFilter.RESOLVED_OPERATION_PROPERTY) instanceof String operation
                        ? operation : null, ctx);
    }

    /**
     * {@link #resolve(String, String, ContainerRequestContext)} for a request calling {@code operation}, as
     * {@code <namespace>:<Operation>}, which picks the table's entry for an operation AWS authorizes under another
     * action's name; null reads the action's own.
     */
    public Map<String, List<String>> resolve(String credentialScope, String action, String operation,
                                             ContainerRequestContext ctx) {
        // A namespace's own reader reads the keys of the action a request is checked as, which hold what the table
        // reads them as for that action's request: a part S3 checks as s3:PutObject carries its upload's KMS key.
        Map<String, List<String>> serviceConditions = withFoundResourceArns(action, switch (credentialScope) {
            case "apigateway" -> apiGatewayConditionContext(action, operation, ctx);
            case "cloudformation" -> driftConditionContext(action, ctx);
            case "batch" -> batchSchedulingPolicyConditions(action, ctx);
            case "account" -> accountRegionConditionContext(action, ctx);
            case "s3" -> s3ConditionContext(action, operation, ctx);
            case "kms" -> kmsConditionContext(action, ctx);
            case "cloudfront" -> cloudFrontTestConditionContext(action, ctx);
            case "ec2" -> ec2ConditionContext(action, ctx);
            case "ecr" -> ecrPreviewConditionContext(action, ctx);
            case "elasticloadbalancing" -> elbV2Contexts(action, ctx).stream().findFirst().orElse(null);
            case "dynamodb" -> dynamoDbConditionContext(action, ctx);
            case "iam" -> iamConditionContext(action, ctx);
            case "acm-pca" -> privateCaConditionContext(action, ctx);
            case "logs" -> logsConditionContext(action, ctx);
            case "lambda" -> lambdaConditionContext(action, ctx);
            case "glue", "identitystore", "organizations", "redshift-data" -> namedRecordContext(action, ctx);
            case "ssm" -> ssmSyncConditionContext(action, ctx);
            case "athena" -> athenaPreparedStatementConditions(action, ctx);
            case "kinesis" -> kinesisConditionContext(action, ctx);
            case "eks" -> "eks:UpdateAccessEntry".equals(action) && eksAccessEntryUpdates != null
                    && eksAccessEntryUpdates.isResolvable() ? eksAccessEntryUpdates.get().resolve(ctx) : null;
            case "memorydb" -> memoryDbParameterGroupConditions(action, ctx);
            case "redshift" -> redshiftConditionContext(action, ctx);
            case "states" -> stepFunctionsConditionContext(action, ctx);
            case "cloudwatch" -> metricConditionContext(action, ctx);
            default -> null;
        });
        Map<String, List<String>> modeled = withApiConditions(
                requestMemberConditions(credentialScope, action, operation, ctx), action, operation, ctx);
        JsonNode rules = RequestResources.conditionValues(action);
        if (!rules.isMissingNode()) {
            Map<String, List<String>> documented = ConditionValueReaders.values(rules, PassedRoles.jsonBody(ctx));
            if (!documented.isEmpty()) {
                Map<String, List<String>> conditions = new LinkedHashMap<>(modeled == null ? Map.of() : modeled);
                conditions.putAll(documented);
                modeled = conditions;
            }
        }
        if (serviceConditions == null || modeled == null) {
            return serviceConditions == null ? modeled : serviceConditions;
        }
        Map<String, List<String>> combined = new LinkedHashMap<>(serviceConditions);
        modeled.forEach(combined::putIfAbsent);
        return combined;
    }

    /**
     * The tags a documentation version inherits from its API, or what the definition says that an import or a reimport
     * is authorized by ({@link ImportConditions}).
     */
    private Map<String, List<String>> apiGatewayConditionContext(String action, String operation,
                                                                 ContainerRequestContext ctx) {
        Map<String, List<String>> documentation = documentationConditions != null
                && documentationConditions.isResolvable() ? documentationConditions.get().resolve(action, ctx) : null;
        if (documentation != null || operation == null || importConditions == null
                || !IMPORT_ACTIONS.contains(action)) {
            return documentation;
        }
        MultivaluedMap<String, String> query = ctx.getUriInfo() == null ? new MultivaluedHashMap<>()
                : ctx.getUriInfo().getQueryParameters();
        Map<String, String> labels = IamActionRegistry.pathLabels("apigateway", ctx);
        return importConditions(operation, () -> bodyText(ctx), requestRegion(),
                name -> labels.containsKey(name) ? labels.get(name) : query.getFirst(name));
    }

    /** What the definition an import holds says of what it makes, null for a request that imports none. */
    private Map<String, List<String>> importConditions(String operation, Supplier<String> body, String region,
                                                       UnaryOperator<String> parameter) {
        if (importConditions != null) {
            for (ImportConditions service : importConditions) {
                Map<String, List<String>> conditions = service.importConditions(operation, body, region, parameter);
                if (!conditions.isEmpty()) {
                    return conditions;
                }
            }
        }
        return null;
    }

    /**
     * KMS's own condition keys: the request's encryption context; kms:ResourceAliases, every alias of
     * the key its KeyId names (by id, ARN, alias name or alias ARN); kms:RequestAlias, the alias name
     * when the KeyId is an alias name or alias ARN; and on CreateGrant kms:GrantOperations, the
     * operations it grants. A KeyId naming no key the account holds adds no alias, so the handler
     * still answers its own NotFoundException.
     */
    private Map<String, List<String>> kmsConditionContext(String action, ContainerRequestContext ctx) {
        JsonNode body = bufferedJsonBody(ctx);
        if (body == null || !body.isObject()) {
            return null;
        }
        Map<String, List<String>> conditions = new LinkedHashMap<>();
        String keyId = body.path("KeyId").isString() ? body.path("KeyId").stringValue() : null;
        if (keyId != null && !keyId.isBlank() && kmsService != null && kmsService.isResolvable()) {
            String region = requestContext.getRegion() == null ? config.defaultRegion() : requestContext.getRegion();
            try {
                List<String> aliases = kmsService.get().listAliases(keyId, region).stream()
                        .map(KmsAlias::getAliasName).filter(name -> name != null && !name.isBlank()).sorted().toList();
                if (!aliases.isEmpty()) {
                    conditions.put("kms:ResourceAliases", aliases);
                }
            } catch (AwsException expected) {
                // No such key: the handler answers NotFoundException.
            }
        }
        String requestAlias = kmsRequestAlias(keyId);
        if (requestAlias != null) {
            conditions.put("kms:RequestAlias", List.of(requestAlias));
        }
        if ("kms:CreateGrant".equals(action) && body.path("Operations").isArray()) {
            List<String> operations = new ArrayList<>();
            body.path("Operations").forEach(operation -> operations.add(JsonNodes.asText(operation)));
            conditions.put("kms:GrantOperations", operations);
        }
        if (!body.path("EncryptionContext").isObject()) {
            return conditions.isEmpty() ? null : conditions;
        }
        List<String> keys = new ArrayList<>();
        Map<String, String> values = new HashMap<>();
        body.path("EncryptionContext").properties().forEach(entry -> {
            keys.add(entry.getKey());
            if (entry.getValue().isString()) {
                conditions.put(ENCRYPTION_CONTEXT_PREFIX + entry.getKey(), List.of(entry.getValue().stringValue()));
                values.put(entry.getKey(), entry.getValue().stringValue());
            }
        });
        // Pairs whose keys differ only in letter case each keep their value under the folded key.
        KmsGrantConditions.putEncryptionContext(conditions, keys, values::get);
        if (!keys.isEmpty()) {
            conditions.put(ENCRYPTION_CONTEXT_KEYS, keys);
        }
        return conditions;
    }

    /** The alias name ({@code alias/...}) a KeyId names by alias name or alias ARN, or null for a key id or key ARN. */
    static String kmsRequestAlias(String keyId) {
        if (keyId == null) {
            return null;
        }
        if (keyId.startsWith(KmsResourceType.ALIAS.prefix())) {
            return keyId;
        }
        if (!AwsArnUtils.isArnFor(keyId, "kms")) {
            return null;
        }
        String resource = AwsArnUtils.parse(keyId).resource();
        return resource.startsWith(KmsResourceType.ALIAS.prefix()) ? resource : null;
    }

    private Map<String, List<String>> memoryDbParameterGroupConditions(String action, ContainerRequestContext ctx) {
        JsonNode body = bufferedJsonBody(ctx);
        if (body == null || !body.isObject() || !MemoryDbParameterGroupTarget.claims(action, body)) {
            return null;
        }
        Map<String, List<String>> conditions = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        if (("memorydb:CreateParameterGroup".equals(action) || "memorydb:TagResource".equals(action))
                && body.path("Tags").isArray()) {
            Map<String, String> tags = new LinkedHashMap<>();
            for (JsonNode tag : body.path("Tags")) {
                if (tag.path("Key").isString()
                        && (tag.path("Value").isString() || tag.path("Value").isNull() || !tag.has("Value"))) {
                    String key = tag.path("Key").stringValue();
                    tags.put(key, tag.path("Value").isString() ? tag.path("Value").stringValue() : "");
                }
            }
            if (!tags.isEmpty()) {
                tags.forEach((key, value) -> conditions.computeIfAbsent(REQUEST_TAG_PREFIX + key,
                        ignored -> new ArrayList<>()).add(value));
                conditions.put("aws:TagKeys", List.copyOf(tags.keySet()));
            }
        } else if ("memorydb:UntagResource".equals(action) && body.path("TagKeys").isArray()) {
            List<String> keys = new ArrayList<>();
            body.path("TagKeys").forEach(key -> {
                if (key.isString()) {
                    keys.add(key.stringValue());
                }
            });
            if (!keys.isEmpty()) {
                conditions.put("aws:TagKeys", keys);
            }
        }
        if (!"memorydb:CreateParameterGroup".equals(action)
                && memoryDbGroups != null && memoryDbGroups.isResolvable()) {
            String region = requestContext.getRegion() == null ? config.defaultRegion() : requestContext.getRegion();
            String account = requestContext.getAccountId() == null ? config.defaultAccountId() : requestContext.getAccountId();
            String partition = requestContext.getPartition() == null
                    ? AwsRegions.partitionFor(region) : requestContext.getPartition();
            String arn = MemoryDbParameterGroupTarget.resourceArn(action, body, partition, region, account);
            memoryDbGroups.get().parameterGroupTags(arn, partition, region, account).forEach((key, value) ->
                    conditions.computeIfAbsent(RESOURCE_TAG_PREFIX + key, ignored -> new ArrayList<>()).add(value));
        }
        return conditions.isEmpty() ? null : conditions;
    }

    private Map<String, List<String>> batchSchedulingPolicyConditions(String action, ContainerRequestContext ctx) {
        boolean create = "batch:CreateSchedulingPolicy".equals(action);
        boolean selected = "batch:UpdateSchedulingPolicy".equals(action) || "batch:DeleteSchedulingPolicy".equals(action);
        boolean tag = "batch:TagResource".equals(action);
        boolean untag = "batch:UntagResource".equals(action);
        boolean listTags = "batch:ListTagsForResource".equals(action);
        String arn = BatchSchedulingPolicyTarget.taggedArn(ctx);
        if (!create && !selected && (!(tag || untag || listTags) || !BatchSchedulingPolicyTarget.isPolicySelector(arn))) {
            return null;
        }
        JsonNode body = create || selected || tag ? PassedRoles.jsonBody(ctx) : null;
        if (selected) {
            arn = body != null && body.path("arn").isString() ? body.path("arn").stringValue() : null;
        }
        Map<String, List<String>> conditions = new LinkedHashMap<>();
        if ((create || tag) && body != null && body.path("tags").isObject()) {
            List<String> keys = new ArrayList<>();
            body.path("tags").properties().forEach(entry -> {
                if (entry.getValue().isString()) {
                    keys.add(entry.getKey());
                    conditions.put(REQUEST_TAG_PREFIX + entry.getKey(), List.of(entry.getValue().stringValue()));
                }
            });
            if (!keys.isEmpty()) {
                conditions.put("aws:TagKeys", keys);
            }
        }
        if (untag) {
            List<String> keys = ctx.getUriInfo().getQueryParameters().get("tagKeys");
            if (keys != null && !keys.isEmpty()) {
                conditions.put("aws:TagKeys", List.copyOf(keys));
            }
        }
        if (!create && batchSchedulingPolicies != null && batchSchedulingPolicies.isResolvable()) {
            String region = requestContext.getRegion() == null ? config.defaultRegion() : requestContext.getRegion();
            String account = requestContext.getAccountId() == null ? config.defaultAccountId() : requestContext.getAccountId();
            String partition = requestContext.getPartition() == null
                    ? RegionResolver.effectivePartition(config.defaultRegion(), config.partitions().id())
                    : requestContext.getPartition();
            batchSchedulingPolicies.get().iamTags(arn, partition, region, account).forEach((key, value) ->
                    conditions.put(RESOURCE_TAG_PREFIX + key, List.of(value)));
        }
        return conditions.isEmpty() ? null : conditions;
    }

    private List<Map<String, List<String>>> elbV2Contexts(String action, ContainerRequestContext ctx) {
        return elbV2ConditionKeys != null && elbV2ConditionKeys.isResolvable()
                ? elbV2ConditionKeys.get().resourceContexts(action, formParameters(ctx)) : List.of();
    }

    /**
     * These calls authorize the base state-machine ARN. A version or alias in the
     * request is a qualifier condition, including when an alias selects a version.
     */
    private Map<String, List<String>> stepFunctionsConditionContext(String action, ContainerRequestContext ctx) {
        if (!("states:DescribeStateMachine".equals(action) || "states:StartExecution".equals(action))) {
            return null;
        }
        JsonNode body = bufferedJsonBody(ctx);
        String value = body == null ? null : JsonNodes.asText(body.path("stateMachineArn"), null);
        if (value == null) {
            return null;
        }
        try {
            AwsArnUtils.Arn arn = AwsArnUtils.parse(value);
            String[] resource = arn.resource().split(":", -1);
            if ("states".equals(arn.service()) && resource.length == 3
                    && StepFunctionsResourceType.STATE_MACHINE.typeName().equals(resource[0])
                    && !resource[1].isBlank() && !resource[2].isBlank()) {
                return Map.of("states:StateMachineQualifier", List.of(resource[2]));
            }
        } catch (IllegalArgumentException expected) {
            // Leave malformed selectors to the ordinary authorization and API validation.
        }
        return null;
    }

    /** Run Command checks each document and target with that resource's own tags. */
    public Map<String, List<String>> ssmCommandResourceContext(String resource,
                                                              Map<String, List<String>> base,
                                                              String region, String accountId) {
        Map<String, List<String>> conditions = base == null ? new LinkedHashMap<>() : new LinkedHashMap<>(base);
        conditions.keySet().removeIf(key -> key.startsWith(RESOURCE_TAG_PREFIX)
                || key.startsWith("ssm:resourceTag/"));
        if (!AwsArnUtils.isArn(resource)) {
            return conditions; // "*", for an ID that names no node: SendCommand refuses it
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(resource);
        String partition = requestContext.getPartition() == null
                ? AwsRegions.partitionFor(region) : requestContext.getPartition();
        if (!region.equals(arn.region()) || !accountId.equals(arn.accountId())
                || !partition.equals(arn.partition())) {
            return conditions;
        }
        if ("ec2".equals(arn.service()) && arn.resource().startsWith(Ec2ResourceType.INSTANCE.prefix())) {
            String instance = arn.resource().substring(Ec2ResourceType.INSTANCE.prefix().length());
            addResourceTags(conditions, instance);
            new LinkedHashMap<>(conditions).forEach((key, value) -> {
                if (key.startsWith(RESOURCE_TAG_PREFIX)) {
                    conditions.put("ssm:resourceTag/" + key.substring(RESOURCE_TAG_PREFIX.length()), value);
                }
            });
        } else if ("ssm".equals(arn.service()) && arn.resource().startsWith(SsmResourceType.DOCUMENT.prefix())
                && ssmService != null && ssmService.isResolvable()) {
            try {
                ssmService.get().listDocumentTags(arn.resource().substring(SsmResourceType.DOCUMENT.prefix().length()), region)
                        .forEach((key, value) -> conditions.put(RESOURCE_TAG_PREFIX + key, List.of(value)));
            } catch (AwsException expected) {
                if (!"InvalidResourceId".equals(expected.getErrorCode())) {
                    throw expected;
                }
                // Missing documents have no tags; the handler retains its normal not-found response.
            }
        }
        return conditions;
    }

    private Map<String, List<String>> ecrPreviewConditionContext(String action, ContainerRequestContext ctx) {
        if (!("ecr:StartLifecyclePolicyPreview".equals(action) || "ecr:GetLifecyclePolicyPreview".equals(action))
                || ecrService == null || !ecrService.isResolvable()) {
            return null;
        }
        JsonNode body = bufferedJsonBody(ctx);
        if (body == null) {
            return null;
        }
        String region = requestContext.getRegion() == null ? config.defaultRegion() : requestContext.getRegion();
        Map<String, String> tags = ecrService.get().lifecyclePreviewTags(JsonNodes.asText(body.path("repositoryName"), null),
                JsonNodes.asText(body.path("registryId"), null), region);
        Map<String, List<String>> conditions = new LinkedHashMap<>();
        tags.forEach((key, value) -> {
            if (key != null && value != null) {
                conditions.put("aws:ResourceTag/" + key, List.of(value));
                conditions.put("ecr:ResourceTag/" + key, List.of(value));
            }
        });
        return conditions;
    }

    private Map<String, List<String>> driftConditionContext(String action, ContainerRequestContext ctx) {
        if (!CloudFormationDriftService.handles(action)
                || "cloudformation:DescribeStackDriftDetectionStatus".equals(action)
                || driftService == null || !driftService.isResolvable()) {
            return null;
        }
        String account = requestContext.getAccountId() == null ? config.defaultAccountId() : requestContext.getAccountId();
        String region = requestContext.getRegion() == null ? config.defaultRegion() : requestContext.getRegion();
        CloudFormationDriftSnapshot stack = driftService.get().authorizationTarget(
                formParameters(ctx).get("StackName"), region, account);
        Map<String, List<String>> context = new LinkedHashMap<>();
        stack.tags().forEach((key, value) -> context.put("aws:ResourceTag/" + key, List.of(value)));
        return context;
    }

    private Map<String, List<String>> accountRegionConditionContext(String action, ContainerRequestContext ctx) {
        if (!("account:EnableRegion".equals(action) || "account:DisableRegion".equals(action)
                || "account:GetRegionOptStatus".equals(action))) {
            return null;
        }
        JsonNode body = PassedRoles.jsonBody(ctx);
        Map<String, List<String>> conditions = new LinkedHashMap<>();
        for (String key : RequestConditionKeys.requestKeys(action)) {
            for (String member : RequestConditionKeys.members(action, key)) {
                JsonNode value = body == null ? null : body.get(member);
                if (value != null && value.isString()) {
                    putIfPresent(conditions, key, value.stringValue());
                }
            }
        }
        return conditions.isEmpty() ? null : conditions;
    }


    /**
     * The tags a CloudWatch Logs call asks to attach or remove, read as its handler reads them: a tagged
     * {@code CreateLogGroup}'s and a {@code TagResource}'s {@code tags} as {@code aws:RequestTag/<key>} and
     * {@code aws:TagKeys}, an {@code UntagResource}'s {@code tagKeys} as {@code aws:TagKeys}. The tags of what the
     * request names come from Logs' {@link StoredResourceArns}, as for every namespace the table reads.
     */
    private Map<String, List<String>> logsConditionContext(String action, ContainerRequestContext ctx) {
        // Stream creation/deletion has no resource tags; the generated table owns those checks.
        if (!("logs:PutLogEvents".equals(action)
                || LogGroupTagTarget.supports(action) || LogTransformerTarget.supports(action)
                || "logs:CreateLogGroup".equals(action) || "logs:DeleteLogGroup".equals(action)
                || "logs:PutRetentionPolicy".equals(action) || "logs:DeleteRetentionPolicy".equals(action)
                || "logs:CreateExportTask".equals(action))) {
            return null;
        }
        JsonNode body = bufferedJsonBody(ctx);
        if (body == null) {
            return null;
        }
        if ("logs:CreateLogGroup".equals(action)) {
            JsonNode tags = body.path("tags");
            if (!tags.isObject() || tags.isEmpty()) {
                return null;
            }
            Map<String, List<String>> conditions = new LinkedHashMap<>();
            List<String> keys = new ArrayList<>();
            tags.properties().forEach(entry -> {
                keys.add(entry.getKey());
                conditions.put("aws:RequestTag/" + entry.getKey(), List.of(JsonNodes.asText(entry.getValue())));
            });
            conditions.put("aws:TagKeys", keys);
            return conditions;
        }
        String region = requestContext.getRegion() == null ? config.defaultRegion() : requestContext.getRegion();
        Map<String, List<String>> conditions = new LinkedHashMap<>();
        boolean direct = LogGroupTagTarget.supports(action);
        if ("logs:TagResource".equals(action) && body.path("tags").isObject()) {
            List<String> keys = new ArrayList<>();
            body.path("tags").properties().iterator().forEachRemaining(entry -> {
                keys.add(entry.getKey());
                conditions.put(REQUEST_TAG_PREFIX + entry.getKey(), List.of(JsonNodes.asText(entry.getValue())));
            });
            if (!keys.isEmpty()) {
                conditions.put("aws:TagKeys", keys);
            }
        } else if ("logs:UntagResource".equals(action)) {
            List<String> keys = new ArrayList<>();
            body.path("tagKeys").forEach(key -> keys.add(JsonNodes.asText(key)));
            if (!keys.isEmpty()) {
                conditions.put("aws:TagKeys", keys);
            }
        }
        if (logsService == null || !logsService.isResolvable()) {
            return conditions.isEmpty() ? null : conditions;
        }
        String taggedArn = JsonNodes.asText(body.path("resourceArn"));
        if (direct && (CloudWatchLogsDeliveryService.isDeliveryResourceArn(taggedArn)
                || CloudWatchLogsAnomalyDetectorService.isAnomalyDetectorArn(taggedArn)
                || AwsArnUtils.isArnFor(taggedArn, "logs")
                && AwsArnUtils.parse(taggedArn).resource().startsWith(CloudWatchLogsResourceType.DESTINATION.prefix()))) {
            // A destination, delivery resource or anomaly detector is no log group; its own table-backed tags apply.
            return conditions.isEmpty() ? null : conditions;
        }
        String group = direct ? logsService.get().resolveTagTarget(JsonNodes.asText(body.path("resourceArn")), region).name()
                : JsonNodes.asText(body.path("logGroupName"));
        if (LogTransformerTarget.supports(action)) {
            group = logsService.get().resolveTransformerTarget(JsonNodes.asText(body.path("logGroupIdentifier")), region).name();
        }
        Map<String, String> tags;
        try {
            tags = "logs:CreateExportTask".equals(action)
                        ? logsService.get().readLogExportTags(requestContext.getAccountId() == null
                                ? config.defaultAccountId() : requestContext.getAccountId(), region, group)
                        : logsService.get().listTagsLogGroup(group, region);
        } catch (AwsException e) {
            if (!"ResourceNotFoundException".equals(e.getErrorCode())) {
                throw e;
            }
            // Leave the handler to report a missing group; unexpected lookup errors must not hide a deny.
            return conditions.isEmpty() ? null : conditions;
        }
        if (tags == null || tags.isEmpty()) {
            return conditions.isEmpty() ? null : conditions;
        }
        tags.forEach((key, value) -> conditions.put(RESOURCE_TAG_PREFIX + key,
                List.of(value == null ? "" : value)));
        return conditions;
    }

    private Map<String, List<String>> privateCaConditionContext(String action, ContainerRequestContext ctx) {
        JsonNode body = bufferedJsonBody(ctx);
        if (body == null) {
            return null;
        }
        Map<String, List<String>> conditions = new LinkedHashMap<>();
        if (privateAuthorities != null && privateAuthorities.isResolvable()
                && body.path("CertificateAuthorityArn").isString()) {
            String authority = body.path("CertificateAuthorityArn").stringValue();
            inArnScope(authority, () -> privateAuthorities.get().storedTags(authority))
                    .forEach((key, value) -> conditions.put(RESOURCE_TAG_PREFIX + key, List.of(value)));
        }
        if ("acm-pca:IssueCertificate".equals(action)) {
            RequestConditionSpelling certificates = requestConditionSpelling("acm-pca");
            if (certificates != null) {
                String region = requestContext.getRegion() == null ? config.defaultRegion() : requestContext.getRegion();
                conditions.putAll(certificates.made(action, body, AwsPartitions.forRegion(region).map(AwsPartition::id)
                        .orElseGet(() -> RegionResolver.effectivePartition(
                                config.defaultRegion(), config.partitions().id()))));
            }
        }
        return conditions.isEmpty() ? null : conditions;
    }

    /**
     * {@code members} with each key the request holds by the API it reached the service by
     * ({@link RequestConditionKeys#apiValues}), where its members give that key none: a request of SES's API v2 holds
     * {@code ses:ApiVersion} {@code 2}, and one of its API v1 {@code 1}. The API is the one its route or its Query form
     * names ({@link RequestResources#requestApi}), never a member a caller adds, read as its members are read
     * ({@link #apiReads}): a v1 request declaring v2's API version in its form, or none, is run by v1's handler and
     * holds {@code 1}. {@code members} as they are where the request's API is not known or the table gives none.
     */
    private static Map<String, List<String>> withApiConditions(Map<String, List<String>> members, String action,
                                                               String operation, ContainerRequestContext ctx) {
        Map<String, Map<String, String>> values = RequestConditionKeys.apiValues(
                RequestConditionKeys.entry(action, operation));
        if (values.isEmpty() || operation == null) {
            return members;
        }
        Set<String> apis = new LinkedHashSet<>();
        values.values().forEach(byApi -> apis.addAll(byApi.keySet()));
        Predicate<String> reads = apiReads(apis, RequestResources.requestApi(operation, ctx), ctx);
        if (reads == null) {
            return members;
        }
        Map<String, List<String>> conditions = members == null ? new LinkedHashMap<>() : new LinkedHashMap<>(members);
        values.forEach((key, byApi) -> byApi.forEach((named, value) -> {
            if (reads.test(named)) {
                conditions.putIfAbsent(key, List.of(value));
            }
        }));
        return conditions.isEmpty() ? null : conditions;
    }

    /**
     * The condition keys of the request a service makes to IAM to create {@code created}, a service-linked role an
     * operation has it create as the caller: those its members carry as IAM reads them from a request it receives
     * ({@link #iamRequestConditions}, {@code iam:AWSServiceName}), the ones every call a service makes for its
     * caller holds ({@link #putForwardedCallValues}), and the service creating the role, which the request is called
     * via ({@link #putForwardingService}). The filter deciding the role for the signer of a request and a service
     * deciding it for a role it acts as both read them here.
     */
    public Map<String, List<String>> createdRoleConditions(IamAuthorizedActions.CreatedRole created) {
        Map<String, List<String>> conditions = new HashMap<>(iamRequestConditions(created.action(),
                created.request()));
        putForwardedCallValues(conditions);
        putForwardingService(conditions, created.endpoint());
        return conditions;
    }

    /**
     * The condition keys an IAM request for {@code action} carries in its members, each read from the member of
     * {@code request} holding it, as from the form of a request IAM receives: {@code iam:AWSServiceName} from the
     * {@code AWSServiceName} of a request a service makes to create its service-linked role.
     */
    public Map<String, List<String>> iamRequestConditions(String action, Map<String, String> request) {
        Map<String, List<String>> conditions = new LinkedHashMap<>();
        IamConditionKeys.members(action).forEach((key, member) -> {
            String value = request.get(member);
            if (value != null) {
                conditions.put(key, List.of(value));
            }
        });
        return conditions;
    }

    private Map<String, List<String>> iamConditionContext(String action, ContainerRequestContext ctx) {
        return iamConditions(action, () -> formParameters(ctx));
    }

    /**
     * The {@code iam:} keys of a request to IAM with the Query parameters {@code parameters}, read only for an action
     * that has any: from its members, as {@code iam:PolicyARN}, and from the role or user it names, found in the
     * account the request is made in, as {@code iam:ResourceTag/<key>}, with those IAM makes from the whole of it
     * ({@link RequestConditionSpelling#madeOfForm}). Null when it gives none.
     */
    private Map<String, List<String>> iamConditions(String action, Supplier<Map<String, String>> parameters) {
        Map<String, String> members = IamConditionKeys.members(action);
        Map<String, String> targets = IamConditionKeys.targets(action);
        Map<String, IamConditionKeys.MapKeyPart> mapKeyParts = IamConditionKeys.mapKeyParts(action);
        RequestConditionSpelling spelling = requestConditionSpelling("iam");
        Map<String, List<String>> made = spelling == null ? Map.of() : spelling.madeOfForm(action, parameters);
        if (members.isEmpty() && targets.isEmpty() && mapKeyParts.isEmpty()) {
            return made.isEmpty() ? null : new LinkedHashMap<>(made);
        }
        Map<String, String> form = parameters.get();
        Map<String, List<String>> conditions = iamRequestConditions(action, form);
        targets.forEach((key, target) -> {
            if (key.contains("${TagKey}")) {
                Map<String, String> tags = storedTargetValue(target, form.get(target), IamRole::getTags, IamUser::getTags);
                if (tags != null) {
                    tags.forEach((tag, value) -> conditions.put(key.replace("${TagKey}", tag), List.of(value)));
                }
            } else {
                String value = storedTargetValue(target, form.get(target),
                        IamRole::getPermissionsBoundaryArn, IamUser::getPermissionsBoundaryArn);
                if (value != null) {
                    conditions.put(key, List.of(value));
                }
            }
        });
        if (!mapKeyParts.isEmpty()) {
            addIamMapKeyParts(conditions, form, mapKeyParts);
        }
        made.forEach(conditions::putIfAbsent);
        return conditions.isEmpty() ? null : conditions;
    }

    /**
     * The keys a request takes from a part of each key of a map it carries, as the table gives them from the format the
     * API reference gives the map's keys: {@code iam:AccountPropertyNamespaces} is the {@code Namespace} of each
     * {@code PutAccountProperties} {@code Properties} key, "each key uses the format Namespace/PropertyName". A key not
     * in the format names nothing, and a part two keys share is named once.
     */
    private static void addIamMapKeyParts(Map<String, List<String>> conditions, Map<String, String> form,
                                          Map<String, IamConditionKeys.MapKeyPart> mapKeyParts) {
        MultivaluedMap<String, String> parameters = queryParameters(form);
        mapKeyParts.forEach((key, part) -> {
            List<String> values = new ArrayList<>();
            for (AwsQueryLists.IndexedMember entry : AwsQueryLists.members(parameters, part.member(), "entry")) {
                String mapKey = form.get(entry.prefix() + "." + part.keyMember());
                String value = mapKey == null ? null : part.of(mapKey);
                if (value != null && !values.contains(value)) {
                    values.add(value);
                }
            }
            if (!values.isEmpty()) {
                conditions.put(key, values);
            }
        });
    }

    /** A Query request's flat form as the parameters the Query list readers take. */
    private static MultivaluedMap<String, String> queryParameters(Map<String, String> form) {
        MultivaluedMap<String, String> parameters = new MultivaluedHashMap<>();
        form.forEach(parameters::putSingle);
        return parameters;
    }

    private <T> T storedTargetValue(String target, String name,
                                    Function<IamRole, T> roleValue, Function<IamUser, T> userValue) {
        if (name == null || !iamService.isResolvable()) {
            return null;
        }
        String account = requestContext.getAccountId();
        return switch (target) {
            case "RoleName" -> iamService.get().findRole(account, name).map(roleValue).orElse(null);
            case "UserName" -> iamService.get().findUser(account, name).map(userValue).orElse(null);
            default -> throw new IllegalStateException("Unknown IAM condition key target: " + target);
        };
    }

    /**
     * The contexts a Query request for {@code action} is checked in by a policy the operation evaluates itself, as STS
     * does the trust policy of the role an AssumeRole names: {@code context} with each key the request condition key
     * table reads from the request's members ({@code sts:RoleSessionName}, {@code sts:ExternalId}), once for each set
     * of tags the tag-on-create table reads from it, with that set's tags as {@code aws:RequestTag/<key>} and
     * {@code aws:TagKeys}, as the enforcement filter checks the caller's own policies; once with the member keys alone
     * when it carries none. A repeated parameter keeps its first value, as a Query handler reads it, and a list gives
     * each of its members ({@link #formValues}), as {@code sts:TransitiveTagKeys} does.
     */
    public static List<Map<String, List<String>>> requestContextsOfForm(String action,
                                                                        MultivaluedMap<String, String> params,
                                                                        Map<String, List<String>> context) {
        Map<String, String> form = firstValues(params);
        Map<String, List<String>> withMembers = new HashMap<>(context);
        Map<String, List<String>> members = requestConditions(action,
                member -> formValues(form, member.startsWith("?") ? member.substring(1) : member),
                NOTHING_FILLED, member -> false, NAMING_NOTHING, FINDING_NOTHING, null);
        if (members != null) {
            withMembers.putAll(members);
        }
        return withRequestTags(withMembers, TagOnCreate.ofForm(action, form).filter(TagOnCreate.Tagging::requestTags)
                .map(TagOnCreate::requestTagContexts).orElse(List.of()));
    }

    /** The namespace's registered spelling and execution defaults for a backend operation's input. */
    public RequestConditionSpelling requestConditionSpellingFor(String operation) {
        if (operation == null || operation.indexOf(':') < 1) {
            return null;
        }
        String action = requestAction(operation);
        return requestConditionSpelling(action.substring(0, action.indexOf(':')));
    }

    /**
     * As {@link #requestConditionsOfBody(String, JsonNode, RequestConditionSpelling, String, String, String)}, with no
     * key given the ARN of a resource the input names by its ID or name.
     */
    public static Map<String, List<String>> requestConditionsOfBody(String operation, JsonNode body,
                                                                     RequestConditionSpelling spelling) {
        return requestConditionsOfBody(operation, body, spelling, FINDING_NOTHING);
    }

    /**
     * The generated condition keys of an SDK input, including members carried outside the wire body. A key holding the
     * ARN of a resource the input gives by its ID or its name ({@link RequestConditionKeys#placedResource}) holds the
     * one of that resource in {@code region} of {@code accountId}, those of the request. With the keys of what its
     * service makes from the whole of it ({@link RequestConditionSpelling#made}).
     */
    public static Map<String, List<String>> requestConditionsOfBody(String operation, JsonNode body,
                                                                    RequestConditionSpelling spelling,
                                                                    String partition, String region,
                                                                    String accountId) {
        Map<String, List<String>> given = requestConditionsOfBody(operation, body, spelling,
                new ValueArns(FINDING_NOTHING.found(), idArns(partition, region, accountId)));
        Map<String, List<String>> made = spelling == null || body == null ? Map.of()
                : spelling.made(requestAction(operation), body, partition);
        if (made.isEmpty()) {
            return given;
        }
        Map<String, List<String>> conditions = new LinkedHashMap<>(made);
        conditions.putAll(given);
        return Map.copyOf(conditions);
    }

    private static Map<String, List<String>> requestConditionsOfBody(String operation, JsonNode body,
                                                                     RequestConditionSpelling spelling,
                                                                     ValueArns valueArns) {
        String entry = RequestConditionKeys.entry(requestAction(operation), operation);
        JsonNode json = body == null || spelling == null ? body : spelling.requestBody(body);
        Set<String> unselected = RequestResources.unselectedOfBody(operation, body);
        BiFunction<String, String, JsonNode> documents = documents(entry, spelling);
        Function<String, List<String>> values = member -> {
            String input = RequestConditionKeys.inputMember(entry, member);
            if (json == null || unselected.contains(input)) {
                return List.of();
            }
            JsonNode held = jsonAt(json, input);
            if (held.isArray() && RequestConditionKeys.memberSeparator(entry, member) != null) {
                return separated(entry, member, listElements(held), true);
            }
            return separated(entry, member, memberValues(json, input,
                    "boolean".equals(RequestConditionKeys.type(entry, member)),
                    (ignored, text) -> documents.apply(member, text)), held.isString());
        };
        Function<String, Map<String, List<String>>> filled = member -> {
            String input = RequestConditionKeys.inputMember(entry, member);
            return json == null || unselected.contains(input) ? Map.of()
                    : filledValues(json, input, "boolean".equals(RequestConditionKeys.type(entry, member)));
        };
        Predicate<String> has = member -> {
            String input = RequestConditionKeys.inputMember(entry, member);
            return json != null && !unselected.contains(input) && json.hasNonNull(input);
        };
        Map<String, List<String>> conditions = requestConditions(entry,
                member -> formattedValues(entry, member, values), filled, has, NAMING_NOTHING, valueArns, spelling);
        return conditions == null ? Map.of() : Map.copyOf(conditions);
    }

    /**
     * The condition keys a request for {@code action} reads from a field of each entry of a list AWS authorizes entry by
     * entry ({@link RequestConditionKeys#entryList}: PutEvents' {@code events:source}, from {@code Entries.*.Source}),
     * which a check of one entry holds that entry's value of alone; empty for an action of no such list. The one
     * definition the direct request, an integration's call and a state machine's task all read entries by.
     */
    public static Set<String> entryKeys(String action) {
        return RequestConditionKeys.entryKeys(action);
    }

    /**
     * Whether {@code key}, in any letter case, is a key read from a request that AWS's Service Reference types as
     * holding one value ({@code String}), not a list of them ({@code ArrayOfString}).
     */
    public static boolean holdsOneValue(String key) {
        return RequestConditionKeys.holdsOneValue(key);
    }

    /**
     * The generated condition keys of an SDK input whose entries AWS authorizes one by one
     * ({@link RequestConditionKeys#entryList}: PutEvents' {@code Entries}), one set for each entry in order: the input
     * with that entry alone in its list, read as {@link #requestConditionsOfBody} reads it, so the keys read from an
     * entry's fields ({@code events:source}, {@code events:detail-type}) hold that entry's values alone, as
     * {@link #requestContexts} gives the same request's entries. Empty for an operation of no such list, or an
     * input that has none.
     */
    public static List<Map<String, List<String>>> requestConditionsOfEntries(String operation, JsonNode body,
                                                                             RequestConditionSpelling spelling) {
        String list = RequestConditionKeys.entryList(RequestConditionKeys.entry(requestAction(operation), operation));
        JsonNode entries = list == null || body == null ? null : body.path(list);
        if (!(body instanceof ObjectNode request) || entries == null || !entries.isArray()) {
            return List.of();
        }
        List<Map<String, List<String>>> each = new ArrayList<>();
        for (JsonNode entry : entries) {
            ObjectNode alone = request.deepCopy();
            alone.putArray(list).add(entry);
            each.add(requestConditionsOfBody(operation, alone, spelling));
        }
        return List.copyOf(each);
    }

    /**
     * The same generated condition keys read from the original flat Query parameters, with those the service makes from
     * the whole request ({@link RequestConditionSpelling#madeOfForm}).
     */
    public static Map<String, List<String>> requestConditionsOfForm(String operation, Map<String, String> form,
                                                                     RequestConditionSpelling spelling) {
        String entry = RequestConditionKeys.entry(requestAction(operation), operation);
        Set<String> unselected = RequestResources.unselectedOfForm(operation, form);
        Function<String, List<String>> values = member -> {
            String name = member.startsWith("?") ? member.substring(1) : member;
            return member.startsWith("/") || member.startsWith("^") || unselected.contains(name) ? List.of()
                    : typedFormValues(entry, form, name);
        };
        Map<String, List<String>> conditions = requestConditions(entry,
                member -> formattedValues(entry, member, values), NOTHING_FILLED, member -> false, NAMING_NOTHING,
                FINDING_NOTHING, spelling);
        Map<String, List<String>> made = spelling == null ? Map.of()
                : spelling.madeOfForm(requestAction(operation), () -> form);
        if (made.isEmpty()) {
            return conditions == null ? Map.of() : Map.copyOf(conditions);
        }
        Map<String, List<String>> all = new LinkedHashMap<>(made);
        all.putAll(conditions == null ? Map.of() : conditions);
        return Map.copyOf(all);
    }

    /** The generated request keys carried in HTTP headers for one action. */
    public static Map<String, List<String>> requestConditionsOfHeaders(String action,
                                                                         Function<String, String> header) {
        Map<String, List<String>> conditions = requestConditions(action,
                member -> member.startsWith("^") ? header.apply(member.substring(1)) : null);
        return conditions == null ? Map.of() : Map.copyOf(conditions);
    }

    private static String requestAction(String operation) {
        return IamAuthorizedActions.actionOf(operation);
    }

    /**
     * {@code contexts}, those of the part of an operation checked as {@code action}, each with every key the request
     * condition key table gives the part whether the operation's parts are checked on the same resource, from the
     * resources each of {@code parts} is checked on: {@code kms:ReEncryptOnSameKey}, {@code true} where a ReEncrypt's
     * destination key is the key its ciphertext was encrypted under. As they are where the part takes no such key, or
     * where the operation has fewer than two parts or one is checked on no one resource it names.
     */
    public static List<Map<String, List<String>>> withSameResourceKeys(List<Map<String, List<String>>> contexts,
                                                                       String action, List<List<String>> parts) {
        List<String> keys = RequestConditionKeys.sameResourceKeys(action);
        if (keys.isEmpty() || parts.size() < 2) {
            return contexts;
        }
        Set<String> resources = new LinkedHashSet<>();
        for (List<String> part : parts) {
            if (part.size() != 1 || "*".equals(part.getFirst())) {
                return contexts;
            }
            resources.add(part.getFirst());
        }
        List<String> same = List.of(String.valueOf(resources.size() == 1));
        List<Map<String, List<String>>> found = new ArrayList<>();
        for (Map<String, List<String>> context : contexts) {
            Map<String, List<String>> with = context == null ? new HashMap<>() : new HashMap<>(context);
            keys.forEach(key -> with.put(key, same));
            found.add(with);
        }
        return found;
    }

    /**
     * The tags a request passes as the keys it carries them as, {@code aws:RequestTag/<key>} and {@code aws:TagKeys},
     * written as the caller's own policies read a tagged create's: for a trust policy an operation reads itself with
     * tags that arrive outside the request's members, an assertion's or a token's. Empty for no tags.
     */
    public static Map<String, List<String>> requestTagKeys(Map<String, String> tags) {
        return tags == null || tags.isEmpty() ? Map.of() : TagOnCreate.requestTagContext(tags);
    }

    /** {@link #requestTagKeys(Map)}, with the tags also under each of {@code action}'s {@link #ownRequestTagKeys}. */
    public static Map<String, List<String>> requestTagKeys(String action, Map<String, String> tags) {
        Map<String, List<String>> keys = new HashMap<>(requestTagKeys(tags));
        if (tags != null) {
            ownRequestTagKeys(action).forEach(prefix ->
                    tags.forEach((key, value) -> keys.put(prefix + key, List.of(value))));
        }
        return keys;
    }

    /**
     * {@link #requestTagKeys(Map)} for {@code action}, the create {@code operation} or a tagging action it needs, on
     * {@code made}, a resource a service is about to make with {@code tags} and checks itself: the tags also as the
     * resource's own ({@code aws:ResourceTag/<key>} and the service's own key for them) where AWS decides on the
     * request with them so. Each of the contexts given must be allowed: there are two where AWS isn't known to give a
     * create the service's own key.
     */
    public static List<Map<String, List<String>>> madeTagKeys(String operation, String action, String made,
                                                              Map<String, String> tags) {
        Map<String, List<String>> keys = requestTagKeys(tags);
        return keys.isEmpty() ? List.of(keys) : TagOnCreate.ofMade(operation, action, made, keys);
    }

    /**
     * The keys of its namespace {@code action} takes a request's tags as beside {@code aws:RequestTag/<key>}, as
     * prefixes: {@code rds:req-tag/} for {@code rds:AddTagsToResource}. None for most.
     */
    public static List<String> ownRequestTagKeys(String action) {
        return TagOnCreateMembers.table().requestTagKeys(action);
    }

    /**
     * The tagging actions the generated tag-on-create table gives {@code operation} for the tags its request passes,
     * every one of which it needs ({@code sts:TagSession} for an AssumeRole), or none for an operation it gives none.
     */
    public static List<String> taggingActions(String operation) {
        TagOnCreateMembers.Entry entry = TagOnCreateMembers.of(operation);
        return entry == null ? List.of() : entry.tagging();
    }

    /**
     * Whether the request names {@code member}: a Query form's parameter, or a JSON body's top-level member.
     */
    static boolean namesMember(ContainerRequestContext ctx, String member) {
        if (formParameters(ctx).containsKey(member)) {
            return true;
        }
        JsonNode body = PassedRoles.jsonBody(ctx);
        return body != null && body.has(member);
    }

    /**
     * The values the request gives the member at {@code member}, spelled as the request condition key table spells it:
     * {@code ?name} a query parameter, {@code ^Name} a header, {@code /label} the label of the route the request
     * matches, and a bare name a Query form's parameter, or those a path into its lists names ({@link #formValues}), or
     * a JSON body's member. A query parameter or a header gives
     * the one value a handler binding it reads, the first of a repeated parameter, and none when it is blank, as a
     * handler takes a blank one for none (CodeArtifact's {@code duration}). Empty when the request names none.
     */
    public static List<String> requestValues(String credentialScope, String member, ContainerRequestContext ctx) {
        String name = member.startsWith("?") || member.startsWith("^") || member.startsWith("/")
                ? member.substring(1) : member;
        if (member.startsWith("?")) {
            return bound(ctx.getUriInfo() == null ? null : ctx.getUriInfo().getQueryParameters().getFirst(name));
        }
        if (member.startsWith("^")) {
            return bound(RequestResources.headerValue(ctx, name));
        }
        if (member.startsWith("/")) {
            return Optional.ofNullable(IamActionRegistry.pathLabels(credentialScope, ctx).get(name)).map(List::of)
                    .orElse(List.of());
        }
        List<String> form = formValues(formParameters(ctx), name);
        return form.isEmpty() ? bodyValues(name, PassedRoles.jsonBody(ctx)) : form;
    }

    /**
     * The values a JSON request {@code body} gives the member at {@code member}, a path into it, for a request that is
     * not an HTTP request of its own. A query parameter, a header or a label of a URI, as {@link #requestValues}
     * spells one, is no member of a body, so it gives none.
     */
    public static List<String> bodyValues(String member, JsonNode body) {
        return body == null ? List.of() : memberValues(body, member, false, JSON_DOCUMENTS);
    }

    /** The value a handler binding a parameter reads: none for one absent or blank. */
    private static List<String> bound(String value) {
        return value == null || value.isBlank() ? List.of() : List.of(value);
    }

    /**
     * {@code context} with each key the request condition key table reads for {@code action} from {@code member}
     * taking {@code value} where the context has none of its own, for a value the request does not name but its caller
     * carries: a chained AssumeRole's source identity, for which "both the aws:SourceIdentity and sts:SourceIdentity
     * keys are present in the request context".
     */
    public static Map<String, List<String>> withCarriedMember(Map<String, List<String>> context, String action,
                                                              String member, String value) {
        Map<String, List<String>> carried = context == null ? new HashMap<>() : new HashMap<>(context);
        for (String key : RequestConditionKeys.requestKeys(action)) {
            if (RequestConditionKeys.members(action, key).contains(member)) {
                // A key the table maps the member's value for takes the mapped value, as it does from a request.
                Map<String, String> taken = RequestConditionKeys.memberValues(action, key);
                String held = taken.isEmpty() ? value : taken.get(value);
                if (held != null) {
                    carried.putIfAbsent(key, List.of(held));
                }
            }
        }
        return carried;
    }

    /**
     * {@code context} with each key the request condition key table reads for {@code action}, or for an operation it
     * gives apart as {@code <namespace>:<Operation>}, from the query parameter {@code parameter}, taking {@code value}
     * ({@link #withCarriedMember}), for a request a service makes itself, which no HTTP request carries:
     * {@code s3:versionid} of an {@code s3:GetObjectVersion} naming a {@code versionId}, {@code s3:prefix} of a
     * ListObjectsV2 naming a {@code prefix}.
     */
    public static Map<String, List<String>> withQueryParameter(Map<String, List<String>> context, String action,
                                                               String parameter, String value) {
        return withCarriedMember(context, action, "?" + parameter, value);
    }

    /**
     * The value {@code context} holds for a key the request condition key table reads for {@code action} from the
     * query parameter {@code parameter}, as {@link #withQueryParameter} puts it; null for none.
     */
    public static String queryParameterValue(Map<String, List<String>> context, String action, String parameter) {
        for (String key : RequestConditionKeys.requestKeys(action)) {
            if (RequestConditionKeys.members(action, key).contains("?" + parameter)) {
                List<String> values = conditionValues(context, key);
                if (!values.isEmpty()) {
                    return values.getFirst();
                }
            }
        }
        return null;
    }

    /**
     * The keys the request condition key table reads for {@code entry}, an action or an operation it gives apart as
     * {@code <namespace>:<Operation>} ({@link RequestConditionKeys#entry}), from the headers of its request (its
     * {@code ^<header>} members), each header's value read through {@code header}, null or blank for one not sent;
     * empty when none is. {@code foundOnly} keeps those alone whose value names a resource the table finds by it
     * ({@link RequestConditionKeys#foundResource}): the KMS key an S3 object creation names, which S3 finds in the
     * bucket's Region rather than the request's. For a caller holding the values of the headers wherever they came
     * from: a browser POST's form fields, which the S3 POST Object page says are the headers of the operation its
     * fields are ({@link IamAuthorizedActions#postObjectFields}), and the encryption an upload recorded when it was
     * created.
     */
    public static Map<String, List<String>> headerConditions(String entry, boolean foundOnly,
                                                             Function<String, String> header) {
        Map<String, List<String>> conditions = new HashMap<>();
        for (String key : RequestConditionKeys.requestKeys(entry)) {
            if (foundOnly && RequestConditionKeys.foundResource(entry, key) == null) {
                continue;
            }
            for (String member : RequestConditionKeys.members(entry, key)) {
                String value = member.startsWith("^") ? header.apply(member.substring(1)) : null;
                if (value != null && !value.isBlank()) {
                    conditions = withCarriedMember(conditions, entry, member, value);
                }
            }
        }
        if (foundOnly) {
            // A member another key reads too gives that key its value as well; it is the request's reading's to give.
            conditions.keySet().removeIf(key -> RequestConditionKeys.foundResource(entry, key) == null);
        }
        return conditions;
    }

    /**
     * The context once for each set of tags the request carries, with that set's keys where the context has
     * none of its own, so each resource's tags are checked apart; the context alone when it carries none.
     */
    static List<Map<String, List<String>>> withRequestTags(Map<String, List<String>> context,
                                                           List<Map<String, List<String>>> requestTags) {
        List<Map<String, List<String>>> contexts = new ArrayList<>();
        if (requestTags.isEmpty()) {
            contexts.add(context);
        }
        for (Map<String, List<String>> tags : requestTags) {
            Map<String, List<String>> withTags = context == null ? new HashMap<>() : new HashMap<>(context);
            tags.forEach(withTags::putIfAbsent);
            contexts.add(withTags);
        }
        return contexts;
    }

    /**
     * The keys a request for {@code action} carries in its own members, such as an OpenTunnel remotePort, read
     * through {@code parameter} from the table in {@code request-condition-keys.json}; null when it carries none. The
     * table names a member of the query string by {@code ?} and the parameter's name, which is what {@code parameter}
     * is given.
     */
    static Map<String, List<String>> requestConditions(String action, Function<String, String> parameter) {
        return requestConditions(action, member -> {
            String value = parameter.apply(member.startsWith("?") ? member.substring(1) : member);
            return value == null ? List.of() : List.of(value);
        }, NOTHING_FILLED, member -> false, NAMING_NOTHING, FINDING_NOTHING, null);
    }

    /**
     * As {@link #requestConditions(String, Function)}, for a request already read into its members, each with its
     * values; empty when it carries none.
     */
    static Map<String, List<String>> requestConditions(String action, Map<String, List<String>> members) {
        Map<String, List<String>> carried = requestConditions(action,
                member -> members.getOrDefault(member.startsWith("?") ? member.substring(1) : member, List.of()),
                NOTHING_FILLED, member -> false, NAMING_NOTHING, FINDING_NOTHING, null);
        return carried == null ? Map.of() : carried;
    }

    /**
     * The keys a request for {@code action} carries in its own members, such as a Redshift DbUser, the record names
     * of a Route 53 change batch or an EKS cluster's endpoint access, read as its namespace's protocol carries them
     * (a Query form, an XML, JSON or CBOR body), from the table in {@code request-condition-keys.json}; null when it
     * carries none, or is sent in a protocol no reader here reads yet. A namespace botocore models in
     * smithy-rpc-v2-cbor can take awsJson and Query beside it, as CloudWatch does, so its request is read in the one
     * it arrives in. A member left out, or given a JSON null, names nothing unless its service supplies an execution
     * default through {@link RequestConditionSpelling#requestBody}; an update takes no value from what the resource
     * already has. A member of the query string ({@code ?name}) is read from it in any protocol, one of
     * the URI's path ({@code /label}, EKS's DisassociateAccessPolicy {@code policyArn}) from the label of the route
     * the request matches ({@link IamActionRegistry#pathLabels}), decoded, and one in a header ({@code ^Name},
     * SageMaker Runtime's {@code X-Amzn-SageMaker-Target-Model}) from that header, in any protocol. A key holding a
     * variable is read from a JSON or CBOR body alone, under the name each entry or element its member steps through
     * fills it with ({@link #filledValues}). An operation AWS authorizes under another action's name is read from the
     * members the table gives it apart, where it does ({@link RequestConditionKeys#entry}): Converse's guardrail, in
     * its body. A request a documented route takes ({@link #readNoMembers}) gives a member only where
     * its route locates it, so S3 Tables' Iceberg routes give {@code s3tables:namespace} the path's
     * {@code {namespace}}, never a query parameter the caller adds. A key holding an ARN whose member names its
     * resource by a name or an id ({@link RequestConditionKeys#arnResource}) holds the ARN the request names that
     * resource by, as {@link RequestResources} reads it: {@code ecs:cluster} the ARN of the cluster an ECS request
     * names, {@code secretsmanager:SecretId} that of the secret Secrets Manager holds under the name given.
     */
    private Map<String, List<String>> requestMemberConditions(String credentialScope, String action,
                                                              String operation, ContainerRequestContext ctx) {
        String entry = RequestConditionKeys.entry(action, operation);
        List<String> keys = RequestConditionKeys.requestKeys(entry);
        if (keys.isEmpty()) {
            // A key can hold one value on an operation whose request carries none of its keys: rds:Vpc, on a delete.
            Map<String, List<String>> fixed = new HashMap<>();
            RequestConditionKeys.defaults(entry).forEach((key, value) -> fixed.put(key, List.of(value)));
            return fixed.isEmpty() ? null : fixed;
        }
        String namespace = action.substring(0, action.indexOf(':'));
        RequestConditionSpelling spelling = requestConditionSpelling(namespace);
        // An action whose members the table reads for some APIs alone is read in the protocol of the API the request
        // reached the service by: SES's SendEmail in v1's Query form or in v2's JSON body.
        boolean v2Target = isApiGatewayV2Target(ctx);
        Predicate<String> reads = operation == null ? null : apiReads(RequestConditionKeys.entryApis(entry),
                v2Target ? RequestResources.restApi(API_GATEWAY_V2) : RequestResources.requestApi(operation, ctx), ctx);
        String protocol = reads == null ? RequestConditionKeys.protocol(entry)
                : RequestConditionKeys.protocol(entry, reads);
        List<String> bodyMembers = Stream.concat(keys.stream()
                        .flatMap(key -> RequestConditionKeys.members(entry, key).stream()),
                        RequestConditionKeys.headerMembers(entry).stream())
                .flatMap(member -> placedMembers(member).stream())
                .filter(member -> !member.startsWith("?") && !member.startsWith("/") && !member.startsWith("^"))
                .toList();
        Function<String, List<String>> body;
        // What the body holds at a member as it stands, a value its service refuses included (`carried`).
        Function<String, List<String>> raw;
        Function<String, Map<String, List<String>>> filled = NOTHING_FILLED;
        JsonNode jsonBody = null;
        BiFunction<JsonNode, String, List<String>> ofJson = null;
        boolean cbor = "smithy-rpc-v2-cbor".equals(protocol);
        if ("query".equals(protocol) || "ec2".equals(protocol) || (cbor && IamActionRegistry.isQueryRequest(ctx))) {
            Map<String, String> form = formParameters(ctx);
            body = member -> separated(entry, member, typedFormValues(entry, form, member), true);
            raw = member -> formValues(form, member);
        } else if ("rest-xml".equals(protocol)) {
            // A request sending no body sets none of its body's members and still sets its headers and query
            // string: a CreateBucket in us-east-1 sends no CreateBucketConfiguration, and its x-amz-acl is its
            // s3:x-amz-acl all the same.
            String text = bodyMembers.isEmpty() ? null : bodyText(ctx);
            Map<String, List<String>> read = text == null || text.isEmpty() ? Map.of()
                    : XmlParser.valuesAt(text, bodyMembers);
            if (read == null) {
                // The handler refuses a body it cannot read the same elements from, so nothing is checked on it.
                return null;
            }
            body = member -> read.getOrDefault(member, List.of());
            raw = body;
        } else if ("json".equals(protocol) || "rest-json".equals(protocol) || cbor) {
            JsonNode read = bodyMembers.isEmpty() ? null : PassedRoles.jsonBody(ctx);
            JsonNode sent = read == null || !v2Target ? read
                    : ApiGatewayV2JsonHandler.restNamed(DOCUMENT_MAPPER, read);
            JsonNode json = sent == null || spelling == null ? sent : spelling.requestBody(sent);
            if (json == null && !bodyMembers.isEmpty()) {
                return null;
            }
            jsonBody = json;
            BiFunction<String, String, JsonNode> documents = documents(entry, spelling);
            BiFunction<JsonNode, String, List<String>> reading = (sentJson, member) -> {
                if (sentJson == null) {
                    return List.of();
                }
                JsonNode held = jsonAt(sentJson, member);
                if (held.isArray() && RequestConditionKeys.memberSeparator(entry, member) != null) {
                    return separated(entry, member, listElements(held), true);
                }
                return separated(entry, member, memberValues(sentJson, member,
                        "boolean".equals(RequestConditionKeys.type(entry, member)), documents), held.isString());
            };
            ofJson = reading;
            body = member -> reading.apply(json, member);
            raw = member -> json == null ? List.of() : memberValues(json, member, false, documents);
            filled = member -> json == null ? Map.of()
                    : filledValues(json, member, "boolean".equals(RequestConditionKeys.type(entry, member)));
        } else {
            return null;
        }
        MultivaluedMap<String, String> query = ctx.getUriInfo() == null ? null : ctx.getUriInfo().getQueryParameters();
        Map<String, String> routed = carriesNoMembers(ctx) ? RequestResources.routeLocatedValues(action, ctx,
                IamActionRegistry.pathLabels(credentialScope, ctx)) : null;
        Map<String, String> labels = routed == null && keys.stream()
                .flatMap(key -> RequestConditionKeys.members(entry, key).stream())
                .anyMatch(member -> member.startsWith("/")) ? IamActionRegistry.pathLabels(credentialScope, ctx)
                : Map.of();
        // A member naming none of the resources the request is checked on gives no key a value (a GetTable's name
        // beside the tableArn it is checked on).
        Set<String> unselected = RequestResources.unselected(action, ctx,
                () -> IamActionRegistry.pathLabels(credentialScope, ctx));
        Set<String> otherApis = otherApiMembers(entry, keys, reads);
        Function<String, List<String>> values = member -> {
            String name = member.startsWith("?") || member.startsWith("/") || member.startsWith("^")
                    ? member.substring(1) : member;
            if (unselected.contains(name) || otherApis.contains(member)) {
                return List.of();
            }
            if (routed != null) {
                String value = routed.get(name);
                return value == null ? List.of() : List.of(value);
            }
            return member.startsWith("?") ? queryValues(query == null ? List.of() : query.getOrDefault(name, List.of()),
                    RequestConditionKeys.type(entry, member))
                    : member.startsWith("/") ? Optional.ofNullable(labels.get(name)).map(List::of).orElse(List.of())
                    : member.startsWith("^") ? Optional.ofNullable(RequestResources.headerValue(ctx, name))
                            .map(List::of).orElse(List.of())
                    : body.apply(member);
        };
        // A member is carried where the request holds a value of it, one its service refuses as no boolean included, so
        // a key's default is not taken in its place ("if parameter is not present").
        Predicate<String> carried = member -> holdsValue(formattedValues(entry, member, values))
                || routed == null && !unselected.contains(member) && !otherApis.contains(member)
                && holdsValue(raw.apply(member));
        String region = requestRegion();
        Function<RequestResourceMembers.Resource, List<String>> named = resource -> RequestResources.resourceArns(
                entry, resource, ctx, regionResolver.partitionForRegion(region), region, requestContext.getAccountId(),
                storedResourceFinder(namespace), IamActionRegistry.pathLabels(credentialScope, ctx));
        // Another service's resource is found by that service in the request's account, a KMS key where the resource the
        // request acts on is, as the request names it, and the action's resource named by its ID is the one of that ID
        // in the request's account.
        AwsArnUtils.Arn owner = keyOwner(entry, values, regionResolver.getAccountId(), region);
        ValueArns found = new ValueArns((resource, value) -> owner == null ? foundArn(resource, value, region)
                : foundArnInAccount(resource, value, owner.accountId(), owner.region()),
                idArns(region, requestContext.getAccountId()));
        JsonNode sentBody = jsonBody;
        Predicate<String> has = member -> sentBody != null && sentBody.hasNonNull(member);
        List<JsonNode> nested = ofJson == null ? List.of()
                : NestedEntries.each(jsonBody, RequestConditionKeys.nestedEntries(entry));
        if (nested.size() > 1) {
            BiFunction<JsonNode, String, List<String>> reading = ofJson;
            List<Map<String, List<String>>> each = new ArrayList<>();
            for (JsonNode one : nested) {
                Function<String, List<String>> own = member -> member.startsWith("?") || member.startsWith("/")
                        || member.startsWith("^") || unselected.contains(member) || otherApis.contains(member)
                        || routed != null ? values.apply(member) : reading.apply(one, member);
                each.add(Objects.requireNonNullElse(requestConditions(entry,
                        member -> formattedValues(entry, member, own), filled, has, named, found, spelling), Map.of()));
            }
            // They differ in what they hold and not in what they are of: every resource is checked with each.
            ctx.setProperty(ENTRY_CONDITIONS + action, new EntryConditions(RequestConditionKeys.entryKeys(entry),
                    List.copyOf(each), List.of()));
            return each.getFirst().isEmpty() ? null : each.getFirst();
        }
        String list = RequestConditionKeys.entryList(entry);
        JsonNode entries = list == null || jsonBody == null ? null : jsonBody.path(list);
        if (entries == null || !entries.isArray() || entries.size() < 2) {
            return withSourceConditions(entry, values, region, requestContext.getAccountId(), requestConditions(entry,
                    member -> formattedValues(entry, member, values), filled, has, named, found, spelling,
                    carried));
        }
        // Each entry is authorized on its own, so each is read alone: the first's keys are the request's, the others'
        // are kept for entryContexts.
        String field = list + ".*.";
        Set<String> entryKeys = RequestConditionKeys.entryKeys(entry);
        List<Map<String, List<String>>> each = new ArrayList<>();
        for (JsonNode element : entries) {
            Function<String, List<String>> own = member -> !member.startsWith(field) ? values.apply(member)
                    : unselected.contains(member) ? List.of()
                    : memberValues(element, member.substring(field.length()),
                            "boolean".equals(RequestConditionKeys.type(entry, member)), JSON_DOCUMENTS);
            Predicate<String> ownCarried = member -> !member.startsWith(field) ? carried.test(member)
                    : holdsValue(formattedValues(entry, member, own)) || !unselected.contains(member)
                    && holdsValue(memberValues(element, member.substring(field.length()), false, JSON_DOCUMENTS));
            // An entry giving none of the keys (no Source and no DetailType) is read as giving none of them.
            each.add(Objects.requireNonNullElse(requestConditions(entry, member -> formattedValues(entry, member, own),
                    filled, has, named, found, spelling, ownCarried), Map.of()));
        }
        List<Set<String>> resources = RequestResources.ofEntries(operation == null ? action : operation, ctx,
                regionResolver.partitionForRegion(region), region, requestContext.getAccountId(),
                storedResourceFinder(namespace), IamActionRegistry.pathLabels(credentialScope, ctx));
        ctx.setProperty(ENTRY_CONDITIONS + action, new EntryConditions(entryKeys, List.copyOf(each), resources));
        return each.getFirst().isEmpty() ? null : each.getFirst();
    }

    /**
     * Whether the request is an API Gateway v2 call sent by its {@code X-Amz-Target} rather than to its REST route.
     * Its handler runs it as the REST call whose members it carries, spelled as botocore names them
     * ({@link ApiGatewayV2JsonHandler#restNamed}), so its keys are read as that call's.
     */
    private static boolean isApiGatewayV2Target(ContainerRequestContext ctx) {
        return ctx.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY) instanceof ProtocolClaim claim
                && claim.protocol() != WireProtocol.REST && claim.service() != null
                && API_GATEWAY_V2.equals(claim.service().externalKey());
    }

    /**
     * Which of {@code apis}, those the table reads some of an entry's members for alone
     * ({@link RequestConditionKeys#memberApis}) or gives a key a value on ({@link RequestConditionKeys#apiValues}), a
     * request of {@code api} is read as: its own, where it is one of them; else, for a request in Query's wire
     * protocol, which names its API by a {@code Version} the caller writes, the one Query API among them, as the
     * handler serving that API runs the request whatever Version it declares, or none (an SES SendEmail declaring
     * 2011-01-01 is sent as v1's). Null where the request's API is not known.
     */
    private static Predicate<String> apiReads(Set<String> apis, RequestResources.Api api, ContainerRequestContext ctx) {
        if (api != null && apis.stream().anyMatch(api::reads) || !RequestResources.queryWire(ctx)) {
            return api == null ? null : api::reads;
        }
        List<String> query = apis.stream().filter(one -> one.indexOf('/') > 0
                && "query".equals(RequestResources.Api.family(one.substring(0, one.indexOf('/'))))).toList();
        return query.size() == 1 ? query.getFirst()::equals : api == null ? null : api::reads;
    }

    /**
     * The members of {@code entry}'s keys the table gives for some of the APIs serving the operation alone
     * ({@link RequestConditionKeys#memberApis}) that the request, of another API or of none its wire protocol tells,
     * does not carry: v2's {@code authorizerType} in a CreateAuthorizer of v1, whose route is v1's. The API is the one
     * the request reached the service by ({@link #apiReads}), never a member a caller could add.
     */
    private static Set<String> otherApiMembers(String entry, List<String> keys, Predicate<String> reads) {
        List<String> limited = Stream.concat(keys.stream()
                        .flatMap(key -> RequestConditionKeys.members(entry, key).stream()),
                        RequestConditionKeys.headerMembers(entry).stream())
                .filter(member -> !RequestConditionKeys.memberApis(entry, member).isEmpty()).toList();
        if (limited.isEmpty()) {
            return Set.of();
        }
        return Set.copyOf(limited.stream().filter(member -> reads == null
                || RequestConditionKeys.memberApis(entry, member).stream().noneMatch(reads)).toList());
    }

    /**
     * One condition context for each entry after the first of a request whose entries AWS authorizes one by one
     * ({@link RequestConditionKeys#entryList}: PutEvents' {@code Entries}, each refused on its own as
     * {@code NotAuthorizedForSourceException}): {@code context}, the request's, with the keys read from each entry's
     * fields ({@code events:source}, {@code events:detail-type}) holding that entry's values alone, as the first's do
     * in {@code context}. Empty for a request of one entry, or an action of no such list.
     */
    public List<Map<String, List<String>>> entryContexts(String action, ContainerRequestContext ctx,
                                                         Map<String, List<String>> context) {
        if (!(ctx.getProperty(ENTRY_CONDITIONS + action) instanceof EntryConditions entries)) {
            return List.of();
        }
        List<Map<String, List<String>>> contexts = new ArrayList<>();
        for (Map<String, List<String>> own : entries.each().subList(1, entries.each().size())) {
            Map<String, List<String>> entryContext = context == null ? new LinkedHashMap<>()
                    : new LinkedHashMap<>(context);
            entries.keys().forEach(entryContext::remove);
            own.forEach((key, value) -> {
                if (entries.keys().contains(key)) {
                    entryContext.put(key, value);
                }
            });
            contexts.add(entryContext);
        }
        return contexts;
    }

    /**
     * The ARN a request's value names a resource by, for a key holding one, where the value is no ARN: the resource of
     * another service that service finds by it ({@link RequestConditionKeys#foundResource}), empty for none, and the
     * action's resource whose ARN ends in the ID it is ({@link RequestConditionKeys#placedResource}), null to keep the
     * ID as it is; each in the account and Region the request's own resources are.
     */
    private record ValueArns(BiFunction<RequestConditionKeys.FoundResource, String, Optional<String>> found,
                             BiFunction<RequestConditionKeys.PlacedResource, String, String> placed) {}

    /**
     * The ARN of the resource of the ID a key's format's place gives, in {@code accountId} and {@code region}
     * ({@link ValueArns#placed}).
     */
    private BiFunction<RequestConditionKeys.PlacedResource, String, String> idArns(String region, String accountId) {
        return idArns(regionResolver.partitionForRegion(region), region, accountId);
    }

    private static BiFunction<RequestConditionKeys.PlacedResource, String, String> idArns(
            String partition, String region, String accountId) {
        return (resource, id) -> RequestResources.idArn(resource.namespace(), resource.type(), id, partition, region,
                accountId);
    }

    /**
     * Whether {@code value} is the ARN of a resource of the type {@code resource} gives, of its service, which the key
     * holds as it is, rather than what that service finds by it.
     */
    private static boolean isArnOf(RequestConditionKeys.FoundResource resource, String value) {
        return AwsArnUtils.isArn(value) && resource.type().equals(resourceType(resource.namespace(), value));
    }

    /**
     * What a key the request condition key table gives as the ARN of {@code resource}'s type holds of {@code values}:
     * an ARN of that type as it is ({@link #isArnOf}), any other value the ARN of the resource {@code found} gives by
     * it, the one its service finds, and none where it gives none.
     */
    private static List<String> foundResourceArns(RequestConditionKeys.FoundResource resource, List<String> values,
                                                  BiFunction<RequestConditionKeys.FoundResource, String,
                                                          Optional<String>> found) {
        return values.stream()
                .map(value -> isArnOf(resource, value) ? Optional.of(value) : found.apply(resource, value))
                .flatMap(Optional::stream).toList();
    }

    /**
     * The values of a key's format's place naming its resource by its ID, each the ARN {@code arnOf} gives that ID,
     * where it gives one; a value meant as an ARN, even a malformed one, which the service refuses rather than reading
     * as an ID, or blank, is kept as it is. A place holding a name alone
     * ({@link RequestConditionKeys.PlacedResource#nameAlone}) is a name whatever it looks like: a thing named
     * {@code arn:one} is {@code thing/arn:one}.
     */
    private static List<String> placedValues(RequestConditionKeys.PlacedResource placed, List<String> values,
                                             Function<String, String> arnOf) {
        return values.stream().map(value -> value.isBlank() || !placed.nameAlone() && AwsArnUtils.looksLikeArn(value)
                ? value : Objects.requireNonNullElse(arnOf.apply(value), value)).toList();
    }

    /**
     * The ARNs of the resource {@code key} holds for {@code operation} ({@link RequestConditionKeys#placedResource}),
     * read from {@code values} as the key reads them; empty where the request names none.
     */
    static List<String> placedResourceArns(String operation, String key, Function<String, List<String>> values,
                                           String partition, String region, String accountId) {
        RequestConditionKeys.PlacedResource placed = RequestConditionKeys.placedResource(operation, key);
        if (placed == null) {
            return List.of();
        }
        return placed.given(values).stream().flatMap(place -> placedValues(placed, values.apply(place),
                id -> RequestResources.idArn(placed.namespace(), placed.type(), id, partition, region, accountId))
                .stream()).filter(value -> !value.isBlank()).distinct().toList();
    }

    /**
     * The {@link MetricConditionKeys} of the metric a CloudWatch request names, where the operator set their prefix. Each
     * metric of a PutMetricData is authorized on its own: the first's keys are the request's, and the others' are kept
     * for {@link #entryContexts}.
     */
    private Map<String, List<String>> metricConditionContext(String action, ContainerRequestContext ctx) {
        String prefix = MetricConditionKeys.has(action)
                ? config.services().cloudwatchmetrics().metricConditionKeyPrefix().orElse(null) : null;
        if (prefix == null) {
            return null;
        }
        List<Map<String, List<String>>> metrics = (IamActionRegistry.isQueryRequest(ctx)
                ? MetricConditionKeys.ofForm(prefix, action, formParameters(ctx))
                : MetricConditionKeys.ofBody(prefix, action, PassedRoles.jsonBody(ctx))).stream().distinct().toList();
        if (metrics.isEmpty()) {
            return null;
        }
        if (metrics.size() > 1) {
            Set<String> keys = metrics.stream().flatMap(metric -> metric.keySet().stream()).collect(Collectors.toSet());
            ctx.setProperty(ENTRY_CONDITIONS + action, new EntryConditions(keys, metrics, List.of()));
        }
        return metrics.getFirst();
    }

    /**
     * Those of {@code contexts} the request {@code ctx} carries for {@code action} that {@code resource} is checked
     * with, where AWS authorizes the request's entries one by one ({@link #entryContexts}): the ones holding the keys
     * of an entry naming it, as each entry sent alone would be checked. An event bus is checked with the source of
     * each event sent to it, not of one sent to another bus. All of them for any other request, and for a resource no
     * entry is read to name.
     */
    public static List<Map<String, List<String>>> ofEntriesNaming(String resource, String action,
                                                                  ContainerRequestContext ctx,
                                                                  List<Map<String, List<String>>> contexts) {
        return ctx.getProperty(ENTRY_CONDITIONS + action) instanceof EntryConditions entries
                ? entries.naming(resource, contexts) : contexts;
    }

    /**
     * The keys read from each entry's fields, every entry's own reading and the resources each names
     * ({@link RequestResources#ofEntries}), as a request's are kept on it.
     */
    private record EntryConditions(Set<String> keys, List<Map<String, List<String>>> each,
                                   List<Set<String>> resources) {
        /** Those of {@code contexts} holding the keys of an entry naming {@code resource}; all where none does. */
        List<Map<String, List<String>>> naming(String resource, List<Map<String, List<String>>> contexts) {
            if (resources.size() != each.size() || resources.stream().noneMatch(named -> named.contains(resource))) {
                return contexts;
            }
            return contexts.stream().filter(context -> IntStream.range(0, each.size())
                    .anyMatch(entry -> resources.get(entry).contains(resource) && holdsKeysOf(context, entry)))
                    .toList();
        }

        private boolean holdsKeysOf(Map<String, List<String>> context, int entry) {
            return keys.stream().allMatch(key -> Objects.equals(context == null ? null : context.get(key),
                    each.get(entry).get(key)));
        }
    }

    /**
     * The values a request gives a member, split on the separator the table gives that member where the request holds
     * it as one string ({@code text}): {@code a, b} and {@code a,b} both give {@code a} and {@code b}, each part
     * trimmed of the spaces and control characters about it, as the service trims it, an empty part dropped.
     */
    static List<String> separated(String entry, String member, List<String> values, boolean text) {
        String separator = text ? RequestConditionKeys.memberSeparator(entry, member) : null;
        if (separator == null) {
            return values;
        }
        return values.stream().flatMap(value -> Arrays.stream(value.split(Pattern.quote(separator), -1)))
                .map(String::trim).filter(part -> !part.isEmpty()).toList();
    }

    /** The node a JSON body holds at {@code member}, a dotted path into it; a missing node where it holds none. */
    private static JsonNode jsonAt(JsonNode json, String member) {
        return json.at("/" + member.replace('.', '/'));
    }

    /**
     * The values of a list a JSON body holds for a member with a separator: each value as text, the lists within it
     * flattened, since a stack's {@code Fn::Split} is held in a list of its own. The stack joins them into the one string
     * the API takes, so each one is split as that string is.
     */
    static List<String> listElements(JsonNode list) {
        List<String> values = new ArrayList<>();
        list.forEach(element -> {
            if (element.isArray()) {
                values.addAll(listElements(element));
            } else if (element.isValueNode()) {
                values.add(JsonNodes.asText(element));
            }
        });
        return values;
    }

    /**
     * The values a flat form gives a member of the table: its parameter's, or, for a list, which the table spells with
     * {@code *} for the number of each of its values ({@code TransitiveTagKeys.member.*}), the value of each of its
     * members as a Query handler reads the list ({@link AwsQueryLists}), in order: under the generic
     * {@code member}, the name the table gives, or a bare number. A path through a list of structures
     * ({@code Destinations.member.*.Destination.ToAddresses.member.*}) is read in each of its members, in order. A path
     * ending in {@link #COUNT_STEP} gives how many entries the list has, each a structure to its Query handler, and one
     * ending in {@link #DISTINCT_STEP} how many different values, each nothing for none. The path after {@code #} is
     * read in the JSON document each value before it holds, as in a JSON body ({@link #memberValues}).
     */
    static List<String> formValues(Map<String, String> form, String member) {
        int document = member.indexOf('#');
        if (document >= 0) {
            List<String> found = new ArrayList<>();
            for (String text : formValues(form, member.substring(0, document))) {
                jsonValues(jsonDocument(text), member.substring(document + 1).split("\\."), 0, found, false);
            }
            return found;
        }
        int nested = member.indexOf(".*.");
        if (nested >= 0) {
            // A list of structures: each of its members in order, read for the rest of the path under the prefix its
            // fields arrive under (Destinations.member.1.Destination.ToAddresses.member.*).
            String rest = member.substring(nested + ".*.".length());
            List<String> values = new ArrayList<>();
            for (AwsQueryLists.IndexedMember each : formStructures(form, member.substring(0, nested))) {
                values.addAll(formValues(form, each.prefix() + "." + rest));
            }
            return values;
        }
        if (member.endsWith("." + COUNT_STEP)) {
            return counted(formStructures(form, member.substring(0, member.length() - COUNT_STEP.length() - 1)).size());
        }
        if (member.endsWith("." + DISTINCT_STEP)) {
            return counted(distinct(formValues(form, member.substring(0, member.length() - DISTINCT_STEP.length())
                    + "*")));
        }
        if (!member.endsWith(".*")) {
            String value = form.get(member);
            return value == null ? List.of() : List.of(value);
        }
        String numbered = member.substring(0, member.length() - ".*".length());
        int dot = numbered.lastIndexOf('.');
        String list = dot < 0 ? numbered : numbered.substring(0, dot);
        String name = dot < 0 || "member".equals(numbered.substring(dot + 1)) ? null : numbered.substring(dot + 1);
        Pattern keys = AwsQueryLists.memberKeys(list, name);
        return form.keySet().stream()
                .filter(key -> keys.matcher(key).matches())
                .sorted(Comparator.comparingInt(AwsQueryLists::memberIndex))
                .map(form::get)
                .toList();
    }

    /** The structures of a form's list, which the table spells {@code numbered} up to the number of each. */
    private static List<AwsQueryLists.IndexedMember> formStructures(Map<String, String> form, String numbered) {
        int dot = numbered.lastIndexOf('.');
        String list = dot < 0 ? numbered : numbered.substring(0, dot);
        String name = dot < 0 || "member".equals(numbered.substring(dot + 1)) ? null : numbered.substring(dot + 1);
        return AwsQueryLists.members(form.keySet(), list, name);
    }

    private static long distinct(List<String> values) {
        return values.stream().filter(value -> value != null && !value.isBlank()).map(String::trim).distinct().count();
    }

    private static List<String> counted(long number) {
        return number == 0 ? List.of() : List.of(Long.toString(number));
    }

    /**
     * As {@link #formValues}, for a member of the table's {@code entry}. The text of a boolean that is neither
     * {@code true} nor {@code false}, a blank one included, is read as either: a form carries it as it was sent, and a
     * service may take {@code " true"}, or nothing at all, for true where IAM's {@code Bool} takes it for false.
     */
    private static List<String> typedFormValues(String entry, Map<String, String> form, String member) {
        List<String> values = formValues(form, member);
        return !"boolean".equals(RequestConditionKeys.type(entry, member)) || values.stream()
                .allMatch(value -> EITHER.contains(value.toLowerCase(Locale.ROOT)))
                ? values : EITHER;
    }

    /**
     * The members a member of the table names: itself, or, for a format of members (Route 53's
     * {@code VPCId={VPC.VPCId},VPCRegion={VPC.VPCRegion}}), each member in braces in it.
     */
    private static List<String> placedMembers(String member) {
        if (member.indexOf('{') < 0) {
            return List.of(member);
        }
        List<String> placed = new ArrayList<>();
        Matcher place = MEMBER_PLACE.matcher(member);
        while (place.find()) {
            placed.add(place.group(1));
        }
        return placed;
    }

    /**
     * The values of a member of the table as {@code values} reads each member: its own, or, for a format of members,
     * the format with each member's place holding its value, when each holds one; none when one holds none or several.
     * A place holding a value the table leaves out for it ({@link RequestConditionKeys#omitted}) is left out with the
     * text before it: a guardrail's ARN alone for its {@code DRAFT} version, its ARN, {@code :} and the version for a
     * numeric one.
     */
    private static List<String> formattedValues(String entry, String member,
                                                Function<String, List<String>> values) {
        if (member.indexOf('{') < 0) {
            return values.apply(member);
        }
        StringBuilder formatted = new StringBuilder();
        Matcher place = MEMBER_PLACE.matcher(member);
        int after = 0;
        while (place.find()) {
            List<String> value = values.apply(place.group(1));
            if (value.size() != 1) {
                return List.of();
            }
            if (!RequestConditionKeys.omitted(entry, place.group(1)).contains(value.getFirst())) {
                formatted.append(member, after, place.start()).append(value.getFirst());
            }
            after = place.end();
        }
        formatted.append(member, after, member.length());
        return List.of(formatted.toString());
    }

    /**
     * The scalar values of the member at {@code member} in a JSON body, a path as the table writes it: the values at
     * the path ({@link #jsonValues}), or, for a string member holding a JSON document, the path after {@code #} read
     * in each document it holds (an EventBridge rule's {@code EventPattern#source.*}, the literal strings of its
     * {@code source}), as {@code documents} reads the document of the member it is given. A document it cannot read,
     * which the handler refuses, names nothing. A {@code bool} member
     * is read as AWS's JSON deserializers read one ({@link JsonBooleanCoercion#deserialized}): a string {@code yes}
     * is {@code true}, and a number, which they refuse before the request is authorized, names nothing.
     */
    private static List<String> memberValues(JsonNode body, String member, boolean bool,
                                             BiFunction<String, String, JsonNode> documents) {
        int document = member.indexOf('#');
        if (document < 0) {
            return jsonValues(body, member.split("\\."), 0, new ArrayList<>(), bool);
        }
        List<String> found = new ArrayList<>();
        for (String text : jsonValues(body, member.substring(0, document).split("\\."), 0, new ArrayList<>(),
                false)) {
            jsonValues(documents.apply(member, text), member.substring(document + 1).split("\\."), 0, found, bool);
        }
        return found;
    }

    /** The JSON document {@code text} is; null for one that is not JSON, which the handler refuses. */
    private static JsonNode jsonDocument(String text) {
        try {
            return DOCUMENT_MAPPER.readTree(text);
        } catch (JacksonException ignored) {
            return null;
        }
    }

    /**
     * Reads the document a member of a request for {@code entry} holds, by the member and its text: as {@code spelling}
     * reads one of the member's shape, or else as JSON. Each document is read once, whichever of its fields the
     * request's keys are read from: KMS verifies the signature of an attestation document, which 59 keys are read from.
     */
    private static BiFunction<String, String, JsonNode> documents(String entry, RequestConditionSpelling spelling) {
        if (spelling == null) {
            return JSON_DOCUMENTS;
        }
        Map<List<String>, Optional<JsonNode>> read = new HashMap<>();
        return (member, text) -> {
            String shape = RequestConditionKeys.shape(entry, member);
            return read.computeIfAbsent(Arrays.asList(shape, text), document -> spelling.document(shape, text)
                    .or(() -> Optional.ofNullable(jsonDocument(text)))).orElse(null);
        };
    }

    /**
     * The scalar values at {@code path} in a JSON body, a member path as the table writes it, {@code *} stepping into
     * every element of a list or map, or every member of a structure; a JSON null, a structure or a list where the
     * path ends names nothing. A value
     * read as a {@code bool} is {@code true} or {@code false}, as {@link JsonBooleanCoercion#deserialized} reads it,
     * and one it refuses names nothing. A step {@code name[field=/path]} steps into each element of the list
     * {@code name} whose {@code field} holds that path or one under it, as API Gateway's API reference has a patch
     * operation name what it changes ("the path for this property is /name", "the path for the child/name property
     * will be /name/child~1name"): {@code patchOperations[path=/policy].op}. The {@code value} after such a step is
     * the one the operations leave there ({@link #patched}), and the {@code op} of one that leaves its path empty is
     * {@code remove}, as the API Gateway developer guide turns mutual TLS off by replacing its truststore's URI with
     * an empty value. A step {@link #ELEMENT_STEP} steps into the one element of a list at its place, none where the
     * list ends before it. A last step {@link #COUNT_STEP} gives how many entries the list there has, and
     * {@link #DISTINCT_STEP} how many different values, each nothing for none and for what is no list. A last step
     * {@link #GIVEN_STEP} gives {@code true} once for whatever there is.
     */
    private static List<String> jsonValues(JsonNode node, String[] path, int step, List<String> found, boolean bool) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return found;
        }
        Matcher matching = step < path.length ? MATCHING_STEP.matcher(path[step]) : null;
        if (matching != null && matching.matches()) {
            JsonNode list = node.path(matching.group(1));
            String field = matching.group(2);
            String under = matching.group(3);
            if (step + 1 < path.length && PATCH_VALUE.equals(path[step + 1])) {
                return jsonValues(patched(list, field, under, matching.group(4) != null), path, step + 1, found, bool);
            }
            if (list.isArray()) {
                for (JsonNode element : list) {
                    String held = JsonNodes.asText(element.path(field), null);
                    if (held != null && (held.equals(under) || held.startsWith(under + "/"))) {
                        if (step + 2 == path.length && PATCH_OP.equals(path[step + 1]) && empties(element)) {
                            found.add(PATCH_REMOVE);
                        } else {
                            jsonValues(element, path, step + 1, found, bool);
                        }
                    }
                }
            }
            return found;
        }
        if (step == path.length) {
            Boolean deserialized = bool ? JsonBooleanCoercion.deserialized(node) : null;
            if (node.isValueNode() && (!bool || deserialized != null)) {
                found.add(bool ? deserialized.toString() : JsonNodes.asText(node));
            }
            return found;
        }
        if ("*".equals(path[step])) {
            node.forEach(element -> jsonValues(element, path, step + 1, found, bool));
            return found;
        }
        Matcher element = ELEMENT_STEP.matcher(path[step]);
        if (element.matches()) {
            return jsonValues(node.isArray() ? node.get(Integer.parseInt(element.group(1))) : null, path, step + 1,
                    found, bool);
        }
        if (COUNT_STEP.equals(path[step])) {
            found.addAll(counted(node.isArray() ? node.size() : 0));
            return found;
        }
        if (DISTINCT_STEP.equals(path[step])) {
            found.addAll(counted(node.isArray()
                    ? distinct(jsonValues(node, new String[] {"*"}, 0, new ArrayList<>(), false)) : 0));
            return found;
        }
        if (GIVEN_STEP.equals(path[step])) {
            if (!found.contains(GIVEN) && (node.isContainer() || !JsonNodes.asText(node).isBlank())) {
                found.add(GIVEN);
            }
            return found;
        }
        return jsonValues(node.get(path[step]), path, step + 1, found, bool);
    }

    /** Whether a patch operation adds nothing, or replaces what its path names with nothing. */
    private static boolean empties(JsonNode operation) {
        return switch (JsonNodes.asText(operation.path(PATCH_OP), "")) {
            case "add", "replace" -> JsonNodes.asText(operation.path(PATCH_VALUE), "").isEmpty();
            default -> false;
        };
    }

    /**
     * The patch operation of {@code operations} whose value is the one its resource is left with at {@code under}, or,
     * for a list, at an entry of it, as an update applies its operations in turn: the last that adds or replaces it,
     * and null where none does or a later one removes it or what holds it.
     */
    private static JsonNode patched(JsonNode operations, String field, String under, boolean list) {
        JsonNode last = null;
        if (!operations.isArray()) {
            return null;
        }
        for (JsonNode operation : operations) {
            String path = JsonNodes.asText(operation.path(field), "");
            boolean names = path.equals(under) || list && path.startsWith(under + "/");
            switch (JsonNodes.asText(operation.path(PATCH_OP), "")) {
                case "add", "replace" -> last = names ? operation : last;
                case PATCH_REMOVE -> last = names || !path.isEmpty() && under.startsWith(path + "/") ? null : last;
                default -> { }
            }
        }
        return last;
    }

    /**
     * Every value {@code values} reads for each member the table names for each key {@code action} takes, spelled by
     * {@code spelling} as the namespace's service spells the member's shape; null when there are none. A key holding a
     * variable takes the values {@code filled} reads for its member under the name each fills its variable with
     * ({@code kms:EncryptionContext:AppName} for an encryption context pair {@code AppName}), a blank one included: the
     * pair is in the request, and its service acts on it as given; a blank name fills no key's variable, and a name
     * holding no value gives no value. A key holding no variable read from such a member takes every name itself,
     * blank or holding no value alike, as the request's service keeps every one: {@code kms:EncryptionContextKeys}, the
     * key of each encryption context pair; or, where the table names the members it takes the names of
     * ({@link RequestConditionKeys#memberNames}), only those the request has, a JSON null being none, as KMS reads a
     * null constraint ({@code kms:GrantConstraintType}). A key holding a name ({@link RequestConditionKeys#namePrefix})
     * takes each value that is such a name, or an ARN of the key's own service whose resource is one, as the name
     * ({@code kms:RequestAlias}). A key holding a qualifier ({@link RequestConditionKeys#qualifiedType}) takes what
     * each ARN its members name adds past its type's own, and the name a member writes as it is
     * ({@code states:StateMachineQualifier}, a state machine's version number or alias name). A key the table gives a
     * value for each of some values of its member
     * ({@link RequestConditionKeys#memberValues}) takes that value for each, and nothing for another
     * ({@code kms:MultiRegionKeyType}, {@code PRIMARY} on a CreateKey whose MultiRegion is true). A boolean key the
     * table gives by what several members hold together ({@link RequestConditionKeys#memberCases}) takes the value of
     * the first case that holds, and is read as either value where the request has one of them and no case does. A key
     * holding whether
     * the request has a member ({@link RequestConditionKeys#presentMembers}) takes what {@code has} says of it, a JSON
     * null being none ({@code secretsmanager:ModifyRotationRules}). A key the request
     * carries none of the members of holds the value the table gives it there ({@link RequestConditionKeys#defaults}),
     * a member being carried where {@code values} reads a value of it.
     */
    private static Map<String, List<String>> requestConditions(String action, Function<String, List<String>> values,
                                                               Function<String, Map<String, List<String>>> filled,
                                                               Predicate<String> has,
                                                               Function<RequestResourceMembers.Resource,
                                                                       List<String>> resourceArns,
                                                               ValueArns valueArns,
                                                               RequestConditionSpelling spelling) {
        return requestConditions(action, values, filled, has, resourceArns, valueArns, spelling,
                member -> holdsValue(values.apply(member)));
    }

    /**
     * Whether one of {@code values} is a value a key could hold. A blank one is none, as {@link #addConditions} gives a
     * key none: a PutMethod with a blank {@code authorizationType} makes the open method one without it makes, so
     * {@code apigateway:Request/RouteAuthorizationType} is {@code NONE} for both.
     */
    private static boolean holdsValue(List<String> values) {
        return values.stream().anyMatch(value -> value != null && !value.isBlank());
    }

    /**
     * As {@link #requestConditions(String, Function, Function, Predicate, Function, ValueArns,
     * RequestConditionSpelling)}, a member being carried where {@code carried} says the request holds a value of it, one
     * its service refuses included: the Service Authorization Reference gives {@code memorydb:TLSEnabled} true "if
     * parameter is not present", so a CreateCluster whose {@code TLSEnabled} is a number, which MemoryDB refuses, holds
     * none. A member the request leaves out holds what its service takes in its place
     * ({@link RequestConditionSpelling#omitted}).
     */
    private static Map<String, List<String>> requestConditions(String action, Function<String, List<String>> sent,
                                                               Function<String, Map<String, List<String>>> filled,
                                                               Predicate<String> has,
                                                               Function<RequestResourceMembers.Resource,
                                                                       List<String>> resourceArns,
                                                               ValueArns valueArns,
                                                               RequestConditionSpelling spelling,
                                                               Predicate<String> sends) {
        Map<String, List<String>> conditions = new LinkedHashMap<>();
        Function<String, List<String>> values = spelling == null ? sent : member -> {
            List<String> given = sent.apply(member);
            List<String> taken = spelling.omitted(action, member, sent);
            return taken.isEmpty() ? given : Stream.concat(given.stream(), taken.stream()).toList();
        };
        Predicate<String> carried = spelling == null ? sends
                : member -> sends.test(member) || !spelling.omitted(action, member, sent).isEmpty();
        for (String key : RequestConditionKeys.requestKeys(action)) {
            // A key holding an ARN takes no name a member also accepts (ECS's cluster) as it is: AWS gives it the ARN.
            boolean arns = RequestConditionKeys.takesArns(key);
            List<RequestConditionKeys.MemberCase> cases = RequestConditionKeys.memberCases(action, key);
            if (!cases.isEmpty()) {
                if (RequestConditionKeys.members(action, key).stream()
                        .anyMatch(member -> carried.test(member) || holdsValue(values.apply(member)))) {
                    conditions.put(key, cases.stream().filter(each -> each.holds(values)).findFirst()
                            .map(each -> List.of(each.value())).orElse(EITHER));
                }
                continue;
            }
            for (String member : RequestConditionKeys.members(action, key)) {
                if (member.endsWith("." + GIVEN_STEP) && conditions.containsKey(key)) {
                    continue;
                }
                String shape = RequestConditionKeys.shape(action, member);
                if (!member.contains(FILLING_STEP)) {
                    Map<String, String> taken = RequestConditionKeys.memberValues(action, key);
                    if (!taken.isEmpty()) {
                        // The value the table gives is the key's own, not the member's, so no spelling of its shape.
                        addConditions(conditions, key, values.apply(member).stream().map(taken::get)
                                .filter(Objects::nonNull).toList(), arns, null, null, false);
                        continue;
                    }
                    String prefix = RequestConditionKeys.namePrefix(key);
                    // A format's place naming the resource by its ID holds the ARN of the resource of that ID: a
                    // guardrail Bedrock's request names by its ID, ahead of its version. So does a member giving
                    // the resource by its name alone, the thing IoT's path names, or by its ID or its ARN, the first of
                    // them its service reads: the namespace of a Cloud Map service. And so does each member naming a
                    // resource of its own: the models of an endpoint configuration's variants.
                    RequestConditionKeys.PlacedResource placed = RequestConditionKeys.placedResource(action, key);
                    if (placed != null && placed.places().size() > 1 && !placed.given(values).contains(member)) {
                        continue;
                    }
                    List<String> given = addressed(key, placed == null ? values.apply(member)
                            : formattedValues(action, member, place -> !placed.places().contains(place)
                                    ? values.apply(place)
                                    : placedValues(placed, values.apply(place),
                                            id -> valueArns.placed().apply(placed, id))));
                    // A member naming another service's resource gives the key the ARN that service finds it by,
                    // unless it gives an ARN of that resource's type: the Cloud Map namespace an ECS Service Connect
                    // configuration names by its name, the KMS key an S3 write names by its ID, an alias or the
                    // alias's ARN. A name starting with arn: that is no whole ARN, or the ARN of another type, is
                    // looked up as the service looks it up: ECS's CreateService joins the namespace of that name.
                    RequestConditionKeys.FoundResource other = RequestConditionKeys.foundResource(action, key);
                    String qualified = RequestConditionKeys.qualifiedType(key);
                    if (other != null) {
                        addConditions(conditions, key, foundResourceArns(other, given, valueArns.found()), true, null,
                                null, false);
                    } else if (qualified != null) {
                        List<String> held = RequestConditionKeys.qualifierNames(action, key).contains(member) ? given
                                : qualifiers(given, key.substring(0, key.indexOf(':')), qualified);
                        addConditions(conditions, key, held, false, null, null, false);
                    } else {
                        addConditions(conditions, key, prefix == null
                                ? given.stream().filter(Objects::nonNull)
                                        .map(value -> RequestConditionKeys.supportedValue(key, value)).toList()
                                : prefixedNames(given, prefix, key.substring(0, key.indexOf(':'))), arns,
                                shape, spelling, false);
                    }
                    // A member naming the resource by a name or an id gives the key that resource's ARN, the one the
                    // request is checked on: ECS's cluster of that name, the secret Secrets Manager finds by it.
                    RequestResourceMembers.Resource resource = RequestConditionKeys.arnResource(action, key);
                    if (resource != null && given.stream().anyMatch(value -> !AwsArnUtils.isArn(value))) {
                        addConditions(conditions, key, resourceArns.apply(resource), true, null, null, false);
                    }
                    continue;
                }
                Map<String, List<String>> pairs = filled.apply(member);
                if (!KEY_VARIABLE.matcher(key).find()) {
                    Set<String> named = RequestConditionKeys.memberNames(key);
                    List<String> names = new ArrayList<>(pairs.keySet());
                    if (!named.isEmpty()) {
                        names.retainAll(named);
                        names.removeIf(name -> pairs.get(name) == null);
                    }
                    // A key the table gives a value for a name takes that value where the request has the member of
                    // that name, and nothing for another: Payment Cryptography's ExportDukptInitialKey, true where an
                    // export carries the ExportDukptInitialKey of its ExportAttributes.
                    Map<String, String> taken = RequestConditionKeys.memberValues(action, key);
                    addConditions(conditions, key, taken.isEmpty() ? names
                            : names.stream().map(taken::get).filter(Objects::nonNull).toList(), arns, null, null, true);
                    continue;
                }
                pairs.forEach((variable, found) -> {
                    if (!variable.isBlank() && found != null) {
                        addConditions(conditions,
                                KEY_VARIABLE.matcher(key).replaceFirst(Matcher.quoteReplacement(variable)), found,
                                arns, shape, spelling, true);
                    }
                });
            }
            // A key a raw message's header lines carry where none of its members is in the request: a SendRawEmail
            // naming no Source is sent from its message's From, and one naming no Destinations to its To, Cc and Bcc.
            if (headersStandIn(action, key, values)) {
                RequestConditionKeys.MemberHeaders headers = RequestConditionKeys.memberHeaders(action, key);
                addConditions(conditions, key, headerValues(key, values.apply(headers.in()), headers), arns, null,
                        null, false);
            }
        }
        RequestConditionKeys.presentMembers(action).forEach((key, member) ->
                conditions.put(key, List.of(Boolean.toString(has.test(member)))));
        RequestConditionKeys.defaults(action).forEach((key, value) -> {
            boolean excepted = RequestConditionKeys.defaultExceptions(action, key).entrySet().stream()
                    .anyMatch(exception -> values.apply(exception.getKey()).contains(exception.getValue()));
            if (!excepted && !conditions.containsKey(key)
                    && RequestConditionKeys.members(action, key).stream().noneMatch(carried)) {
                conditions.put(key, List.of(value));
            }
        });
        return conditions.isEmpty() ? null : conditions;
    }

    /** The condition keys that have a value of their own where a request for {@code operation} leaves out a member. */
    public static List<String> defaultedKeys(String operation, Collection<String> members) {
        return operation == null ? List.of() : RequestConditionKeys.defaults(operation).keySet().stream()
                .filter(key -> inputs(operation, key).anyMatch(members::contains)).toList();
    }

    /** Whether {@code key} has only that value, as {@code body}, the request's, gives it none. */
    public static boolean isDefaulted(String operation, String key, JsonNode body) {
        return operation != null && RequestConditionKeys.defaults(operation).containsKey(key)
                && inputs(operation, key).allMatch(member -> bodyValues(member, body).isEmpty());
    }

    private static Stream<String> inputs(String operation, String key) {
        return RequestConditionKeys.members(operation, key).stream()
                .map(member -> RequestConditionKeys.inputMember(operation, member));
    }

    /**
     * {@code conditions}, those the members of a request for {@code action} give, with each key whose member AWS takes
     * from the source the request names where it is left out ({@link RequestConditionKeys#sourceMembers}): the
     * {@code rds:DatabaseEngine} of a DB instance restored from a snapshot is the snapshot's, found in {@code region} of
     * {@code accountId}, the caller's. A member the source decides alone ({@link StoredResourceArns#sourceDecides}) is
     * the source's whatever the request gives. A request naming no source, several, or one its service does not hold,
     * which the handler refuses, gives none.
     */
    private Map<String, List<String>> withSourceConditions(String action, Function<String, List<String>> values,
                                                           String region, String accountId,
                                                           Map<String, List<String>> conditions) {
        Map<String, RequestConditionKeys.SourceMember> members = RequestConditionKeys.sourceMembers(action);
        StoredResourceArns stored = members.isEmpty() ? null
                : storedResourceFinder(action.substring(0, action.indexOf(':')));
        if (stored == null) {
            return conditions;
        }
        Map<String, List<String>> found = new LinkedHashMap<>(conditions == null ? Map.of() : conditions);
        members.forEach((key, source) -> {
            if (found.containsKey(key) && !stored.sourceDecides(source.member())) {
                return;
            }
            Map<String, String> named = new LinkedHashMap<>();
            source.sources().forEach(member -> values.apply(member).stream()
                    .filter(value -> value != null && !value.isBlank()).findFirst()
                    .ifPresent(value -> named.put(member, value)));
            if (named.size() == 1) {
                Map.Entry<String, String> from = named.entrySet().iterator().next();
                RequestScopes.callInAccount(accountId, region,
                                () -> stored.ofSource(from.getKey(), from.getValue(), source.member(), region))
                        .ifPresent(value -> found.put(key, List.of(RequestConditionKeys.supportedValue(key, value))));
            }
        });
        return found.isEmpty() ? conditions : found;
    }

    /**
     * The qualifier each of {@code values} gives a resource of {@code type} ({@link RequestResources#qualifier}): the
     * version number or alias name a state machine's ARN ends in; nothing for an unqualified ARN.
     */
    private static List<String> qualifiers(List<String> values, String namespace, String type) {
        return values.stream().map(value -> RequestResources.qualifier(namespace, type, value))
                .filter(Objects::nonNull).toList();
    }

    /**
     * Each of {@code values} that is a name starting with {@code prefix}, or an ARN of {@code service} whose resource
     * is one, as the name: {@code alias/finance-key} for {@code alias/finance-key} and for
     * {@code arn:aws:kms:us-west-2:111122223333:alias/finance-key}, nothing for a key ID, a key ARN or another
     * service's ARN.
     */
    private static List<String> prefixedNames(List<String> values, String prefix, String service) {
        List<String> names = new ArrayList<>();
        for (String value : values) {
            if (value.startsWith(prefix)) {
                names.add(value);
                continue;
            }
            AwsArnUtils.resourceIfArnFor(value, service).filter(resource -> resource.startsWith(prefix))
                    .ifPresent(names::add);
        }
        return names;
    }

    /**
     * {@code values} as {@code key} holds them where the table reads it as an address
     * ({@link RequestConditionKeys#addressForm}): each value's bare address, or the display name in front of it, none
     * for a value that has none, or the ID a value that is an ARN ends in; else {@code values} as they are.
     */
    private static List<String> addressed(String key, List<String> values) {
        String form = RequestConditionKeys.addressForm(key);
        if (form == null) {
            return values;
        }
        return values.stream().map(value -> switch (form) {
            case "addrSpec" -> MimeMessages.addrSpec(value);
            case "displayName" -> MimeMessages.displayName(value);
            case "arnId" -> AwsArnUtils.looksLikeArn(value) ? value.substring(value.lastIndexOf('/') + 1) : value;
            default -> throw new IllegalStateException("No reading of an address as " + form);
        }).filter(Objects::nonNull).toList();
    }

    /**
     * Whether the header lines of a raw message stand in for {@code key}'s members in a request whose members give
     * {@code values}: the table reads the key from such lines, and the request gives none of its members, or only blank
     * values, which name no address (a SendRawEmail with a blank Source is sent from its message's From).
     */
    private static boolean headersStandIn(String action, String key, Function<String, List<String>> values) {
        return RequestConditionKeys.memberHeaders(action, key) != null && RequestConditionKeys.members(action, key)
                .stream().allMatch(member -> values.apply(member).stream().allMatch(String::isBlank));
    }

    /**
     * The values {@code key} takes from the header lines {@code headers} names in the raw message {@code raw}, the one
     * value of the member carrying it: each line is an address list, read as the send reads it
     * ({@link MimeMessages#mailboxes}), the first mailbox of the first instance of the first line the message has,
     * the mailbox it is sent from, or every mailbox every instance of each lists; the key holds each one's address,
     * or its display name where the table reads it so ({@link RequestConditionKeys#addressForm}). None for no
     * message, or one whose header cannot be read.
     */
    private static List<String> headerValues(String key, List<String> raw,
                                             RequestConditionKeys.MemberHeaders headers) {
        if (raw.size() != 1) {
            return List.of();
        }
        List<Mailbox> mailboxes = headers.every() ? MimeMessages.everyMailbox(raw.getFirst(), headers.names())
                : MimeMessages.firstHeaders(raw.getFirst(), headers.names()).stream().limit(1)
                        .flatMap(line -> MimeMessages.mailboxes(line).stream().limit(1)).toList();
        boolean names = "displayName".equals(RequestConditionKeys.addressForm(key));
        return mailboxes.stream()
                .map(mailbox -> names ? mailbox.getName() : mailbox.getAddress())
                .filter(Objects::nonNull).toList();
    }

    private static void addConditions(Map<String, List<String>> conditions, String key, List<String> values,
                                      boolean arns, String shape, RequestConditionSpelling spelling, boolean blanks) {
        for (String value : values) {
            if (value != null && (blanks || !value.isBlank()) && (!arns || AwsArnUtils.isArn(value))) {
                conditions.computeIfAbsent(key, ignored -> new ArrayList<>())
                        .add(spelling == null ? value : spelling.spell(shape, value));
            }
        }
    }

    /**
     * The scalar values at a member of the table that fills a key's variable, by the name each fills it with: its step
     * {@code *()} steps into each entry of a map, whose key fills it (KMS's {@code EncryptionContext.*()}), and
     * {@code *(name)} into each element of a list, whose member {@code name} fills it (CodeBuild's
     * {@code secondarySources.*(sourceIdentifier).location}); an element whose member holds no value or a JSON null
     * fills nothing. Every name is kept, a blank one and one holding no value included, the latter with no values, and
     * an entry that is a JSON null with null in place of its values, as the request's service keeps the entry
     * ({@link #requestConditions} decides what each key takes of them). A later
     * element of a name replaces an earlier one, as a map built from the list holds it: CodeBuild's build runs with the
     * last of its environment variables of a name. The steps around it are read as {@link #jsonValues} reads them.
     */
    private static Map<String, List<String>> filledValues(JsonNode body, String member, boolean bool) {
        Map<String, List<String>> found = new LinkedHashMap<>();
        filledValues(body, member.split("\\."), 0, found, bool);
        return found;
    }

    private static void filledValues(JsonNode node, String[] path, int step, Map<String, List<String>> found,
                                     boolean bool) {
        if (node == null || node.isNull() || node.isMissingNode() || step == path.length) {
            return;
        }
        if ("*".equals(path[step])) {
            node.forEach(element -> filledValues(element, path, step + 1, found, bool));
            return;
        }
        if (!path[step].startsWith(FILLING_STEP)) {
            filledValues(node.get(path[step]), path, step + 1, found, bool);
            return;
        }
        String named = path[step].substring(FILLING_STEP.length(), path[step].length() - 1);
        if (named.isEmpty()) {
            node.properties().forEach(entry -> fill(found, entry.getKey(), entry.getValue(), path, step, bool));
        } else if (node.isArray()) {
            node.forEach(element -> {
                JsonNode variable = element.get(named);
                if (variable != null && variable.isValueNode() && !variable.isNull()) {
                    fill(found, JsonNodes.asText(variable), element, path, step, bool);
                }
            });
        }
    }

    private static void fill(Map<String, List<String>> found, String variable, JsonNode node, String[] path,
                             int step, boolean bool) {
        found.remove(variable);
        found.put(variable, node.isNull() ? null : jsonValues(node, path, step + 1, new ArrayList<>(), bool));
    }

    /**
     * The keys {@code action} is checked with where a request holds it as {@code attributes} and none is made for it
     * ({@link RequestConditionKeys#pseudoAction}): a decision Amazon SWF is answered with. A key whose member
     * {@code attributes} leaves out has no value. Empty for an action that is none of these.
     */
    public static Optional<Map<String, List<String>>> pseudoActionConditions(String action, JsonNode attributes) {
        return Optional.ofNullable(RequestConditionKeys.pseudoAction(action)).map(pseudo -> {
            Map<String, List<String>> conditions = new HashMap<>();
            pseudo.members().forEach((key, member) -> {
                List<String> values = memberValues(attributes, member, false, JSON_DOCUMENTS);
                if (!values.isEmpty()) {
                    conditions.put(key, values);
                }
            });
            return conditions;
        });
    }

    /**
     * The keys a request for {@code action} carries in its JSON {@code body}, read from the table in
     * {@code request-condition-keys.json} as {@link #requestMemberConditions} reads a JSON request's body: a request
     * a service sends another as the caller, such as the {@code kms:GenerateDataKey} S3 sends KMS with the encryption
     * context it writes, carries {@code kms:EncryptionContext:aws:s3:arn} so. A key holding an ARN whose member names
     * its resource by a name holds the ARN of the resource of that name in {@code region} of {@code accountId}, the
     * caller's account, whose resources a name names whatever account the request is made on, looked up there alone.
     * Null when it carries none.
     */
    public Map<String, List<String>> jsonRequestConditions(String action, JsonNode body, String region,
                                                           String accountId) {
        return requestConditions(action, SentRequest.json(body), region, accountId);
    }

    /**
     * As {@link #jsonRequestConditions}, for a JSON request or a Query request's form ({@link SentRequest}), read from
     * the form as the filter reads a direct Query request's ({@link #formValues}): an SNS Subscribe sent as a form
     * carries its {@code Protocol} as {@code sns:Protocol}. One checked as {@code s3:PutObject}, sent as JSON, carries
     * the Object Lock keys its members set as well, as the filter reads them from an object creation's headers
     * ({@link S3ObjectActions#objectCreationConditions}), and one checked as {@code s3:PutObjectRetention} or
     * {@code s3:PutObjectLegalHold} those of its {@code Retention} or {@code LegalHold}, as the filter reads them from
     * the XML body ({@link S3ObjectActions#retentionBodyConditions}), {@code s3:object-lock-remaining-retention-days}
     * counted from now; the table's keys, {@code s3:x-amz-acl} among them, come from the members at the SDK's input paths when the
     * checks are made ({@link #requestConditionsOfBody}).
     */
    public Map<String, List<String>> requestConditions(String action, SentRequest request, String region,
                                                       String accountId) {
        String namespace = action.substring(0, action.indexOf(':'));
        JsonNode body = request.body();
        boolean form = !request.form().isEmpty();
        Function<String, List<String>> values = form ? named -> typedFormValues(action, request.form(), named)
                : named -> memberValues(body, named, "boolean".equals(RequestConditionKeys.type(action, named)),
                        JSON_DOCUMENTS);
        AwsArnUtils.Arn owner = keyOwner(action, values, accountId, region);
        Map<String, List<String>> conditions = withSourceConditions(action, values, region, accountId,
                sentConditions(action, request, resource -> RequestResources.resourceArns(action, resource, request,
                                regionResolver.partitionForRegion(region), region, accountId,
                                storedResourceFinder(namespace)),
                        new ValueArns((resource, value) -> owner == null
                                ? foundArnInAccount(resource, value, accountId, region)
                                : foundArnInAccount(resource, value, owner.accountId(), owner.region()),
                                idArns(region, accountId)),
                        requestConditionSpelling(namespace)));
        if (form) {
            Map<String, List<String>> own = "iam".equals(namespace) ? iamConditions(action, request::form) : null;
            if (own != null && conditions != null) {
                own.putAll(conditions);
            }
            return own != null ? own : conditions;
        }
        // The Object Lock keys the filter reads from an object's creation's headers, and from a PutObjectRetention's
        // or PutObjectLegalHold's XML body (S3ObjectActions.retentionBodyConditions, legalHoldBodyConditions), are
        // the SDK input's members here: Retention.Mode, Retention.RetainUntilDate and LegalHold.Status.
        return switch (action) {
            case "s3:PutObject" -> withAbsentConditions(withAbsentConditions(conditions,
                    S3ObjectActions.objectCreationConditions(action, S3ObjectActions.headersOfMembers(request::value),
                            clock.instant())), sentEncryptionConditions(action, request, region, accountId));
            case "s3:PutObjectRetention" -> withAbsentConditions(conditions, S3ObjectActions.objectLockConditions(
                    nestedText(body, "Retention", "Mode"), nestedText(body, "Retention", "RetainUntilDate"), null,
                    clock.instant()));
            case "s3:PutObjectLegalHold" -> withAbsentConditions(conditions, S3ObjectActions.objectLockConditions(
                    null, null, nestedText(body, "LegalHold", "Status"), clock.instant()));
            case "eks:UpdateAccessEntry" -> {
                // The table reads no member for this action, whose keys the filter reads from the request as well.
                Map<String, List<String>> keys = EksAccessEntryUpdateConditions.ofBody(body);
                if (conditions != null) {
                    keys.putAll(conditions);
                }
                yield keys;
            }
            default -> !"apigateway".equals(namespace) || body == null ? conditions
                    : withAbsentConditions(sentImportConditions(action, request, region), conditions);
        };
    }

    /**
     * What the definition an import sent as JSON holds says of what it makes. The body is the direct request's, a REST
     * API's definition itself, with what that request's path and query string name beside it: so it has the
     * {@code mode} or, for an HTTP API, the {@code body}, but where the definition is not known yet.
     */
    private Map<String, List<String>> sentImportConditions(String action, SentRequest request, String region) {
        return !request.body().has("mode") && !request.body().has("body") ? null
                : importConditions(action, request.body()::toString, region,
                        name -> request.value("restapi_id".equals(name) ? "restApiId" : name));
    }

    /** The text {@code body} holds at {@code outer.inner}, null when it holds no scalar there. */
    private static String nestedText(JsonNode body, String outer, String inner) {
        JsonNode value = body == null ? null : body.path(outer).path(inner);
        return value != null && value.isValueNode() && !value.isNull() ? JsonNodes.asText(value) : null;
    }

    /**
     * The encryption keys of an object's creation sent as JSON, the KMS key its {@code SSEKMSKeyId} names by its ID or
     * an alias given as the key's ARN, as a direct one's header is ({@link #s3CreationConditionContext}): found in
     * {@code accountId} and the bucket's Region, where S3 reads it.
     */
    private Map<String, List<String>> sentEncryptionConditions(String action, SentRequest request, String region,
                                                               String accountId) {
        return withFoundResourceArns(action, S3ObjectActions.encryptionConditions(
                        request.value("ServerSideEncryption"), request.value("SSEKMSKeyId")),
                accountId, s3BucketRegion(request.value("Bucket"), region));
    }

    /**
     * {@code conditions} with the keys of {@code more} it has none of its own for, such as the Object Lock keys a
     * request sent as JSON sets. As they are when {@code more} is null or empty.
     */
    private static Map<String, List<String>> withAbsentConditions(Map<String, List<String>> conditions,
                                                                  Map<String, List<String>> more) {
        if (more == null || more.isEmpty()) {
            return conditions;
        }
        Map<String, List<String>> with = conditions == null ? new LinkedHashMap<>() : new LinkedHashMap<>(conditions);
        more.forEach(with::putIfAbsent);
        return with;
    }

    /**
     * The values {@code key} takes in a request for {@code action} carrying {@code request}, read as
     * {@link #requestConditions(String, SentRequest, String, String)} reads them with no resource looked up, as its
     * members give them, unspelled. The request resources table names a resource by the value of a key holding no ARN
     * so ({@link RequestResourceMembers.KeyResource}): SES's v1 sends, and its v2 SendEmail, are checked on the identity
     * of their {@code ses:FromAddress}.
     */
    static List<String> keyValues(String action, String key, SentRequest request) {
        Map<String, List<String>> conditions = sentConditions(action, request, resource -> List.of(),
                new ValueArns((resource, value) -> Optional.empty(), (resource, id) -> null), null);
        return conditions == null ? List.of() : conditions.getOrDefault(key, List.of());
    }

    /**
     * Whether {@code request} gives {@code key} from the header lines of its raw message, as
     * {@link #requestConditions(String, SentRequest, String, String)} reads it ({@link #headersStandIn}).
     */
    static boolean readsFromHeaders(String action, String key, SentRequest request) {
        return headersStandIn(action, key, sentValues(action, request, null));
    }

    /**
     * The keys a request for {@code action} carries in {@code request}, as
     * {@link #requestConditions(String, SentRequest, String, String)} reads them, each resource a member names giving
     * {@code resourceArns} and each value naming one {@code valueArns}.
     */
    private static Map<String, List<String>> sentConditions(String action, SentRequest request,
                                                            Function<RequestResourceMembers.Resource,
                                                                    List<String>> resourceArns,
                                                            ValueArns valueArns, RequestConditionSpelling spelling) {
        JsonNode body = request.body();
        boolean form = !request.form().isEmpty();
        // A Query request fills no key from a map's entries, as the filter reads one.
        Function<String, Map<String, List<String>>> filled = form ? NOTHING_FILLED
                : member -> filledValues(body, member, "boolean".equals(RequestConditionKeys.type(action, member)));
        return requestConditions(action, sentValues(action, request, spelling), filled,
                member -> !form && body != null && body.hasNonNull(member), resourceArns, valueArns, spelling);
    }

    /** The values each member of a request for {@code action} carrying {@code request} gives, formatted. */
    private static Function<String, List<String>> sentValues(String action, SentRequest request,
                                                             RequestConditionSpelling spelling) {
        JsonNode body = request.body();
        boolean form = !request.form().isEmpty();
        BiFunction<String, String, JsonNode> documents = documents(action, spelling);
        Function<String, List<String>> values = form ? named -> typedFormValues(action, request.form(), named)
                : named -> memberValues(body, named, "boolean".equals(RequestConditionKeys.type(action, named)),
                        documents);
        // A member the table reads for some APIs alone is read in a request of their protocols alone, a form for
        // Query's and a JSON body for the others': a v2 SendEmail's JSON body gives no ses:FromAddress from a Source
        // member v1's form has.
        Predicate<String> carried = member -> {
            List<String> apis = RequestConditionKeys.memberApis(action, member);
            return apis.isEmpty() || apis.stream().anyMatch(api -> RequestResources.Api.sends(api, form));
        };
        return member -> carried.test(member) ? formattedValues(action, member, values) : List.of();
    }

    /**
     * {@code conditions}, the keys a request for {@code operation}, as {@code <namespace>:<Operation>}, carries as its
     * service reads them itself, each the request condition key table gives that operation's request as the ARN of
     * another service's resource ({@link RequestConditionKeys#foundResource}) holding what the table reads it as: a
     * value that is an ARN of that resource's type as it is, any other the ARN that service finds by it in the
     * request's Region and account, and none where it finds none. S3 reads
     * {@code s3:x-amz-server-side-encryption-aws-kms-key-id} itself, from a write's header naming a KMS key by its ID,
     * an alias or an ARN, and from what an upload recorded. {@code conditions} as they are, null included, where the
     * table gives none of their keys so.
     */
    public Map<String, List<String>> withFoundResourceArns(String operation, Map<String, List<String>> conditions) {
        return withFoundResourceArns(operation, conditions, null, null);
    }

    /**
     * {@link #withFoundResourceArns(String, Map)}, what the service finds looked up where it reads it: in
     * {@code accountId}, the caller's where null, and {@code region}, the request's where null. S3 reads the KMS key
     * a write names in its bucket's Region, and the one a part or a completion carries, which its upload named, in
     * the account of the upload's initiator, whoever sends the part.
     */
    public Map<String, List<String>> withFoundResourceArns(String operation, Map<String, List<String>> conditions,
                                                           String accountId, String region) {
        if (conditions == null || conditions.keySet().stream()
                .noneMatch(key -> RequestConditionKeys.foundResource(operation, key) != null)) {
            return conditions;
        }
        String where = region == null ? requestRegion() : region;
        BiFunction<RequestConditionKeys.FoundResource, String, Optional<String>> found = accountId == null
                ? (resource, value) -> foundArn(resource, value, where)
                : (resource, value) -> foundArnInAccount(resource, value, accountId, where);
        Map<String, List<String>> held = new LinkedHashMap<>();
        conditions.forEach((key, values) -> {
            RequestConditionKeys.FoundResource other = RequestConditionKeys.foundResource(operation, key);
            List<String> kept = other == null ? values
                    : foundResourceArns(other, values, found).stream().distinct().toList();
            if (other == null || !kept.isEmpty()) {
                held.put(key, kept);
            }
        });
        return held;
    }

    /** The ARN of the caller's resource of the type {@code resource} gives, its service finding it by {@code value}. */
    private Optional<String> foundArn(RequestConditionKeys.FoundResource resource, String value, String region) {
        return storedResourceArns(resource.namespace()).stream()
                .flatMap(stored -> stored.findNamedByOtherService(resource.type(), value, region).stream()).findFirst();
    }

    /** As {@link #foundArn}, {@code accountId}'s resource. */
    private Optional<String> foundArnInAccount(RequestConditionKeys.FoundResource resource, String value,
                                               String accountId, String region) {
        return storedResourceArns(resource.namespace()).stream()
                .flatMap(stored -> stored.findNamedByOtherServiceInAccount(resource.type(), value, accountId, region)
                        .stream()).findFirst();
    }

    /**
     * The resource a request for {@code entry} acts on, whose account and Region KMS finds the key the request names
     * in, where a key holds that KMS key's ARN and the request names the resource by an ARN
     * ({@link RequestConditionKeys#arnResource}): the one of {@code accountId}, the caller's, its service finds by the
     * ARN, else the one the ARN names. A key ID or an alias in an UpdateSecret of another account's secret names that
     * account's KMS key, as Secrets Manager reads it. Null for any other request, whose key is found in the caller's
     * account.
     */
    private AwsArnUtils.Arn keyOwner(String entry, Function<String, List<String>> values, String accountId,
                                     String region) {
        List<String> keys = RequestConditionKeys.requestKeys(entry);
        if (keys.stream().map(key -> RequestConditionKeys.foundResource(entry, key))
                .noneMatch(found -> found != null && "kms".equals(found.namespace()))) {
            return null;
        }
        String namespace = entry.substring(0, entry.indexOf(':'));
        for (String key : keys) {
            RequestResourceMembers.Resource resource = RequestConditionKeys.arnResource(entry, key);
            String named = resource == null ? null : RequestConditionKeys.members(entry, key).stream()
                    .flatMap(member -> values.apply(member).stream()).filter(AwsArnUtils::isArn).findFirst().orElse(null);
            if (named != null) {
                return AwsArnUtils.parse(storedResourceArns(namespace).stream().flatMap(stored -> stored.findInAccount(
                        resource.types().getFirst(), List.of(named), accountId, region).stream()).findFirst()
                        .orElse(named));
            }
        }
        return null;
    }

    /** The registered spelling of the namespace's request members; null when there is none. */
    private RequestConditionSpelling requestConditionSpelling(String namespace) {
        if (requestConditionSpellings == null || requestConditionSpellings.isUnsatisfied()) {
            return null;
        }
        for (RequestConditionSpelling spelling : requestConditionSpellings) {
            if (spelling.namespace().equals(namespace)) {
                return spelling;
            }
        }
        return null;
    }

    /** The same destination default the sync handler uses for omitted create/list/delete types. */
    private Map<String, List<String>> ssmSyncConditionContext(String action, ContainerRequestContext ctx) {
        if (!RequestConditionKeys.takes(action, "ssm:SyncType")) {
            return null;
        }
        JsonNode body = bufferedJsonBody(ctx);
        if (body == null || !body.isObject()) {
            return null;
        }
        for (String member : RequestConditionKeys.members(action, "ssm:SyncType")) {
            JsonNode value = body.get(member);
            if (value != null && !value.isNull()) {
                return value.isString() ? Map.of("ssm:SyncType", List.of(JsonNodes.asText(value))) : null;
            }
        }
        return "ssm:UpdateResourceDataSync".equals(action)
                ? null : Map.of("ssm:SyncType", List.of("SyncToDestination"));
    }

    /**
     * Gives each key of {@code action} that holds whose something is ({@link RequestConditionKeys#callerUserKeys}) the
     * caller's {@code aws:userid}. A request that names the thing has its owner, or none where that has none
     * ({@link #NAMED_OWNER}). A listing of all that the caller's role owns is no one session's: on one that a session
     * of a role makes the key has no value, unless the request asks for that session's own alone
     * ({@link #OWN_SESSION}).
     */
    private static void putCallerUser(Map<String, List<String>> conditions, String action) {
        List<String> ownSession = conditions.remove(OWN_SESSION);
        List<String> named = conditions.remove(NAMED_OWNER);
        if (action == null) {
            return;
        }
        List<String> userId = conditions.get(IamGlobalConditionKeys.key(ValueSource.PRINCIPAL_ID));
        List<String> type = conditions.get(IamGlobalConditionKeys.key(ValueSource.PRINCIPAL_TYPE));
        boolean oneSession = type != null && !type.contains(IamService.CallerArns.TYPE_ASSUMED_ROLE);
        RequestConditionKeys.callerUserKeys(action).forEach((key, roleLevel) -> {
            if (userId != null && !conditions.containsKey(key) && (named == null || !named.contains(key))
                    && (roleLevel.isEmpty() || oneSession || ownSession != null && ownSession.contains(key))) {
                conditions.put(key, userId);
            }
        });
    }

    public static Map<String, List<String>> withGlobalContext(Map<String, List<String>> serviceContext,
                                                        String resourceArn, String region,
                                                        String accountId, String resourceOwnerAccountId) {
        return withGlobalContext(serviceContext, resourceArn, region, accountId, resourceOwnerAccountId, null);
    }

    public static Map<String, List<String>> withGlobalContext(Map<String, List<String>> serviceContext,
                                                        String resourceArn, String region,
                                                        String accountId, String resourceOwnerAccountId, String action) {
        Map<String, List<String>> conditions = serviceContext == null
                ? new LinkedHashMap<>()
                : new LinkedHashMap<>(serviceContext);
        putResourceAccount(conditions, resourceArn, resourceOwnerAccountId, action);
        putIfPresent(conditions, ValueSource.PRINCIPAL_ACCOUNT, accountId);
        if (action != null) {
            for (String key : RequestConditionKeys.callerAccountKeys(action)) {
                // The record of a resource already there says who created it, which its next caller is not.
                if (!conditions.containsKey(key)) {
                    putIfPresent(conditions, key, accountId);
                }
            }
        }
        putCallerUser(conditions, action);
        List<String> invokedIn = conditions.remove(INVOKED_IN);
        putRegionCalled(conditions, invokedIn == null ? region : invokedIn.getFirst());
        putDirectCallValues(conditions);
        // This key exists for signed AWS credentials, not anonymous resource-policy callers.
        if ("anonymous".equals(accountId)) {
            IamGlobalConditionKeys.keys(ValueSource.SERVICE_PRINCIPAL).forEach(conditions::remove);
        } else {
            // Enforcement evaluates signed IAM credentials, not direct AWS service principals.
            IamGlobalConditionKeys.put(conditions, ValueSource.SERVICE_PRINCIPAL, List.of("false"));
        }
        putRequestTime(conditions);
        if (action != null) {
            putEquatedGlobalKeys(conditions, action);
        }
        return conditions;
    }

    /**
     * Adds the value of each global key {@code conditions} hold under each key {@code action} takes that a service's
     * guide equates with it ({@link RequestConditionKeys#equatedKeys}), in place of any the context holds: "All Amazon
     * EC2 actions support the aws:RequestedRegion and ec2:Region condition keys". None for a global key the context
     * holds no value of.
     */
    private static void putEquatedGlobalKeys(Map<String, List<String>> conditions, String action) {
        RequestConditionKeys.equatedKeys(action).forEach((key, equals) -> conditions.entrySet().stream()
                .filter(entry -> entry.getKey().equalsIgnoreCase(equals) && entry.getValue() != null)
                .findFirst()
                .map(Map.Entry::getValue)
                .ifPresent(value -> conditions.put(key, List.copyOf(value))));
    }

    /**
     * The global keys of an AssumeRoleWithSAML or an AssumeRoleWithWebIdentity, which no AWS credentials sign: those
     * {@link #withGlobalContext} gives a request, without the ones that describe its signer. The IAM user guide has
     * {@code aws:PrincipalIsAWSService} "present in the request context for all signed API requests that use AWS
     * credentials" alone, and does not say which account {@code aws:PrincipalAccount} names for an identity an
     * assertion or a token authenticates, so that key is left out too.
     */
    public static Map<String, List<String>> federatedRequestContext(String resourceArn, String region,
                                                                    String resourceOwnerAccountId, String action) {
        Map<String, List<String>> conditions = withGlobalContext(null, resourceArn, region, null,
                resourceOwnerAccountId, action);
        IamGlobalConditionKeys.keys(ValueSource.SERVICE_PRINCIPAL).forEach(conditions::remove);
        return conditions;
    }

    /**
     * Adds the keys an anonymous request carries, with the values the IAM user guide gives one
     * ({@link IamGlobalConditionKeys#anonymousValues}).
     */
    public static void putAnonymousPrincipalKeys(Map<String, List<String>> conditions) {
        IamGlobalConditionKeys.anonymousValues().forEach((key, value) -> conditions.put(key, List.of(value)));
    }

    /**
     * Adds the keys the connection a request arrived on gives it: the address it was made from under each key the IAM
     * user guide says takes the requester's IP address ({@link IamGlobalConditionKeys#requesterAddressKeys}), whether
     * it was sent over TLS under each it says takes that ({@link IamGlobalConditionKeys#sentOverTlsKeys}), and each key
     * the caller provides in an HTTP header it sent ({@link RequestConnection#headerKeys}). On a call an AWS service
     * makes with forward access sessions, a context holding the values the guide gives such a call
     * ({@link IamGlobalConditionKeys#forwardedCallValues}), a key the guide says such a call has redacted is left out
     * ({@link IamGlobalConditionKeys#redactedOnServiceCalls}), and so is one the forward access sessions page says what
     * such a call carries of the initial request under ({@link IamGlobalConditionKeys#forwardedCallConnections}): the
     * initial request's value of each it carries is put by what makes the call ({@link #forwardedConnectionKeys}), as
     * this connection's is not. Nothing is added for a null {@code connection}, a check
     * made off a request or a request Floci makes for a service. A value the context already holds is kept.
     */
    public static void putConnectionKeys(Map<String, List<String>> conditions, RequestConnection connection) {
        putConnectionKeys(conditions, connection, null);
    }

    /**
     * As above, for a request for {@code action}. Made through a VPC endpoint ({@link RequestConnection#endpoint}), a
     * key the guide says such a request does not carry is left out
     * ({@link IamGlobalConditionKeys#notCarriedThroughEndpoint}), and each it says only such a request carries, for the
     * action ({@link IamGlobalConditionKeys#carriedThroughEndpoint}), takes what the endpoint gives it
     * ({@link IamGlobalConditionKeys#endpointKeys}), none when the endpoint gives nothing. Each S3 key the action takes
     * that holds a property of how the request was signed or sent takes the one the connection gives it
     * ({@link #putSigningKeys}). A key AWS says is not available for the action has no value
     * ({@link RequestConditionKeys#pseudoAction}).
     */
    public static void putConnectionKeys(Map<String, List<String>> conditions, RequestConnection connection,
                                         String action) {
        if (connection != null) {
            putKeysOf(conditions, connection, action);
        }
        RequestConditionKeys.PseudoAction pseudo = RequestConditionKeys.pseudoAction(action);
        if (pseudo != null) {
            conditions.keySet().removeIf(pseudo.notCarried()::contains);
        }
    }

    private static void putKeysOf(Map<String, List<String>> conditions, RequestConnection connection, String action) {
        boolean viaService = isForwardedCall(conditions);
        RequestEndpoint endpoint = connection.endpoint();
        IamGlobalConditionKeys.requesterAddressKeys().stream()
                .filter(key -> endpoint == null || !IamGlobalConditionKeys.notCarriedThroughEndpoint(key))
                .forEach(key -> putConnectionKey(conditions, key, connection.sourceIp(), viaService));
        IamGlobalConditionKeys.sentOverTlsKeys().forEach(key ->
                putConnectionKey(conditions, key, Boolean.toString(connection.secure()), viaService));
        connection.headerKeys().forEach((key, value) -> putConnectionKey(conditions, key, value, viaService));
        putSigningKeys(conditions, connection.signing(), connection.tlsVersion(), action, viaService);
        if (endpoint == null) {
            return;
        }
        for (EndpointValue value : EndpointValue.values()) {
            IamGlobalConditionKeys.endpointKeys(value).stream()
                    .filter(key -> IamGlobalConditionKeys.carriedThroughEndpoint(key, action))
                    .forEach(key -> putConnectionKey(conditions, key, endpoint.value(value), viaService));
        }
    }

    /**
     * Each S3 key {@code action} takes that AWS's pages say holds a property of how the request was signed or sent
     * ({@link S3ControlTagConditionKeys#signingKeys}), with the value {@code signing} or {@code tlsVersion} gives
     * it: the value the way of signing gives, the algorithm signed with where it is a signature version's value, the
     * age of the signature in the unit the pages give, the value of the header the key holds, or the TLS version, for
     * a key given for the way and version of the signing. A key a call a service makes for its caller has redacted is
     * left out of one, and a value the context already holds is kept.
     */
    public static void putSigningKeys(Map<String, List<String>> conditions, RequestSigning signing, String tlsVersion,
                                      String action, boolean viaService) {
        if (action == null) {
            return;
        }
        S3ControlTagConditionKeys.signingKeys().forEach((key, facts) -> {
            if (!S3ControlTagConditionKeys.takes(action, key) || viaService && facts.redactedOnServiceCalls()) {
                return;
            }
            String value = switch (facts.valueFrom()) {
                case S3ControlTagConditionKeys.AUTHENTICATION_METHOD ->
                        facts.givenFor(signing) ? facts.values().get(signing.method()) : null;
                case S3ControlTagConditionKeys.SIGNATURE_VERSION ->
                        facts.givenFor(signing) && facts.values().containsValue(signing.algorithm())
                                ? signing.algorithm() : null;
                case S3ControlTagConditionKeys.SIGNATURE_AGE ->
                        facts.givenFor(signing) && signing.signatureAge() != null && facts.unit() != null
                                ? Long.toString(facts.unit().convert(signing.signatureAge())) : null;
                case S3ControlTagConditionKeys.HEADER ->
                        facts.givenFor(signing) ? signing.headers().get(facts.header()) : null;
                case S3ControlTagConditionKeys.TLS_VERSION -> tlsVersion;
                default -> null;
            };
            if (value != null && !value.isBlank()) {
                conditions.putIfAbsent(key, List.of(value));
            }
        });
    }

    /**
     * {@code conditions} with the S3 keys {@code signing} gives each of {@code actions} ({@link #putSigningKeys}), for
     * a request whose signing no connection shows: a browser POST, signed in its form.
     */
    public static Map<String, List<String>> withSigningKeys(Map<String, List<String>> conditions,
                                                            RequestSigning signing, Collection<String> actions) {
        Map<String, List<String>> context = conditions == null ? new LinkedHashMap<>()
                : new LinkedHashMap<>(conditions);
        actions.forEach(action -> putSigningKeys(context, signing, null, action, false));
        return context.isEmpty() ? conditions : context;
    }

    /**
     * The keys of {@code initial}, the context of the request a call a service makes with forward access sessions
     * follows, that the forward access sessions page says such a call carries the same value of
     * ({@link IamGlobalConditionKeys.ForwardedConnection#SAME}): aws:SourceIp, "A FAS request can occur after an
     * initial request reaches a public AWS service endpoint. In this case, subsequent FAS requests use the same
     * aws:SourceIP condition key value", none where the initial request carried none, one made through a VPC endpoint.
     */
    public static Map<String, List<String>> forwardedConnectionKeys(Map<String, List<String>> initial) {
        Map<String, List<String>> kept = new HashMap<>();
        IamGlobalConditionKeys.forwardedCallConnections().forEach((key, carried) -> {
            if (carried == IamGlobalConditionKeys.ForwardedConnection.SAME && initial.get(key) != null) {
                kept.put(key, initial.get(key));
            }
        });
        return Map.copyOf(kept);
    }

    /** Whether {@code conditions} holds the values the guide gives a call made with forward access sessions. */
    static boolean isForwardedCall(Map<String, List<String>> conditions) {
        Map<String, String> forwarded = IamGlobalConditionKeys.forwardedCallValues();
        return !forwarded.isEmpty() && forwarded.entrySet().stream()
                .allMatch(value -> List.of(value.getValue()).equals(conditions.get(value.getKey())));
    }

    /**
     * The condition keys of the request {@code use} gives, which a service makes on {@code target} for its caller:
     * those its body carries, the ones every such call holds ({@link #putForwardedCall}), those its action holds on
     * such a call alone ({@link IamAuthorizedActions#forwardedKeys}), and those the resource gives it
     * ({@link #withResourceContext}).
     *
     * @param partition     the partition of the caller, whose service endpoint the request comes through
     * @param callerAccount the caller's account, whose resources the request names by name
     * @param request       the JSON body of the forwarded request, or null for one whose body no condition key reads
     */
    public Map<String, List<String>> forwardedConditions(IamAuthorizedActions.Forwarded use, String target,
                                                         String region, String partition, String callerAccount,
                                                         JsonNode request) {
        return forwardedConditions(use, target, region, partition, callerAccount, request, null);
    }

    /**
     * As {@link #forwardedConditions(IamAuthorizedActions.Forwarded, String, String, String, String, JsonNode)}, for a
     * request that the service {@code forwardedBy}, a principal, forwarded for the caller (null for one no service
     * forwarded): the chain {@code aws:CalledVia} lists names it before the service that makes the request
     * ({@link #calledViaChain}).
     */
    public Map<String, List<String>> forwardedConditions(IamAuthorizedActions.Forwarded use, String target,
                                                         String region, String partition, String callerAccount,
                                                         JsonNode request, String forwardedBy) {
        Map<String, List<String>> context = carriedConditions(use, request, region, callerAccount);
        IamAuthorizedActions.forwardedKeys(use.action()).forEach(key -> context.put(key, List.of("true")));
        putForwardedCall(context, use.viaService(), use.endpoint(), region, partition);
        if (use.calledVia() != null) {
            putCalledVia(context, calledViaChain(forwardedBy, use.calledVia()));
        } else if (forwardedBy != null && use.endpoint() != null) {
            putCalledVia(context, calledViaChain(forwardedBy, ServicePrincipals.of(use.endpoint())));
        }
        return withResourceContext(context, use.action(), target);
    }

    /**
     * Adds the keys every call a service makes for its caller holds, in place of any the context holds: the values the
     * IAM user guide gives such a call ({@link #putForwardedCallValues}), the principal of the service making it, whose
     * endpoint {@code endpoint} names ({@link #putForwardingService}), and, under {@code viaService} where the action
     * takes one, that endpoint in {@code region} of {@code partition}, the request's, which a custom Region of a China
     * or GovCloud deployment keeps.
     */
    public static void putForwardedCall(Map<String, List<String>> conditions, String viaService, String endpoint,
                                        String region, String partition) {
        putForwardedCallValues(conditions);
        putForwardingService(conditions, endpoint);
        if (viaService != null) {
            AwsPartition endpoints = AwsPartitions.find(partition)
                    .orElseGet(() -> AwsPartitions.forRegionOrCommercial(region));
            conditions.put(viaService, List.of(endpoints.regionalHostname(endpoint, region)));
        }
    }

    /**
     * The condition keys the body {@code request} of the request {@code use} gives carries, whoever makes it: those of
     * its members, a grant's encryption context among them, and as unknown ({@link IamPolicyEvaluator#UNKNOWN_KEYS})
     * those of the members AWS documents no value of, and those keys it documents none of for the service.
     */
    public Map<String, List<String>> carriedConditions(IamAuthorizedActions.Forwarded use, JsonNode request,
                                                       String region, String accountId) {
        Map<String, List<String>> context = new HashMap<>();
        Map<String, List<String>> carried = request == null ? null
                : jsonRequestConditions(use.action(), request, region, accountId);
        if (carried != null) {
            context.putAll(carried);
        }
        if (use.unknown().isEmpty()) {
            return context;
        }
        // A key naming each pair of a map (kms:EncryptionContext:${EncryptionContextKey}) is unknown for every pair.
        Stream<String> ofMembers = RequestConditionKeys.requestKeys(use.action()).stream()
                .filter(key -> RequestConditionKeys.members(use.action(), key).stream()
                        .anyMatch(member -> use.unknown().contains(member.split("\\.", 2)[0])))
                .map(key -> KEY_VARIABLE.matcher(key).replaceFirst("*"));
        // A key no member holds, as kms:ViaService, is named itself.
        context.put(IamPolicyEvaluator.UNKNOWN_KEYS, Stream.concat(ofMembers,
                use.unknown().stream().filter(name -> name.indexOf(':') > 0)).toList());
        return context;
    }

    /**
     * Adds the value the IAM user guide gives each key on a call a service makes with forward access sessions
     * ({@link IamGlobalConditionKeys#forwardedCallValues}), in place of any the context holds.
     */
    public static void putForwardedCallValues(Map<String, List<String>> conditions) {
        IamGlobalConditionKeys.forwardedCallValues().forEach((key, value) -> conditions.put(key, List.of(value)));
    }

    /**
     * Adds the keys naming {@code service}, a principal, as the one service that made the request for the caller:
     * "When FAS requests are made, aws:CalledVia, aws:CalledViaFirst, and aws:CalledViaLast condition keys are
     * populated with the service principal of the service that initiated the FAS call" (IAM user guide, "Forward access
     * sessions").
     */
    public static void putCalledVia(Map<String, List<String>> conditions, String service) {
        putCalledVia(conditions, List.of(service));
    }

    /**
     * Adds the keys naming {@code chain}, the principals of the services that made the request for the caller in the
     * order each passed it on, each key as its entry says it holds them
     * ({@link IamGlobalConditionKeys#forwardedCallServices}), in place of any the context holds: "The
     * {@code aws:CalledVia} key contains an ordered list of each service in the chain that made requests
     * on the principal's behalf", and {@code aws:CalledViaFirst} and {@code aws:CalledViaLast} name its first and last
     * (IAM user guide, "AWS global condition context keys"). A request CloudFormation sent to DynamoDB, which asked AWS
     * KMS, holds {@code cloudformation.amazonaws.com} and {@code dynamodb.amazonaws.com}, in that order. Build the
     * chain with {@link #calledViaChain}.
     *
     * @throws IllegalArgumentException when {@code chain} names no service: a request no service made has none of the keys
     */
    public static void putCalledVia(Map<String, List<String>> conditions, List<String> chain) {
        if (chain.isEmpty()) {
            throw new IllegalArgumentException("A chain of services that made a request names at least one");
        }
        List<String> principals = List.copyOf(chain);
        IamGlobalConditionKeys.forwardedCallServices().forEach((key, position) -> conditions.put(key,
                switch (position) {
                    case CHAIN -> principals;
                    case FIRST -> List.of(principals.getFirst());
                    case LAST -> List.of(principals.getLast());
                }));
    }

    /**
     * Adds the keys naming the services a request came through as unknown ({@link IamPolicyEvaluator#UNKNOWN_KEYS}),
     * beside those the context lists already: for a request a service makes for the caller where nothing AWS publishes
     * says what they name. An Allow that depends on one does not hold then, and a Deny does.
     */
    public static void putCalledViaUnknown(Map<String, List<String>> conditions) {
        List<String> unknown = new ArrayList<>(conditions.getOrDefault(IamPolicyEvaluator.UNKNOWN_KEYS, List.of()));
        IamGlobalConditionKeys.forwardedCallServiceKeys().stream().sorted().forEach(unknown::add);
        conditions.put(IamPolicyEvaluator.UNKNOWN_KEYS, unknown);
    }

    /**
     * The chain of services a request {@code service} makes for the caller comes through: {@code service} alone, or,
     * for a request that {@code forwardedBy} forwarded for the caller first (a read Athena sends S3 with the caller's
     * forward access session, for which S3 asks AWS KMS), {@code forwardedBy} and then {@code service}. A null
     * {@code forwardedBy} is a request no service forwarded.
     */
    public static List<String> calledViaChain(String forwardedBy, String service) {
        return forwardedBy == null ? List.of(service) : List.of(forwardedBy, service);
    }

    /**
     * Adds the principal of the service whose endpoint {@code endpoint} names, which makes a call with forward access
     * sessions, under each key the IAM user guide says such a call holds it in ({@link #putCalledVia(Map, String)}):
     * the {@code kms:GenerateDataKey} S3 asks for a PutObject under a customer managed key holds {@code aws:CalledVia}
     * {@code s3.amazonaws.com}. One service makes the call, so each key holds that one principal. Nothing is added for
     * a null {@code endpoint}.
     */
    public static void putForwardingService(Map<String, List<String>> conditions, String endpoint) {
        if (endpoint != null) {
            putForwardingServices(conditions, List.of(endpoint));
        }
    }

    /**
     * Adds the principals of the services whose endpoints {@code endpoints} name, in the order they made their calls
     * for the principal, the last making this one ({@link #putCalledVia(Map, List)}). The
     * {@code kms:Decrypt} S3 asks for the object a DynamoDB import reads holds {@code aws:CalledVia}
     * {@code dynamodb.amazonaws.com} and {@code s3.amazonaws.com}, in that order. Nothing is added for no endpoint.
     */
    public static void putForwardingServices(Map<String, List<String>> conditions, List<String> endpoints) {
        if (!endpoints.isEmpty()) {
            putCalledVia(conditions, endpoints.stream().map(ServicePrincipals::of).toList());
        }
    }

    /**
     * Whether {@code conditions} are those of a call an AWS service makes for the principal: they hold every value
     * {@link #putForwardedCallValues} puts, read by key whatever its case, as a condition key is.
     */
    public static boolean forwardedCall(Map<String, List<String>> conditions) {
        return conditions != null && IamGlobalConditionKeys.forwardedCallValues().entrySet().stream()
                .allMatch(value -> conditionValues(conditions, value.getKey()).contains(value.getValue()));
    }

    /** The values {@code conditions} hold under {@code key}, read whatever its case, as a condition key is. */
    public static List<String> conditionValues(Map<String, List<String>> conditions, String key) {
        if (conditions == null) {
            return List.of();
        }
        List<String> exact = conditions.get(key);
        if (exact != null) {
            return exact;
        }
        for (Map.Entry<String, List<String>> entry : conditions.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(key) && entry.getValue() != null) {
                return entry.getValue();
            }
        }
        return List.of();
    }

    /**
     * The pairs a request for {@code action} gives the member its condition keys hold the pairs of
     * ({@link RequestConditionKeys#pairKeys}: an Encrypt's encryption context), as {@code context} holds them. A pair
     * the keys give no value for, as they give none for a blank name, is kept with a null one: it is still in the
     * request. Null when a request for the action carries no such member.
     */
    public static Map<String, String> requestPairs(String action, Map<String, List<String>> context) {
        RequestConditionKeys.PairKeys keys = RequestConditionKeys.pairKeys(action);
        if (keys == null) {
            return null;
        }
        Map<String, String> pairs = new LinkedHashMap<>();
        for (String name : conditionValues(context, keys.names())) {
            if (name == null) {
                continue;
            }
            List<String> values = name.isEmpty() ? List.of() : conditionValues(context, keys.prefix() + name);
            pairs.put(name, values.isEmpty() ? null : values.getFirst());
        }
        return pairs;
    }

    /**
     * Adds the value the IAM user guide gives each key on a call the principal makes directly
     * ({@link IamGlobalConditionKeys#directCallValues}). A value the context already holds is kept, so a call a
     * service forwards keeps its own.
     */
    public static void putDirectCallValues(Map<String, List<String>> conditions) {
        IamGlobalConditionKeys.directCallValues().forEach((key, value) -> conditions.putIfAbsent(key, List.of(value)));
    }

    /**
     * Adds {@code true} under each key the IAM user guide says takes whether the request was sent using TLS
     * ({@link IamGlobalConditionKeys#sentOverTlsKeys}), for a request an AWS service makes itself, of another service
     * or of STS for a role, which no caller sent. The guide says the key "is always included in the request context",
     * with no exception for a service's requests, and services call each other over TLS: "All data that passes
     * between Step Functions and integrated services is encrypted using Transport Layer Security (TLS)". So an Allow
     * on {@code Bool aws:SecureTransport true} allows such a request, and a Deny on {@code Bool aws:SecureTransport
     * false} does not match it, as a Deny on {@code BoolIfExists} would if the key were left out. A value the context
     * already holds is kept.
     *
     * <p>Only for a request Floci makes for a service, never for one a caller sent, which carries how it arrived
     * ({@link #putConnectionKeys}).
     *
     * <p>https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_policies_condition-keys.html<br>
     * https://docs.aws.amazon.com/step-functions/latest/dg/encryption-in-transit.html<br>
     * https://docs.aws.amazon.com/firehose/latest/dev/encryption.html<br>
     * https://docs.aws.amazon.com/wellarchitected/latest/security-pillar/sec_protect_data_transit_encrypt.html
     */
    public static void putServiceCallTransport(Map<String, List<String>> conditions) {
        IamGlobalConditionKeys.sentOverTlsKeys().forEach(key -> conditions.putIfAbsent(key, List.of("true")));
    }

    /**
     * {@code context}, or an empty one for null, for an action a request sent to one Region invokes in {@code region},
     * which {@link #withGlobalContext} then gives the keys that take the Region called: a DynamoDB UpdateTable adding a
     * replica "invokes the CreateTableReplica action in the destination Region" (botocore), and the policy the DynamoDB
     * developer guide allows it by has {@code aws:RequestedRegion} the replicas' Regions for the actions they need and
     * the table's own for UpdateTable
     * (https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/globaltables-security.html).
     */
    public static Map<String, List<String>> invokedIn(Map<String, List<String>> context, String region) {
        Map<String, List<String>> invoked = context == null ? new HashMap<>() : new HashMap<>(context);
        invoked.put(INVOKED_IN, List.of(region));
        return invoked;
    }

    /**
     * Adds {@code region}, the Region the request was called in, under each key the IAM user guide says takes it
     * ({@link IamGlobalConditionKeys#regionCalledKeys}), in place of any the context holds. Nothing is added for a null
     * or blank {@code region}.
     */
    public static void putRegionCalled(Map<String, List<String>> conditions, String region) {
        IamGlobalConditionKeys.regionCalledKeys().forEach(key -> putIfPresent(conditions, key, region));
    }

    /** A context holding only {@code region} as the Region the request was called in ({@link #putRegionCalled}). */
    public static Map<String, List<String>> regionCalledContext(String region) {
        Map<String, List<String>> conditions = new HashMap<>();
        putRegionCalled(conditions, region);
        return conditions;
    }

    /**
     * The Region {@code conditions} say the request was called in, under the first key the IAM user guide says takes
     * it ({@link IamGlobalConditionKeys#regionCalledKeys}) that holds a value; null when none does.
     */
    public static String regionCalled(Map<String, List<String>> conditions) {
        for (String key : IamGlobalConditionKeys.regionCalledKeys()) {
            List<String> values = conditionValues(conditions, key);
            if (!values.isEmpty()) {
                return values.getFirst();
            }
        }
        return null;
    }

    /** The account of the caller {@code conditions} were gathered for, its {@code aws:PrincipalAccount}, or null. */
    public static String principalAccount(Map<String, List<String>> conditions) {
        for (String key : IamGlobalConditionKeys.keys(ValueSource.PRINCIPAL_ACCOUNT)) {
            List<String> values = conditionValues(conditions, key);
            if (!values.isEmpty()) {
                return values.getFirst();
            }
        }
        return null;
    }

    /**
     * The keys {@code connection} gives a request ({@link #putConnectionKeys}) and the time of the request
     * ({@link #putRequestTime}), for a policy a service evaluates on its own against the request, such as the one a
     * Lambda authorizer returns.
     */
    public static Map<String, List<String>> connectionContext(RequestConnection connection) {
        Map<String, List<String>> conditions = new HashMap<>();
        putConnectionKeys(conditions, connection);
        putRequestTime(conditions);
        return conditions;
    }

    private static void putConnectionKey(Map<String, List<String>> conditions, String key, String value,
                                         boolean viaService) {
        if (value != null && !value.isBlank() && !(viaService && (IamGlobalConditionKeys.redactedOnServiceCalls(key)
                || IamGlobalConditionKeys.forwardedCallConnections().containsKey(key)))) {
            conditions.putIfAbsent(key, List.of(value));
        }
    }

    /**
     * The time of the request, which the IAM User Guide says "is always included in the request
     * context" under two keys: {@code aws:CurrentTime}, a Date, and {@code aws:EpochTime}, "the
     * date and time of the request in epoch or Unix time", a Date and a Numeric, so whole seconds.
     * Every context a request is evaluated against carries them, including those built outside
     * {@link #withGlobalContext}, such as S3's own bucket-policy check.
     */
    public static void putRequestTime(Map<String, List<String>> conditions) {
        Instant now = Instant.now();
        IamGlobalConditionKeys.put(conditions, ValueSource.REQUEST_TIME, List.of(now.toString()));
        IamGlobalConditionKeys.put(conditions, ValueSource.REQUEST_EPOCH_TIME,
                List.of(Long.toString(now.getEpochSecond())));
    }

    private static void putResourceAccount(Map<String, List<String>> conditions, String resourceArn,
                                           String resourceOwnerAccountId, String action) {
        // S3 ARNs omit the owner account. Both condition keys must use the stored bucket owner,
        // never the caller; leave them absent when neither the ARN nor service state knows it.
        String account = AwsArnUtils.accountOrDefault(resourceArn, null);
        if (account == null || account.isBlank()) {
            account = resourceOwnerAccountId;
        }
        putResourceAccountKeys(conditions, account, action);
    }

    /**
     * {@code aws:ResourceAccount}, the account owning the resource, and its value under each S3 key the S3 user guide
     * equates with it, for an action the Service Reference gives that key ({@link #putEquatedKeys}). All are left out
     * when the account is unknown.
     */
    public static void putResourceAccountKeys(Map<String, List<String>> conditions, String account, String action) {
        putIfPresent(conditions, ValueSource.RESOURCE_ACCOUNT, account);
        putEquatedKeys(conditions, IamGlobalConditionKeys.keys(ValueSource.RESOURCE_ACCOUNT), account, action);
    }

    /**
     * {@code value}, the value of {@code globalKeys}, under each S3 key the S3 user guide equates with one of them, for
     * an action the Service Reference gives that key ({@link S3ControlTagConditionKeys#equatedKeys}): "You can use
     * either the aws:ResourceAccount or s3:ResourceAccount condition key". None when the value is unknown.
     */
    private static void putEquatedKeys(Map<String, List<String>> conditions, Set<String> globalKeys, String value,
                                       String action) {
        S3ControlTagConditionKeys.equatedKeys().forEach((key, equals) -> {
            if (globalKeys.stream().anyMatch(equals::equalsIgnoreCase)
                    && S3ControlTagConditionKeys.takes(action, key)) {
                putIfPresent(conditions, key, value);
            }
        });
    }

    /**
     * The request context of a call an AWS service makes on its own behalf, such as SES publishing to
     * a topic, from the IAM User Guide's global condition keys: {@code aws:PrincipalIsAWSService} is
     * {@code true}; {@code aws:PrincipalServiceName} and {@code aws:PrincipalServiceNamesList} name the
     * service; {@code aws:SourceArn} and {@code aws:SourceAccount} name the resource whose
     * configuration triggered the call, when it has them; and {@code aws:ResourceAccount} and
     * {@code aws:RequestedRegion} describe the target; {@code aws:CurrentTime} and
     * {@code aws:EpochTime} carry the time of the request, as on every request. The keys that describe an IAM principal,
     * {@code aws:PrincipalArn} and {@code aws:PrincipalAccount} among them, are left out: no IAM
     * principal makes the call. A call to an SNS topic also carries each key the Amazon SNS developer guide
     * says the service sets, from {@link SnsPublisherKeys}: {@code aws:SourceOwner}, the source account, for
     * CloudWatch, SES and the others it lists.
     */
    public static Map<String, List<String>> serviceCallContext(String servicePrincipal, String resourceArn,
                                                               String resourceOwnerAccountId,
                                                               String sourceArn, String sourceAccount) {
        return serviceCallContext(servicePrincipal, resourceArn, resourceOwnerAccountId, sourceArn, sourceAccount, null);
    }

    public static Map<String, List<String>> serviceCallContext(String servicePrincipal, String resourceArn,
                                                               String resourceOwnerAccountId,
                                                               String sourceArn, String sourceAccount, String action) {
        Map<String, List<String>> conditions = new LinkedHashMap<>();
        IamGlobalConditionKeys.put(conditions, ValueSource.SERVICE_PRINCIPAL, List.of("true"));
        putDirectCallValues(conditions);
        IamGlobalConditionKeys.put(conditions, ValueSource.SERVICE_PRINCIPAL_NAME, List.of(servicePrincipal));
        IamGlobalConditionKeys.put(conditions, ValueSource.SERVICE_PRINCIPAL_NAMES, List.of(servicePrincipal));
        putIfPresent(conditions, ValueSource.SOURCE_ARN, sourceArn);
        putIfPresent(conditions, ValueSource.SOURCE_ACCOUNT, sourceAccount);
        SnsPublisherKeys.put(conditions, servicePrincipal, resourceArn);
        putResourceAccount(conditions, resourceArn, resourceOwnerAccountId, action);
        putRegionCalled(conditions, AwsArnUtils.regionOrDefault(resourceArn, null));
        putRequestTime(conditions);
        return conditions;
    }

    /**
     * The request context of a call an AWS service makes as an account of its own, such as Elastic Load Balancing
     * writing access logs as its Region's ELB account where a bucket policy grants that account rather than the
     * service. The keys are those of {@link #serviceCallContext}, with the account in place of the service:
     * {@code aws:PrincipalArn} and {@code aws:PrincipalAccount} name it, and {@code aws:PrincipalIsAWSService} is
     * {@code false}, since no service principal makes the call.
     */
    public static Map<String, List<String>> accountCallContext(String principalArn, String resourceArn,
                                                               String resourceOwnerAccountId, String sourceArn,
                                                               String sourceAccount, String action) {
        Map<String, List<String>> conditions = new LinkedHashMap<>();
        IamGlobalConditionKeys.put(conditions, ValueSource.SERVICE_PRINCIPAL, List.of("false"));
        putDirectCallValues(conditions);
        IamGlobalConditionKeys.put(conditions, ValueSource.PRINCIPAL_ARN, List.of(principalArn));
        putIfPresent(conditions, ValueSource.PRINCIPAL_ACCOUNT, AwsArnUtils.parse(principalArn).accountId());
        putIfPresent(conditions, ValueSource.SOURCE_ARN, sourceArn);
        putIfPresent(conditions, ValueSource.SOURCE_ACCOUNT, sourceAccount);
        putResourceAccount(conditions, resourceArn, resourceOwnerAccountId, action);
        putRegionCalled(conditions, AwsArnUtils.regionOrDefault(resourceArn, null));
        putRequestTime(conditions);
        return conditions;
    }

    private static void putIfPresent(Map<String, List<String>> conditions, String key, String value) {
        if (value != null && !value.isBlank()) {
            conditions.put(key, List.of(value));
        }
    }

    private static void putIfPresent(Map<String, List<String>> conditions, ValueSource source, String value) {
        IamGlobalConditionKeys.keys(source).forEach(key -> putIfPresent(conditions, key, value));
    }

    // ── Lambda ──────────────────────────────────────────────────────────────────

    /**
     * What a web function endpoint is configured with before the request; what the request names is read from its
     * members, as every key the request condition key table reads.
     */
    private Map<String, List<String>> lambdaConditionContext(String action, ContainerRequestContext ctx) {
        Map<String, List<String>> conditions = new LinkedHashMap<>();
        if (("lambda:GetFunctionRecursionConfig".equals(action) || "lambda:PutFunctionRecursionConfig".equals(action))
                && lambdaService != null && lambdaService.isResolvable()) {
            String path = ctx.getUriInfo().getPath();
            String prefix = "2024-08-31/functions/";
            if (path.startsWith("/")) {
                path = path.substring(1);
            }
            if (path.startsWith(prefix) && path.endsWith("/recursion-config")) {
                String reference = path.substring(prefix.length(), path.length() - "/recursion-config".length());
                String region = requestContext.getRegion() == null ? config.defaultRegion() : requestContext.getRegion();
                try {
                    lambdaService.get().recursionResourceTags(region, reference)
                            .forEach((key, value) -> {
                                if (key != null && value != null) {
                                    conditions.put(RESOURCE_TAG_PREFIX + key, List.of(value));
                                }
                            });
                } catch (AwsException expected) {
                    // Invalid or missing targets have no resource tags; the handler rejects them.
                }
            }
        }
        if (("lambda:GetRuntimeManagementConfig".equals(action)
                || "lambda:PutRuntimeManagementConfig".equals(action))
                && runtimeManagement != null && runtimeManagement.isResolvable()) {
            String region = requestContext.getRegion() == null ? config.defaultRegion() : requestContext.getRegion();
            String account = requestContext.getAccountId() == null ? config.defaultAccountId()
                    : requestContext.getAccountId();
            runtimeManagement.get().authorizationTags(region, account,
                    ctx.getUriInfo().getPathParameters().getFirst("functionName"),
                    ctx.getUriInfo().getQueryParameters().getFirst("Qualifier"))
                    .forEach((key, value) -> conditions.put(RESOURCE_TAG_PREFIX + key, List.of(value)));
        }
        String region = requestContext.getRegion() == null ? config.defaultRegion() : requestContext.getRegion();
        String functionName = ctx.getUriInfo().getPathParameters().getFirst("functionName");
        conditions.putAll(vpcConditions(action, PassedRoles.jsonBody(ctx), region,
                () -> lambdaService.isResolvable() && functionName != null
                        ? lambdaService.get().storedVpcId(region, functionName) : null));

        // The auth type the endpoint has before the request; the one a request sets is the table's reading of it.
        if (!RequestConditionKeys.storedMembers(action).isEmpty()) {
            conditions.putAll(storedContext(action, storedEndpoint(action, ctx)));
        }
        return conditions.isEmpty() ? null : conditions;
    }

    /**
     * The VPC keys of a request (lambda:VpcIds, the table's {@code vpcOf}): the VPCs its subnets are in, as the caller
     * sees them ({@link Ec2Service#vpcIdsOfSubnetsForNewResources}, which reads and changes nothing). A subnet that
     * does not exist counts as one in no VPC: its ID is the value beside the known VPCs, and the call is refused for
     * it in any case. A request naming no subnet (a detach) has no key. A request naming no VPC configuration takes
     * the stored function's VPC where the table says so. The Lambda guide describes neither of those two cases; this
     * is Floci's reading.
     */
    private Map<String, List<String>> vpcConditions(String action, JsonNode body, String region,
                                                    Supplier<String> storedVpc) {
        Map<String, List<String>> conditions = new LinkedHashMap<>();
        for (Map.Entry<String, RequestConditionKeys.VpcOf> entry : RequestConditionKeys.vpcOf(action).entrySet()) {
            RequestConditionKeys.VpcOf spec = entry.getValue();
            JsonNode config = body == null ? null : body.get(spec.absent());
            List<String> values;
            if (config != null && !config.isNull()) {
                values = subnetsVpcs(region, subnetIdsIn(config, spec.subnets()));
            } else {
                String stored = spec.stored() ? storedVpc.get() : null;
                values = stored == null ? List.of() : List.of(stored);
            }
            if (!values.isEmpty()) {
                conditions.put(entry.getKey(), values);
            }
        }
        return conditions;
    }

    /**
     * The keys of a JSON request that hold what the resources it names have, the same the direct request reads: the VPC
     * its subnets are in, or that of its stored function, found by its ARN among {@code resources} (the function a
     * request names is the one its resource is, as the request checks find it), and what the resources it names are
     * configured with ({@link #namedRecordConditions}).
     */
    public Map<String, List<String>> conditionsOfNamed(String action, JsonNode body, List<String> resources,
                                                       String region, String accountId) {
        Map<String, List<String>> conditions = vpcConditions(action, body, region, () -> resources.stream()
                .filter(arn -> arn.contains(LambdaResourceType.FUNCTION.prefix()))
                .findFirst()
                .map(arn -> lambdaService.isResolvable() ? lambdaService.get().storedVpcId(region, arn) : null)
                .orElse(null));
        conditions.putAll(namedRecordConditions(action, body, region, accountId));
        conditions.putAll(ownerKeys(action, body));
        return conditions;
    }

    /**
     * Names the keys of {@code action} that {@link #putCallerUser} is to treat by what the request asks for: those
     * whose listing it limits to what the caller's own session owns, as their
     * {@link RequestConditionKeys#callerUserKeys} member is false in it, and those of a thing it names itself.
     */
    private static Map<String, List<String>> ownerKeys(String action, JsonNode body) {
        Map<String, String> callers = RequestConditionKeys.callerUserKeys(action);
        if (body == null || callers.isEmpty()) {
            return Map.of();
        }
        Map<String, List<String>> keys = new LinkedHashMap<>();
        List<String> ownSession = callers.entrySet().stream()
                .filter(key -> body.path(key.getValue()).isBoolean() && !body.path(key.getValue()).booleanValue())
                .map(Map.Entry::getKey).toList();
        if (!ownSession.isEmpty()) {
            keys.put(OWN_SESSION, ownSession);
        }
        List<String> named = RequestConditionKeys.namedRecordKeys(action).entrySet().stream()
                .filter(key -> callers.containsKey(key.getKey()) && !bodyValues(key.getValue().names(), body).isEmpty())
                .map(Map.Entry::getKey).toList();
        if (!named.isEmpty()) {
            keys.put(NAMED_OWNER, named);
        }
        return keys;
    }

    private Map<String, List<String>> namedRecordContext(String action, ContainerRequestContext ctx) {
        String region = RegionResolver.regionOrDefault(requestContext.getRegion(), config.defaultRegion());
        String account = requestContext.getAccountId() == null ? config.defaultAccountId()
                : requestContext.getAccountId();
        JsonNode body = PassedRoles.jsonBody(ctx);
        Map<String, List<String>> conditions = new LinkedHashMap<>(namedRecordConditions(action, body, region,
                account));
        conditions.putAll(ownerKeys(action, body));
        return conditions.isEmpty() ? null : conditions;
    }

    /**
     * The keys of a request that hold what the resources it names are configured with
     * ({@link RequestConditionKeys#namedRecordKeys}: {@code glue:VpcIds}, {@code glue:SubnetIds} and
     * {@code glue:SecurityGroupIds}, those of the connections a job names), each with the values all of them have
     * there, and none where none of them has any. A key is unknown ({@link IamPolicyEvaluator#UNKNOWN_KEYS}) where a
     * resource the request names doesn't exist, or a subnet whose VPC it holds: the service takes such a request, and
     * what it will use is then decided by whoever makes that resource. Where the service refuses such a request, the
     * key has no value ({@code organizations:PolicyType}, the type of the policy a request names;
     * {@code redshift-data:statement-owner-iam-userid}, who submitted the statement it names), and is unknown where
     * the request changes what it holds ({@code identitystore:UserExternalIdIssuers} on an update of them).
     */
    private Map<String, List<String>> namedRecordConditions(String action, JsonNode body, String region,
                                                            String accountId) {
        Map<String, RequestConditionKeys.NamedRecordKey> keys = RequestConditionKeys.namedRecordKeys(action);
        if (keys.isEmpty() || body == null) {
            return Map.of();
        }
        String namespace = action.substring(0, action.indexOf(':'));
        List<StoredResourceArns> stored = storedResourceArns(namespace);
        Map<String, List<String>> conditions = new LinkedHashMap<>();
        List<String> unknown = new ArrayList<>();
        keys.forEach((key, named) -> {
            Set<String> values = new LinkedHashSet<>();
            boolean known = true;
            for (String name : new LinkedHashSet<>(bodyValues(named.names(), body))) {
                if (named.refused()) {
                    List<Optional<List<String>>> held = RequestScopes.callInAccount(accountId, region,
                            () -> stored.stream().map(reader -> reader.recordedOf(named.type(), name, named.member(),
                                    body, region)).toList());
                    known &= held.stream().allMatch(Optional::isPresent);
                    held.stream().flatMap(Optional::stream).forEach(values::addAll);
                    continue;
                }
                String arn = RequestResources.idArn(namespace, named.type(), name,
                        regionResolver.partitionForRegion(region), region, accountId);
                Optional<Object> record = inArnScope(arn, () -> stored.stream()
                        .map(reader -> reader.heldRecord(arn)).flatMap(Optional::stream).findFirst());
                known &= record.isPresent();
                record.ifPresent(held -> values.addAll(RecordMembers.values(held, List.of(named.member()))
                        .getOrDefault(named.member(), List.of())));
            }
            if (named.vpc() && !values.isEmpty()) {
                Map<String, String> vpcs = ec2Service.isResolvable()
                        ? ec2Service.get().vpcIdsOfSubnetsForNewResources(region, List.copyOf(values)) : Map.of();
                known &= vpcs.keySet().containsAll(values);
                values.clear();
                values.addAll(vpcs.values());
            }
            if (!values.isEmpty()) {
                conditions.put(key, List.copyOf(values));
            }
            if (!known) {
                unknown.add(key);
            }
        });
        if (!unknown.isEmpty()) {
            conditions.put(IamPolicyEvaluator.UNKNOWN_KEYS, unknown);
        }
        return conditions;
    }

    private static List<String> subnetIdsIn(JsonNode config, String subnets) {
        String member = subnets.substring(subnets.lastIndexOf('.') + 1);
        List<String> ids = new ArrayList<>();
        for (JsonNode id : config.path(member)) {
            if (id.isString()) {
                ids.add(id.stringValue());
            }
        }
        return ids;
    }

    /**
     * The values of the key for the subnets a request names: the VPC each known subnet is in, and, for a subnet with no
     * entry, the subnet's own ID, which is no VPC ID. Deny with ForAnyValue on a VPC then matches a known subnet's VPC,
     * and an Allow with ForAllValues on named VPCs refuses the request. Empty when the request names none.
     */
    private List<String> subnetsVpcs(String region, List<String> subnetIds) {
        Set<String> distinct = new LinkedHashSet<>(subnetIds);
        if (distinct.isEmpty()) {
            return List.of();
        }
        Map<String, String> vpcs = ec2Service.isResolvable()
                ? ec2Service.get().vpcIdsOfSubnetsForNewResources(region, List.copyOf(distinct)) : Map.of();
        Set<String> values = new LinkedHashSet<>();
        for (String subnet : distinct) {
            values.add(vpcs.getOrDefault(subnet, subnet));
        }
        return List.copyOf(values);
    }

    /**
     * The keys {@code action} takes that hold what the {@code resource} it acts on is configured with, each with the
     * value of the member the table names for it. Empty when the action takes none, or the resource is null.
     */
    public static Map<String, List<String>> storedContext(String action, Object resource) {
        Map<String, List<String>> conditions = new LinkedHashMap<>();
        Map<String, String> members = RequestConditionKeys.storedMembers(action);
        if (resource != null && !members.isEmpty()) {
            JsonNode stored = JacksonConfig.jsonMapper().valueToTree(resource);
            members.forEach((key, member) ->
                    putIfPresent(conditions, key, stored.path(member).asString(null)));
        }
        return conditions;
    }

    /** The web function endpoint the request names, as the request resources read it. */
    private WebFunctionEndpoint storedEndpoint(String action, ContainerRequestContext ctx) {
        if (!lambdaWebService.isResolvable()) {
            return null;
        }
        String region = RegionResolver.regionOrDefault(requestContext.getRegion(), config.defaultRegion());
        String endpointPrefix = LambdaResourceType.WEB_ENDPOINT.prefix();
        String endpointArn = RequestResources.of(action, ctx, regionResolver.partitionForRegion(region), region,
                        requestContext.getAccountId(), null, IamActionRegistry.pathLabels("lambda", ctx)).stream()
                .filter(arn -> arn.contains(endpointPrefix)).findFirst().orElse("");
        int child = endpointArn.lastIndexOf(endpointPrefix);
        if (child < 0) {
            return null;
        }
        try {
            return lambdaWebService.get().getEndpoint(region, endpointArn.substring(0, child),
                    endpointArn.substring(child + endpointPrefix.length()));
        } catch (AwsException expected) {
            // The handler refuses the same names, so the key is only left out, as for a missing endpoint on AWS.
            return null;
        }
    }

    /**
     * The values of a query parameter a request sent, as its handler reads them: all of them for a member botocore
     * models as a list, and the first for one it models as a single value (a {@code string}, an {@code integer}, a
     * {@code boolean}), which is the one a handler reading the parameter acts on when it is repeated. A member botocore
     * gives no type keeps every value it was sent.
     */
    private static List<String> queryValues(List<String> sent, String type) {
        return sent.size() < 2 || type == null || "list".equals(type) ? sent : List.of(sent.getFirst());
    }

    // ── S3 ──────────────────────────────────────────────────────────────────────

    private Map<String, List<String>> s3ConditionContext(String action, String operation,
                                                         ContainerRequestContext ctx) {
        // S3 Control's request tag keys are read as every service's are, by the tag-on-create table (TagOnCreate),
        // and so are S3's; S3's own below are the Object Lock keys, a part's recorded encryption and an object's tags.
        if (IamActionRegistry.isS3ControlRequest("s3", ctx)) {
            return null;
        }
        // A version action's s3:versionid is the request's own versionId, which the request condition key table
        // reads.
        Map<String, List<String>> conditions = s3ActionConditionContext(action, operation, ctx);
        Map<String, List<String>> signature = S3SignatureConditions.request(ctx.getHeaderString("Authorization"),
                ctx.getUriInfo() == null ? null : ctx.getUriInfo().getQueryParameters());
        if (signature.isEmpty()) {
            return conditions;
        }
        Map<String, List<String>> signed = conditions == null ? new LinkedHashMap<>() : new LinkedHashMap<>(conditions);
        signed.putAll(signature);
        return signed;
    }

    private Map<String, List<String>> s3ActionConditionContext(String action, String operation,
                                                               ContainerRequestContext ctx) {
        // A bucket's own tags, for every bucket action, are its stored tags once ABAC is enabled on it, which
        // resourceTags reads. A PutBucketTagging's body offers no keys: the Service Reference gives s3:PutBucketTagging
        // neither aws:RequestTag nor aws:TagKeys, and the S3 user guide names TagResource and CreateBucket as the
        // operations whose tags aws:RequestTag restricts, as the tag-on-create table reads them.
        // An operation the table gives keys its upload recorded, for the action checked (RequestConditionKeys
        // .uploadKeys: a part's and a completion's encryption, for s3:PutObject), takes those, read as the request of
        // the operation that created the upload is.
        List<String> uploaded = RequestConditionKeys.uploadKeys(operation, action);
        if (!uploaded.isEmpty()) {
            return s3UploadConditionContext(operation, uploaded, ctx, uploadKeysReading(operation));
        }
        // The KMS key an object creation's encryption names comes from the header the request condition key table
        // reads it from for the request's entry, whatever action the request is checked as, found in the bucket's
        // Region; a request whose entry reads no such header offers none. The Object Lock keys come from what the
        // request sets: an object creation's headers, the retention and legal-hold bodies. The table gives none of
        // them, as no page names the member each holds, but they are the keys the S3 user guide limits retention with.
        // The tags a creation or a PutObjectTagging sets are the tag-on-create table's (TagOnCreate), which the filter
        // adds.
        Map<String, List<String>> created = switch (operation == null ? action : operation) {
            case "s3:PutObjectRetention" -> S3ObjectActions.retentionBodyConditions(bodyText(ctx), clock.instant());
            case "s3:PutObjectLegalHold" -> S3ObjectActions.legalHoldBodyConditions(bodyText(ctx), clock.instant());
            default -> s3CreationConditionContext(action, operation, ctx);
        };
        // Object tags: an action the Service Reference gives s3:ExistingObjectTag/<key>
        // (S3ControlTagConditionKeys) carries the tags of the version the request targets, the
        // versionId picking it. That is what real AWS was measured to do as well: s3:DeleteObject
        // is given neither key, and s3:PutObject the tags of the REQUEST only, never those of an
        // object it is about to overwrite. See S3ObjectTagConditionEnforcementIntegrationTest.
        Map<String, List<String>> existing = S3ControlTagConditionKeys.takes(action,
                S3ControlTagConditionKeys.EXISTING_OBJECT_TAG) ? s3ExistingObjectTagConditionContext(ctx) : null;
        if (created == null || existing == null) {
            return created == null ? existing : created;
        }
        Map<String, List<String>> both = new LinkedHashMap<>(existing);
        both.putAll(created);
        return both;
    }

    /**
     * The keys an object's creation sets from its headers ({@link S3ObjectActions#objectCreationConditions}), the KMS
     * key its encryption names found in its bucket's Region, where S3 reads it, as the table's entry for the request
     * finds it. Each header is read only where the request of {@code operation} sends it ({@link #sendsHeader}): an
     * UploadPartCopy, checked as {@code s3:PutObject}, sends neither the encryption nor the Object Lock headers, and
     * applies none of them to the part it copies, so none of its keys is read from them. The keys of its other headers
     * are the table's reading of the request ({@link #requestMemberConditions}).
     */
    private Map<String, List<String>> s3CreationConditionContext(String action, String operation,
                                                                 ContainerRequestContext ctx) {
        String entry = RequestConditionKeys.entry(action, operation);
        String routed = operation == null ? action : operation;
        Map<String, List<String>> conditions = S3ObjectActions.objectCreationConditions(entry,
                name -> sendsHeader(entry, routed, name) ? ctx.getHeaderString(name) : null, clock.instant());
        if (conditions == null) {
            return null;
        }
        return withFoundResourceArns(entry, conditions, null,
                s3BucketRegion(s3BucketName(ctx.getUriInfo().getPath()), null));
    }

    /** The Region of {@code bucket}, {@code unknown} where the request names none S3 holds. */
    private String s3BucketRegion(String bucket, String unknown) {
        return bucket == null || !s3Service.isResolvable() ? unknown
                : s3Service.get().findBucketRegion(bucket).orElse(unknown);
    }

    /**
     * Whether the request of {@code operation}, as {@code <namespace>:<Operation>}, whose request condition key table
     * entry is {@code entry} ({@link RequestConditionKeys#entry}), sends {@code header}: as a member the table reads
     * one of its keys from, or as a header setting what one of its conditionally required actions governs
     * ({@link IamAuthorizedActions#settingHeaders}).
     */
    private static boolean sendsHeader(String entry, String operation, String header) {
        String member = "^" + header;
        return RequestConditionKeys.requestKeys(entry).stream()
                .anyMatch(key -> RequestConditionKeys.members(entry, key).contains(member))
                || IamAuthorizedActions.settingHeaders(operation).stream()
                        .anyMatch(setting -> setting.headers().contains(header));
    }

    /**
     * The {@code keys} a request takes from what its upload recorded when it was created
     * ({@link RequestConditionKeys#uploadKeys}: a part's and a completion's encryption keys, as measured on AWS, since
     * neither sends the headers), as {@code reading} reads them where S3 reads the upload's KMS key, in the account of
     * its initiator and its bucket's Region. An upload not held offers none, and so does a request naming no upload,
     * which has no record to read and which its handler runs as no part or completion.
     */
    private Map<String, List<String>> s3UploadConditionContext(String operation, List<String> keys,
                                                               ContainerRequestContext ctx,
                                                               S3Service.KmsKeyConditionsReading reading) {
        String uploadId = namedUploadId(ctx);
        if (!s3Service.isResolvable() || uploadId == null) {
            return null;
        }
        String bucket = s3BucketName(ctx.getUriInfo().getPath());
        try {
            return s3Service.get().uploadConditions(operation, keys, bucket, s3RequestObjectKey(ctx, bucket), uploadId,
                    reading);
        } catch (AwsException expected) {
            // The handler answers an upload not held as NoSuchUpload; here it offers no keys.
            return null;
        }
    }

    /**
     * The keys of what an upload recorded that S3's own check of a request for {@code operation}, as
     * {@code <namespace>:<Operation>}, checked as {@code action}, reads ({@link RequestConditionKeys#uploadKeys});
     * empty for an operation or an action reading none.
     */
    public static List<String> uploadKeys(String operation, String action) {
        return RequestConditionKeys.uploadKeys(operation, action);
    }

    /**
     * The operation entry, as {@code <namespace>:<Operation>}, that created the upload whose recorded keys a request
     * for {@code operation} takes ({@link RequestConditionKeys#upload}): {@code s3:CreateMultipartUpload} for a part
     * and a completion. Null for an operation taking none.
     */
    public static String uploadEntry(String operation) {
        return RequestConditionKeys.upload(operation);
    }

    /**
     * How the keys a request for {@code operation} takes from what its upload recorded are read: as the request of the
     * operation that created the upload reads them ({@link RequestConditionKeys#upload},
     * {@code s3:CreateMultipartUpload} for a part), in {@code account} and {@code region}, where S3 reads the upload's
     * KMS key
     * ({@link #withFoundResourceArns(String, Map, String, String)}).
     */
    public S3Service.KmsKeyConditionsReading uploadKeysReading(String operation) {
        String upload = RequestConditionKeys.upload(operation);
        return (conditions, account, region) -> upload == null ? conditions
                : withFoundResourceArns(upload, conditions, account, region);
    }

    /**
     * The error AWS answers a request for {@code operation} naming an upload it does not hold before any policy
     * ({@link RequestConditionKeys#uploadNotHeld}); null where none was measured.
     */
    public static String uploadNotHeld(String operation) {
        return RequestConditionKeys.uploadNotHeld(operation);
    }

    /**
     * Whether the request names an upload S3 does not hold, for an operation AWS answers so before any policy reads
     * the upload's keys ({@link RequestConditionKeys#uploadNotHeld}: a part, as measured). There is no upload to judge
     * it by, so its handler answers it.
     */
    boolean namesUploadNotHeld(ContainerRequestContext ctx) {
        String operation = ctx.getProperty(IamEnforcementFilter.RESOLVED_OPERATION_PROPERTY) instanceof String routed
                ? routed : null;
        return RequestConditionKeys.uploadNotHeld(operation) != null && s3Service.isResolvable()
                && namedUploadId(ctx) != null
                && s3UploadConditionContext(operation, List.of(), ctx, (conditions, account, region) -> conditions)
                == null;
    }

    /** The upload an S3 request names in its {@code uploadId} query parameter, as its handler reads it, or null. */
    private static String namedUploadId(ContainerRequestContext ctx) {
        return ctx.getUriInfo().getQueryParameters().getFirst("uploadId");
    }

    /**
     * The request's body as the text its handler is given, buffered once and restored for it; null when it has none.
     * That is UTF-8 whatever charset its content type names: the server reads a handler's text body so.
     */
    static String bodyText(ContainerRequestContext ctx) {
        byte[] body = bufferEntity(ctx);
        return body == null ? null : new String(body, StandardCharsets.UTF_8);
    }

    /**
     * Whether an S3 delete or retention change that sends {@code x-amz-bypass-governance-retention}
     * overrides governance-mode retention, which is when AWS requires {@code s3:BypassGovernanceRetention}
     * for it: a delete that removes a version under a governance lock, or a retention change that
     * shortens or removes one (see {@link S3Service#deleteOverridesGovernanceRetention} and
     * {@link S3Service#retentionChangeOverridesGovernance}). A retention date that does not parse
     * overrides nothing, since the change is refused as malformed.
     */
    boolean s3OverridesGovernanceRetention(ContainerRequestContext ctx) {
        if (ctx.getUriInfo() == null || !s3Service.isResolvable()) {
            return false;
        }
        String bucket = s3BucketName(ctx.getUriInfo().getPath());
        String key = s3RequestObjectKey(ctx, bucket);
        if (key == null) {
            return false;
        }
        String versionId = ctx.getUriInfo().getQueryParameters().getFirst("versionId");
        // A retention change is a PUT of the object's retention, which may shorten or remove it; any other request
        // sending the header deletes the version.
        if (!"PUT".equalsIgnoreCase(ctx.getMethod())) {
            return s3Service.get().deleteOverridesGovernanceRetention(bucket, key, versionId);
        }
        String date = XmlParser.extractFirst(bodyText(ctx), "RetainUntilDate", null);
        Instant retainUntil;
        try {
            retainUntil = date == null ? null : Instant.parse(date);
        } catch (DateTimeParseException e) {
            LOG.debugv("Retention date {0} does not parse, so the change overrides no lock", date);
            return false;
        }
        return s3Service.get().retentionChangeOverridesGovernance(bucket, key, versionId, retainUntil);
    }

    /**
     * {@code s3:ExistingObjectTag/<key>} from the tags of the version this request targets. An
     * object that does not exist, or has no tags, offers no keys, so a {@code StringEquals} on one
     * does not match and an allow conditioned on it does not apply.
     *
     * <p>The {@code versionId} query parameter decides which version is read. Falling back to the
     * current version would authorize a read of an older version against tags it does not carry,
     * which lets a request through that the policy refuses.
     */
    private Map<String, List<String>> s3ExistingObjectTagConditionContext(ContainerRequestContext ctx) {
        if (ctx.getUriInfo() == null || !s3Service.isResolvable()) {
            return null;
        }
        String bucket = s3BucketName(ctx.getUriInfo().getPath());
        String key = s3RequestObjectKey(ctx, bucket);
        if (key == null) {
            return null;
        }
        return s3ExistingObjectTags(bucket, key, ctx.getUriInfo().getQueryParameters().getFirst("versionId"));
    }

    /**
     * {@code s3:ExistingObjectTag/<key>} for {@code action} on the S3 object {@code resource} names, the tags of its
     * current version, where the action takes the key ({@link S3ControlTagConditionKeys}); null otherwise. A read
     * another service makes with a caller's credential, such as CloudFront's of an origin object with the signature a
     * viewer sent, is checked with them as the object's own request is.
     */
    public Map<String, List<String>> existingObjectTags(String action, String resource) {
        return existingObjectTags(action, resource, null);
    }

    /**
     * {@link #existingObjectTags(String, String)} of the version {@code versionId} names, the current one where it is
     * null: a copy reading a version of its source is checked with that version's tags.
     */
    public Map<String, List<String>> existingObjectTags(String action, String resource, String versionId) {
        if (!S3ControlTagConditionKeys.takes(action, S3ControlTagConditionKeys.EXISTING_OBJECT_TAG)
                || !AwsArnUtils.isArnFor(resource, "s3") || !s3Service.isResolvable()) {
            return null;
        }
        String key = S3ResourceArns.keyOf(resource);
        return key == null ? null : s3ExistingObjectTags(S3ResourceArns.bucketOf(resource), key, versionId);
    }

    /**
     * The keys a read of the object version {@code versionId} names carries beside the request it is made for, a
     * copy's source: the version's tags ({@link #existingObjectTags(String, String, String)}), and for a version
     * action the version itself, as the request condition key table reads it from the parameter naming the version
     * ({@link S3ObjectActions#versionConditions}).
     */
    public Map<String, List<String>> objectVersionConditions(String action, String resource, String versionId) {
        Map<String, List<String>> tags = existingObjectTags(action, resource, versionId);
        Map<String, List<String>> version = S3ObjectActions.versionConditions(action, versionId);
        if (version.isEmpty()) {
            return tags;
        }
        Map<String, List<String>> conditions = tags == null ? new LinkedHashMap<>() : new LinkedHashMap<>(tags);
        conditions.putAll(version);
        return conditions;
    }

    private Map<String, List<String>> s3ExistingObjectTags(String bucket, String key, String versionId) {
        Map<String, String> tags;
        try {
            tags = s3Service.get().getObjectTagging(bucket, key, versionId);
        } catch (RuntimeException e) {
            LOG.debugv(e, "Could not read object tags for the IAM condition context: {0}/{1} version {2}",
                    bucket, key, versionId);
            return null;
        }
        return objectTagConditions(tags);
    }

    /**
     * {@code s3:ExistingObjectTag/<key>} for {@code action} on an object version already read whose tags are
     * {@code tags}, where the action takes the key ({@link S3ControlTagConditionKeys}); null otherwise or for none. A
     * service reading an object for itself checks the tags of the version it opened, as
     * {@link #existingObjectTags(String, String)} checks the current one's.
     */
    public static Map<String, List<String>> existingObjectTags(String action, Map<String, String> tags) {
        return S3ControlTagConditionKeys.takes(action, S3ControlTagConditionKeys.EXISTING_OBJECT_TAG)
                ? objectTagConditions(tags) : null;
    }

    private static Map<String, List<String>> objectTagConditions(Map<String, String> tags) {
        if (tags == null || tags.isEmpty()) {
            return null;
        }
        Map<String, List<String>> conditions = new LinkedHashMap<>();
        tags.forEach((k, v) -> conditions.put(S3ControlTagConditionKeys.EXISTING_OBJECT_TAG_PREFIX + k, List.of(v)));
        return conditions;
    }

    /**
     * The object key an S3 request names, null for a bucket-level request. It is read from the path
     * as it arrived, as {@code S3Controller} reads it, since the normalized path drops a key's
     * leading slash and so names another object. Without a current Vert.x request, as in a unit
     * test, the request URI's raw path stands in for it.
     */
    private String s3RequestObjectKey(ContainerRequestContext ctx, String bucket) {
        if (bucket == null) {
            return null;
        }
        URI requestUri = ctx.getUriInfo().getRequestUri();
        RoutingContext current = currentVertxRequest == null ? null : currentVertxRequest.getCurrent();
        String sentPath = current != null && current.request() != null ? current.request().path()
                : requestUri == null ? null : requestUri.getRawPath();
        return S3ObjectKeys.objectKey(sentPath, requestUri == null ? null : requestUri.getPath(),
                ctx.getUriInfo().getPath(), bucket);
    }

    /** Path-style bucket, the same reading {@code ResourceArnBuilder} applies to S3 paths. */
    private static String s3BucketName(String path) {
        String stripped = path.startsWith("/") ? path.substring(1) : path;
        if (stripped.isEmpty()) {
            return null;
        }
        int slash = stripped.indexOf('/');
        return slash < 0 ? stripped : stripped.substring(0, slash);
    }

    // ── EC2 ─────────────────────────────────────────────────────────────────────

    private Map<String, List<String>> ec2ConditionContext(String action, ContainerRequestContext ctx) {
        if ("ec2:CreatePlacementGroup".equals(action) || "ec2:DeletePlacementGroup".equals(action)) {
            return placementGroupConditionContext(action, ctx);
        }
        if ("ec2:RunInstances".equals(action)) {
            return ec2RunInstancesConditionContext(ctx);
        }
        RequestResourceMembers.Targets targets = RequestResourceMembers.table().targets().get(action);
        if (targets == null) {
            return switch (action) {
                case "ec2:CreateTags" -> ec2CreateTagsConditionContext(ctx);
                case "ec2:DeleteTags" -> ec2ResourceTagConditionContext(ctx, "ResourceId.1");
                case "ec2:TerminateInstances" ->
                        ec2ResourceTagConditionContext(ctx, "InstanceId.1");
                case "ec2:DeleteSecurityGroup", "ec2:AuthorizeSecurityGroupIngress", "ec2:AuthorizeSecurityGroupEgress",
                        "ec2:RevokeSecurityGroupIngress", "ec2:RevokeSecurityGroupEgress" ->
                        ec2ResourceTagConditionContext(ctx, "GroupId");
                default -> null;
            };
        }
        Map<String, List<String>> conditions = new LinkedHashMap<>();
        Map<String, String> form = formParameters(ctx);
        if (targets != null) {
            addTargetTags(conditions, action, form.get(targets.query() + ".1"));
            addResourceKeys(conditions, action, form.get(targets.query() + ".1"),
                    heldTargets(action, ctx, form, targets));
        }
        return conditions.isEmpty() ? null : conditions;
    }

    private Map<String, List<String>> placementGroupConditionContext(String action, ContainerRequestContext ctx) {
        Map<String, String> form = formParameters(ctx);
        String region = requestContext.getRegion() == null ? config.defaultRegion() : requestContext.getRegion();
        Map<String, List<String>> conditions = new LinkedHashMap<>();
        String name = form.get("GroupName");
        if (name != null) {
            conditions.put("ec2:PlacementGroupName", List.of(name));
        }
        if ("ec2:CreatePlacementGroup".equals(action)) {
            String strategy = form.get("Strategy");
            if (strategy != null) {
                conditions.put("ec2:PlacementGroupStrategy", List.of(strategy));
            }
            for (String prefix : List.of("TagSpecification.", "TagSpecifications.")) {
                for (int spec = 1; form.containsKey(prefix + spec + ".ResourceType"); spec++) {
                    if (Ec2ResourceType.PLACEMENT_GROUP.stem().equals(form.get(prefix + spec + ".ResourceType"))) {
                        addRequestTags(conditions, form, prefix + spec + ".Tag.");
                    }
                }
            }
        } else if (placementGroupService != null && placementGroupService.isResolvable()) {
            Ec2PlacementGroup group = placementGroupService.get().authorizationTarget(region, name);
            if (group != null) {
                conditions.put("ec2:PlacementGroupStrategy", List.of(group.strategy()));
                group.tags().forEach((key, value) -> {
                    conditions.put("aws:ResourceTag/" + key, List.of(value));
                    conditions.put("ec2:ResourceTag/" + key, List.of(value));
                });
            }
        }
        return conditions;
    }

    /**
     * {@code aws:RequestTag/<key>} from every {@code TagSpecification.N.Tag.M} pair. The instance
     * does not exist yet, so there is no resource tag to offer.
     */
    private Map<String, List<String>> ec2RunInstancesConditionContext(ContainerRequestContext ctx) {
        Map<String, String> form = formParameters(ctx);
        Map<String, List<String>> conditions = new LinkedHashMap<>();
        // TagOnCreate checks each resource type with its own tags; they never share a request-wide tag map.
        String region = requestContext.getRegion() == null ? config.defaultRegion() : requestContext.getRegion();
        LaunchTemplate template = Ec2LaunchAuthorization.template(ctx,
                ec2Service.isResolvable() ? ec2Service.get() : null, region);
        if (template != null) {
            String account = requestContext.getAccountId() == null ? config.defaultAccountId() : requestContext.getAccountId();
            String partition = requestContext.getPartition() == null
                    ? AwsRegions.partitionFor(region) : requestContext.getPartition();
            conditions.put("ec2:LaunchTemplate", List.of(new AwsArnUtils.Arn(
                    partition, "ec2", region, account, Ec2ResourceType.LAUNCH_TEMPLATE.prefix() + template.getLaunchTemplateId()).toString()));
        }
        return conditions.isEmpty() ? null : conditions;
    }

    /** EC2 resource types whose ARN names the resource by the id the EC2 tag store keys its tags by. */
    static final Set<String> TAG_STORE_ID_TYPES = Set.of(
            Ec2ResourceType.VPC_ENDPOINT.stem(),
            Ec2ResourceType.NETWORK_INTERFACE.stem(),
            Ec2ResourceType.SUBNET.stem(),
            Ec2ResourceType.SECURITY_GROUP.stem(),
            Ec2ResourceType.VPC.stem(),
            Ec2ResourceType.ROUTE_TABLE.stem(),
            Ec2ResourceType.IMAGE.stem(),
            Ec2ResourceType.SNAPSHOT.stem(),
            Ec2ResourceType.INSTANCE.stem(),
            Ec2ResourceType.VOLUME.stem());

    /**
     * {@code aws:ResourceTag/<key>} for one EC2 resource being authorized, from that resource's own
     * stored tags, as AWS evaluates each resource a request acts on with its own tags: present (an
     * empty map for an untagged resource, which leaves every key absent so a condition on one does not
     * match) for an EC2 ARN naming one resource of a type whose ARN carries the id the EC2 tag store
     * keys its tags by ({@link #TAG_STORE_ID_TYPES}); empty for anything else (a type wildcard such as
     * {@code vpc-endpoint/*}, a type whose ARN names the resource another way, such as a placement
     * group by name, a non-EC2 ARN, {@code *}), whose context is left as the request built it. An ARN
     * without an account (an image, a snapshot) is read in the caller's account, the ARN's region
     * otherwise the request's.
     */
    public Optional<Map<String, List<String>>> ec2ResourceTags(String resource) {
        if (!AwsArnUtils.isArnFor(resource, "ec2") || !ec2Service.isResolvable()) {
            return Optional.empty();
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(resource);
        int slash = arn.resource().indexOf('/');
        String type = slash < 0 ? arn.resource() : arn.resource().substring(0, slash);
        String id = slash < 0 ? "" : arn.resource().substring(slash + 1);
        if (!TAG_STORE_ID_TYPES.contains(type) || id.isEmpty() || id.contains("*") || id.contains("?")) {
            return Optional.empty();
        }
        String region = !arn.region().isEmpty() ? arn.region()
                : requestContext.getRegion() == null ? config.defaultRegion() : requestContext.getRegion();
        String account = !arn.accountId().isEmpty() ? arn.accountId()
                : requestContext.getAccountId() == null ? config.defaultAccountId() : requestContext.getAccountId();
        Map<String, List<String>> tags = new LinkedHashMap<>();
        for (Tag tag : ec2Service.get().resourceTags(account, region, id)) {
            tags.put(RESOURCE_TAG_PREFIX + tag.getKey(), List.of(tag.getValue() == null ? "" : tag.getValue()));
        }
        return Optional.of(tags);
    }

    /** A termination batch pairs each instance ARN with that instance's own tags. */
    public Map<String, List<String>> ec2TerminationContext(String resource, Map<String, List<String>> base) {
        Map<String, List<String>> conditions = base == null ? new LinkedHashMap<>() : new LinkedHashMap<>(base);
        conditions.keySet().removeIf(key -> key.startsWith(RESOURCE_TAG_PREFIX));
        if (AwsArnUtils.isArn(resource)) {
            String id = AwsArnUtils.parse(resource).resource();
            if (id.startsWith(Ec2ResourceType.INSTANCE.prefix())) {
                addResourceTags(conditions, id.substring(Ec2ResourceType.INSTANCE.prefix().length()));
            }
        }
        return conditions;
    }

    /**
     * One condition context per target after the first, for the EC2 actions that accept several
     * resource ids in one request. An untagged target yields an empty context rather than none,
     * so a policy scoped through {@code aws:ResourceTag} fails to match it. Requests naming a
     * single target get an empty list.
     */
    public List<Map<String, List<String>>> resolveRemainingTargets(String credentialScope, String action,
                                                                   ContainerRequestContext ctx) {
        if ("elasticloadbalancing".equals(credentialScope)) {
            List<Map<String, List<String>>> contexts = elbV2Contexts(action, ctx);
            return contexts.size() < 2 ? List.of() : contexts.subList(1, contexts.size());
        }
        if (!"ec2".equals(credentialScope)) {
            return List.of();
        }
        RequestResourceMembers.Targets generatedTargets = RequestResourceMembers.table().targets().get(action);
        if (generatedTargets == null) {
            return List.of();
        }
        String idParameter = generatedTargets.query() + ".";
        Map<String, String> form = formParameters(ctx);
        List<Map<String, List<String>>> targets = new ArrayList<>();
        if (!form.containsKey(idParameter + 1)) {
            // The handlers read numbered members from 1 up to the first gap, and so does this.
            return targets;
        }
        Map<String, Object> held = heldTargets(action, ctx, form, generatedTargets);
        for (int i = 2; form.containsKey(idParameter + i); i++) {
            Map<String, List<String>> conditions = new LinkedHashMap<>();
            addTargetTags(conditions, action, form.get(idParameter + i));
            addResourceKeys(conditions, action, form.get(idParameter + i), held);
            targets.add(conditions);
        }
        return targets;
    }

    /**
     * What EC2 holds under each numbered target of an {@code action} request whose type has generated resource keys,
     * keyed by id. The targets are looked up together, once per request and action, so the first target's context
     * and the remaining targets' contexts share a single pass over EC2's stores however many the request names.
     */
    private Map<String, Object> heldTargets(String action, ContainerRequestContext ctx, Map<String, String> form,
                                            RequestResourceMembers.Targets targets) {
        String property = HELD_TARGETS + action;
        if (ctx.getProperty(property) instanceof HeldTargets cached) {
            return cached.byId();
        }
        Map<String, Object> held = new LinkedHashMap<>();
        if (ec2Service.isResolvable()) {
            Map<String, Set<String>> idsByType = new LinkedHashMap<>();
            for (int i = 1; form.containsKey(targets.query() + "." + i); i++) {
                String id = form.get(targets.query() + "." + i);
                String type = targetType(action, id);
                if (type != null && !ec2ResourceKeys(type).isEmpty()) {
                    idsByType.computeIfAbsent(type, ignored -> new LinkedHashSet<>()).add(id);
                }
            }
            idsByType.forEach((type, ids) -> held.putAll(ec2Service.get().heldResources(requestRegion(), type, ids)));
        }
        ctx.setProperty(property, new HeldTargets(held));
        return held;
    }

    /**
     * {@code context} with the keys a request using a thing whose parameters it takes gives the resource
     * {@code resource} names ({@link RequestResources#inheritedKeys}): a launch's {@code ec2:LaunchTemplate} and
     * {@code ec2:IsLaunchTemplateResource}. The context as it is for an operation taking no thing's parameters, or a
     * request naming none. What the request takes is read once, for its first resource.
     */
    public Map<String, List<String>> withInheritedKeys(String operation, String resource, ContainerRequestContext ctx,
                                                       String region, String accountId,
                                                       Map<String, List<String>> context) {
        if (!RequestResources.takesParameters(operation)) {
            return context;
        }
        RequestResources.Inheritance inheritance = inheritance(operation, ctx, region, accountId);
        Map<String, List<String>> keys = inheritance == null ? Map.of()
                : RequestResources.inheritedKeys(operation, resource, inheritance);
        if (keys.isEmpty()) {
            return context;
        }
        Map<String, List<String>> result = context == null ? new LinkedHashMap<>() : new LinkedHashMap<>(context);
        result.putAll(keys);
        return result;
    }

    /**
     * What a request using a thing whose parameters it takes takes from it ({@link RequestResources#inheritance}): of a
     * launch's launch template, what the launch applies. Null for an operation taking no thing's parameters, or a
     * request naming none the caller holds.
     */
    public JsonNode takenParameters(String operation, ContainerRequestContext ctx, String region, String accountId) {
        RequestResources.Inheritance inheritance = !RequestResources.takesParameters(operation) ? null
                : inheritance(operation, ctx, region, accountId);
        return inheritance == null ? null : inheritance.parameters();
    }

    /** What the request takes from the thing it names, null for none, read once and kept on it. */
    private RequestResources.Inheritance inheritance(String operation, ContainerRequestContext ctx, String region,
                                                     String accountId) {
        String property = INHERITANCE + operation;
        if (ctx.getProperty(property) instanceof Inherited cached) {
            return cached.inheritance();
        }
        RequestResources.Inheritance inheritance = RequestResources.inheritance(operation, ctx,
                regionResolver.partitionForRegion(region), region, accountId,
                storedResourceFinder(operation.substring(0, operation.indexOf(':')))).orElse(null);
        ctx.setProperty(property, new Inherited(inheritance));
        return inheritance;
    }

    /**
     * As {@link #withInheritedKeys(String, String, ContainerRequestContext, String, String, Map)}, for the Query
     * {@code form} of a request a service sends another.
     */
    public Map<String, List<String>> withInheritedKeys(String operation, String resource, Map<String, String> form,
                                                       String region, String accountId,
                                                       Map<String, List<String>> context) {
        if (!RequestResources.takesParameters(operation) || !AwsArnUtils.isArn(resource)) {
            return context;
        }
        Map<String, List<String>> result = new LinkedHashMap<>(context);
        RequestResources.inheritance(operation, form, regionResolver.partitionForRegion(region), region, accountId,
                        storedResourceFinder(operation.substring(0, operation.indexOf(':'))))
                .ifPresent(inheritance ->
                        result.putAll(RequestResources.inheritedKeys(operation, resource, inheritance)));
        return result;
    }

    /** What a request takes from the thing whose parameters it takes, null for none, kept on it once read. */
    private record Inherited(RequestResources.Inheritance inheritance) {
    }

    /**
     * Puts in {@code context}, the one the check of {@code resource} is evaluated with, the keys that check carries
     * when the request reaches the resource through a thing it names ({@link RequestResources#routed}: a foundation
     * model of a Region an inference profile routes to, with {@code bedrock:InferenceProfileArn} and that Region), in
     * place of any it holds: called after {@link #withGlobalContext}, whose Region it may replace. The resources are
     * read once for a request, and kept on it.
     */
    public void putRoutedKeys(String operation, String resource, ContainerRequestContext ctx, String region,
                              String accountId, Map<String, List<String>> context) {
        if (!RequestResources.routes(operation)) {
            return;
        }
        String property = ROUTED + operation;
        Routed routed;
        if (ctx.getProperty(property) instanceof Routed cached) {
            routed = cached;
        } else {
            String namespace = operation.substring(0, operation.indexOf(':'));
            Map<String, Map<String, List<String>>> keys = new LinkedHashMap<>();
            RequestResources.routed(operation, ctx, regionResolver.partitionForRegion(region), region, accountId,
                            storedResourceFinder(namespace), IamActionRegistry.pathLabels(namespace, ctx))
                    .forEach(reached -> keys.put(reached.resource(), reached.keys()));
            routed = new Routed(Map.copyOf(keys));
            ctx.setProperty(property, routed);
        }
        context.putAll(routed.keys().getOrDefault(resource, Map.of()));
    }

    /** The keys of each resource a request reaches through a thing it names, kept on it once read. */
    private record Routed(Map<String, Map<String, List<String>>> keys) {
    }

    /**
     * Puts in {@code context} the condition keys of the access point a request of {@code operation} is checked with on
     * {@code resource} ({@link AccessPointRequests#keys}), each in place of any key of the same name, case aside: of
     * the access point the request was made through, where its operation is one a request may make through one
     * ({@link RequestContext#getS3AccessPointArn}), so every resource it is checked on, the bucket underneath
     * included, holds them; else of the access point {@code resource} names
     * ({@link AccessPointRequests#accessPointOf}).
     * The access point's record is what its namespace's stored resources give, and a member an operation making it
     * specifies is read from the request's body.
     */
    public void putAccessPointKeys(String operation, String resource, ContainerRequestContext ctx,
                                   Map<String, List<String>> context) {
        String routed = requestContext == null ? null : requestContext.getS3AccessPointArn();
        String accessPoint = routed != null && AccessPointRequests.servedThrough(operation) ? routed
                : AccessPointRequests.accessPointOf(resource);
        if (accessPoint == null) {
            return;
        }
        List<StoredResourceArns> stored = storedResourceArns(AwsArnUtils.parse(accessPoint).service());
        Map<String, List<String>> keys = AccessPointRequests.keys(operation, accessPoint,
                (arn, members) -> inArnScope(arn, () -> recordedValues(arn, members, stored)),
                member -> specifies(ctx, member));
        keys.forEach((key, values) -> {
            context.keySet().removeIf(key::equalsIgnoreCase);
            context.put(key, values);
        });
    }

    /**
     * Whether the request's body specifies {@code member}: a field of its JSON body, or an element of its XML one;
     * false for a check made off a request.
     */
    private static boolean specifies(ContainerRequestContext ctx, String member) {
        if (ctx == null) {
            return false;
        }
        JsonNode json = PassedRoles.jsonBody(ctx);
        if (json != null && json.isObject()) {
            return json.has(member);
        }
        String body = bodyText(ctx);
        // An element is read whole, so a structure such as CreateAccessPoint's VpcConfiguration counts, as a leaf does.
        return body != null && XmlParser.extractElementTree(body, member) != null;
    }

    /** The resources {@link #heldTargets} found for a request, kept on it under the action they were read for. */
    private record HeldTargets(Map<String, Object> byId) {
    }

    /**
     * The generated record keys of one EC2 ARN (see {@link #putResourceKeys}), retaining their caller-scoped
     * lookup. Clear earlier generated tag keys before the shared {@link #resourceTags} path reads this ARN. The ARN of
     * the resource a create makes, which EC2 holds nothing under yet, takes the keys its request gives
     * ({@link #withMadeResourceKeys}) from the request's {@code form}, and that of a resource a request changes those
     * it asks for ({@link RequestResourceMembers.ResourceKey#asked}).
     */
    public Map<String, List<String>> withEc2ResourceContext(String scope, String action, String resource,
                                                           String region, String accountId, Map<String, String> form,
                                                           Map<String, List<String>> context) {
        if (!"ec2".equals(scope) || RequestResources.isTarget(action, resource)) {
            return context;
        }
        return withEc2ArnContext(action, resource, region, accountId, form, context);
    }

    /**
     * As {@link #withEc2ResourceContext}, for a check of an EC2 resource made outside an EC2 request: the Resource
     * Groups Tagging API's check of each resource it tags. The resource's keys are read even where the action reads
     * resources of its type as targets, whose keys an EC2 request gives from its parameters
     * ({@link #ec2ConditionContext}): this check has none. The context as it is for a resource of another service.
     */
    public Map<String, List<String>> withEc2EntryContext(String action, String resource, String region,
                                                        String accountId, Map<String, List<String>> context) {
        return withEc2EntryContext(action, resource, region, accountId, Map.of(), context);
    }

    /**
     * As {@link #withEc2EntryContext(String, String, String, String, Map)}, for a check of a request whose Query
     * {@code form} gives a resource it makes its keys ({@link #withMadeResourceKeys}).
     */
    public Map<String, List<String>> withEc2EntryContext(String action, String resource, String region,
                                                        String accountId, Map<String, String> form,
                                                        Map<String, List<String>> context) {
        return region == null || accountId == null ? context
                : withEc2ArnContext(action, resource, region, accountId, form, context);
    }

    /**
     * The keys of the EC2 resource {@code resource} that hold what a request for {@code action} asks for
     * ({@link RequestResourceMembers.ResourceKey#asked}) and that {@code parameters}, those known of it, give no value.
     */
    public static List<String> keysNotAskedFor(String action, String resource, Map<String, String> parameters) {
        return !AwsArnUtils.isArn(resource) ? List.of()
                : ec2ResourceKeys(AwsArnUtils.parse(resource).resourceType()).entrySet().stream()
                .filter(key -> key.getValue().asked().containsKey(action))
                .filter(key -> parameters.keySet().stream().noneMatch(given -> (given + ".")
                        .startsWith(key.getValue().asked().get(action) + ".")))
                .map(Map.Entry::getKey).toList();
    }

    private Map<String, List<String>> withEc2ArnContext(String action, String resource, String region,
                                                        String accountId, Map<String, String> form,
                                                        Map<String, List<String>> context) {
        if (!AwsArnUtils.isArn(resource) || !ec2Service.isResolvable()) {
            return context;
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(resource);
        if (!"ec2".equals(arn.service())) {
            return context;
        }
        String resourceRegion = arn.region().isEmpty() ? region : arn.region();
        String resourceAccount = arn.accountId().isEmpty() ? accountId : arn.accountId();
        String[] parts = arn.resource().split("/", 2);
        if (parts.length != 2) {
            return context;
        }
        boolean callerResource = region.equals(resourceRegion) && accountId.equals(resourceAccount);
        if (parts[1].contains("*") || parts[1].contains("?")) {
            Map<String, RequestResourceMembers.MadeResourceKey> made = callerResource && "*".equals(parts[1])
                    ? madeResourceKeys(action, parts[0]) : Map.of();
            return made.isEmpty() ? context : withMadeResourceKeys(context, made, form, region, accountId);
        }
        List<String> prefixes = RequestResourceMembers.table().resourceTagKeys()
                .getOrDefault("ec2", Map.of()).getOrDefault(parts[0], List.of());
        if (callerResource && Ec2ResourceType.PLACEMENT_GROUP.stem().equals(parts[0])
                && ("ec2:CreatePlacementGroup".equals(action) || "ec2:DeletePlacementGroup".equals(action))
                && context != null && context.containsKey("ec2:PlacementGroupName")) {
            // A direct delete's tags and strategy are those of the group the request was first checked on, and a direct
            // create's, for a group no store holds yet, come from its request (placementGroupConditionContext), so
            // neither is cleared here. A stack's request has none of them yet.
            return context;
        }
        // A resource another account shares with the caller has its keys too, read in its owner's account.
        boolean shared = !callerResource && storedResourceArns("ec2").stream()
                .anyMatch(reader -> reader.reachedInItsAccount(resource, accountId));
        Map<String, RequestResourceMembers.ResourceKey> keys = callerResource || shared
                ? ec2ResourceKeys(parts[0]) : Map.of();
        if (prefixes.isEmpty() && keys.isEmpty()) {
            return context;
        }
        Map<String, List<String>> result = context == null ? new LinkedHashMap<>() : new LinkedHashMap<>(context);
        result.keySet().removeIf(key -> prefixes.stream().anyMatch(key::startsWith) || keys.containsKey(key));
        if (!keys.isEmpty()) {
            inArnScope(resource, () -> {
                Supplier<Optional<Object>> held = () -> Optional.ofNullable(ec2Service.get()
                        .heldResources(resourceRegion, parts[0], List.of(parts[1])).get(parts[1]));
                Supplier<Optional<Object>> made = () -> storedResourceArns("ec2").stream()
                        .<Object>flatMap(reader -> reader.made(action, parts[0], form, resourceRegion).stream())
                        .findFirst();
                // What a create names itself, a key pair, has the keys the request gives it, whatever has its name.
                putResourceKeys(result, resourceRegion, action, parts[0], (action.startsWith("ec2:Create")
                        ? made.get().or(held) : held.get().or(made)).orElse(null));
                return result;
            });
            // What the request asks for goes before what EC2 holds: a policy on it is not met by the value it replaces.
            keys.forEach((key, spec) -> {
                String parameter = spec.asked().get(action);
                String asked = parameter == null ? null : spec.member() != null ? form.get(parameter)
                        : ec2Service.get().iamReadProfileArn(form.get(parameter + ".Name"),
                                form.get(parameter + ".Arn"));
                if (asked != null && !asked.isBlank()) {
                    result.put(key, List.of(asked));
                }
            });
        }
        return result;
    }

    /**
     * {@code contexts}, each once for every resource of its type the request makes that the caller's EC2 ARN
     * {@code resource} with its id open ({@code volume/*}) stands for ({@link StoredResourceArns#made}), with the
     * generated resource keys that resource will hold in place of the context's own ({@link #putResourceKeys}): a
     * launch's root and data volumes, each with its own {@code ec2:Encrypted}, and the interface it makes, with its
     * subnet. Two resources holding the same keys give one context. {@code contexts} as they are where the request
     * makes none of the type.
     */
    public List<Map<String, List<String>>> withMadeResources(String scope, String action, String resource,
                                                             String region, String accountId,
                                                             Map<String, String> form,
                                                             List<Map<String, List<String>>> contexts) {
        return withMade(scope, action, resource, region, accountId,
                type -> storedResourceArns("ec2").stream()
                        .flatMap(reader -> reader.made(action, type, form, region).stream()).toList(),
                contexts);
    }

    /**
     * As {@link #withMadeResources(String, String, String, String, String, Map, List)}, the resources of each type the
     * request makes being those {@code made} gives for the type: a fleet's launch's, checked as the action it is
     * checked as ({@link RequestResources.Launch#made}).
     */
    public List<Map<String, List<String>>> withMade(String scope, String action, String resource, String region,
                                                    String accountId, Function<String, List<Object>> made,
                                                    List<Map<String, List<String>>> contexts) {
        if (!"ec2".equals(scope) || RequestResources.isTarget(action, resource) || !AwsArnUtils.isArn(resource)) {
            return contexts;
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(resource);
        String type = arn.resourceType();
        if (!"ec2".equals(arn.service()) || type.isEmpty() || !"*".equals(arn.resourceAfterType())
                || !region.equals(arn.region()) || !accountId.equals(arn.accountId())) {
            return contexts;
        }
        Map<String, RequestResourceMembers.ResourceKey> keys = ec2ResourceKeys(type);
        List<Object> ofType = keys.isEmpty() ? List.of() : made.apply(type);
        if (ofType.isEmpty()) {
            return contexts;
        }
        Set<Map<String, List<String>>> result = new LinkedHashSet<>();
        for (Map<String, List<String>> context : contexts) {
            for (Object each : ofType) {
                Map<String, List<String>> held = context == null ? new LinkedHashMap<>() : new LinkedHashMap<>(context);
                held.keySet().removeAll(keys.keySet());
                putResourceKeys(held, region, action, type, each);
                result.add(held);
            }
        }
        return List.copyOf(result);
    }

    /**
     * The structure keys a create's request gives the resource of its type it makes ({@code made}): each the ARN of
     * its type, every variable filled by the EC2 Query parameter the table gives it, a Region or account the request
     * leaves out being the request's own, in that Region's partition ({@code CreateVpcPeeringConnection}'s
     * {@code ec2:AccepterVpc}, a VPC of the request's Region and the caller's account without {@code PeerRegion} and
     * {@code PeerOwnerId}, as botocore documents their defaults). A resource EC2 holds under the ARN's id is in the
     * account holding it, whatever account the request claims, as its handler records it
     * ({@link Ec2Service#heldAccount}). A key whose ARN's own variable the request leaves out stays absent.
     */
    private Map<String, List<String>> withMadeResourceKeys(Map<String, List<String>> context,
                                                           Map<String, RequestResourceMembers.MadeResourceKey> made,
                                                           Map<String, String> form, String region, String accountId) {
        Map<String, List<String>> result = context == null ? new LinkedHashMap<>() : new LinkedHashMap<>(context);
        result.keySet().removeAll(made.keySet());
        made.forEach((key, spec) -> {
            Map<String, String> filling = new HashMap<>();
            spec.query().forEach((variable, parameter) -> {
                String value = form.get(parameter);
                if (value != null && !value.isBlank()) {
                    filling.put(variable, value);
                }
            });
            Set<String> variables = ec2ResourceKeys(spec.type()).get(key).fill().keySet();
            ownId(variables, filling).flatMap(id -> ec2Service.get()
                            .heldAccount(filling.getOrDefault("Region", region), spec.arn(), id))
                    .ifPresent(holder -> filling.put("Account", holder));
            String arn = filledArn(spec.arn(), variables, filling, region, accountId);
            if (arn != null) {
                result.put(key, List.of(arn));
            }
        });
        return result;
    }

    /** The id an ARN of {@code variables} names its resource by: its one variable past the Region and account. */
    private static Optional<String> ownId(Set<String> variables, Map<String, String> filling) {
        List<String> own = variables.stream()
                .filter(variable -> !"Region".equals(variable) && !"Account".equals(variable)).toList();
        return own.size() == 1 ? Optional.ofNullable(filling.get(own.getFirst())) : Optional.empty();
    }

    /** The structure keys the request-resources table gives a create's resource of {@code type} it makes. */
    private static Map<String, RequestResourceMembers.MadeResourceKey> madeResourceKeys(String action, String type) {
        Map<String, RequestResourceMembers.MadeResourceKey> keys = new LinkedHashMap<>();
        RequestResourceMembers.table().madeResourceKeys().getOrDefault(action, Map.of()).forEach((key, spec) -> {
            if (spec.type().equals(type)) {
                keys.put(key, spec);
            }
        });
        return keys;
    }

    /**
     * The ARN of EC2's type {@code type}, each of its {@code variables} taking its value in {@code filling}, the
     * Region and account those of {@code region} and {@code accountId} it leaves out, in the partition of the Region
     * it takes; null when it leaves out another variable, or when a Region or account it is given would move the
     * ARN's other parts (a {@code PeerRegion} of {@code eu-west-1:111111111111:vpc/x} is no Region).
     */
    private String filledArn(String type, Set<String> variables, Map<String, String> filling, String region,
                             String accountId) {
        Map<String, String> others = new HashMap<>(filling);
        String arnRegion = others.remove("Region");
        String arnAccount = others.remove("Account");
        if (!others.keySet().containsAll(variables.stream()
                .filter(variable -> !"Region".equals(variable) && !"Account".equals(variable)).toList())) {
            return null;
        }
        arnRegion = arnRegion == null ? region : arnRegion;
        arnAccount = arnAccount == null ? accountId : arnAccount;
        String arn = RequestResources.filledArn("ec2", type, others, regionResolver.partitionForRegion(arnRegion),
                arnRegion, arnAccount);
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        return parsed.region().equals(arnRegion) && parsed.accountId().equals(arnAccount) ? arn : null;
    }

    private void addTargetTags(Map<String, List<String>> conditions, String action, String resourceId) {
        if (resourceId == null || resourceId.isBlank() || !ec2Service.isResolvable()) {
            return;
        }
        String type = targetType(action, resourceId);
        List<String> prefixes = type == null ? List.of(RESOURCE_TAG_PREFIX)
                : RequestResourceMembers.table().resourceTagKeys().getOrDefault("ec2", Map.of())
                .getOrDefault(type, List.of());
        putStoredTags(conditions, requestRegion(), resourceId, prefixes);
    }

    /**
     * The generated resource keys of the type the target {@code resourceId} is of, from what {@code held} says EC2
     * holds under it (see {@link #putResourceKeys}).
     */
    private void addResourceKeys(Map<String, List<String>> conditions, String action, String resourceId,
                                 Map<String, Object> held) {
        String type = targetType(action, resourceId);
        if (type != null) {
            putResourceKeys(conditions, requestRegion(), action, type, held.get(resourceId));
        }
    }

    /** The type of the resource whose ARN the target {@code resourceId} is checked on, or null for one checked on *. */
    private String targetType(String action, String resourceId) {
        StoredResourceArns.Identified target = RequestResources.target(action, resourceId, requestRegion(),
                storedResourceFinder("ec2"));
        return target == null ? null : target.type();
    }

    /**
     * {@code contexts} without the keys an {@code action} read through its targets gives each of them
     * ({@link #addResourceTags}, {@link #addResourceKeys}): the tags under each prefix the table gives a type its
     * targets are read as, or under {@code aws:ResourceTag/} for an id of none, and that type's generated resource
     * keys. A resource the action acts on that is none of its targets, the flow log {@code CreateFlowLogs} makes for
     * what it names, holds none of theirs. Contexts the same once without them give one.
     */
    public static List<Map<String, List<String>>> withoutTargetKeys(String action,
                                                                    List<Map<String, List<String>>> contexts) {
        if (!RequestResources.hasIndividualTargets(action)) {
            return contexts;
        }
        Set<String> prefixes = new LinkedHashSet<>(List.of(RESOURCE_TAG_PREFIX));
        Set<String> keys = new LinkedHashSet<>();
        for (String type : RequestResources.targetTypes(action)) {
            prefixes.addAll(RequestResourceMembers.table().resourceTagKeys().getOrDefault("ec2", Map.of())
                    .getOrDefault(type, List.of()));
            keys.addAll(ec2ResourceKeys(type).keySet());
        }
        Set<Map<String, List<String>>> result = new LinkedHashSet<>();
        for (Map<String, List<String>> context : contexts) {
            Map<String, List<String>> held = context == null ? new LinkedHashMap<>() : new LinkedHashMap<>(context);
            held.keySet().removeIf(key -> keys.contains(key) || prefixes.stream().anyMatch(key::startsWith));
            result.add(held);
        }
        return List.copyOf(result);
    }

    /** The condition keys the request-resources table reads from a member of EC2's resource {@code type}. */
    private static Map<String, RequestResourceMembers.ResourceKey> ec2ResourceKeys(String type) {
        return RequestResourceMembers.table().resourceKeys().getOrDefault("ec2", Map.of())
                .getOrDefault(type, Map.of());
    }

    private String requestRegion() {
        return RegionResolver.regionOrDefault(requestContext.getRegion(), config.defaultRegion());
    }

    /**
     * Each condition key the request-resources table gives EC2's resource {@code type} as a member of its botocore
     * shape, valued from that member of {@code held}, the resource EC2 holds under the target's id, as the ARN of the
     * key's type where the Service Reference types the key as one. A structure key's fields fill its ARN, the Region
     * and account the structure gives included (a peering connection's {@code AccepterVpcInfo}, the accepter VPC in
     * its own Region and account). A key with an {@code alias} holds that member's value where the resource has one,
     * the member's otherwise ({@code ec2:Owner}, an image's owner alias, else its owner's account). A member with no
     * value gives the key its {@code unset} value ({@code ec2:InstanceMarketType}, {@code on-demand} on an instance
     * with no {@code InstanceLifecycle}), or leaves one without it absent, as no resource held does, and so does a key
     * the Service Reference does not list on the type for {@code action} ({@code unlistedResourceKeys}).
     */
    private void putResourceKeys(Map<String, List<String>> conditions, String region, String action, String type,
                                 Object held) {
        Map<String, RequestResourceMembers.ResourceKey> keys = ec2ResourceKeys(type);
        if (keys.isEmpty() || held == null) {
            return;
        }
        // A key the Service Reference does not list on the type for the action is not in its request context.
        Set<String> unlisted = RequestResourceMembers.table().unlistedResourceKeys()
                .getOrDefault(action, Map.of()).getOrDefault(type, Set.of());
        JsonNode resource = RecordMembers.tree(held);
        String account = requestContext.getAccountId();
        String partition = regionResolver.partitionForRegion(region);
        keys.forEach((key, spec) -> {
            if (unlisted.contains(key) || spec.member() == null) {
                return;
            }
            String given = spec.fill().isEmpty() ? aliasOrMemberValue(resource, spec)
                    : structureArn(RecordMembers.member(resource, spec.member()), spec, region, account);
            String value = given == null || given.isBlank() ? spec.unset() : given;
            if (value != null && !value.isBlank()) {
                conditions.put(key, List.of(spec.arn() == null || !spec.fill().isEmpty() ? value
                        : RequestResources.idArn("ec2", spec.arn(), value, partition, region,
                        sharedOwnerOrOwn(spec.arn(), value, region, account))));
            }
        });
    }

    /**
     * The account of the EC2 subnet or VPC {@code id}: that storing it where another account shares it with the
     * request's, as its ARN names it ({@link Ec2Service#sharedOwnerAccount}), else {@code account}, the request's.
     */
    private String sharedOwnerOrOwn(String type, String id, String region, String account) {
        return ec2Service.isResolvable()
                ? ec2Service.get().sharedOwnerAccount(region, type, id).orElse(account) : account;
    }

    /**
     * The ARN a structure key's {@code structure} gives, each variable of its type filled by the field the key's
     * {@code fill} names; null when the structure is absent or leaves a field out.
     */
    private String structureArn(JsonNode structure, RequestResourceMembers.ResourceKey spec, String region,
                                String accountId) {
        if (structure == null || !structure.isObject()) {
            return null;
        }
        Map<String, String> filling = new HashMap<>();
        spec.fill().forEach((variable, field) -> {
            String value = memberValue(structure, field);
            if (value != null && !value.isBlank()) {
                filling.put(variable, value);
            }
        });
        return filling.size() == spec.fill().size()
                ? filledArn(spec.arn(), spec.fill().keySet(), filling, region, accountId) : null;
    }

    /** The alias the resource holds in the key's {@code alias} member, else what it holds in its {@code member}. */
    private static String aliasOrMemberValue(JsonNode resource, RequestResourceMembers.ResourceKey spec) {
        String alias = spec.alias() == null ? null : memberValue(resource, spec.alias());
        return alias != null && !alias.isBlank() ? alias : memberValue(resource, spec.member());
    }

    /** The scalar the resource holds in the botocore member {@code member}, its field of that name, case aside. */
    private static String memberValue(JsonNode resource, String member) {
        JsonNode value = RecordMembers.member(resource, member);
        return value != null && value.isValueNode() && !value.isNull() ? JsonNodes.asText(value) : null;
    }

    private void putStoredTags(Map<String, List<String>> conditions, String region, String resourceId,
                               List<String> prefixes) {
        for (Tag tag : ec2Service.get().resourceTags(region, resourceId)) {
            for (String prefix : prefixes) {
                conditions.put(prefix + tag.getKey(), List.of(tag.getValue() == null ? "" : tag.getValue()));
            }
        }
    }

    // ── Request body access ─────────────────────────────────────────────────────

    /**
     * Has every reader of the request's members read none from it: its JSON body reads as one naming nothing, and its
     * form, its raw body and a Query request's parameters as absent. A request a route AWS documents outside botocore
     * takes, or an endpoint a guide gives a path of its own ({@link RequestResources#routedAtItsGuidesEndpoint}), is
     * another API's, so a member its body gives was added by the caller, naming a resource or giving a condition key a
     * value its handler never acts on.
     */
    static void readNoMembers(ContainerRequestContext ctx) {
        ctx.setProperty(NO_MEMBERS, Boolean.TRUE);
        ctx.setProperty(BUFFERED_JSON_BODY, JsonNodeFactory.instance.objectNode());
    }

    /**
     * Has the readers of a JSON or CBOR body read none from the request, leaving its body unread: one of a service
     * Floci serves over REST-XML alone, whose body is XML or an object's payload (an S3 upload, which S3 streams to
     * storage), never a document they parse, so it is not buffered whole to find none.
     */
    static void readNoJsonBody(ContainerRequestContext ctx) {
        ctx.setProperty(NO_JSON_BODY, Boolean.TRUE);
    }

    /** Whether the request's body is no JSON or CBOR document to read ({@link #readNoJsonBody}). */
    public static boolean sendsNoJsonBody(ContainerRequestContext ctx) {
        return Boolean.TRUE.equals(ctx.getProperty(NO_JSON_BODY));
    }

    private static boolean carriesNoMembers(ContainerRequestContext ctx) {
        return Boolean.TRUE.equals(ctx.getProperty(NO_MEMBERS));
    }

    /**
     * The decoded form parameters of a Query-protocol request, one the Query controller dispatches
     * ({@link IamActionRegistry#isQueryRequest}), buffered once per request and restored for the
     * controller that reads the form next; none for any other request. A repeated key keeps its first
     * value, which is the value the Query handlers read through {@code getFirst}, so the
     * resource this context describes is the resource the handler acts on.
     */
    public static Map<String, String> formParameters(ContainerRequestContext ctx) {
        Map<String, String> sent = sentFormParameters(ctx);
        if (ctx.getProperty(DERIVED_FORM_MEMBERS) instanceof Map<?, ?> derived && !derived.isEmpty()) {
            Map<String, String> read = new LinkedHashMap<>(sent);
            // A member sent empty is read as absent, as the handlers read it, so the derived value replaces it.
            derived.forEach((key, value) -> {
                String member = String.valueOf(key);
                String sentValue = read.get(member);
                if (sentValue == null || sentValue.isBlank()) {
                    read.put(member, String.valueOf(value));
                }
            });
            return read;
        }
        return sent;
    }

    /**
     * A security group the request names by {@code GroupName} alone, as AuthorizeSecurityGroupIngress,
     * RevokeSecurityGroupIngress, DeleteSecurityGroup and UpdateSecurityGroupRuleDescriptionsIngress/Egress accept it,
     * is authorized as the group the call acts on: the id the caller's account's default VPC holds under that name is read as the request's
     * {@code GroupId} by the resource ARN, the resource tags and the generated request checks. The reading is
     * recorded for the request ({@code Ec2Service#authorizationGroupIdByName}), so the call acts on that group or
     * refuses, never on one recreated under the name after the check. A name naming no group leaves the target
     * unresolved, as the call then refuses it.
     */
    public void deriveSecurityGroupTarget(ContainerRequestContext ctx, String operation, String region,
                                          String accountId) {
        if (!SECURITY_GROUP_BY_NAME_OPERATIONS.contains(operation)) {
            return;
        }
        Map<String, String> form = sentFormParameters(ctx);
        String groupId = form.get("GroupId");
        String groupName = form.get("GroupName");
        if ((groupId != null && !groupId.isBlank()) || groupName == null || groupName.isBlank()
                || ec2Service == null || !ec2Service.isResolvable()) {
            return;
        }
        RequestScopes.callAs(accountId, region, () -> ec2Service.get().authorizationGroupIdByName(region, groupName))
                .ifPresent(id -> ctx.setProperty(DERIVED_FORM_MEMBERS, Map.of("GroupId", id)));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> sentFormParameters(ContainerRequestContext ctx) {
        if (carriesNoMembers(ctx)) {
            return Map.of();
        }
        if ("GET".equalsIgnoreCase(ctx.getMethod()) && IamActionRegistry.isQueryRequest(ctx)) {
            return firstValues(ctx.getUriInfo().getQueryParameters());
        }
        // Only a request the Query controller dispatches carries its members as a form. Another protocol's handler
        // reads its own body (S3's XML, a REST service's JSON) whatever Content-Type it is sent with, so a form type on
        // it names no members here.
        if (!IamActionRegistry.isQueryRequest(ctx)) {
            return Map.of();
        }
        Object cached = ctx.getProperty(BUFFERED_FORM_BODY);
        if (cached instanceof Map<?, ?> map) {
            return (Map<String, String>) map;
        }
        MediaType mediaType = ResteasyRequests.mediaType(ctx);
        byte[] body = bufferEntity(ctx);
        if (body == null || body.length == 0) {
            return Map.of();
        }
        Charset charset = charsetOf(mediaType);
        Map<String, String> parameters = new LinkedHashMap<>();
        for (String pair : new String(body, charset).split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String key = eq < 0 ? pair : pair.substring(0, eq);
            String value = eq < 0 ? "" : pair.substring(eq + 1);
            parameters.putIfAbsent(QueryFormDecoder.decode(key, charset, ctx),
                    QueryFormDecoder.decode(value, charset, ctx));
        }
        ctx.setProperty(BUFFERED_FORM_BODY, parameters);
        return parameters;
    }

    /** Each parameter with its first value, the one a Query handler reads through {@code getFirst}. */
    static Map<String, String> firstValues(MultivaluedMap<String, String> params) {
        Map<String, String> parameters = new LinkedHashMap<>();
        params.forEach((key, values) -> {
            if (values != null && !values.isEmpty()) {
                parameters.put(key, values.getFirst());
            }
        });
        return parameters;
    }

    /**
     * Reads the entity fully and puts an equivalent stream back for downstream readers; none for a request that
     * carries no members, whose entity is left to its handler.
     */
    static byte[] bufferEntity(ContainerRequestContext ctx) {
        return carriesNoMembers(ctx) ? null : sentEntity(ctx);
    }

    /**
     * Reads the entity fully and puts an equivalent stream back for downstream readers, whatever the request's members
     * are read as: a route a page documents may locate a member at a position of its body ({@code body.<path>}).
     */
    static byte[] sentEntity(ContainerRequestContext ctx) {
        InputStream in = ctx.getEntityStream();
        if (in == null) {
            return null;
        }
        byte[] body;
        try {
            body = in.readAllBytes();
        } catch (IOException e) {
            LOG.debugv(e, "Failed to buffer the request body for the IAM condition context");
            ctx.setEntityStream(new ByteArrayInputStream(new byte[0]));
            return null;
        }
        ctx.setEntityStream(new ByteArrayInputStream(body));
        return body;
    }

    private static Charset charsetOf(MediaType mediaType) {
        String name = mediaType.getParameters().get("charset");
        if (name == null || name.isBlank()) {
            return StandardCharsets.UTF_8;
        }
        try {
            return Charset.forName(name);
        } catch (RuntimeException e) {
            return StandardCharsets.UTF_8;
        }
    }

    // ── DynamoDB ────────────────────────────────────────────────────────────────

    /**
     * Populates {@code dynamodb:LeadingKeys}, {@code dynamodb:Attributes} and
     * {@code dynamodb:Select} and single-item write {@code dynamodb:ReturnValues} from the buffered request body.
     *
     * <p>A key that cannot be resolved (unknown table, a Key that omits the partition
     * attribute, an unparseable KeyConditionExpression) is omitted rather than guessed.
     * A {@code ForAllValues} condition matches an absent key; policies must pair it with
     * {@code Null:false} to require a resolved key.
     */
    Map<String, List<String>> dynamoDbConditionContext(String action, ContainerRequestContext ctx) {
        JsonNode body = bufferedJsonBody(ctx);
        if (body == null || !body.isObject()) {
            return null;
        }
        if (isDynamoDbBatch(action)) {
            return dynamoDbBatchConditionContext(action, ctx, null);
        }
        TableDefinition table = describeTargetTable(DynamoDbConditionKeys.requestTable(action, body));
        Map<String, List<String>> conditions = dynamoDbKeys(action, body, table, ctx).conditionKeys();
        return conditions.isEmpty() ? null : new LinkedHashMap<>(conditions);
    }

    record AthenaQueryTarget(String resource, Map<String, List<String>> context) {
    }

    static boolean athenaQueryAction(String action) {
        if (action == null) {
            return false;
        }
        return switch (action) {
            case "athena:BatchGetQueryExecution", "athena:GetQueryExecution", "athena:GetQueryResults",
                    "athena:StopQueryExecution", "athena:ListQueryExecutions" -> true;
            default -> false;
        };
    }

    List<AthenaQueryTarget> athenaQueryTargets(String action, JsonNode body,
                                              String region, String account) {
        if (!athenaQueryAction(action) || athenaBatchQueryService == null
                || !athenaBatchQueryService.isResolvable()) {
            return List.of();
        }
        return athenaBatchQueryService.get().authorizationTargets(action, region, account, body).stream()
                .map(target -> new AthenaQueryTarget(target.resource(), target.context())).toList();
    }

    /** One transaction item keeps its action, table and condition keys together. */
    record DynamoDbTransactionItem(String action, String resource, Map<String, List<String>> context) {
    }

    /**
     * The condition keys of one check of an operation whose request's parts each take an action (see
     * {@link RequestResources#targets}): those {@link #resolve} gives the request for {@code action} when the check
     * is of the request itself ({@code part} null), and otherwise those of the part, a DynamoDB transaction's item or
     * a batch's or transaction's PartiQL statement ({@link DynamoDbConditionKeys#partConditionKeys}). Null when it
     * gives none.
     */
    public Map<String, List<String>> resolvePart(String credentialScope, String action, String operation,
                                                 ContainerRequestContext ctx, JsonNode part, String region) {
        if (part == null || !"dynamodb".equals(credentialScope) || operation == null) {
            return resolve(credentialScope, action, ctx);
        }
        return requestPartConditions(operation, action, part, bufferedJsonBody(ctx), region);
    }

    /** The condition keys of a part of {@code request}, its table found in the backend request's Region. */
    public Map<String, List<String>> requestPartConditions(String operation, String action, JsonNode part,
                                                           JsonNode request, String region) {
        if (part == null || operation == null || !operation.startsWith("dynamodb:")) {
            return null;
        }
        String enclosing = operation.substring(operation.indexOf(':') + 1);
        return DynamoDbConditionKeys.partConditionKeys(action, enclosing, part, request,
                table -> describeTable(table, region), region);
    }

    /**
     * The condition keys of {@code part}, a part of {@code request}, a JSON request for {@code operation}, that AWS
     * authorizes as {@code action} ({@link RequestChecks.Check#part}), as {@link #resolvePart} gives the same part of
     * a direct request: a DynamoDB transaction item's or PartiQL statement's, its table found in {@code region} of
     * {@code accountId}, the caller's. Null for a part of another namespace's request, which no reader here reads keys
     * of.
     */
    public Map<String, List<String>> jsonPartConditions(String action, String operation, JsonNode part,
                                                        JsonNode request, String region, String accountId) {
        if (part == null || !operation.startsWith("dynamodb:")) {
            return null;
        }
        String enclosing = operation.substring(operation.indexOf(':') + 1);
        return DynamoDbConditionKeys.partConditionKeys(action, enclosing, part, request,
                name -> describeTable(name, region, accountId), region);
    }

    /** Request-wide context for callers that do not yet have a resolved resource. */
    Map<String, List<String>> dynamoDbBatchConditionContext(String action, ContainerRequestContext ctx,
                                                            String resourceArn) {
        List<Map<String, List<String>>> entries = dynamoDbBatchConditionContexts(action, ctx, resourceArn);
        if (entries == null) {
            return null;
        }
        Map<String, List<String>> combined = new LinkedHashMap<>();
        for (Map<String, List<String>> entry : entries) {
            entry.forEach((key, values) -> combined.computeIfAbsent(key, ignored -> new ArrayList<>()).addAll(values));
        }
        return combined;
    }

    /** Each table reference retains its own scalar selection, even when name and ARN resolve alike. */
    List<Map<String, List<String>>> dynamoDbBatchConditionContexts(String action, ContainerRequestContext ctx,
                                                                  String resourceArn) {
        if (!isDynamoDbBatch(action)) {
            return null;
        }
        return batchEntryContexts(action, bufferedJsonBody(ctx), resourceArn,
                (entry, reference) -> dynamoDbKeys(action, entry, describeTargetTable(reference), ctx));
    }

    /**
     * The keys of each entry of a DynamoDB batch {@code body} for {@code action} for the table {@code resourceArn}
     * names, or of every entry where it is null, as {@code keys} reads an entry's request for the table reference it
     * is under.
     */
    private static List<Map<String, List<String>>> batchEntryContexts(String action, JsonNode body, String resourceArn,
            BiFunction<JsonNode, String, DynamoDbConditionKeys.Result> keys) {
        JsonNode items = DynamoDbConditionKeys.batchTables(action, body);
        if (items == null) {
            return List.of(Map.of());
        }
        List<Map<String, List<String>>> contexts = new ArrayList<>();
        // Only the tables the checked resource names are copied out, each as a shallow copy of the batch.
        items.properties().forEach(entry -> {
            String reference = entry.getKey().trim();
            if (resourceArn != null && !matchesTableResource(reference, resourceArn)) {
                return;
            }
            contexts.add(new LinkedHashMap<>(keys.apply(
                    DynamoDbConditionKeys.batchTableRequest(action, body, entry.getKey()), reference)
                    .conditionKeys()));
        });
        return contexts.isEmpty() ? List.of(Map.of()) : contexts;
    }

    /**
     * The sets of condition keys a request for {@code action}, a JSON request or a Query request's form, gives its
     * check of {@code resource}, read as the filter reads the same request made directly ({@link #resolve},
     * {@link #resolveRemainingTargets}): the keys the request condition key table reads
     * ({@link #requestConditions(String, SentRequest, String, String)}), such as {@code sns:Protocol}, and DynamoDB's
     * own, which a table's partition key decides ({@code dynamodb:LeadingKeys}), with {@code dynamodb:Attributes},
     * {@code dynamodb:Select} and those the generated table reads from one member of the request, such as
     * {@code dynamodb:ReturnValues}, and a batch's those of its entries for the table {@code resource} names, each
     * sharing the batch's other members. The table is found in {@code region} of
     * {@code accountId}, the caller's. A request whose entries AWS authorizes one by one gives a set for each entry
     * naming {@code resource} ({@link #entryConditions}). One empty set when the request gives none.
     */
    public List<Map<String, List<String>>> requestContexts(String action, SentRequest request, String resource,
                                                           String region, String accountId) {
        List<Map<String, List<String>>> carried = entryConditions(action, request, resource, region, accountId);
        JsonNode body = request.body();
        List<Map<String, List<String>>> own = List.of(Map.of());
        if (action.startsWith("dynamodb:") && body != null && body.isObject()) {
            own = isDynamoDbBatch(action)
                    ? batchEntryContexts(action, body, AwsArnUtils.isArn(resource) ? resource : null,
                            (entry, reference) -> DynamoDbConditionKeys.extract(action, entry,
                                    describeTable(reference, region, accountId)))
                    : List.of(DynamoDbConditionKeys.extract(action, body,
                            describeTable(DynamoDbConditionKeys.requestTable(action, body), region, accountId))
                            .conditionKeys());
        }
        List<Map<String, List<String>>> contexts = new ArrayList<>();
        for (Map<String, List<String>> keys : own) {
            for (Map<String, List<String>> members : carried) {
                Map<String, List<String>> context = new LinkedHashMap<>(keys);
                members.forEach(context::putIfAbsent);
                contexts.add(context);
            }
        }
        return contexts;
    }

    /**
     * The keys a request for {@code action} carries ({@link #requestConditions(String, SentRequest, String, String)}):
     * for a JSON request of several entries AWS authorizes one by one ({@link RequestConditionKeys#entryList}:
     * PutEvents' {@code Entries}), one set for each entry naming {@code resource}, or for each where none is read to,
     * the keys read from its fields holding its values alone, as {@link #entryContexts} and {@link #ofEntriesNaming}
     * give the same request made directly; for one whose entries its structures hold
     * ({@link RequestConditionKeys#nestedEntries}), one set for each of them; for any other, one set, empty where it
     * carries none.
     */
    private List<Map<String, List<String>>> entryConditions(String action, SentRequest request, String resource,
                                                            String region, String accountId) {
        List<JsonNode> nested = NestedEntries.each(request.body(), RequestConditionKeys.nestedEntries(action));
        if (nested.size() > 1) {
            return nested.stream().map(one -> Objects.requireNonNullElse(
                    jsonRequestConditions(action, one, region, accountId), Map.<String, List<String>>of())).toList();
        }
        String list = RequestConditionKeys.entryList(action);
        JsonNode body = request.body();
        JsonNode entries = list == null || body == null ? null : body.path(list);
        if (entries == null || !entries.isArray() || entries.size() < 2) {
            return List.of(Objects.requireNonNullElse(requestConditions(action, request, region, accountId),
                    Map.of()));
        }
        List<Map<String, List<String>>> each = new ArrayList<>();
        for (JsonNode entry : entries) {
            // The request with this entry alone in its list, read as a request of one entry is.
            ObjectNode alone = ((ObjectNode) body).deepCopy();
            alone.putArray(list).add(entry);
            each.add(Objects.requireNonNullElse(jsonRequestConditions(action, alone, region, accountId), Map.of()));
        }
        List<Set<String>> resources = RequestResources.ofEntries(action, request,
                regionResolver.partitionForRegion(region), region, accountId,
                storedResourceFinder(action.substring(0, action.indexOf(':'))));
        if (resources.size() == each.size() && resources.stream().anyMatch(named -> named.contains(resource))) {
            return IntStream.range(0, each.size()).filter(entry -> resources.get(entry).contains(resource))
                    .mapToObj(each::get).toList();
        }
        return each;
    }

    /** Whether a DynamoDB request names its tables by its entries' keys, each entry a table's request. */
    private static boolean isDynamoDbBatch(String action) {
        return RequestResources.namedByMapKeys(action);
    }

    private static boolean matchesTableResource(String reference, String resourceArn) {
        if (AwsArnUtils.isArn(reference)) {
            return reference.equals(resourceArn);
        }
        return AwsArnUtils.parse(resourceArn).resource().equals(DynamoDbResourceType.TABLE.prefix() + reference);
    }

    private JsonNode bufferedJsonBody(ContainerRequestContext ctx) {
        Object cached = ctx.getProperty(BUFFERED_JSON_BODY);
        return cached instanceof JsonNode node ? node : null;
    }

    private static boolean isLegacyDynamoDbMediaType(ContainerRequestContext ctx) {
        MediaType mediaType = ResteasyRequests.mediaType(ctx);
        return mediaType != null && mediaType.isCompatible(MediaType.valueOf("application/x-amz-json-1.0"));
    }

    private DynamoDbConditionKeys.Result dynamoDbKeys(
            String action, JsonNode body, TableDefinition table, ContainerRequestContext ctx) {
        String target = ctx.getHeaderString("X-Amz-Target");
        boolean legacy = action != null && action.startsWith("dynamodb:")
                && serviceCatalog.matchTarget(target)
                    .filter(ServiceCatalog.TargetMatch::jsonOnly)
                    .filter(match -> "dynamodb".equals(match.descriptor().externalKey()))
                    .filter(match -> match.action().equals(action.substring("dynamodb:".length())))
                    .isPresent()
                && isLegacyDynamoDbMediaType(ctx);
        return legacy ? DynamoDbConditionKeys.extractLegacy(action, body, table)
                : DynamoDbConditionKeys.extract(action, body, table);
    }

    /**
     * Looks up the table whose key schema names the partition key. Resolved lazily through
     * Instance so core.common keeps no hard dependency on the DynamoDB facade, and via
     * {@code findTable} rather than {@code describeTable} so the O(items) item-count refresh
     * never runs on the enforcement hot path.
     */
    private TableDefinition describeTargetTable(String tableName) {
        return describeTable(tableName, RegionResolver.regionOrDefault(requestContext.getRegion(), config.defaultRegion()));
    }

    /** The table of {@code tableName} in {@code region} of the request's account; null for none. */
    private TableDefinition describeTable(String tableName, String region) {
        if (tableName == null || !dynamoDbFacade.isResolvable()) {
            return null;
        }
        DynamoDbFacade dynamoDb = dynamoDbFacade.get();
        return dynamoDb.tables().findTable(dynamoDb.scope(region), tableName).orElse(null);
    }

    /**
     * The table of {@code tableName} in {@code region} of {@code accountId}, which a request sent on a caller's behalf
     * names, whatever account the thread runs as; null for none.
     */
    private TableDefinition describeTable(String tableName, String region, String accountId) {
        if (tableName == null || !dynamoDbFacade.isResolvable()) {
            return null;
        }
        return dynamoDbFacade.get().tables().findTable(new Scope(accountId, region), tableName).orElse(null);
    }

    private Map<String, List<String>> redshiftConditionContext(String action, ContainerRequestContext ctx) {
        List<String> keys = RequestConditionKeys.requestKeys(action);
        if (keys.isEmpty()) {
            return null;
        }
        Map<String, String> form = formParameters(ctx);
        Map<String, List<String>> conditions = new LinkedHashMap<>();
        for (String key : keys) {
            for (String member : RequestConditionKeys.members(action, key)) {
                putIfPresent(conditions, key, form.get(member));
            }
        }
        return conditions.isEmpty() ? null : conditions;
    }

    private Map<String, List<String>> ec2CreateTagsConditionContext(ContainerRequestContext ctx) {
        Map<String, String> form = formParameters(ctx);
        Map<String, List<String>> conditions = new LinkedHashMap<>();
        addRequestTags(conditions, form, "Tag.");
        addResourceTags(conditions, form.get("ResourceId.1"));
        return conditions.isEmpty() ? null : conditions;
    }

    private Map<String, List<String>> ec2ResourceTagConditionContext(ContainerRequestContext ctx,
                                                                     String idParameter) {
        Map<String, List<String>> conditions = new LinkedHashMap<>();
        addResourceTags(conditions, formParameters(ctx).get(idParameter));
        return conditions.isEmpty() ? null : conditions;
    }

    private void addResourceTags(Map<String, List<String>> conditions, String resourceId) {
        if (resourceId == null || resourceId.isBlank() || ec2Service == null || !ec2Service.isResolvable()) {
            return;
        }
        String region = requestContext.getRegion() == null ? config.defaultRegion() : requestContext.getRegion();
        for (Tag tag : ec2Service.get().resourceTags(region, resourceId)) {
            conditions.put(RESOURCE_TAG_PREFIX + tag.getKey(),
                    List.of(tag.getValue() == null ? "" : tag.getValue()));
        }
    }

    private static void addRequestTags(Map<String, List<String>> conditions, Map<String, String> form,
                                       String prefix) {
        for (int i = 1; form.containsKey(prefix + i + ".Key"); i++) {
            String value = form.get(prefix + i + ".Value");
            String key = form.get(prefix + i + ".Key");
            List<String> keys = conditions.computeIfAbsent("aws:TagKeys", ignored -> new ArrayList<>());
            if (!keys.contains(key)) {
                keys.add(key);
            }
            conditions.put(REQUEST_TAG_PREFIX + key,
                    List.of(value == null ? "" : value));
        }
    }
}
