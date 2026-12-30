package io.floci.aws.core.common;

import io.floci.aws.services.autoscaling.AutoScalingLaunchAccess;
import io.floci.aws.services.autoscaling.AutoScalingQueryHandler;
import io.floci.aws.services.cloudformation.CloudFormationQueryHandler;
import io.floci.aws.services.cloudformation.InstanceIdentityController;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsQueryHandler;
import io.floci.aws.services.cognito.CognitoJsonHandler;
import io.floci.aws.services.docdb.DocDbQueryHandler;
import io.floci.aws.services.docdb.DocDbService;
import io.floci.aws.services.ec2.Ec2QueryHandler;
import io.floci.aws.services.elasticache.ElastiCacheQueryHandler;
import io.floci.aws.services.elasticbeanstalk.ElasticBeanstalkQueryHandler;
import io.floci.aws.services.elb.ElbClassicQueryHandler;
import io.floci.aws.services.elbv2.ElbV2QueryHandler;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamQueryHandler;
import io.floci.aws.services.iam.StsCloudTrailEvents;
import io.floci.aws.services.iam.StsQueryHandler;
import io.floci.aws.services.neptune.NeptuneQueryHandler;
import io.floci.aws.services.neptune.NeptuneService;
import io.floci.aws.services.rds.RdsFamilyIdentifiers;
import io.floci.aws.services.rds.RdsQueryHandler;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.redshift.RedshiftQueryHandler;
import io.floci.aws.services.ses.SesQueryHandler;
import io.floci.aws.services.sns.SnsQueryHandler;
import io.floci.aws.services.sqs.SqsQueryHandler;
import io.smallrye.common.annotation.RunOnVirtualThread;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.jboss.logging.Logger;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Generic dispatcher for all AWS services that use the Query Protocol (form-encoded POST, XML response).
 * Routes requests to the appropriate service handler based on the service name extracted from the
 * Authorization header's credential scope. When there is no such header, or its scope names no
 * service that speaks the Query protocol, the action name and the {@code Version} the request
 * declares decide instead, as {@link #inferServiceFromAction} describes.
 * <p>
 * Requests run on virtual threads, so an SQS ReceiveMessage long poll, which waits up to 20 seconds,
 * does not hold one of the shared request workers while it waits.
 *
 * @see AwsJsonController
 */
@Path("/")
public class AwsQueryController {

    static final String QUERY_GET_PATH = "/_query";

    private static final Logger LOG = Logger.getLogger(AwsQueryController.class);
    /** In-flight creates share one identifier space, including before a backend has finished starting. */
    private static final Set<String> FAMILY_CREATES = ConcurrentHashMap.newKeySet();

    private final CloudFormationQueryHandler cloudFormationQueryHandler;
    private final ElastiCacheQueryHandler elastiCacheQueryHandler;
    private final RdsQueryHandler rdsQueryHandler;
    private final NeptuneQueryHandler neptuneQueryHandler;
    private final NeptuneService neptuneService;
    private final DocDbQueryHandler docDbQueryHandler;
    private final DocDbService docDbService;
    private final RdsService rdsService;
    private final RdsFamilyIdentifiers familyIdentifiers;
    /** ARNs already reported as held by both services, so the warning is logged once each. */
    private final Set<String> reportedArnCollisions = ConcurrentHashMap.newKeySet();
    private final SqsQueryHandler sqsQueryHandler;
    private final SnsQueryHandler snsQueryHandler;
    private final SesQueryHandler sesQueryHandler;
    private final IamQueryHandler iamQueryHandler;
    private final StsQueryHandler stsQueryHandler;
    private final StsCloudTrailEvents stsCloudTrailEvents;
    private final CloudWatchMetricsQueryHandler cloudWatchMetricsQueryHandler;
    private final CognitoJsonHandler cognitoJsonHandler;
    private final Ec2QueryHandler ec2QueryHandler;
    private final ElbV2QueryHandler elbV2QueryHandler;
    private final ElbClassicQueryHandler elbClassicQueryHandler;
    private final AutoScalingQueryHandler autoScalingQueryHandler;
    private final AutoScalingLaunchAccess autoScalingLaunchAccess;
    private final ElasticBeanstalkQueryHandler elasticBeanstalkQueryHandler;
    private final RedshiftQueryHandler redshiftQueryHandler;
    private final AwsQueryServiceResolver serviceResolver;
    private final RegionResolver regionResolver;
    private final Instance<StoredResourceArns> storedResourceArns;

    @Inject
    public AwsQueryController(CloudFormationQueryHandler cloudFormationQueryHandler,
                              ElastiCacheQueryHandler elastiCacheQueryHandler,
                              RdsQueryHandler rdsQueryHandler,
                              NeptuneQueryHandler neptuneQueryHandler,
                              NeptuneService neptuneService,
                              DocDbQueryHandler docDbQueryHandler,
                              DocDbService docDbService,
                              RdsService rdsService,
                              RdsFamilyIdentifiers familyIdentifiers,
                              SqsQueryHandler sqsQueryHandler, SnsQueryHandler snsQueryHandler,
                              SesQueryHandler sesQueryHandler,
                              IamQueryHandler iamQueryHandler, StsQueryHandler stsQueryHandler,
                              StsCloudTrailEvents stsCloudTrailEvents,
                              CloudWatchMetricsQueryHandler cloudWatchMetricsQueryHandler,
                              CognitoJsonHandler cognitoJsonHandler,
                              Ec2QueryHandler ec2QueryHandler,
                              ElbV2QueryHandler elbV2QueryHandler,
                              ElbClassicQueryHandler elbClassicQueryHandler,
                              AutoScalingQueryHandler autoScalingQueryHandler,
                              AutoScalingLaunchAccess autoScalingLaunchAccess,
                              ElasticBeanstalkQueryHandler elasticBeanstalkQueryHandler,
                              RedshiftQueryHandler redshiftQueryHandler,
                              AwsQueryServiceResolver serviceResolver,
                              RegionResolver regionResolver,
                              Instance<StoredResourceArns> storedResourceArns) {
        this.cloudFormationQueryHandler = cloudFormationQueryHandler;
        this.elastiCacheQueryHandler = elastiCacheQueryHandler;
        this.rdsQueryHandler = rdsQueryHandler;
        this.neptuneQueryHandler = neptuneQueryHandler;
        this.neptuneService = neptuneService;
        this.docDbQueryHandler = docDbQueryHandler;
        this.docDbService = docDbService;
        this.rdsService = rdsService;
        this.familyIdentifiers = familyIdentifiers;
        this.sqsQueryHandler = sqsQueryHandler;
        this.snsQueryHandler = snsQueryHandler;
        this.sesQueryHandler = sesQueryHandler;
        this.iamQueryHandler = iamQueryHandler;
        this.stsQueryHandler = stsQueryHandler;
        this.stsCloudTrailEvents = stsCloudTrailEvents;
        this.cloudWatchMetricsQueryHandler = cloudWatchMetricsQueryHandler;
        this.cognitoJsonHandler = cognitoJsonHandler;
        this.ec2QueryHandler = ec2QueryHandler;
        this.elbV2QueryHandler = elbV2QueryHandler;
        this.elbClassicQueryHandler = elbClassicQueryHandler;
        this.autoScalingQueryHandler = autoScalingQueryHandler;
        this.autoScalingLaunchAccess = autoScalingLaunchAccess;
        this.elasticBeanstalkQueryHandler = elasticBeanstalkQueryHandler;
        this.redshiftQueryHandler = redshiftQueryHandler;
        this.serviceResolver = serviceResolver;
        this.regionResolver = regionResolver;
        this.storedResourceArns = storedResourceArns;
    }

    @POST
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    @Produces(MediaType.APPLICATION_XML)
    @RunOnVirtualThread
    public Response dispatch(
            @HeaderParam("Authorization") String authorization,
            @Context UriInfo uriInfo,
            @Context ContainerRequestContext request,
            byte[] form) {
        // Reading the query parameters builds a map, so only a request without the header does it.
        String auth = authorization != null
                ? authorization : IamEnforcementFilter.requestAuthorization(null, uriInfo.getQueryParameters());
        // Read as the authorization of the request read it, never by the server library's own form reader.
        return dispatch(auth, QueryForm.parameters(form, request));
    }

    Response dispatch(String authorization, MultivaluedMap<String, String> formParams) {
        if (InstanceIdentityController.isIdentity(authorization)) {
            // Only that controller takes it. Here the request would be served as one without a caller.
            AwsException refusal = InstanceIdentityController.notSigned();
            return xmlErrorResponse(refusal.getErrorCode(), refusal.getMessage(), refusal.getHttpStatus());
        }
        String action = AwsQueryServiceResolver.action(formParams);
        if (action == null) {
            return xmlErrorResponse("MissingAction",
                    "The request must contain the parameter Action", 400);
        }

        String service = serviceResolver.resolve(authorization, action, formParams.getFirst("Version"));
        LOG.debugv("Query protocol service={0} action={1}", service, action);

        String region = regionResolver.resolveRegionFromAuth(authorization);

        Response response;
        try {
            response = dispatchToHandler(service, action, formParams, authorization, region);
        } catch (AwsException e) {
            // Handlers that don't render their own error XML would otherwise reach
            // AwsExceptionMapper, which emits JSON — the same JSON-on-the-XML-wire defect.
            // The declared code and status must survive; only the encoding changes.
            response = xmlErrorResponse(e.getErrorCode(), e.getMessage(), e.getHttpStatus(),
                    e.getHttpStatus() >= 500 ? "Receiver" : "Sender");
        } catch (Exception e) {
            // A handler bug (e.g. an NPE) must never leak Quarkus's JSON error page onto
            // the Query/XML wire — SDK parsers fail before they can surface anything useful.
            LOG.errorv(e, "Unhandled error dispatching Query action {0} for service {1}", action, service);
            response = xmlErrorResponse("InternalFailure",
                    "Unexpected error: " + AwsErrorMessages.describe(e), 500, "Receiver");
        }
        if (response.getMediaType() == null) {
            // Else the caller's Accept header would name the type of an XML answer.
            response = Response.fromResponse(response).type(MediaType.APPLICATION_XML).build();
        }
        if ("sts".equals(service)) {
            // Recorded here rather than in the handler: STS answers some refusals by throwing,
            // and the record names the answer the caller got.
            stsCloudTrailEvents.record(action, formParams, authorization, response);
        }
        return response;
    }

    /**
     * The request with each name its service stores in lower case given as it is stored, so that every handler finds
     * the resource whatever letters the request names it in ({@link RequestResources#storedNames}).
     */
    private MultivaluedMap<String, String> withStoredNames(String service, MultivaluedMap<String, String> formParams,
                                                           String region) {
        String namespace = switch (service) {
            case "rds", "docdb", "neptune" -> "rds";
            case "elasticache" -> service;
            default -> null;
        };
        if (namespace == null) {
            return formParams;
        }
        Map<String, String> form = new HashMap<>();
        formParams.keySet().forEach(parameter -> form.put(parameter, formParams.getFirst(parameter)));
        StoredResourceArns stored = storedResourceArns.stream()
                .filter(candidate -> namespace.equals(candidate.namespace())).findFirst().orElse(null);
        // Copies the lists too, so that the request keeps the letters it came in.
        MultivaluedMap<String, String> named = new MultivaluedHashMap<>(formParams);
        RequestResources.storedNames(namespace, form, regionResolver.partitionForRegion(region), region,
                regionResolver.getAccountId(), stored).forEach(named::putSingle);
        return named;
    }

    private Response dispatchToHandler(String service, String action,
                                       MultivaluedMap<String, String> request,
                                       String authorization, String region) {
        MultivaluedMap<String, String> formParams = withStoredNames(service, request, region);
        if (Set.of("rds", "docdb", "neptune").contains(service)) {
            String member = switch (action) {
                case "CreateDBClusterSnapshot" -> "DBClusterSnapshotIdentifier";
                case "CopyDBClusterSnapshot" -> "TargetDBClusterSnapshotIdentifier";
                case "DeleteDBCluster" -> "FinalDBSnapshotIdentifier";
                case "CreateDBCluster", "RestoreDBClusterFromSnapshot", "RestoreDBClusterToPointInTime" ->
                        "DBClusterIdentifier";
                case "ModifyDBCluster" -> "NewDBClusterIdentifier";
                case "CreateDBInstance", "CreateDBInstanceReadReplica", "RestoreDBInstanceFromDBSnapshot" ->
                        "DBInstanceIdentifier";
                case "RestoreDBInstanceToPointInTime" -> "TargetDBInstanceIdentifier";
                case "ModifyDBInstance" -> "NewDBInstanceIdentifier";
                default -> null;
            };
            String identifier = member == null ? null : formParams.getFirst(member);
            if (identifier != null && !identifier.isBlank()) {
                String existsCode = member.contains("Snapshot") ? "DBClusterSnapshotAlreadyExistsFault"
                        : member.contains("Cluster") ? "DBClusterAlreadyExistsFault" : "DBInstanceAlreadyExists";
                String identity = regionResolver.getAccountId() + "/" + region + "/"
                        + existsCode + "/" + identifier.toLowerCase(Locale.ROOT);
                if (!FAMILY_CREATES.add(identity)) {
                    return xmlErrorResponse(existsCode, "The identifier is already being created.", 400);
                }
                try {
                    return dispatchOwnedIdentifier(service, action, formParams, request, authorization, region);
                } finally {
                    FAMILY_CREATES.remove(identity);
                }
            }
        }
        return dispatchOwnedIdentifier(service, action, formParams, request, authorization, region);
    }

    private Response dispatchOwnedIdentifier(String service, String action,
                                             MultivaluedMap<String, String> formParams,
                                             MultivaluedMap<String, String> request,
                                             String authorization, String region) {
        if (Set.of("rds", "docdb", "neptune").contains(service)) {
            Response ambiguity = ambiguousSnapshotFamily(action, formParams, region);
            if (ambiguity != null) {
                return ambiguity;
            }
        }
        String version = formParams.getFirst("Version");
        if ("monitoring".equals(service) && version != null
                && !("2009-05-15".equals(version)
                    ? Set.of("ListMetrics", "GetMetricStatistics").contains(action)
                    : QUERY_SERVICES.stream().anyMatch(candidate -> candidate.name().equals(service)
                        && candidate.apiVersions().contains(version) && candidate.actions().contains(action)))) {
            return xmlErrorResponse("InvalidAction", "Could not find operation " + action + " for version "
                    + version, 404);
        }
        return switch (service) {
            case "sqs" -> sqsQueryHandler.handle(action, formParams, region, authorization);
            case "sns" -> snsQueryHandler.handle(action, formParams, region, authorization);
            case "iam" -> iamQueryHandler.handle(action, formParams, authorization);
            case "sts" -> stsQueryHandler.handle(action, formParams);
            case "elasticache" -> elastiCacheQueryHandler.handle(action, formParams, request, region,
                    Caller.signer(authorization));
            case "rds" -> {
                // Neptune signs requests with "rds" credential scope (same wire protocol).
                // Route to Neptune when Engine=neptune (create ops), when the cluster/instance
                // already exists in Neptune storage (describe/modify/delete ops), or when a
                // tagging ResourceName is a Neptune ARN.
                String engine = formParams.getFirst("Engine");
                String clusterId = formParams.getFirst("DBClusterIdentifier");
                String instanceId = formParams.getFirst("DBInstanceIdentifier");

                requireFreeIdentifier(action, formParams, region);

                if ("neptune".equalsIgnoreCase(engine)
                        || neptuneService.hasCluster(clusterId)
                        || neptuneService.hasInstance(instanceId)
                        || ("CreateDBClusterSnapshot".equals(action)
                                && neptuneService.findSnapshotSource(clusterId).isPresent())
                        || (!"CreateDBClusterSnapshot".equals(action)
                                && neptuneService.hasClusterSnapshot(formParams.getFirst("DBClusterSnapshotIdentifier")))
                        || neptuneService.hasClusterSnapshot(formParams.getFirst("SnapshotIdentifier"))
                        || neptuneService.hasResourceWithArn(formParams.getFirst("ResourceName"))) {
                    yield neptuneQueryHandler.handle(action, formParams, authorization);
                }

                if ("docdb".equalsIgnoreCase(engine)
                       || docDbService.hasCluster(clusterId, region)
                       || docDbService.hasInstance(instanceId, region)
                       || docDbService.hasCluster(formParams.getFirst("SourceDBClusterIdentifier"), region)
                       // A create names the snapshot it makes, not one that exists: it follows its cluster.
                       || (!"CreateDBClusterSnapshot".equals(action)
                               && docDbService.hasClusterSnapshot(formParams.getFirst("DBClusterSnapshotIdentifier"), region))
                       || docDbService.hasClusterSnapshot(formParams.getFirst("SnapshotIdentifier"), region)
                       || namesDocDbResource(formParams.getFirst("ResourceName"), region)) {
                        yield docDbQueryHandler.handle(action, formParams, authorization);
                }
                yield rdsQueryHandler.handle(action, formParams, region, authorization);
            }
            case "neptune" -> {
                requireFreeIdentifier(action, formParams, region);
                yield isFamilyListing(action, formParams)
                        ? rdsQueryHandler.handle(action, formParams, region, authorization)
                        : neptuneQueryHandler.handle(action, formParams, authorization);
            }
            case "docdb" -> {
                // The same check as on the rds scope: DocumentDB is reachable under either, and a
                // create that skipped it here would put a second record under an ARN RDS owns.
                requireFreeIdentifier(action, formParams, region);
                // The list form answers for the whole RDS family on either endpoint; the RDS
                // handler assembles it from both stores.
                if (isFamilyListing(action, formParams)) {
                    yield rdsQueryHandler.handle(action, formParams, region, authorization);
                }
                yield docDbQueryHandler.handle(action, formParams, authorization);
            }
            case "email" -> sesQueryHandler.handle(action, formParams, region);
            case "monitoring" -> cloudWatchMetricsQueryHandler.handle(action, formParams, region);
            case "cloudformation" -> cloudFormationQueryHandler.handle(action, formParams, region);
            case "cognito-idp" -> handleCognitoQuery(action, formParams, region);
            case "ec2" -> ec2QueryHandler.handle(action, formParams, region, authorization);
            case "elasticloadbalancing" -> isElbClassicRequest(action, formParams)
                    ? elbClassicQueryHandler.handle(action, formParams, region)
                    : elbV2QueryHandler.handle(action, formParams, region);
            case "autoscaling" -> {
                autoScalingLaunchAccess.require(Caller.signer(authorization), action, formParams, region);
                yield autoScalingQueryHandler.handle(action, formParams, region);
            }
            case "elasticbeanstalk" -> elasticBeanstalkQueryHandler.handle(action, formParams, region);
            case "redshift" -> redshiftQueryHandler.handle(action, formParams, authorization);
            default -> xmlErrorResponse("UnknownService",
                    "Unknown or unsupported service: " + service, 400);
        };
    }

    /** The API version a Classic (v1) Elastic Load Balancing request declares. */
    private static final String ELB_CLASSIC_API_VERSION = "2012-06-01";

    /** The API version an ELBv2 (ALB/NLB) request declares. */
    private static final String ELB_V2_API_VERSION = "2015-12-01";

    /** The version of the Elastic Load Balancing API a request runs in, which IAM reads its members by too. */
    static String elbApiVersion(String action, MultivaluedMap<String, String> formParams) {
        return isElbClassicRequest(action, formParams) ? ELB_CLASSIC_API_VERSION : ELB_V2_API_VERSION;
    }

    /**
     * Whether an {@code elasticloadbalancing} request is for the Classic (2012-06-01) API.
     *
     * <p>Classic ELB and ELBv2 share an endpoint host <em>and</em> a credential scope, so the
     * service name cannot separate them — the same in-case split the {@code rds} scope already
     * needs for Neptune and DocumentDB. What separates them is the API version, which every
     * Query-protocol request carries as the {@code Version} form parameter and which both service
     * models declare. That is the discriminator used here, in preference to guessing from the
     * shape of the parameters: a client that says {@code Version=2012-06-01} has told us which API
     * it is speaking, and answering it from the other one is the defect this routing exists to fix.
     *
     * <p>The parameter shape is only a fallback, for a hand-rolled client that omitted
     * {@code Version}. Then an action unique to one API decides, and for the action names both
     * APIs define, the presence of a Classic-only parameter does: {@code LoadBalancerName} or
     * {@code LoadBalancerNames} identify a load balancer by name, which is Classic's addressing
     * model, whereas ELBv2 uses {@code LoadBalancerArn}, {@code Name} or {@code ResourceArns}.
     * With neither present the request stays with ELBv2, which is the pre-existing behaviour.
     */
    private static boolean isElbClassicRequest(String action, MultivaluedMap<String, String> formParams) {
        String version = formParams.getFirst("Version");
        if (ELB_CLASSIC_API_VERSION.equals(version)) {
            return true;
        }
        if (ELB_V2_API_VERSION.equals(version)) {
            return false;
        }
        if (ElbClassicQueryHandler.CLASSIC_ONLY_ACTIONS.contains(action)) {
            return true;
        }
        if (!ElbClassicQueryHandler.SHARED_ACTIONS.contains(action)) {
            return false;
        }
        return formParams.getFirst("LoadBalancerName") != null
                || !AwsQueryLists.members(formParams, "LoadBalancerNames", null).isEmpty();
    }

    /**
     * Refuses a create naming an identifier one of the three services already holds here.
     *
     * <p>One identifier space covers the whole RDS family: a live account refuses to create an
     * Aurora cluster named like an existing DocumentDB one. Answering that way is what stops two
     * services holding one identifier in one region, which no ARN could then tell apart — so the
     * check has to run on every route that reaches them, not only the {@code rds} scope.
     *
     * <p>Only the identifier being created is checked: {@code CreateDBInstance} names its parent
     * cluster too, and that cluster existing in RDS is the normal case rather than a clash. A modify that
     * renames is checked the same way for the name it gives.
     */
    private void requireFreeIdentifier(String action, MultivaluedMap<String, String> formParams, String region) {
        switch (action) {
            case "CreateDBCluster", "RestoreDBClusterFromSnapshot", "RestoreDBClusterToPointInTime" ->
                    familyIdentifiers.requireFreeCluster(formParams.getFirst("DBClusterIdentifier"), region);
            case "CreateDBInstance", "CreateDBInstanceReadReplica", "RestoreDBInstanceFromDBSnapshot" ->
                    familyIdentifiers.requireFreeInstance(formParams.getFirst("DBInstanceIdentifier"), region);
            case "RestoreDBInstanceToPointInTime" ->
                    familyIdentifiers.requireFreeInstance(formParams.getFirst("TargetDBInstanceIdentifier"), region);
            case "ModifyDBCluster" ->
                    familyIdentifiers.requireClusterRename(formParams.getFirst("DBClusterIdentifier"),
                            formParams.getFirst("NewDBClusterIdentifier"), region);
            case "ModifyDBInstance" ->
                    familyIdentifiers.requireInstanceRename(formParams.getFirst("DBInstanceIdentifier"),
                            formParams.getFirst("NewDBInstanceIdentifier"), region);
            case "CreateDBClusterSnapshot" -> requireFreeClusterSnapshot(
                    formParams.getFirst("DBClusterSnapshotIdentifier"), region, true, true, true);
            case "CopyDBClusterSnapshot" -> requireFreeClusterSnapshot(
                    formParams.getFirst("TargetDBClusterSnapshotIdentifier"), region, true, true, true);
            case "DeleteDBCluster" -> {
                // The service that has the cluster decides about its own snapshots: a delete sent again after a
                // failure keeps the final snapshot it took.
                String clusterId = formParams.getFirst("DBClusterIdentifier");
                boolean ofNeptune = neptuneService.hasCluster(clusterId);
                boolean ofDocDb = !ofNeptune && docDbService.hasCluster(clusterId, region);
                boolean ofRds = !ofNeptune && !ofDocDb && rdsService.hasClusterOrInstance(clusterId, null, region);
                if (ofNeptune || ofDocDb || ofRds) {
                    requireFreeClusterSnapshot(formParams.getFirst("FinalDBSnapshotIdentifier"), region, !ofRds,
                            !ofDocDb, !ofNeptune);
                }
            }
            default -> {
            }
        }
    }

    /** Refuses a new DB cluster snapshot whose name one of the services to be asked has given already. */
    private void requireFreeClusterSnapshot(String snapshotId, String region, boolean inRds, boolean inDocDb,
                                            boolean inNeptune) {
        if (inRds && rdsService.hasClusterSnapshot(snapshotId, region)
                || inDocDb && docDbService.hasClusterSnapshot(snapshotId, region)
                || inNeptune && neptuneService.hasClusterSnapshot(snapshotId)) {
            throw new AwsException("DBClusterSnapshotAlreadyExistsFault",
                    "DB cluster snapshot " + snapshotId + " already exists.", 400);
        }
    }

    /** A shared RDS ARN cannot select a family when legacy stores contain the same snapshot. */
    private Response ambiguousSnapshotFamily(String action, MultivaluedMap<String, String> params, String region) {
        String identifier = switch (action) {
            case "DeleteDBClusterSnapshot", "DescribeDBClusterSnapshots" ->
                    params.getFirst("DBClusterSnapshotIdentifier");
            case "RestoreDBClusterFromSnapshot" -> params.getFirst("SnapshotIdentifier");
            case "ListTagsForResource", "AddTagsToResource", "RemoveTagsFromResource" ->
                    params.getFirst("ResourceName");
            default -> null;
        };
        if (identifier != null && !identifier.isBlank()) {
            int owners = (rdsService.hasClusterSnapshot(identifier, region) ? 1 : 0)
                    + (docDbService.hasClusterSnapshot(identifier, region) ? 1 : 0)
                    + (neptuneService.hasClusterSnapshot(identifier) ? 1 : 0);
            if (owners > 1) {
                return xmlErrorResponse("InvalidParameterCombination",
                        "The snapshot identifier is ambiguous across RDS-family stores.", 400);
            }
        }
        if ("CreateDBClusterSnapshot".equals(action)) {
            String source = params.getFirst("DBClusterIdentifier");
            if (source != null && !source.isBlank()) {
                boolean ofRds = rdsService.hasClusterOrInstance(source, null, region)
                        || rdsService.hasClusterOrInstance(source.toLowerCase(Locale.ROOT), null, region);
                int owners = (ofRds ? 1 : 0) + (docDbService.hasCluster(source, region) ? 1 : 0)
                        + (neptuneService.findSnapshotSource(source).isPresent() ? 1 : 0);
                if (owners > 1) {
                    return xmlErrorResponse("InvalidParameterCombination",
                            "The source cluster identifier is ambiguous across RDS-family stores.", 400);
                }
            }
        }
        return null;
    }

    /**
     * Whether a tagging {@code ResourceName} names a DocumentDB cluster or instance.
     *
     * <p>The tag actions carry no engine or identifier to route on — only the ARN of the resource
     * they address — so without reading it they reach the RDS handler, which does not hold
     * DocumentDB's records. The whole ARN is matched, not its trailing name: RDS and DocumentDB
     * share one ARN space, so a name both services use would otherwise be answered from the wrong
     * store, and an RDS parameter group or option group could be resolved as a cluster. Anything
     * DocumentDB does not hold under that exact ARN stays with RDS.
     *
     * <p>State persisted before creates were made to share one identifier space can still hold the
     * same identifier in both stores. DocumentDB answers it, which is what the identifier checks
     * above already do for every other action on that record — describe, modify and delete
     * included — so one identifier keeps one answer. The collision is logged once, because the
     * RDS record behind it is unreachable on this scope and only deleting one of the two fixes it.
     */
    private static boolean isFamilyListing(String action, MultivaluedMap<String, String> formParams) {
        return switch (action) {
            case "DescribeDBClusters" -> isBlank(formParams.getFirst("DBClusterIdentifier"));
            case "DescribeDBInstances" -> isBlank(formParams.getFirst("DBInstanceIdentifier"));
            case "DescribeDBClusterSnapshots" -> isBlank(formParams.getFirst("DBClusterSnapshotIdentifier"))
                    && isBlank(formParams.getFirst("DBClusterIdentifier"));
            default -> false;
        };
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private boolean namesDocDbResource(String resourceName, String region) {
        if (!docDbService.hasResourceWithArn(resourceName)) {
            return AwsArnUtils.isArn(resourceName) && docDbService.hasClusterSnapshot(resourceName, region);
        }
        String identifier = resourceName.substring(resourceName.lastIndexOf(':') + 1);
        if (rdsService.hasClusterOrInstance(identifier, identifier, region)
                && reportedArnCollisions.add(resourceName)) {
            LOG.warnv("RDS and DocumentDB both hold {0}; DocumentDB answers for it, as it does for "
                    + "every other action on that identifier. Delete one of the two records.",
                    resourceName);
        }
        return true;
    }

    private Response handleCognitoQuery(String action, MultivaluedMap<String, String> formParams, String region) {
        // Cognito is primarily JSON 1.1, but we provide a bridge for Query protocol if hit.
        // Convert MultivaluedMap to JsonNode if needed, but for now just return UnsupportedOperation 
        // with Cognito namespace.
        return xmlErrorResponse("UnsupportedOperation",
                "Operation " + action + " is not supported by Cognito via Query protocol.", 400);
    }

    private static final String CLOUDWATCH_API_VERSION = "2010-08-01";

    private static final Set<String> COGNITO_ACTIONS = Set.of(
            "AdminCreateUser", "AdminGetUser", "AdminDeleteUser", "AdminSetUserPassword",
            "AdminUpdateUserAttributes", "AdminUserGlobalSignOut", "ListUsers",
            "InitiateAuth", "AdminInitiateAuth", "RespondToAuthChallenge", "AdminRespondToAuthChallenge",
            "SignUp", "ConfirmSignUp", "ChangePassword", "ForgotPassword",
            "ConfirmForgotPassword", "GetUser", "UpdateUserAttributes",
            "CreateUserPool", "DescribeUserPool", "ListUserPools", "UpdateUserPool", "DeleteUserPool",
            "TagResource", "UntagResource", "ListTagsForResource",
            "CreateUserPoolClient", "DescribeUserPoolClient", "ListUserPoolClients", "DeleteUserPoolClient",
            "CreateGroup", "GetGroup", "ListGroups", "DeleteGroup",
            "AdminAddUserToGroup", "AdminRemoveUserFromGroup", "AdminListGroupsForUser"
    );

    @GET
    @Path(QUERY_GET_PATH)
    // JSON as well: cfn-init accepts nothing else, and an action without a JSON answer gives its XML.
    @Produces({MediaType.APPLICATION_XML, MediaType.TEXT_HTML, MediaType.APPLICATION_JSON})
    @RunOnVirtualThread
    public Response dispatchQueryGet(@HeaderParam("Authorization") String authorization,
                                               @Context UriInfo uriInfo,
                                               @Context ContainerRequestContext request) {
        // Only the pre-matching Query claim may select this internal route.
        if (!(request.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY) instanceof ProtocolClaim claim)
                || claim.protocol() != WireProtocol.AWS_QUERY) {
            return Response.status(404).build();
        }
        MultivaluedMap<String, String> queryParams = uriInfo.getQueryParameters();
        String action = AwsQueryServiceResolver.action(queryParams);
        String auth = IamEnforcementFilter.requestAuthorization(authorization, queryParams);
        String service = serviceResolver.resolve(auth, action, queryParams.getFirst("Version"));
        if (!"monitoring".equals(service)) {
            return dispatch(auth, queryParams);
        }
        if (action == null) {
            return Response.status(404).type(MediaType.APPLICATION_XML)
                    .entity("<UnknownOperationException/>").build();
        }
        String version = queryParams.getFirst("Version");
        version = version == null ? "2009-05-15" : version;
        Set<String> actions = switch (version) {
            case "2009-05-15" -> Set.of("ListMetrics", "GetMetricStatistics");
            case CLOUDWATCH_API_VERSION -> QueryServiceModels.of("monitoring").operations();
            case "2013-01-16" -> QueryServiceModels.legacyCloudWatchOperations();
            default -> Set.of();
        };
        if (!actions.contains(action)) {
            return xmlErrorResponse("InvalidAction", "Could not find operation " + action + " for version "
                    + version, 404);
        }
        return dispatch(IamEnforcementFilter.requestAuthorization(authorization, queryParams), queryParams);
    }

    /**
     * A Query service, the API versions its clients declare, the action names its clients' latest versions define and
     * Floci serves, and those each older version has ({@link QueryServiceModels.ServiceModel#olderVersions}).
     */
    private record QueryService(String name, Set<String> apiVersions, Set<String> actions,
                                Map<String, Set<String>> olderVersions) {

        /** Whether some version of the service has the action. */
        boolean serves(String action) {
            return actions.contains(action) || olderVersions.values().stream().anyMatch(older -> older.contains(action));
        }

        /**
         * Whether a request declaring {@code version} is this service's, calling {@code action}: an older version's
         * request names one that version has (RDS's 2014-09-01 has no {@code DescribeAccountAttributes}, EC2's has),
         * a current version's one its latest versions have.
         */
        boolean declares(String version, String action) {
            Set<String> older = olderVersions.get(version);
            return older != null ? older.contains(action) : apiVersions.contains(version) && actions.contains(action);
        }

        /**
         * A service as its botocore models define it (see {@link QueryServiceModels}), plus any
         * action Floci serves that no model defines.
         */
        static QueryService modeled(String name, String... floci) {
            QueryServiceModels.ServiceModel model = QueryServiceModels.of(name);
            return new QueryService(name, model.apiVersions(),
                    Stream.concat(model.operations().stream(), Stream.of(floci))
                            .collect(Collectors.toUnmodifiableSet()), model.olderVersions());
        }
    }

    /**
     * Every Query service, in the order they are tried when the action name alone has to decide:
     * where two services define the same name, the earlier one takes it, unless
     * {@link #UNVERSIONED_OWNERS} names another.
     *
     * <p>Each service's versions and actions are those of its botocore models, so a name a service
     * defines reaches it whether Floci implements it or not. SES and Elastic Beanstalk publish the
     * same version and share no action name, so the action settles which of the two a request is
     * for. Both Elastic Load Balancing APIs lead to one service here and {@link #isElbClassicRequest}
     * splits them on the same field, and DocumentDB and Neptune publish RDS's version and are split
     * from it in the {@code rds} case. {@code ValidateIamAuthToken} is Floci's own ElastiCache
     * action. Cognito's model is JSON only, so it has no Query model and no Query client declares a
     * version for it; its names are listed by hand. SQS is tried last, so by name alone it takes only
     * what no other service defines, and its {@code Version} wins back the two names SNS also
     * defines.
     */
    private static final List<QueryService> QUERY_SERVICES = List.of(
            QueryService.modeled("sts"),
            QueryService.modeled("iam"),
            QueryService.modeled("sns"),
            QueryService.modeled("elasticache", "ValidateIamAuthToken"),
            QueryService.modeled("rds"),
            QueryService.modeled("monitoring"),
            new QueryService("monitoring", Set.of("2013-01-16"),
                    QueryServiceModels.legacyCloudWatchOperations(), Map.of()),
            QueryService.modeled("cloudformation"),
            QueryService.modeled("email"),
            new QueryService("cognito-idp", Set.of(), COGNITO_ACTIONS, Map.of()),
            QueryService.modeled("ec2"),
            QueryService.modeled("elasticloadbalancing", "DescribeProvisionedCapacity", "ModifyProvisionedCapacity"),
            QueryService.modeled("autoscaling"),
            QueryService.modeled("elasticbeanstalk"),
            QueryService.modeled("redshift"),
            QueryService.modeled("sqs"));

    /**
     * Where a name several services define goes when the request's {@code Version} does not decide:
     * the service that serves it here, where the order would pick an earlier one that does not.
     * {@code AwsQueryActionRoutingParityTest} fails when a name some service serves reaches one that
     * does not.
     */
    static final Map<String, String> UNVERSIONED_OWNERS = Map.ofEntries(
            Map.entry("AddTagsToResource", "rds"),
            Map.entry("RemoveTagsFromResource", "rds"),
            Map.entry("DescribeEngineDefaultParameters", "rds"),
            Map.entry("DescribeEvents", "rds"),
            Map.entry("DescribeEventCategories", "redshift"),
            Map.entry("DescribeAccountAttributes", "ec2"),
            Map.entry("DescribeSnapshots", "ec2"),
            // ElastiCache defines it too, but Floci's ElastiCache does not serve it.
            Map.entry("CopySnapshot", "ec2"),
            Map.entry("CreateSnapshot", "ec2"),
            Map.entry("DeleteSnapshot", "ec2"),
            Map.entry("DescribeAccountLimits", "elasticloadbalancing"),
            Map.entry("CreateIntegration", "redshift"),
            Map.entry("DeleteIntegration", "redshift"),
            Map.entry("DescribeIntegrations", "redshift"),
            Map.entry("ModifyIntegration", "redshift"),
            // Elastic Load Balancing v2 defines it too, but Floci's ELB does not serve it.
            Map.entry("GetResourcePolicy", "redshift"));

    /** Whether some service defines the action, so {@link #inferServiceFromAction} does not fall back to SQS. */
    static boolean definesAction(String action) {
        return QUERY_SERVICES.stream().anyMatch(service -> service.serves(action));
    }

    /**
     * The service a Query request goes to when its credential scope does not name one.
     *
     * <p>The action name alone is ambiguous wherever two services define it, and then the earlier
     * one in {@link #QUERY_SERVICES} wins, or the one {@link #UNVERSIONED_OWNERS} names. The
     * {@code Version} every Query client sends is what
     * tells them apart, as {@link #isElbClassicRequest} already uses it for the two Elastic Load
     * Balancing APIs: {@code CreateUser} under IAM's version is IAM's, and under ElastiCache's it
     * is ElastiCache's.
     *
     * <p>{@code Version} only chooses among the services that define the name. One that names a
     * service without it, or none at all, leaves the name to decide, as it does for a hand-rolled
     * request that omits the field.
     */
    static String inferServiceFromAction(String action, String version) {
        String byName = null;
        for (QueryService service : QUERY_SERVICES) {
            if (!service.serves(action)) {
                continue;
            }
            if (version != null && service.declares(version, action)) {
                return service.name();
            }
            if (byName == null) {
                byName = service.name();
            }
        }
        if (byName != null && UNVERSIONED_OWNERS.containsKey(action)) {
            return UNVERSIONED_OWNERS.get(action);
        }
        // A name no service defines goes to SQS, which is how a raw SQS request without an
        // Authorization header gets there.
        return byName != null ? byName : "sqs";
    }

    private Response xmlErrorResponse(String code, String message, int status) {
        return xmlErrorResponse(code, message, status, "Sender");
    }

    private Response xmlErrorResponse(String code, String message, int status, String type) {
        return ProtocolErrorResponses.queryXml(code, message, status, type);
    }
}
