package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PassedRoleLookups;
import io.floci.aws.core.common.RequestChecks;
import io.floci.aws.core.common.RequestConditionSpelling;
import io.floci.aws.core.common.RequestPathLabels;
import io.floci.aws.core.common.RequestResources;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.common.StoredResourceArnsByNamespace;
import io.floci.aws.core.common.auth.SigV4Canonicalization;
import io.floci.aws.services.apigateway.ApiGatewayResourceType;
import io.floci.aws.services.batch.BatchSchedulingPolicyTarget;
import io.floci.aws.services.cloudwatch.logs.LogGroupTagTarget;
import io.floci.aws.services.ec2.Ec2ResourceType;
import io.floci.aws.services.eks.EksService;
import io.floci.aws.services.iot.IotResourceType;
import io.floci.aws.services.kinesis.KinesisCursors;
import io.floci.aws.services.kinesis.KinesisResourceType;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.lambda.LambdaArnUtils;
import io.floci.aws.services.lambda.LambdaResourceType;
import io.floci.aws.services.s3.S3ControlArnUtils;
import io.floci.aws.services.ssm.SsmResourceType;
import io.floci.aws.services.ssm.SsmService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.MultivaluedMap;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.StringJoiner;

/**
 * Constructs the target resource ARN for a request so the policy evaluator
 * can match it against Resource patterns in policy documents.
 *
 * Returns {@code *} when the resource cannot be determined, which matches
 * permissive wildcard policies.
 */
@ApplicationScoped
public class ResourceArnBuilder {

    /** The only scheme IAM accepts on an OIDC provider URL, and the part its ARN drops. */
    private static final String OIDC_URL_SCHEME = "https://";

    /** The segment that starts an API Gateway v2 management path, and is not part of the resource it names. */
    private static final String API_GATEWAY_V2_SEGMENT = "v2";

    /** The segment a tagging route names before the ARN it tags, which it captures whole, slashes included. */
    private static final String API_GATEWAY_TAGS_SEGMENT = ApiGatewayResourceType.TAGS.segment();

    private final ObjectMapper objectMapper;
    /**
     * Looked up lazily through a provider, to read the ARN a resource the request-resources table names by a name its
     * service follows with a minted id, or by members its minted ARN does not hold, is stored under: this builder is
     * constructed by the enforcement filter, which the services themselves do not depend on, and a direct injection
     * would close that loop.
     */
    private final StoredResourceArnsByNamespace storedResourceArns;
    private final Instance<EksService> eksService;

    private final Instance<KmsService> kmsService;

    private final Instance<RequestPathLabels> requestPathLabels;

    @Inject
    public ResourceArnBuilder(ObjectMapper objectMapper, Instance<EksService> eksService,
                              Instance<KmsService> kmsService, Instance<StoredResourceArns> storedResourceArns,
                              Instance<RequestPathLabels> requestPathLabels) {
        this.objectMapper = objectMapper;
        this.eksService = eksService;
        this.kmsService = kmsService;
        this.storedResourceArns = new StoredResourceArnsByNamespace(storedResourceArns);
        this.requestPathLabels = requestPathLabels;
    }

    public ResourceArnBuilder(ObjectMapper objectMapper, Instance<StoredResourceArns> storedResourceArns,
                              Instance<RequestPathLabels> requestPathLabels) {
        this(objectMapper, null, null, storedResourceArns, requestPathLabels);
    }

    public ResourceArnBuilder(ObjectMapper objectMapper, Instance<StoredResourceArns> storedResourceArns) {
        this(objectMapper, storedResourceArns, null);
    }

    public ResourceArnBuilder() {
        this(JacksonConfig.jsonMapper());
    }

    public ResourceArnBuilder(ObjectMapper objectMapper) {
        this(objectMapper, null);
    }

    public String build(String credentialScope, ContainerRequestContext ctx,
                        String region, String accountId) {
        List<String> list = buildResources(credentialScope, ctx, region, accountId);
        return list.isEmpty() ? "*" : list.getFirst();
    }

    public List<String> buildResources(String credentialScope, ContainerRequestContext ctx,
                                       String region, String accountId) {
        return buildResources(credentialScope, ctx, region, accountId, AwsRegions.partitionFor(region));
    }

    /**
     * The resources a request is checked against, minted in {@code partition}, the request's, as its service mints its
     * own, so a Region no partition publishes gets the deployment's partition rather than {@code aws}.
     */
    public List<String> buildResources(String credentialScope, ContainerRequestContext ctx,
                                       String region, String accountId, String partition) {
        return buildResources(credentialScope, null, ctx, region, accountId, partition);
    }

    /**
     * The resources a request is checked against, {@code operation} the one it is dispatched as, as
     * {@code <namespace>:<Operation>}: the resources its request names for that operation (see
     * {@link RequestResources}), and {@code *} without one.
     */
    public List<String> buildResources(String credentialScope, String operation, ContainerRequestContext ctx,
                                       String region, String accountId, String partition) {
        if (credentialScope == null) {
            return List.of("*");
        }
        if (operation != null && !servedUnder(credentialScope, operation)) {
            return List.of("*");
        }
        // These selectors require service semantics that a member-to-ARN template cannot infer.
        if ("ec2:CopyImage".equals(operation)) {
            return copiedImageArns(ctx, region, partition);
        }
        if ("iam:CreateServiceLinkedRole".equals(operation)) {
            return List.of(serviceLinkedRoleArn(RequestBodyReader.formField(ctx, "AWSServiceName"),
                    RequestBodyReader.formField(ctx, "CustomSuffix"), accountId, partition).orElse("*"));
        }
        if ("iam:CreateOpenIDConnectProvider".equals(operation)) {
            String url = RequestBodyReader.formField(ctx, "Url");
            if (url != null && !url.isBlank()) {
                return List.of(oidcProviderArn(url, accountId, partition));
            }
        }
        if ("sqs:GetQueueUrl".equals(operation)) {
            return List.of(namedQueueArn(ctx, region, accountId, partition));
        }
        if ("s3:ListTagsForResource".equals(operation) || "s3:TagResource".equals(operation)
                || "s3:UntagResource".equals(operation)) {
            String tagged = labels(credentialScope, ctx).get("resourceArn");
            return List.of(S3ControlArnUtils.parse(tagged).map(AwsArnUtils.Arn::toString).orElse("*"));
        }
        if ("ec2:RunInstances".equals(operation)) {
            return namedResources(credentialScope, operation, ctx, region, accountId, partition);
        }
        if ("ec2".equals(credentialScope)) {
            if ("ec2:DescribePlacementGroups".equals(operation)) {
                return List.of("*");
            }
            if ("ec2:CreatePlacementGroup".equals(operation) || "ec2:DeletePlacementGroup".equals(operation)) {
                String name = firstFormParam(ctx, "GroupName");
                return name == null || name.isBlank() ? List.of("*")
                        : List.of(new AwsArnUtils.Arn(partition, "ec2", region, accountId,
                                Ec2ResourceType.PLACEMENT_GROUP.prefix() + name).toString());
            }
        }
        // Access-entry updates resolve the held target without migrating legacy records before authorization.
        if ("eks".equals(credentialScope) && "eks:UpdateAccessEntry".equals(operation)) {
            String[] updatePath = IamActionRegistry.routedPath(ctx).substring(1).split("/", 4);
            if (eksService == null || updatePath.length != 4 || !"clusters".equals(updatePath[0])
                    || !"access-entries".equals(updatePath[2])) {
                return List.of("*");
            }
            return List.of(eksService.get().findAccessEntryUpdateTarget(pathSegment(updatePath[1]), pathSegment(updatePath[3]))
                    .map(entry -> entry.accessEntryArn()).orElse("*"));
        }
        if (operation != null && operation.startsWith("ssm:")) {
            List<String> session = ssmSessionResources(operation.substring("ssm:".length()),
                    readJsonBody(ctx), region, accountId, partition);
            if (session != null) {
                return session;
            }
        }
        if (LogGroupTagTarget.supports(operation)) {
            // Logs takes a log group's plain name where its API asks for an ARN, so the call is checked on that group.
            JsonNode body = readJsonBody(ctx);
            String named = body == null ? "" : JsonNodes.asText(body.path("resourceArn"));
            if (!named.isBlank() && !AwsArnUtils.isArn(named)) {
                return List.of(LogGroupTagTarget.resolve(named, region, accountId, partition).arn());
            }
        }
        if ("lambda:GetRuntimeManagementConfig".equals(operation)
                || "lambda:PutRuntimeManagementConfig".equals(operation)) {
            return List.of(runtimeManagementArn(ctx, region, accountId));
        }
        if ("kms:RetireGrant".equals(operation)) {
            JsonNode body = readJsonBody(ctx);
            if (body != null && body.path("GrantToken").isString()) {
                String grantKey = grantKeyArn(body.path("GrantToken").stringValue(), null, region);
                if (grantKey != null) {
                    return List.of(grantKey);
                }
            }
        }
        if ("iot".equals(credentialScope) && "iot:DeleteJob".equals(operation)) {
            String jobId = ctx.getUriInfo().getPathParameters().getFirst("jobId");
            return List.of(jobId == null ? "*"
                    : AwsArnUtils.Arn.of("iot", region, accountId, IotResourceType.JOB.prefix() + jobId).toString());
        }
        // A cursor names the stream a call reads, which the table, reading only the members a request names, does not see.
        if ("kinesis".equals(credentialScope) && ("kinesis:GetRecords".equals(operation)
                || "kinesis:ListShards".equals(operation))) {
            List<String> read = kinesisCursorResources(operation, ctx, region, accountId);
            if (read != null) {
                return read;
            }
        }
        if (!RequestResources.reads(operation)) {
            // What a request reaches without its model's own route or name is still checked on what its path names.
            if ("s3".equals(credentialScope)) {
                return buildS3Resources(operation, ctx.getUriInfo().getPath(), region);
            }
            if ("apigateway".equals(credentialScope)) {
                return List.of(buildApiGatewayArn(ctx, region, partition));
            }
            if ("elasticloadbalancing:DescribeProvisionedCapacity".equals(operation)) {
                String arn = RequestBodyReader.formField(ctx, "LoadBalancerArn");
                return List.of(arn == null || arn.isBlank() ? "*" : arn);
            }
        }
        return namedResources(credentialScope, operation, ctx, region, accountId, partition);
    }

    /**
     * The resources a request of a namespace this builder has no branch for names, from the vendored table of
     * request resources (see {@link RequestResources}); {@code *} when it names none, or the operation is not one
     * the namespace serves ({@link #servedUnder}). A resource whose service mints an id after its name, or as all of
     * its ARN, is the one the operation's namespace's {@link StoredResourceArns} finds under that name or the members
     * naming it. A label of the request's path is read as the serving namespace's {@link RequestPathLabels} reads it,
     * where it reads one otherwise.
     */
    private List<String> namedResources(String credentialScope, String operation, ContainerRequestContext ctx,
                                        String region, String accountId, String partition) {
        if (!servedUnder(credentialScope, operation)) {
            return List.of("*");
        }
        List<String> named = RequestResources.of(operation, ctx, partition, region, accountId,
                storedResourceArns(operation.substring(0, operation.indexOf(':'))), labels(credentialScope, ctx));
        return named.isEmpty() ? List.of("*") : named;
    }

    /**
     * The resources each entry of the request names, read as {@link #buildResources} reads them, for one whose entries
     * AWS authorizes one by one ({@link RequestResources#ofEntries}); empty for any other.
     */
    public List<Set<String>> entryResources(String credentialScope, String operation, ContainerRequestContext ctx,
                                            String region, String accountId, String partition) {
        return servedUnder(credentialScope, operation) ? RequestResources.ofEntries(operation, ctx, partition, region,
                accountId, storedResourceArns(operation.substring(0, operation.indexOf(':'))),
                labels(credentialScope, ctx)) : List.of();
    }

    /**
     * Whether a request served under {@code credentialScope} calls {@code operation}, as
     * {@code <namespace>:<Operation>}: one of the scope's own, or the one its operation of that name is authorized as
     * under another namespace ({@link IamAuthorizedActions#authorizingNamespace(String, String)}), as the Jobs data
     * plane's StartCommandExecution, served under {@code iotjobsdata}, is {@code iot:StartCommandExecution}.
     */
    private static boolean servedUnder(String credentialScope, String operation) {
        if (operation == null) {
            return false;
        }
        if (operation.startsWith(credentialScope + ":")) {
            return true;
        }
        String name = operation.substring(operation.indexOf(':') + 1);
        return operation.equals(IamAuthorizedActions.authorizingNamespace(credentialScope, name) + ":" + name);
    }

    /**
     * The checks an operation AWS authorizes by actions its request's parts each take is made of, each action on the
     * resources its part names (see {@link RequestResources#targets}), read as {@link #buildResources} reads the
     * others: KMS's ReEncrypt, a DynamoDB transaction's items or PartiQL statements. Empty for every other operation.
     */
    public List<RequestResources.Target> targets(String credentialScope, String operation, ContainerRequestContext ctx,
                                                 String region, String accountId, String partition) {
        if (credentialScope == null || !servedUnder(credentialScope, operation)
                || !RequestResources.reads(operation)) {
            return List.of();
        }
        return RequestResources.targets(operation, ctx, partition, region, accountId,
                storedResourceArns(operation.substring(0, operation.indexOf(':'))), labels(credentialScope, ctx));
    }

    /**
     * The launches a request makes from things it names whose resources the table checks as another action (see
     * {@link RequestResources#launches}): CreateFleet's, each config's launch template's resources as
     * {@code ec2:RunInstances}. Empty for every other operation.
     */
    public List<RequestResources.Launch> launches(String credentialScope, String operation,
                                                  ContainerRequestContext ctx, String region, String accountId,
                                                  String partition) {
        if (credentialScope == null || !servedUnder(credentialScope, operation)
                || !RequestResources.reads(operation)) {
            return List.of();
        }
        return RequestResources.launches(operation, ctx, partition, region, accountId,
                storedResourceArns(operation.substring(0, operation.indexOf(':'))));
    }

    /**
     * As {@link #launches(String, String, ContainerRequestContext, String, String, String)}, for a request a service
     * sends another, which is no HTTP request of its own. Only a Query request makes such launches.
     */
    public List<RequestResources.Launch> launches(String operation, SentRequest request, String partition,
                                                  String region, String accountId) {
        return request.form().isEmpty() ? List.of() : RequestResources.launches(operation, request.form(), partition,
                region, accountId, storedResourceArns(operation.substring(0, operation.indexOf(':'))));
    }

    /**
     * The resources a request reaches through a thing it names that its route checks as an action of its own (see
     * {@link RequestResources#routed}): a Converse naming one of some models' cross-Region inference profiles, the
     * account's default project as {@code bedrock:InvokeModel}. Empty for every other operation.
     */
    public List<RequestResources.Routed> routedChecks(String credentialScope, String operation,
                                                      ContainerRequestContext ctx, String region, String accountId,
                                                      String partition) {
        if (credentialScope == null || !servedUnder(credentialScope, operation)
                || !RequestResources.routes(operation)) {
            return List.of();
        }
        return RequestResources.routed(operation, ctx, partition, region, accountId,
                        storedResourceArns(operation.substring(0, operation.indexOf(':'))), labels(credentialScope, ctx))
                .stream().filter(reached -> reached.action() != null).toList();
    }

    /**
     * The labels of the request's path, as the route it was routed by gives them, each read as the namespace's
     * {@link RequestPathLabels} reads it where it reads one otherwise.
     */
    private Map<String, String> labels(String credentialScope, ContainerRequestContext ctx) {
        Map<String, String> labels = IamActionRegistry.pathLabels(credentialScope, ctx);
        RequestPathLabels read = requestPathLabels(credentialScope);
        Map<String, String> otherwise = read == null ? Map.of() : read.labels(ctx, labels);
        if (otherwise.isEmpty()) {
            return labels;
        }
        Map<String, String> merged = new HashMap<>(labels);
        merged.putAll(otherwise);
        return Map.copyOf(merged);
    }

    /**
     * The registered reader of the namespace's path labels; null when there is none, a reader naming no namespace
     * serving none.
     */
    private RequestPathLabels requestPathLabels(String namespace) {
        if (requestPathLabels == null || requestPathLabels.isUnsatisfied()) {
            return null;
        }
        for (RequestPathLabels read : requestPathLabels) {
            if (namespace != null && namespace.equals(read.namespace())) {
                return read;
            }
        }
        return null;
    }

    /**
     * The requests the service of {@code operation}, the one the request is dispatched as, makes to another service as
     * the caller on what the resources it is checked on hold (see {@link RequestResources#forwarded}), each resource
     * looked up in its own service's stored state; none when the table gives the operation none.
     */
    public List<RequestResources.Forwarded> forwarded(String operation, List<String> resources, String accountId) {
        if (operation == null || operation.indexOf(':') < 0) {
            return List.of();
        }
        return RequestResources.forwarded(operation, resources, accountId,
                storedResourceArns(operation.substring(0, operation.indexOf(':'))), this::storedResourceArns);
    }

    /**
     * The checks the JSON request for {@code operation}, as {@code <namespace>:<Operation>}, needs when made directly
     * ({@link RequestChecks#of}), what it names found in its namespace's stored state and the roles it passes found by
     * {@code roles}, for a call a service makes to another as a role, which is no HTTP request of its own. The
     * condition keys of each request part, the service's spelling and the effective function of an invocation are
     * those a direct request has.
     */
    public List<RequestChecks.Check> requestChecks(String operation, JsonNode request, String partition, String region,
                                                   String accountId, RequestChecks.ContextReader conditions,
                                                   RequestConditionSpelling spelling, PassedRoleLookups roles) {
        return requestChecks(operation, SentRequest.json(request), partition, region, accountId, conditions, spelling,
                roles);
    }

    /**
     * The same generated checks for the original Query parameters sent to a backend, with the same namespace spelling
     * as direct request authorization.
     */
    public List<RequestChecks.Check> requestChecksOfForm(String operation, MultivaluedMap<String, String> request,
                                                         String partition, String region, String accountId,
                                                         RequestConditionSpelling spelling,
                                                         PassedRoleLookups roles) {
        return onDerivedIamResource(operation, request == null ? SentRequest.json(null) : SentRequest.form(request),
                partition, accountId, RequestChecks.ofForm(operation, request, partition, region, accountId,
                        storedResourceArns(operation.substring(0, operation.indexOf(':'))), roles, null, spelling));
    }

    /**
     * {@code checks} on the resource the request creates, where IAM forms its ARN from something else than a name: a
     * service-linked role's from the service principal and an OIDC provider's from the URL. The tables have no ARN for
     * either, and a direct request's is formed the same way ({@link #buildResources}), so that a statement naming the
     * resource holds for both.
     */
    private static List<RequestChecks.Check> onDerivedIamResource(String operation, SentRequest request,
                                                                  String partition, String accountId,
                                                                  List<RequestChecks.Check> checks) {
        Optional<String> created = switch (operation) {
            case "iam:CreateServiceLinkedRole" -> serviceLinkedRoleArn(request.value("AWSServiceName"),
                    request.value("CustomSuffix"), accountId, partition);
            case "iam:CreateOpenIDConnectProvider" -> Optional.ofNullable(request.value("Url"))
                    .filter(url -> !url.isBlank())
                    .map(url -> oidcProviderArn(url, accountId, partition));
            default -> Optional.empty();
        };
        return created.map(arn -> checks.stream()
                .map(check -> new RequestChecks.Check(check.action(), arn, check.context(), check.part(),
                        check.anyOf(), check.unresolved()))
                .distinct().toList()).orElse(checks);
    }

    private static JsonNode resolvedInvocationRequest(String operation, JsonNode request, String partition,
                                                      String region, String accountId) {
        if ((!"lambda:Invoke".equals(operation) && !"lambda:InvokeWithResponseStream".equals(operation))
                || !(request instanceof ObjectNode body)) {
            return request;
        }
        String name = JsonNodes.asText(body.path("FunctionName"), null);
        String qualifier = JsonNodes.asText(body.path("Qualifier"), null);
        if (name == null) {
            return request;
        }
        LambdaArnUtils.ResolvedFunctionRef ref = LambdaArnUtils.resolveWithQualifier(name, qualifier);
        String resource = LambdaResourceType.FUNCTION.prefix() + ref.name()
                + (ref.qualifier() == null ? "" : ":" + ref.qualifier());
        String arn = new AwsArnUtils.Arn(AwsArnUtils.partitionOrDefault(name, partition), "lambda",
                ref.region() != null ? ref.region() : region,
                ref.account() != null ? ref.account() : accountId, resource).toString();
        ObjectNode qualified = body.deepCopy();
        qualified.put("FunctionName", arn);
        return qualified;
    }

    /** The same checks, with no condition keys of the service's own reading. */
    public List<RequestChecks.Check> requestChecks(String operation, JsonNode request, String partition, String region,
                                                   String accountId, PassedRoleLookups roles) {
        return requestChecks(operation, request, partition, region, accountId, null, null, roles);
    }

    /**
     * As {@link #requestChecks(String, JsonNode, String, String, String, PassedRoleLookups)}, for a JSON request or a
     * Query request's form ({@link SentRequest}).
     */
    public List<RequestChecks.Check> requestChecks(String operation, SentRequest request, String partition,
                                                   String region, String accountId, PassedRoleLookups roles) {
        return requestChecks(operation, request, partition, region, accountId, null, null, roles);
    }

    /**
     * The same checks of a JSON request or a Query request's form, with service-resolved condition keys for each
     * action and request element and the service's spelling: a JSON request's as
     * {@link #requestChecks(String, JsonNode, String, String, String, RequestChecks.ContextReader,
     * RequestConditionSpelling, PassedRoleLookups)} makes them.
     */
    public List<RequestChecks.Check> requestChecks(String operation, SentRequest request, String partition,
                                                   String region, String accountId,
                                                   RequestChecks.ContextReader conditions,
                                                   RequestConditionSpelling spelling, PassedRoleLookups roles) {
        if (request.form().isEmpty()) {
            JsonNode invocation = resolvedInvocationRequest(operation, request.body(), partition, region, accountId);
            if (invocation != request.body()) {
                AwsArnUtils.Arn target = AwsArnUtils.parse(JsonNodes.asText(invocation.path("FunctionName")));
                return RequestChecks.of(operation, invocation, target.partition(), target.region(),
                        target.accountId(), storedResourceArns("lambda"), roles, conditions, spelling);
            }
        }
        return onDerivedIamResource(operation, request, partition, accountId,
                RequestChecks.of(operation, request, partition, region, accountId,
                        storedResourceArns(operation.substring(0, operation.indexOf(':'))), roles, conditions,
                        spelling));
    }

    /**
     * Whether the service of {@code namespace} acts on the resource {@code arn} names in the account the ARN names,
     * another than the caller's {@code accountId}, as its {@link StoredResourceArns#reachedInItsAccount} answers, so
     * whether the caller may use it is that service's handler's to answer; false when the namespace registers no
     * finder.
     */
    public boolean reachedInItsAccount(String namespace, String arn, String accountId) {
        if (!AwsArnUtils.isArn(arn)) {
            return false;
        }
        String owner = AwsArnUtils.parse(arn).accountId();
        if (owner.isEmpty() || owner.equals(accountId)) {
            return false;
        }
        StoredResourceArns stored = storedResourceArns(namespace);
        return stored != null && stored.reachedInItsAccount(arn, accountId);
    }

    /**
     * Whether the caller's {@code accountId} owns what a request for {@code action} acts on although {@code arn} names
     * another account, as the service of {@code namespace} answers ({@link StoredResourceArns#ownedByCaller}).
     */
    public boolean ownedByCaller(String namespace, String action, String arn, String accountId) {
        if (!AwsArnUtils.isArn(arn) || AwsArnUtils.parse(arn).accountId().equals(accountId)) {
            return false;
        }
        StoredResourceArns stored = storedResourceArns(namespace);
        return stored != null && stored.ownedByCaller(action, arn, accountId);
    }

    /**
     * The registered finder of the namespace's stored ARNs; null when there is none, a finder naming no namespace
     * serving none.
     */
    public StoredResourceArns storedResourceArns(String namespace) {
        List<StoredResourceArns> finders = storedResourceArns.of(namespace);
        return finders.isEmpty() ? null : finders.getFirst();
    }

    /**
     * The image a {@code CopyImage} copies, in the Region it is copied from, and the image and snapshot it makes, whose
     * ids EC2 has not given yet. The ARNs of images and snapshots have no account.
     */
    private static List<String> copiedImageArns(ContainerRequestContext ctx, String region, String partition) {
        String source = RequestBodyReader.formField(ctx, "SourceImageId");
        String sourceRegion = RequestBodyReader.formField(ctx, "SourceRegion");
        if (source == null || source.isBlank() || sourceRegion == null || sourceRegion.isBlank()) {
            return List.of("*");
        }
        return List.of(new AwsArnUtils.Arn(AwsRegions.partitionFor(sourceRegion), "ec2", sourceRegion, "",
                        Ec2ResourceType.IMAGE.resource(source)).toString(),
                new AwsArnUtils.Arn(partition, "ec2", region, "", Ec2ResourceType.IMAGE.resource("*")).toString(),
                new AwsArnUtils.Arn(partition, "ec2", region, "", Ec2ResourceType.SNAPSHOT.resource("*")).toString());
    }

    /** The ARN of the OIDC provider of a URL, which carries the URL without its scheme. */
    private static String oidcProviderArn(String url, String accountId, String partition) {
        return AwsArnUtils.Arn.global(partition, "iam", accountId, IamResourceType.OIDC_PROVIDER.prefix()
                + (url.startsWith(OIDC_URL_SCHEME) ? url.substring(OIDC_URL_SCHEME.length()) : url)).toString();
    }

    /**
     * The role {@code CreateServiceLinkedRole} would create. Its name is not in the request: AWS
     * derives it from {@code AWSServiceName}, so the table the create itself reads is read here
     * too, and the path is the service-role path carrying the canonical principal. A service with
     * no entry names no role, leaving nothing to authorize against but {@code *}.
     */
    private static Optional<String> serviceLinkedRoleArn(String serviceName, String suffix, String accountId,
                                                         String partition) {
        if (serviceName == null || serviceName.isBlank()) {
            return Optional.empty();
        }
        String path = ServiceLinkedRoles.PATH + ServicePrincipals.canonical(serviceName) + "/";
        return ServiceLinkedRoles.roleName(serviceName)
                .map(baseName -> baseName + (suffix == null || suffix.isBlank() ? "" : "_" + suffix))
                .map(roleName -> AwsArnUtils.Arn.global(partition, "iam", accountId,
                        IamResourceType.ROLE.resource(path, roleName)).toString());
    }

    // ── S3 ──────────────────────────────────────────────────────────────────────
    // Minted in the request's partition; IamEnforcementFilter re-mints an existing bucket's ARN
    // in the bucket's own partition through S3ResourcePolicyProvider before any policy sees it.
    private static String buildS3Arn(String path, String region) {
        // path: /bucket or /bucket/key
        String partition = AwsRegions.partitionFor(region);
        String stripped = path.startsWith("/") ? path.substring(1) : path;
        if (stripped.isEmpty()) {
            return AwsArnUtils.Arn.global(partition, "s3", "", "*").toString();
        }
        // S3VirtualHostFilter rewrites a bucket-level virtual-hosted request (GET /) to
        // /bucket/, and the empty key after that separator is not part of the resource.
        // A policy names the bucket as arn:<partition>:s3:::bucket, so the trailing slash has to
        // go or a bucket-level ARN never matches. A key that itself ends in a slash
        // (a folder marker such as folder/) keeps it, because there the slash is key data.
        int firstSlash = stripped.indexOf('/');
        if (firstSlash == stripped.length() - 1) {
            stripped = stripped.substring(0, firstSlash);
        }
        return AwsArnUtils.Arn.global(partition, "s3", "", stripped).toString();
    }

    /**
     * What an S3 request no route of the models takes as written is checked on: the bucket or object its path names,
     * and {@code *} for an account's own Block Public Access, which names neither.
     */
    private static List<String> buildS3Resources(String operation, String path, String region) {
        return List.of("s3:PutAccountPublicAccessBlock".equals(operation)
                || "s3:GetAccountPublicAccessBlock".equals(operation) ? "*" : buildS3Arn(path, region));
    }

    private String runtimeManagementArn(ContainerRequestContext ctx, String region, String accountId) {
        String reference = ctx.getUriInfo().getPathParameters().getFirst("functionName");
        if (reference == null) {
            reference = extractSegmentAfter(IamActionRegistry.decodedPath(ctx), "functions");
        }
        try {
            LambdaArnUtils.ResolvedFunctionRef ref = LambdaArnUtils.resolveNamespacedFunctionName(reference);
            String qualifier = LambdaArnUtils.effectiveQualifier(ref.qualifier(),
                    ctx.getUriInfo().getQueryParameters().getFirst("Qualifier"));
            return AwsArnUtils.Arn.of("lambda", ref.region() == null ? region : ref.region(),
                    ref.account() == null ? accountId : ref.account(), LambdaResourceType.FUNCTION.prefix() + ref.name()
                            + (qualifier == null ? "" : ":" + qualifier)).toString();
        } catch (AwsException expected) {
            // Preserve a malformed or foreign identifier for policy matching; the service refuses it.
            return AwsArnUtils.looksLikeArn(reference) ? reference
                    : AwsArnUtils.Arn.of("lambda", region, accountId, LambdaResourceType.FUNCTION.prefix() + reference).toString();
        }
    }

    /**
     * A path segment as sent, decoded as a path parameter is: a {@code +} stays a {@code +}. A malformed
     * escape is kept as sent.
     */
    private static String pathSegment(String raw) {
        try {
            return URLDecoder.decode(raw.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return raw;
        }
    }

    /**
     * API Gateway authorizes a management call as its HTTP method on the path it names, in the Region serving
     * it and with no account: {@code GET /restapis/abc/stages} acts on
     * {@code arn:<partition>:apigateway:<region>::/restapis/abc/stages}. The path is read as the router reads
     * it: each segment decoded, then {@code .} dropped and {@code ..} resolved, then empty segments dropped, so
     * {@code /restapis/%61bc}, {@code /restapis/x/%2E%2E/abc} and {@code /restapis//abc} all act on
     * {@code ::/restapis/abc}, the API they reach, and a stage keeps
     * its name as written, {@code ::/apis/<id>/stages/$default}. The {@code /v2} that starts an HTTP or
     * WebSocket API path is not part of its resource, so {@code GET /v2/apis} acts on {@code ::/apis}. Only the
     * ARN a tagging route names, everything after {@code /tags/}, is re-encoded, in SigV4 canonical form, as AWS
     * names that resource {@code /tags/<UrlEncodedResourceARN>}; elsewhere a decoded {@code %} or {@code /}
     * stays escaped, so a segment cannot pass for more than one.
     */
    private static String buildApiGatewayArn(ContainerRequestContext ctx, String region, String partition) {
        return new AwsArnUtils.Arn(partition, "apigateway", region, "", apiGatewayResourcePath(ctx)).toString();
    }

    /** Canonical routed API Gateway resource path, shared with its read-only tag lookup. */
    public static String apiGatewayResourcePath(ContainerRequestContext ctx) {
        String[] raw = IamActionRegistry.routedPath(ctx).split("/", -1);
        List<String> segments = new ArrayList<>();
        for (int i = 1; i < raw.length; i++) {
            String segment = pathSegment(raw[i]);
            if (segment.equals("..")) {
                if (!segments.isEmpty()) {
                    segments.removeLast();
                }
            } else if (!segment.equals(".")) {
                segments.add(segment);
            }
        }
        segments.removeIf(String::isEmpty);
        if (!segments.isEmpty() && segments.getFirst().equals(API_GATEWAY_V2_SEGMENT)) {
            segments.removeFirst();
        }
        if (segments.size() > 1 && segments.getFirst().equals(API_GATEWAY_TAGS_SEGMENT)) {
            String tagged = String.join("/", segments.subList(1, segments.size()));
            return ApiGatewayResourceType.TAGS.prefix() + SigV4Canonicalization.uriEncode(tagged);
        }
        StringJoiner resource = new StringJoiner("/", "/", "");
        for (String segment : segments) {
            resource.add(segment.replace("%", "%25").replace("/", "%2F"));
        }
        return resource.toString();
    }

    /**
     * The service a request one service makes to another as the caller goes to, as it holds its resources: the
     * namespace of {@code use}'s action; null for one holding none by name.
     */
    public StoredResourceArns forwardedService(IamAuthorizedActions.Forwarded use) {
        return storedResourceArns(use.action().substring(0, use.action().indexOf(':')));
    }

    /**
     * The resource {@code held}'s request is made on for {@code holder}: what the service of its action holds under the
     * value the record of {@code holder} holds in the held member, read in the holder's account and Region, where its
     * own record holds the manager {@code held} is made on (a customer managed key); empty where the record holds
     * nothing there, the value names nothing that service holds, or it holds another manager.
     */
    public Optional<String> heldTarget(IamAuthorizedActions.HeldUse held, RequestResources.Within holder) {
        StoredResourceArns service = forwardedService(held.use());
        AwsArnUtils.Arn arn = AwsArnUtils.parse(holder.arn());
        StoredResourceArns stored = storedResourceArns(arn.service());
        if (service == null || stored == null) {
            return Optional.empty();
        }
        return stored.recordedValues(holder.arn(), List.of(held.held())).getOrDefault(held.held(), List.of())
                .stream().findFirst()
                .flatMap(value -> service.findInAccount(held.use().type(), List.of(value), arn.accountId(),
                        arn.region()))
                .filter(found -> service.recorded(found, held.managerMember()).filter(held.manager()::equals)
                        .isPresent());
    }

    /**
     * The error of its own ({@link IamAuthorizedActions.HeldUse#refusals}) the operation {@code held} is made for
     * answers with where the service of {@code held}'s action does not act on what the record of {@code holder} holds,
     * whatever any policy says: a key KMS holds no longer, or one it will not use (disabled, or pending deletion).
     * Empty for an operation with no such errors, a holder whose record holds nothing there, and a usable target.
     */
    public Optional<AwsException> heldRefusal(IamAuthorizedActions.HeldUse held, RequestResources.Within holder) {
        StoredResourceArns service = forwardedService(held.use());
        AwsArnUtils.Arn arn = AwsArnUtils.parse(holder.arn());
        StoredResourceArns stored = storedResourceArns(arn.service());
        if (held.refusals().isEmpty() || service == null || stored == null) {
            return Optional.empty();
        }
        return stored.recordedValues(holder.arn(), List.of(held.held())).getOrDefault(held.held(), List.of())
                .stream().findFirst()
                .flatMap(value -> service.findInAccount(held.use().type(), List.of(value), arn.accountId(),
                                arn.region())
                        .map(service::unusableError)
                        .orElseGet(() -> service.missingError(held.use().type(), value, arn.accountId(),
                                arn.region())))
                .filter(error -> held.refusals().containsKey(error.getErrorCode()))
                .map(error -> new AwsException(held.refusals().get(error.getErrorCode()), error.getMessage(), 400));
    }

    /**
     * The ARN a shared tagging route acts on, read where its controller reads it: after {@code /tags/} or
     * {@code /v1/tags/} in the path; on {@code POST /tags}, the body's {@code resourceArn}; and on the other
     * bare routes, the {@code resourceArn} query parameter. Null for any other route, or when the request
     * names none.
     */
    public String taggedArn(ContainerRequestContext ctx) {
        String selected = BatchSchedulingPolicyTarget.taggedArn(ctx);
        if (BatchSchedulingPolicyTarget.isPolicySelector(selected)) {
            return selected;
        }
        String path = IamActionRegistry.decodedPath(ctx);
        for (String route : List.of("/tags", "/v1/tags")) {
            if (path.startsWith(route + "/")) {
                return path.substring(route.length() + 1);
            }
        }
        if ("/tags".equals(path) && "POST".equalsIgnoreCase(ctx.getMethod())) {
            JsonNode body = readJsonBody(ctx);
            return body == null ? null : JsonNodes.asText(body.path("resourceArn"), null);
        }
        if ("/tags".equals(path) || "/v1/tags".equals(path)) {
            return ctx.getUriInfo().getQueryParameters().getFirst("resourceArn");
        }
        return null;
    }

    /**
     * The queue a {@code GetQueueUrl} names, even if an unrelated {@code QueueUrl} was sent, in the account its
     * {@code QueueOwnerAWSAccountId} gives when it names one, so the owner's queue (and its policy) is authorized.
     */
    private String namedQueueArn(ContainerRequestContext ctx, String region, String accountId, String partition) {
        String queueName = firstFormParam(ctx, "QueueName");
        String owner = firstFormParam(ctx, "QueueOwnerAWSAccountId");
        JsonNode json = readJsonBody(ctx);
        if (json != null && json.isObject()) {
            queueName = JsonNodes.asText(json.path("QueueName"), null);
            owner = JsonNodes.asText(json.path("QueueOwnerAWSAccountId"), null);
        }
        String queueAccount = owner != null && owner.matches("\\d{12}") ? owner : accountId;
        return new AwsArnUtils.Arn(partition, "sqs", region, queueAccount,
                queueName == null || queueName.isEmpty() ? "*" : queueName).toString();
    }

    /**
     * What a {@code GetRecords}, or a {@code ListShards} that pages on, is checked on when its cursor names a stream:
     * the stream its {@code ShardIterator} or {@code NextToken} reads in the caller's account, which the service serves
     * whatever else the request names, and each stream the request names besides, so a request naming another is
     * checked on both and the service refuses it. Null for any other request, and for one whose cursor names none:
     * the request-resources table reads those.
     */
    private List<String> kinesisCursorResources(String operation, ContainerRequestContext ctx, String region,
                                                String accountId) {
        JsonNode json = readJsonBody(ctx);
        if (json == null || !json.isObject()) {
            return null;
        }
        Optional<String> stream = "kinesis:GetRecords".equals(operation)
                ? KinesisCursors.streamOfShardIterator(JsonNodes.asText(json.path("ShardIterator"), null))
                : KinesisCursors.streamOfShardsToken(JsonNodes.asText(json.path("NextToken"), null));
        if (stream.isEmpty()) {
            return null;
        }
        Set<String> resources = new LinkedHashSet<>();
        resources.add(AwsArnUtils.Arn.of("kinesis", region, accountId, KinesisResourceType.STREAM.prefix() + stream.get())
                .toString());
        for (String member : List.of("StreamARN", "StreamName")) {
            String named = JsonNodes.asText(json.path(member), "").trim();
            if (named.isEmpty()) {
                continue;
            }
            resources.add(AwsArnUtils.isArnFor(named, "kinesis") ? named
                    : AwsArnUtils.Arn.of("kinesis", region, accountId, KinesisResourceType.STREAM.prefix() + named)
                            .toString());
        }
        return List.copyOf(resources);
    }

    /**
     * Session Manager, as its permissions reference gives it: StartSession is authorized on the Session document
     * (an AWS-owned one has no account, and an omitted name is the account's SSM-SessionManagerRunShell) and on
     * the target node; ResumeSession and TerminateSession on the session; GetConnectionStatus on its
     * selected node; DescribeSessions names no resource. And UpdateInstanceInformation, the SSM Agent's
     * heartbeat, on the node its {@code InstanceId} names, as the Service Authorization Reference gives it
     * ({@code instance} and {@code managed-instance}). Read here because botocore has no model of the agent's API,
     * so the generated request table has no row for it.
     */
    private static List<String> ssmSessionResources(String action, JsonNode json, String region,
                                                    String accountId, String partition) {
        if ("GetConnectionStatus".equals(action) || "UpdateInstanceInformation".equals(action)) {
            String member = "GetConnectionStatus".equals(action) ? "Target" : "InstanceId";
            String node = json == null ? "" : JsonNodes.asText(json.path(member), "");
            return List.of(node.isEmpty() ? "*" : ssmNodeArn(node, region, accountId, partition));
        }
        if ("DescribeSessions".equals(action)) {
            return List.of("*");
        }
        if ("ResumeSession".equals(action) || "TerminateSession".equals(action)) {
            String sessionId = json == null ? "" : JsonNodes.asText(json.path("SessionId"), "");
            return List.of(sessionId.isEmpty() ? "*"
                    : new AwsArnUtils.Arn(partition, "ssm", region, accountId, SsmResourceType.SESSION.prefix() + sessionId).toString());
        }
        if (!"StartSession".equals(action)) {
            return null;
        }
        if (json == null) {
            return List.of("*");
        }
        String name = JsonNodes.asText(json.path("DocumentName"), "");
        if (name.isEmpty()) {
            name = "SSM-SessionManagerRunShell";
        }
        Set<String> resources = new LinkedHashSet<>();
        resources.add(AwsArnUtils.isArnFor(name, "ssm") ? name
                : new AwsArnUtils.Arn(partition, "ssm", region,
                        SsmService.isAwsSessionDocument(name) ? "" : accountId, SsmResourceType.DOCUMENT.prefix() + name).toString());
        String target = JsonNodes.asText(json.path("Target"), "");
        if (!target.isEmpty()) {
            resources.add(ssmNodeArn(target, region, accountId, partition));
        }
        return List.copyOf(resources);
    }

    /** The ARN of the node an SSM id names: a managed node ({@code mi-}), else an EC2 instance. */
    private static String ssmNodeArn(String node, String region, String accountId, String partition) {
        boolean managed = node.startsWith("mi-");
        return new AwsArnUtils.Arn(partition, managed ? "ssm" : "ec2", region, accountId,
                (managed ? SsmResourceType.MANAGED_INSTANCE.prefix() : Ec2ResourceType.INSTANCE.prefix()) + node)
                .toString();
    }

    /** The stored ARN of the key the request's grant belongs to, or null when none resolves. */
    private String grantKeyArn(String grantToken, String grantId, String region) {
        if (kmsService == null) {
            return null;
        }
        return kmsService.get()
                .findGrantKeyArn(grantToken, grantId, region)
                .orElse(null);
    }

    // ── Helpers ──────────────────────────────────────────────────────────────────

    /**
     * The request's JSON or CBOR body, buffered so the handler still reads it, or null when it has none. One that is
     * no document is refused where its operation takes one ({@link RequestBodyReader#document}).
     */
    public JsonNode readJsonBody(ContainerRequestContext ctx) {
        Object cached = ctx.getProperty("floci.bufferedJsonBody");
        if (cached instanceof JsonNode node) {
            return node;
        }
        if (IamConditionContextResolver.sendsNoJsonBody(ctx)) {
            return null;
        }
        InputStream in = ctx.getEntityStream();
        if (in == null) {
            return null;
        }
        byte[] body;
        try {
            body = in.readAllBytes();
        } catch (IOException e) {
            ctx.setEntityStream(new ByteArrayInputStream(new byte[0]));
            return null;
        }
        ctx.setEntityStream(new ByteArrayInputStream(body));
        JsonNode node = RequestBodyReader.document(ctx, body, objectMapper);
        if (node != null) {
            ctx.setProperty("floci.bufferedJsonBody", node);
        }
        return node;
    }

    /**
     * A Query-protocol parameter, read from the same place the handler reads it. For a form POST
     * that is the body alone: {@code AwsQueryController} dispatches on the form parameters and never
     * sees the URL query, so authorizing a URL value would check one resource and act on another.
     * An invalid percent escape is rejected by the shared form decoder before authorization.
     */
    private String firstFormParam(ContainerRequestContext ctx, String name) {
        if (RequestBodyReader.isForm(ctx)) {
            return RequestBodyReader.formField(ctx, name);
        }
        return ctx.getUriInfo().getQueryParameters().getFirst(name);
    }

    private String extractSegmentAfter(String path, String segment) {
        String marker = "/" + segment + "/";
        int idx = path.indexOf(marker);
        if (idx < 0) {
            return null;
        }
        String after = path.substring(idx + marker.length());
        // take only the first segment (stop at next /)
        int slash = after.indexOf('/');
        return slash > 0 ? after.substring(0, slash) : after;
    }
}
