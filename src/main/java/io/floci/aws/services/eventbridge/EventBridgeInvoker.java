package io.floci.aws.services.eventbridge;

import io.floci.aws.config.ContainerCaBundle;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.ForwardedHeaderRelay;
import io.floci.aws.core.common.JacksonExceptions;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.OutboundHttpClient;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.ServiceRegistry;
import io.floci.aws.core.common.SsrfProtection;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.common.XmlCharacters;
import io.floci.aws.services.apigatewayv2.proxy.PinnedHttpClient;
import io.floci.aws.services.batch.BatchResourceType;
import io.floci.aws.services.batch.BatchService;
import io.floci.aws.services.ecs.EcsJsonHandler;
import io.floci.aws.services.ecs.EcsResourceType;
import io.floci.aws.services.ecs.EcsService;
import io.floci.aws.services.ecs.model.CapacityProviderStrategyItem;
import io.floci.aws.services.ecs.model.ContainerOverride;
import io.floci.aws.services.ecs.model.LaunchType;
import io.floci.aws.services.ecs.model.RunTaskRequest;
import io.floci.aws.services.eventbridge.model.ApiDestination;
import io.floci.aws.services.eventbridge.model.BatchParameters;
import io.floci.aws.services.eventbridge.model.Connection;
import io.floci.aws.services.eventbridge.model.EcsParameters;
import io.floci.aws.services.eventbridge.model.HttpParameters;
import io.floci.aws.services.eventbridge.model.InputTransformer;
import io.floci.aws.services.eventbridge.model.RedshiftDataParameters;
import io.floci.aws.services.eventbridge.model.Target;
import io.floci.aws.services.eventbridgev2.EventBridgeV2ResourceType;
import io.floci.aws.services.eventbridgev2.EventBridgeV2Service;
import io.floci.aws.services.firehose.FirehoseResourceType;
import io.floci.aws.services.firehose.FirehoseService;
import io.floci.aws.services.firehose.model.Record;
import io.floci.aws.services.iam.AccessDeniedMessages;
import io.floci.aws.services.iam.AccessDeniedMessages.PolicyType;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.kinesis.KinesisResourceType;
import io.floci.aws.services.kinesis.KinesisService;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.redshiftdata.RedshiftDataService;
import io.floci.aws.services.redshiftdata.RedshiftDataTargetSubmitter;
import io.floci.aws.services.redshiftdata.RedshiftTargetAuthorizer;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.stepfunctions.StepFunctionsResourceType;
import io.floci.aws.services.stepfunctions.StepFunctionsService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.MissingNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

import javax.net.ssl.SSLContext;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import static io.floci.aws.services.eventbridge.InputTransformerValidation.RESERVED_VARIABLES;

@ApplicationScoped
public class EventBridgeInvoker {

    private static final Logger LOG = Logger.getLogger(EventBridgeInvoker.class);

    // AWS can't route an event from a sender bus on to a third bus; the second hop is dropped.
    private static final int MAX_BUS_TO_BUS_DEPTH = 1;
    private static final int MAX_IDLE_RATE_WINDOWS = 256;
    private static final String EVERY_ELEMENT = "[*]";
    private static final int MAX_QUOTED_ANSWER = 1024;
    // "API destination error codes" in the EventBridge user guide, which names 429 and 5xx beside them
    private static final Set<Integer> RETRIED_CLIENT_ERRORS = Set.of(401, 407, 409);

    /**
     * The dead-letter {@code ERROR_CODE} AWS gives an API destination that answers 5xx. Floci gives it for the client
     * errors AWS retries too, whose code AWS does not document.
     */
    static final String UNKNOWN_ERROR = "UNKNOWN";
    static final String INVALID_JSON = "INVALID_JSON";
    private static final String EVENTS_PRINCIPAL = ServicePrincipals.of("events");
    private static final Pattern DYNAMIC_PARAMETER_PATH =
            Pattern.compile("\\$(?:\\.[\\w*/-]+|\\[\\d+\\])+");
    // Headers the JDK HttpClient manages itself; setting them by hand throws IllegalArgumentException.
    private static final Set<String> RESTRICTED_HEADERS =
            Set.of("connection", "content-length", "expect", "host", "transfer-encoding", "upgrade");
    private static final ThreadLocal<Integer> BUS_TO_BUS_DEPTH = ThreadLocal.withInitial(() -> 0);

    private final LambdaService lambdaService;
    private final SqsService sqsService;
    private final SnsService snsService;
    private final BatchService batchService;
    private final FirehoseService firehoseService;
    private final KinesisService kinesisService;
    private final EventBridgeService eventBridgeService;
    private final EcsService ecsService;
    private final EcsJsonHandler ecsJsonHandler;
    private final StepFunctionsService stepFunctionsService;
    private final RedshiftDataService redshiftDataService;
    private final RedshiftTargetAuthorizer redshiftTargetAuthorizer;
    private final RedshiftDataTargetSubmitter redshiftSubmitter;
    private final AppSyncTargetInvoker appSyncTargetInvoker;
    private final EventBridgeV2Service eventBridgeV2Service;
    private final EventBridgeTargetAccess targetAccess;
    private final ServiceRegistry serviceRegistry;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;
    private final String baseUrl;
    private final HttpClient httpClient;
    /** Carries the forwarding headers of a request to Floci itself, or null. */
    private final ForwardedHeaderRelay forwardedHeaders;
    private final Map<String, RateWindow> rateWindows = new ConcurrentHashMap<>();

    public EventBridgeInvoker(LambdaService lambdaService, SqsService sqsService, SnsService snsService,
                              BatchService batchService, FirehoseService firehoseService, KinesisService kinesisService,
                              EventBridgeService eventBridgeService, EcsService ecsService,
                              EcsJsonHandler ecsJsonHandler, StepFunctionsService stepFunctionsService,
                              RedshiftDataService redshiftDataService, RedshiftTargetAuthorizer redshiftTargetAuthorizer,
                              ServiceRegistry serviceRegistry, RegionResolver regionResolver, ObjectMapper objectMapper,
                              EmulatorConfig config, AppSyncTargetInvoker appSyncTargetInvoker,
                              EventBridgeV2Service eventBridgeV2Service) {
        this(lambdaService, sqsService, snsService, batchService, firehoseService, kinesisService, eventBridgeService,
                ecsService, ecsJsonHandler, stepFunctionsService, redshiftDataService, redshiftTargetAuthorizer,
                serviceRegistry, regionResolver, objectMapper, config, appSyncTargetInvoker, eventBridgeV2Service,
                EventBridgeTargetAccess.withoutIam(config), null);
    }

    /** {@code targetAccess} decides the deliveries EventBridge makes through a target's execution role. */
    @Inject
    public EventBridgeInvoker(LambdaService lambdaService, SqsService sqsService, SnsService snsService,
                              BatchService batchService, FirehoseService firehoseService, KinesisService kinesisService,
                              EventBridgeService eventBridgeService, EcsService ecsService,
                              EcsJsonHandler ecsJsonHandler, StepFunctionsService stepFunctionsService,
                              RedshiftDataService redshiftDataService, RedshiftTargetAuthorizer redshiftTargetAuthorizer,
                              ServiceRegistry serviceRegistry, RegionResolver regionResolver, ObjectMapper objectMapper,
                              EmulatorConfig config, AppSyncTargetInvoker appSyncTargetInvoker,
                              EventBridgeV2Service eventBridgeV2Service, EventBridgeTargetAccess targetAccess,
                              ForwardedHeaderRelay forwardedHeaders) {
        this(lambdaService, sqsService, snsService, batchService, firehoseService, kinesisService, eventBridgeService,
                ecsService, ecsJsonHandler, stepFunctionsService, redshiftDataService, redshiftTargetAuthorizer,
                serviceRegistry, regionResolver, objectMapper, config,
                apiDestinationClient(ContainerCaBundle.sslContext(config).orElse(null)), appSyncTargetInvoker,
                eventBridgeV2Service, Objects.requireNonNull(targetAccess), forwardedHeaders);
    }

    public EventBridgeInvoker(LambdaService lambdaService, SqsService sqsService, SnsService snsService,
                              BatchService batchService, FirehoseService firehoseService,
                              EventBridgeService eventBridgeService, EcsService ecsService,
                              EcsJsonHandler ecsJsonHandler, StepFunctionsService stepFunctionsService,
                              RedshiftDataService redshiftDataService, RedshiftTargetAuthorizer redshiftTargetAuthorizer,
                              ServiceRegistry serviceRegistry, RegionResolver regionResolver, ObjectMapper objectMapper,
                              EmulatorConfig config, AppSyncTargetInvoker appSyncTargetInvoker) {
        this(lambdaService, sqsService, snsService, batchService, firehoseService, null, eventBridgeService,
                ecsService, ecsJsonHandler, stepFunctionsService, redshiftDataService, redshiftTargetAuthorizer,
                serviceRegistry, regionResolver, objectMapper, config, appSyncTargetInvoker, null);
    }

    private static HttpClient apiDestinationClient(SSLContext sslContext) {
        return ContainerCaBundle.httpClientBuilder(sslContext).connectTimeout(Duration.ofSeconds(5)).build();
    }

    public EventBridgeInvoker(LambdaService lambdaService,
                              SqsService sqsService,
                              SnsService snsService,
                              BatchService batchService,
                              FirehoseService firehoseService,
                              EventBridgeService eventBridgeService,
                              EcsService ecsService,
                              EcsJsonHandler ecsJsonHandler,
                              StepFunctionsService stepFunctionsService,
                              RedshiftDataService redshiftDataService,
                              RedshiftTargetAuthorizer redshiftTargetAuthorizer,
                              ServiceRegistry serviceRegistry,
                              RegionResolver regionResolver,
                              ObjectMapper objectMapper,
                              EmulatorConfig config) {
        this(lambdaService, sqsService, snsService, batchService, firehoseService, eventBridgeService,
                ecsService, ecsJsonHandler, stepFunctionsService, redshiftDataService, redshiftTargetAuthorizer,
                serviceRegistry, regionResolver, objectMapper, config, apiDestinationClient(null), null);
    }

    EventBridgeInvoker(LambdaService lambdaService,
                       SqsService sqsService,
                       SnsService snsService,
                       BatchService batchService,
                       FirehoseService firehoseService,
                       EventBridgeService eventBridgeService,
                       EcsService ecsService,
                       EcsJsonHandler ecsJsonHandler,
                       StepFunctionsService stepFunctionsService,
                       RedshiftDataService redshiftDataService,
                       RedshiftTargetAuthorizer redshiftTargetAuthorizer,
                       ServiceRegistry serviceRegistry,
                       RegionResolver regionResolver,
                       ObjectMapper objectMapper,
                       EmulatorConfig config,
                       HttpClient httpClient) {
        this(lambdaService, sqsService, snsService, batchService, firehoseService, eventBridgeService,
                ecsService, ecsJsonHandler, stepFunctionsService, redshiftDataService, redshiftTargetAuthorizer,
                serviceRegistry, regionResolver, objectMapper, config, httpClient, null);
    }

    private EventBridgeInvoker(LambdaService lambdaService, SqsService sqsService, SnsService snsService,
                               BatchService batchService, FirehoseService firehoseService,
                               EventBridgeService eventBridgeService, EcsService ecsService,
                               EcsJsonHandler ecsJsonHandler, StepFunctionsService stepFunctionsService,
                               RedshiftDataService redshiftDataService, RedshiftTargetAuthorizer redshiftTargetAuthorizer,
                               ServiceRegistry serviceRegistry, RegionResolver regionResolver, ObjectMapper objectMapper,
                               EmulatorConfig config, HttpClient httpClient, AppSyncTargetInvoker appSyncTargetInvoker) {
        this(lambdaService, sqsService, snsService, batchService, firehoseService, null, eventBridgeService,
                ecsService, ecsJsonHandler, stepFunctionsService, redshiftDataService, redshiftTargetAuthorizer,
                serviceRegistry, regionResolver, objectMapper, config, httpClient, appSyncTargetInvoker, null,
                EventBridgeTargetAccess.withoutIam(config), null);
    }

    private EventBridgeInvoker(LambdaService lambdaService, SqsService sqsService, SnsService snsService,
                               BatchService batchService, FirehoseService firehoseService, KinesisService kinesisService,
                               EventBridgeService eventBridgeService, EcsService ecsService,
                               EcsJsonHandler ecsJsonHandler, StepFunctionsService stepFunctionsService,
                               RedshiftDataService redshiftDataService, RedshiftTargetAuthorizer redshiftTargetAuthorizer,
                               ServiceRegistry serviceRegistry, RegionResolver regionResolver, ObjectMapper objectMapper,
                               EmulatorConfig config, HttpClient httpClient, AppSyncTargetInvoker appSyncTargetInvoker,
                               EventBridgeV2Service eventBridgeV2Service, EventBridgeTargetAccess targetAccess,
                               ForwardedHeaderRelay forwardedHeaders) {
        this.lambdaService = lambdaService;
        this.sqsService = sqsService;
        this.snsService = snsService;
        this.batchService = batchService;
        this.firehoseService = firehoseService;
        this.kinesisService = kinesisService;
        this.eventBridgeService = eventBridgeService;
        this.ecsService = ecsService;
        this.ecsJsonHandler = ecsJsonHandler;
        this.stepFunctionsService = stepFunctionsService;
        this.redshiftDataService = redshiftDataService;
        this.redshiftTargetAuthorizer = Objects.requireNonNull(redshiftTargetAuthorizer);
        this.redshiftSubmitter = new RedshiftDataTargetSubmitter(redshiftDataService, objectMapper);
        this.appSyncTargetInvoker = appSyncTargetInvoker;
        this.eventBridgeV2Service = eventBridgeV2Service;
        this.targetAccess = Objects.requireNonNull(targetAccess);
        this.serviceRegistry = serviceRegistry;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
        this.baseUrl = config.baseUrl();
        this.httpClient = httpClient;
        this.forwardedHeaders = forwardedHeaders;
    }

    EventBridgeInvoker(LambdaService lambdaService,
                       SqsService sqsService,
                       SnsService snsService,
                       RedshiftTargetAuthorizer redshiftTargetAuthorizer,
                       ObjectMapper objectMapper,
                       EmulatorConfig config) {
        this(lambdaService, sqsService, snsService,
                null /* batch */, null /* firehose */, null /* eventBridge */, null /* ecs */,
                null /* ecsJsonHandler */, null /* stepFunctions */, null /* redshiftData */,
                redshiftTargetAuthorizer, null /* registry */,
                null /* regionResolver */,
                objectMapper, config);
    }

    EventBridgeInvoker(LambdaService lambdaService,
                       SqsService sqsService,
                       SnsService snsService,
                       RedshiftDataService redshiftDataService,
                       RedshiftTargetAuthorizer redshiftTargetAuthorizer,
                       ServiceRegistry serviceRegistry,
                       ObjectMapper objectMapper,
                       EmulatorConfig config) {
        this(lambdaService, sqsService, snsService,
                null /* batch */, null /* firehose */, null /* eventBridge */, null /* ecs */,
                null /* ecsJsonHandler */, null /* stepFunctions */, redshiftDataService,
                redshiftTargetAuthorizer, serviceRegistry,
                null /* regionResolver */,
                objectMapper, config);
    }

    private void forwardToEventBusV2(String busArn, String ruleArn, String eventJson) {
        if (eventBridgeV2Service == null || ruleArn == null) {
            LOG.warnv("EventBridge V2 event bus target {0} cannot take the event: no V2 service or rule", busArn);
            return;
        }
        eventBridgeV2Service.forwardServiceEvent(busArn, ruleArn, eventJson);
        LOG.debugv("EventBridge delivered to EventBridge V2 bus: {0}", busArn);
    }

    public void invokeTarget(Target target, String eventJson, String region) {
        invokeTarget(target, eventJson, region, null);
    }

    /** {@code ruleArn} is the rule that matched, which a role's trust policy may name in {@code aws:SourceArn}. */
    public void invokeTarget(Target target, String eventJson, String region, String ruleArn) {
        invokeTarget(target, eventJson, region, ruleArn, Instant.now());
    }

    /** {@code receivedAt} is when the rule's bus received the event, which a retry does not change. */
    public void invokeTarget(Target target, String eventJson, String region, String ruleArn, Instant receivedAt) {
        targetAccess.requireRole(ruleArn, ruleAccount(ruleArn), target.getArn(), target.getRoleArn(), region);
        deliver(target, false, eventJson, region, ruleArn, receivedAt);
    }

    /**
     * Delivers to a target of a rule an AWS service manages: the service sets the rule's targets, not the account, so
     * the role in a target's RoleArn the account would set is not asked for. A delivery that is checked for what a
     * role may do, such as one to a stream, still is.
     */
    public void invokeManagedTarget(Target target, String eventJson, String region, String ruleArn,
                                    Instant receivedAt) {
        deliver(target, true, eventJson, region, ruleArn, receivedAt);
    }

    private void deliver(Target target, boolean managed, String eventJson, String region, String ruleArn,
                         Instant receivedAt) {
        String arn = target.getArn();
        String payload;
        if (target.getInput() != null) {
            payload = target.getInput();
        } else if (target.getInputPath() != null) {
            payload = applyInputPath(target.getInputPath(), eventJson);
        } else if (target.getInputTransformer() != null) {
            payload = requireJson(applyInputTransformer(target.getInputTransformer(), eventJson, ruleArn, receivedAt));
        } else {
            payload = eventJson;
        }

        try {
            if (AwsArnUtils.isArnFor(arn, "lambda")) {
                ObjectNode invoke = objectMapper.createObjectNode();
                invoke.put("FunctionName", arn);
                targetAccess.requireRoleOrPolicy(ruleArn, ruleAccount(ruleArn), arn, target.getRoleArn(),
                        "lambda:InvokeFunction", "lambda:Invoke", invoke, AwsArnUtils.regionOrDefault(arn, region));
                invokeFunction(target, arn, payload);
                LOG.debugv("EventBridge delivered to Lambda: {0}", arn);
            } else if (AwsArnUtils.isArnFor(arn, "sqs")) {
                String queueUrl = AwsArnUtils.arnToQueueUrl(arn, baseUrl);
                String queueRegion = AwsArnUtils.regionOrDefault(arn, region);
                String messageGroupId = target.getSqsParameters() != null
                        ? resolveDynamicParameter(target.getSqsParameters().getMessageGroupId(), eventJson) : null;
                ObjectNode sendMessage = objectMapper.createObjectNode();
                sendMessage.put("QueueUrl", queueUrl);
                sendMessage.put("MessageBody", payload);
                targetAccess.requireRoleOrPolicy(ruleArn, ruleAccount(ruleArn), arn, target.getRoleArn(),
                        "sqs:SendMessage", "sqs:SendMessage", sendMessage, queueRegion);
                sqsService.sendMessage(queueUrl, payload, null, messageGroupId, null, queueRegion);
                LOG.debugv("EventBridge delivered to SQS: {0}", arn);
            } else if (AwsArnUtils.isArnFor(arn, "sns")) {
                String topicRegion = AwsArnUtils.regionOrDefault(arn, region);
                ObjectNode publish = objectMapper.createObjectNode();
                publish.put("TopicArn", arn);
                publish.put("Message", payload);
                targetAccess.requireRoleOrPolicy(ruleArn, ruleAccount(ruleArn), arn, target.getRoleArn(),
                        "sns:Publish", "sns:Publish", publish, topicRegion);
                snsService.publish(arn, null, payload, null, topicRegion);
                LOG.debugv("EventBridge delivered to SNS: {0}", arn);
            } else if (AwsArnUtils.isArnFor(arn, "batch", BatchResourceType.JOB_QUEUE.stem())) {
                if (batchService == null || target.getBatchParameters() == null) {
                    LOG.warnv("EventBridge Batch target missing Batch service or parameters: {0}", arn);
                    return;
                }
                String targetRegion = AwsArnUtils.regionOrDefault(arn, region);
                BatchParameters batch = target.getBatchParameters();
                Map<String, String> parameters = parametersFromBatchPayload(payload);
                // The revision checked is the one submitted, though another is registered in between.
                String definition = batchService.jobDefinitionArn(batch.getJobDefinition(), targetRegion)
                        .orElse(batch.getJobDefinition());
                String ruleAccount = ruleAccount(ruleArn);
                targetAccess.requireSameAccount(ruleArn, ruleAccount, arn, "The job queue " + arn
                        + " is another account's: EventBridge submits jobs to no job queue of another account.");
                targetAccess.requireAllowed(ruleArn, ruleAccount, arn, target.getRoleArn(), "batch:SubmitJob",
                        batchService.eventBridgeSubmitJobRequest(arn, definition, batch.getJobName(), parameters,
                                batch.getRetryStrategy()), targetRegion);
                batchService.submitFromEventBridge(
                        arn,
                        definition,
                        batch.getJobName(),
                        parameters,
                        batch.getRetryStrategy(),
                        targetRegion
                );
                LOG.debugv("EventBridge delivered to Batch: {0}", arn);
            } else if (AwsArnUtils.isArnFor(arn, "ecs", EcsResourceType.CLUSTER.stem())) {
                if (ecsService == null || target.getEcsParameters() == null) {
                    LOG.warnv("EventBridge ECS target missing ECS service or EcsParameters: {0}", arn);
                    return;
                }
                String targetRegion = AwsArnUtils.regionOrDefault(arn, region);
                boolean inputOverridden = target.getInput() != null
                        || target.getInputPath() != null
                        || target.getInputTransformer() != null;
                deliverToEcsRunTask(target, payload, inputOverridden, targetRegion, ruleArn);
                LOG.debugv("EventBridge delivered to ECS RunTask: {0}", arn);
            } else if (AwsArnUtils.isArnFor(arn, "firehose", FirehoseResourceType.DELIVERY_STREAM.stem())) {
                if (firehoseService == null) {
                    LOG.warnv("EventBridge Firehose target missing Firehose service: {0}", arn);
                    return;
                }
                AwsArnUtils.Arn streamArn = AwsArnUtils.parse(arn);
                String streamName = streamArn.resource().substring(FirehoseResourceType.DELIVERY_STREAM.prefix().length());
                // AWS puts the (input-transformed) event JSON as the record Data verbatim,
                // without appending a newline; the delivery-side NDJSON flush handles separation.
                Record record = new Record(payload.getBytes(StandardCharsets.UTF_8));
                String ruleAccount = ruleAccount(ruleArn);
                // The user guide's targets in other accounts are API Gateway, Kinesis, Lambda, SNS and SQS. In the
                // rule's account, the stream PutRecord names is the one the record goes to.
                targetAccess.requireSameAccount(ruleArn, ruleAccount, arn, "The Firehose stream " + arn
                        + " is another account's: EventBridge delivers to no Firehose stream of another account.");
                ObjectNode putRecord = objectMapper.createObjectNode();
                putRecord.put("DeliveryStreamName", streamName);
                putRecord.putObject("Record").put("Data", Base64.getEncoder().encodeToString(record.getData()));
                targetAccess.requireAllowed(ruleArn, ruleAccount, arn, target.getRoleArn(), "firehose:PutRecord",
                        putRecord, streamArn.region());
                targetAccess.requireStreamKey(ruleArn, ruleAccount, arn, target.getRoleArn());
                if (regionResolver == null || regionResolver.getRegion() == null) {
                    // Preserve the standalone/test mode where no request ownership context exists.
                    firehoseService.putRecord(streamName, record);
                } else {
                    firehoseService.putRecord(streamArn.accountId(), streamArn.region(), streamName, record);
                }
                LOG.debugv("EventBridge delivered to Firehose: {0}", arn);
            } else if (AwsArnUtils.isArnFor(arn, "kinesis", KinesisResourceType.STREAM.stem())) {
                if (kinesisService == null) {
                    throw new AwsException("ServiceNotAvailableException", "Kinesis delivery is not available.", 400);
                }
                AwsArnUtils.Arn streamArn = AwsArnUtils.parse(arn);
                String partitionKey;
                if (target.getKinesisParameters() == null) {
                    partitionKey = extractJsonPath("$.id", eventJson);
                } else {
                    JsonNode selected = extractNode(target.getKinesisParameters().partitionKeyPath(), eventJson);
                    partitionKey = selected.isMissingNode() ? "{}" : selected.toString();
                }
                if (partitionKey == null || partitionKey.codePointCount(0, partitionKey.length()) < 1
                        || partitionKey.codePointCount(0, partitionKey.length()) > 256) {
                    throw new AwsException("InvalidParameterException",
                            "EventBridge Kinesis partition key is missing or outside 1..256 characters.", 400);
                }
                String streamName = streamArn.resource().substring(KinesisResourceType.STREAM.prefix().length());
                String ruleAccount = ruleAccount(ruleArn);
                targetAccess.requireSameAccount(ruleArn, ruleAccount, arn, "The Kinesis stream " + arn
                        + " is another account's: Floci does not read stream policies yet, so EventBridge"
                        + " delivers to no stream of another account.");
                ObjectNode putRecord = objectMapper.createObjectNode();
                putRecord.put("StreamARN", arn);
                putRecord.put("PartitionKey", partitionKey);
                putRecord.put("Data", Base64.getEncoder().encodeToString(payload.getBytes(StandardCharsets.UTF_8)));
                targetAccess.requireAllowed(ruleArn, ruleAccount, arn, target.getRoleArn(), "kinesis:PutRecord",
                        putRecord, streamArn.region());
                targetAccess.requireStreamKey(ruleArn, ruleAccount, arn, target.getRoleArn());
                kinesisService.putRecordForAccount(streamArn.accountId(), streamName,
                        payload.getBytes(StandardCharsets.UTF_8), partitionKey, streamArn.region());
                LOG.debugv("EventBridge delivered to Kinesis: {0}", arn);
            } else if (AwsArnUtils.isArnFor(arn, "redshift")
                    || AwsArnUtils.isArnFor(arn, "redshift-serverless")) {
                deliverToRedshiftData(target, arn, eventJson, ruleArn);
            } else if (isStateMachineArn(arn)) {
                String targetRegion = AwsArnUtils.regionOrDefault(arn, region);
                String targetAccount = AwsArnUtils.parse(arn).accountId();
                String ruleAccount = ruleAccount(ruleArn);
                // The user guide's targets in other accounts are API Gateway, Kinesis, Lambda, SNS and SQS.
                targetAccess.requireSameAccount(ruleArn, ruleAccount, arn, "The state machine " + arn
                        + " is another account's: EventBridge delivers to no state machine of another account.");
                ObjectNode startExecution = objectMapper.createObjectNode();
                startExecution.put("stateMachineArn", arn);
                startExecution.put("input", payload);
                targetAccess.requireAllowed(ruleArn, ruleAccount, arn, target.getRoleArn(), "states:StartExecution",
                        startExecution, targetRegion);
                RequestScopes.runAs(targetAccount,
                        () -> stepFunctionsService.startExecution(arn, null, payload, targetRegion));
                LOG.debugv("EventBridge started Step Functions execution: {0}", arn);
            } else if (AwsArnUtils.isArnFor(arn, "events", EventBridgeV2ResourceType.EVENT_BUS.stem())) {
                forwardToEventBusV2(arn, ruleArn, eventJson);
            } else if (AwsArnUtils.isArnFor(arn, "events", EventBridgeResourceType.EVENT_BUS.stem())) {
                if (eventBridgeService == null) {
                    LOG.warnv("EventBridge event-bus target missing EventBridge service: {0}", arn);
                    return;
                }
                // Relies on putEvents delivering targets synchronously.
                int depth = BUS_TO_BUS_DEPTH.get();
                if (depth >= MAX_BUS_TO_BUS_DEPTH) {
                    LOG.warnv("EventBridge bus-to-bus depth {0} exceeded at target {1}; dropping", depth, arn);
                    return;
                }
                String targetRegion = AwsArnUtils.regionOrDefault(arn, region);
                // Input overrides shape only Detail; the rest of the entry comes from the original
                // event envelope, matching AWS event-bus target semantics.
                JsonNode envelope = objectMapper.readTree(eventJson);
                if (sendsOnToAThirdAccount(JsonNodes.asText(envelope.path("account"), ""), ruleAccount(ruleArn), arn)) {
                    LOG.warnv("Rule {0} got its event from another account; not sending it on to {1}", ruleArn, arn);
                    return;
                }
                boolean inputOverridden = target.getInput() != null
                        || target.getInputPath() != null
                        || target.getInputTransformer() != null;
                JsonNode detailNode;
                if (inputOverridden) {
                    try {
                        detailNode = objectMapper.readTree(payload);
                    } catch (Exception e) {
                        LOG.warnv("EventBridge event-bus target {0} requires JSON Detail; dropping non-JSON input: {1}",
                                arn, e.getMessage());
                        return;
                    }
                } else {
                    detailNode = envelope.get("detail");
                    if (detailNode == null) {
                        detailNode = objectMapper.createObjectNode();
                    }
                }
                // readTree accepts any well-formed JSON value; AWS emits an event only when
                // Detail is an object, and both arms can produce a scalar or array.
                if (!detailNode.isObject()) {
                    LOG.warnv("EventBridge event-bus target {0} requires a JSON object Detail; dropping: {1}",
                            arn, detailNode);
                    return;
                }
                String detailBody = detailNode.toString();
                Map<String, Object> entry = new HashMap<>();
                // putEvents accepts a full event-bus ARN as EventBusName and validates it.
                entry.put("EventBusName", arn);
                entry.put("Source", JsonNodes.asText(envelope.path("source"), ""));
                entry.put("DetailType", JsonNodes.asText(envelope.path("detail-type"), ""));
                entry.put("Detail", detailBody);
                // AWS keeps the originating account/region; blank falls back inside putEvents.
                entry.put("Region", JsonNodes.asText(envelope.path("region"), ""));
                entry.put("Account", JsonNodes.asText(envelope.path("account"), ""));
                if (envelope.hasNonNull("resources") && envelope.get("resources").isArray()) {
                    entry.put("Resources", envelope.get("resources"));
                }
                entry.put(EventBridgeService.OTHER_FIELDS, EventBridgeService.otherFields(envelope));
                // null routes through RequestContext, the only path carrying the legacy-key
                // fallback; Arn.accountId() is "" when the ARN omits the account segment.
                String targetAccount = AwsArnUtils.parse(arn).accountId();
                String currentAccount = regionResolver != null ? regionResolver.getAccountId() : null;
                String forwardAccount = targetAccount == null || targetAccount.isBlank()
                        || targetAccount.equals(currentAccount)
                        ? null
                        : targetAccount;
                if (forwardAccount != null || !managed) {
                    // The rule's role sends the event, which the policy of another account's bus has to allow too. A
                    // managed rule names no role for a bus of its own account.
                    ObjectNode request = objectMapper.createObjectNode();
                    request.putArray("Entries").add(objectMapper.<JsonNode>valueToTree(entry));
                    targetAccess.requireAllowed(ruleArn, ruleAccount(ruleArn), arn, target.getRoleArn(),
                            "events:PutEvents", request, targetRegion);
                }
                BUS_TO_BUS_DEPTH.set(depth + 1);
                try {
                    EventBridgeService.PutEventsResult result =
                            eventBridgeService.putEvents(List.of(entry), targetRegion, forwardAccount);
                    if (result.failedCount() > 0) {
                        Map<String, String> rejection = result.entries().getFirst();
                        throw new AwsException(rejection.get("ErrorCode"), rejection.get("ErrorMessage"), 400);
                    }
                    LOG.debugv("EventBridge delivered to EventBus: {0}", arn);
                } finally {
                    if (depth == 0) {
                        BUS_TO_BUS_DEPTH.remove();
                    } else {
                        BUS_TO_BUS_DEPTH.set(depth);
                    }
                }
            } else if (AwsArnUtils.isArnFor(arn, "events", EventBridgeResourceType.API_DESTINATION.stem())) {
                deliverToApiDestination(target, payload, eventJson, region, ruleArn);
            } else if (AwsArnUtils.isArnFor(arn, "appsync")) {
                if (appSyncTargetInvoker == null) {
                    throw new AwsException("ServiceNotAvailableException", "AppSync delivery is not available.", 400);
                }
                appSyncTargetInvoker.invoke(target, payload, ruleArn, regionResolver.getAccountId());
            } else {
                LOG.warnv("EventBridge: unsupported target ARN type: {0}", arn);
            }
        } catch (JacksonException e) {
            throw new UncheckedIOException(JacksonExceptions.asIOException(e));
        }
    }

    /**
     * A deleted function has no policy left to allow the rule, so EventBridge reports a target without a role as
     * refused, not as missing.
     */
    private void invokeFunction(Target target, String arn, String payload) {
        try {
            lambdaService.invokeArn(arn, payload.getBytes(), InvocationType.Event);
        } catch (AwsException e) {
            if (target.getRoleArn() != null || !"ResourceNotFoundException".equals(e.getErrorCode())) {
                throw e;
            }
            String action = IamAuthorizedActions.actionFor("lambda", "Invoke");
            throw new AwsException("AccessDeniedException", AccessDeniedMessages.notAuthorized(EVENTS_PRINCIPAL,
                    action, arn, PolicyType.RESOURCE_BASED_POLICY.noAllow(action)), 403);
        }
    }

    private void deliverToRedshiftData(Target target, String targetArn, String eventJson, String ruleArn) {
        if (serviceRegistry != null && !serviceRegistry.isServiceEnabled("redshift-data")) {
            throw new AwsException("ServiceNotAvailableException", "Service redshift-data is not enabled.", 400);
        }
        RedshiftDataParameters parameters = target.getRedshiftDataParameters();
        if (redshiftDataService == null || parameters == null) {
            LOG.warnv("EventBridge Redshift target missing Redshift Data service or parameters: {0}", targetArn);
            return;
        }

        AwsArnUtils.Arn arn = AwsArnUtils.parse(targetArn);
        String fallbackRegion = regionResolver == null ? null : regionResolver.getRegion();
        String targetRegion = AwsArnUtils.regionOrDefault(targetArn, fallbackRegion);
        String ruleAccount = regionResolver != null && regionResolver.getAccountId() != null
                ? regionResolver.getAccountId()
                : arn.accountId();
        RedshiftDataTargetSubmitter.Statement statement = new RedshiftDataTargetSubmitter.Statement(
                parameters.getDatabase(), parameters.getDbUser(), parameters.getSecretManagerArn(),
                parameters.getSql(), parameters.getSqls(), parameters.getStatementName(), parameters.getWithEvent());
        // EventBridge assumes the target's role, so the role has to trust events.amazonaws.com.
        redshiftSubmitter.submit(targetArn, statement, target.getRoleArn(), ruleAccount, targetRegion,
                value -> resolveDynamicParameter(value, eventJson),
                permissions -> redshiftTargetAuthorizer.refusal(EVENTS_PRINCIPAL, target.getRoleArn(), ruleAccount,
                        ruleArn, permissions));
    }

    /** A target parameter's value: what the event has at the path it is, or the value itself when it is no path. */
    private String resolveDynamicParameter(String value, String eventJson) {
        if (value == null || !DYNAMIC_PARAMETER_PATH.matcher(value).matches()) {
            return value;
        }
        JsonNode node = extractNode(value, eventJson);
        if (node.isMissingNode()) {
            throw new AwsException("ValidationException", "Cannot resolve target parameter path: " + value, 400);
        }
        if (node.isNull()) {
            throw new AwsException("ValidationException", "Target parameter path resolved to null: " + value, 400);
        }
        return node.isString() ? JsonNodes.asText(node) : node.toString();
    }

    /**
     * AWS maps an ECS target's (input-transformed) payload 1-to-1 onto the RunTask
     * {@code TaskOverride} structure. Floci's override model only carries
     * {@code containerOverrides}, so that member is parsed out and passed through; a
     * payload that isn't the input-transformed shape (no Input/InputPath/InputTransformer
     * configured) or isn't parseable as JSON launches the task without overrides, matching
     * the documented no-override case rather than failing the whole delivery.
     */
    private void deliverToEcsRunTask(Target target, String payload, boolean inputOverridden, String region,
                                     String ruleArn) {
        EcsParameters ecs = target.getEcsParameters();
        List<ContainerOverride> containerOverrides = List.of();
        JsonNode containerOverridesNode = null;
        if (inputOverridden) {
            try {
                JsonNode node = objectMapper.readTree(payload).path("containerOverrides");
                containerOverrides = ecsJsonHandler.parseContainerOverrides(node);
                containerOverridesNode = node;
            } catch (Exception e) {
                LOG.warnv("EventBridge ECS target {0} InputTransformer output is not a valid TaskOverride, "
                        + "launching without container overrides: {1}", target.getArn(), e.getMessage());
            }
        }
        // The revision checked is the one run, though another is registered in between.
        String taskDefinition = ecsService.taskDefinitionArn(ecs.getTaskDefinitionArn(), region)
                .orElse(ecs.getTaskDefinitionArn());
        int count = ecs.getTaskCount() != null ? ecs.getTaskCount() : 1;
        LaunchType launchType = parseLaunchType(ecs.getLaunchType());
        String ruleAccount = ruleAccount(ruleArn);
        targetAccess.requireSameAccount(ruleArn, ruleAccount, target.getArn(), "The ECS cluster " + target.getArn()
                + " is another account's: EventBridge runs tasks in no cluster of another account.");
        targetAccess.requireAllowed(ruleArn, ruleAccount, target.getArn(), target.getRoleArn(), "ecs:RunTask",
                ecsRunTaskRequest(target, taskDefinition, count, launchType, "eventbridge", containerOverridesNode),
                region);
        RunTaskRequest request = EcsService.runTaskRequest(
                target.getArn(),
                taskDefinition,
                count,
                launchType,
                ecs.getGroup(),
                "eventbridge",
                containerOverrides,
                ecsNetworkConfiguration(ecs.getNetworkConfiguration()));
        request.setCapacityProviderStrategy(
                EcsJsonHandler.parseCapacityProviderStrategy(ecs.getCapacityProviderStrategy()));
        request.setPlatformVersion(ecs.getPlatformVersion());
        request.setReferenceId(ecs.getReferenceId());
        request.setEnableExecuteCommand(Boolean.TRUE.equals(ecs.getEnableExecuteCommand()));
        request.setEnableECSManagedTags(Boolean.TRUE.equals(ecs.getEnableECSManagedTags()));
        request.setPropagateTags(ecs.getPropagateTags());
        request.setTags(EcsJsonHandler.parseTagMap(ecs.getTags(), "Key", "Value"));
        ecsService.runTask(request, region);
    }

    /** The RunTask request {@link #deliverToEcsRunTask} makes, in the ECS API's camelCase form. */
    private ObjectNode ecsRunTaskRequest(Target target, String taskDefinition, int count, LaunchType launchType,
                                         String startedBy, JsonNode containerOverrides) {
        ObjectNode request = objectMapper.createObjectNode();
        request.put("cluster", target.getArn());
        request.put("taskDefinition", taskDefinition);
        request.put("count", count);
        if (launchType != null) {
            request.put("launchType", launchType.name());
        }
        request.put("startedBy", startedBy);
        if (containerOverrides != null && !containerOverrides.isMissingNode()) {
            request.putObject("overrides").set("containerOverrides", containerOverrides);
        }
        // The ECS model's NetworkConfiguration clashes with this package's, so both are qualified.
        io.floci.aws.services.eventbridge.model.NetworkConfiguration network =
                target.getEcsParameters().getNetworkConfiguration();
        if (network != null && network.getAwsvpcConfiguration() != null) {
            io.floci.aws.services.eventbridge.model.AwsVpcConfiguration vpc = network.getAwsvpcConfiguration();
            ObjectNode awsvpc = request.putObject("networkConfiguration").putObject("awsvpcConfiguration");
            if (vpc.getSubnets() != null) {
                awsvpc.set("subnets", objectMapper.valueToTree(vpc.getSubnets()));
            }
            if (vpc.getSecurityGroups() != null) {
                awsvpc.set("securityGroups", objectMapper.valueToTree(vpc.getSecurityGroups()));
            }
            if (vpc.getAssignPublicIp() != null) {
                awsvpc.put("assignPublicIp", vpc.getAssignPublicIp());
            }
        }
        // The members the run also takes, as a RunTask request carries them, so the target's role is asked for the
        // tags, the capacity providers and the execute-command and managed-tag switches the run uses.
        EcsParameters ecs = target.getEcsParameters();
        if (ecs.getGroup() != null) {
            request.put("group", ecs.getGroup());
        }
        if (ecs.getPlatformVersion() != null) {
            request.put("platformVersion", ecs.getPlatformVersion());
        }
        if (ecs.getReferenceId() != null) {
            request.put("referenceId", ecs.getReferenceId());
        }
        request.put("enableExecuteCommand", Boolean.TRUE.equals(ecs.getEnableExecuteCommand()));
        request.put("enableECSManagedTags", Boolean.TRUE.equals(ecs.getEnableECSManagedTags()));
        if (ecs.getPropagateTags() != null) {
            request.put("propagateTags", ecs.getPropagateTags());
        }
        List<CapacityProviderStrategyItem> strategy =
                EcsJsonHandler.parseCapacityProviderStrategy(ecs.getCapacityProviderStrategy());
        if (strategy != null) {
            request.set("capacityProviderStrategy", objectMapper.valueToTree(strategy));
        }
        Map<String, String> tags = EcsJsonHandler.parseTagMap(ecs.getTags(), "Key", "Value");
        if (!tags.isEmpty()) {
            ArrayNode tagArray = request.putArray("tags");
            tags.forEach((key, value) -> tagArray.addObject().put("key", key).put("value", value));
        }
        return request;
    }

    private static LaunchType parseLaunchType(String launchType) {
        if (launchType == null || launchType.isBlank()) {
            return null;
        }
        try {
            return LaunchType.valueOf(launchType);
        } catch (IllegalArgumentException e) {
            LOG.warnv("EventBridge: unsupported ECS LaunchType: {0}", launchType);
            return null;
        }
    }

    private static io.floci.aws.services.ecs.model.NetworkConfiguration ecsNetworkConfiguration(
            io.floci.aws.services.eventbridge.model.NetworkConfiguration source) {
        if (source == null || source.getAwsvpcConfiguration() == null) {
            return null;
        }
        io.floci.aws.services.eventbridge.model.AwsVpcConfiguration sourceVpc = source.getAwsvpcConfiguration();
        io.floci.aws.services.ecs.model.AwsVpcConfiguration targetVpc =
                new io.floci.aws.services.ecs.model.AwsVpcConfiguration();
        targetVpc.setSubnets(sourceVpc.getSubnets());
        targetVpc.setSecurityGroups(sourceVpc.getSecurityGroups());
        targetVpc.setAssignPublicIp(sourceVpc.getAssignPublicIp());

        io.floci.aws.services.ecs.model.NetworkConfiguration target =
                new io.floci.aws.services.ecs.model.NetworkConfiguration();
        target.setAwsvpcConfiguration(targetVpc);
        return target;
    }

    String applyInputPath(String inputPath, String eventJson) {
        if (inputPath == null || "$".equals(inputPath)) {
            return eventJson;
        }
        JsonNode selected = extractNode(inputPath, eventJson);
        return selected.isMissingNode() || selected.isNull() ? eventJson : selected.toString();
    }

    String applyInputTransformer(InputTransformer transformer, String eventJson, String ruleArn, Instant receivedAt) {
        String template = transformer.getInputTemplate();
        if (template == null) {
            return eventJson;
        }
        Map<String, JsonNode> resolved = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : transformer.getInputPathsMap().entrySet()) {
            resolved.put(e.getKey(), extractNode(e.getValue(), eventJson));
        }
        if (template.contains("<" + RESERVED_VARIABLES)) {
            resolved.putAll(reservedVariables(eventJson, ruleArn, receivedAt));
        }
        StringBuilder out = new StringBuilder(template.length() + 32);
        // A text template is one quoted string, or several on lines of their own
        boolean textTemplate = template.stripLeading().startsWith("\"");
        boolean inString = false;
        for (int i = 0; i < template.length(); i++) {
            char c = template.charAt(i);
            if (c == '<') {
                int close = template.indexOf('>', i + 1);
                if (close >= 0) {
                    String name = template.substring(i + 1, close);
                    if (resolved.containsKey(name)) {
                        JsonNode node = resolved.get(name);
                        out.append(inString ? valueInString(name, node, textTemplate) : jsonValue(node));
                        i = close;
                        continue;
                    }
                }
                out.append(c);
                continue;
            }
            if (c == '"' && !isEscaped(template, i)) {
                inString = !inString;
            }
            out.append(c);
        }
        return out.toString();
    }

    /** "Predefined variables" in the EventBridge user guide: they need no path, and a path cannot replace them. */
    private Map<String, JsonNode> reservedVariables(String eventJson, String ruleArn, Instant receivedAt) {
        Map<String, JsonNode> variables = new LinkedHashMap<>();
        if (AwsArnUtils.isArn(ruleArn)) {
            variables.put(RESERVED_VARIABLES + "rule-arn", StringNode.valueOf(ruleArn));
            variables.put(RESERVED_VARIABLES + "rule-name",
                    StringNode.valueOf(AwsArnUtils.parse(ruleArn).resourceId()));
        }
        variables.put(RESERVED_VARIABLES + "event.ingestion-time",
                StringNode.valueOf(receivedAt.truncatedTo(ChronoUnit.SECONDS).toString()));
        JsonNode event = extractNode("$", eventJson);
        variables.put(RESERVED_VARIABLES + "event.json", event);
        JsonNode envelope = event.deepCopy();
        if (envelope instanceof ObjectNode fields) {
            fields.remove("detail");
        }
        variables.put(RESERVED_VARIABLES + "event", envelope);
        return variables;
    }

    // JSON representation for a value-position placeholder: strings quoted+escaped, objects/arrays/
    // numbers/bools/null literal JSON. A path the event lacks gives an empty string, which keeps the output JSON.
    private String jsonValue(JsonNode node) {
        return node == null || node.isMissingNode() ? "\"\"" : node.toString();
    }

    /**
     * A variable inside a quoted string. Only a string in a JSON template is escaped, and only a text template takes the
     * quotes out of an object or array, so either can render input that is not JSON.
     */
    private static String valueInString(String name, JsonNode node, boolean textTemplate) {
        if (node.isMissingNode()) {
            return "";
        }
        if (node.isObject() || node.isArray()) {
            String json = node.toString();
            return textTemplate && !name.startsWith(RESERVED_VARIABLES) ? json.replace("\"", "") : json;
        }
        if (textTemplate || !node.isString()) {
            return JsonNodes.documentText(node);
        }
        String quoted = node.toString();
        return quoted.substring(1, quoted.length() - 1);
    }

    private static String requireJson(String input) {
        try {
            InputTransformerValidation.requireJson(input);
            return input;
        } catch (JacksonException e) {
            throw new InvalidInputException(input);
        }
    }

    /** What an input transformer made of an event is not JSON: no target gets it, and its dead letter holds it. */
    static final class InvalidInputException extends AwsException {
        private final String input;

        InvalidInputException(String input) {
            super(INVALID_JSON, "Invalid input for target.", 400);
            this.input = input;
        }

        String input() {
            return input;
        }
    }

    private static boolean isEscaped(String s, int i) {
        int backslashes = 0;
        for (int j = i - 1; j >= 0 && s.charAt(j) == '\\'; j--) {
            backslashes++;
        }
        return (backslashes & 1) == 1;
    }

    JsonNode extractNode(String jsonPath, String eventJson) {
        if (jsonPath == null || eventJson == null) {
            return MissingNode.getInstance();
        }
        try {
            return nodeAt(objectMapper.readTree(eventJson), jsonPath.startsWith("$") ? jsonPath.substring(1) : jsonPath);
        } catch (Exception e) {
            LOG.warnv("Failed to extract JSONPath {0}: {1}", jsonPath, e.getMessage());
            return MissingNode.getInstance();
        }
    }

    /** The value at {@code path} under {@code node}; {@code [*]} gives the array of what each element has there. */
    private JsonNode nodeAt(JsonNode node, String path) {
        int wildcard = path.indexOf(EVERY_ELEMENT);
        if (wildcard < 0) {
            return node.at(toPointer(path));
        }
        JsonNode array = node.at(toPointer(path.substring(0, wildcard)));
        if (!array.isArray()) {
            return MissingNode.getInstance();
        }
        String rest = path.substring(wildcard + EVERY_ELEMENT.length());
        ArrayNode values = objectMapper.createArrayNode();
        for (JsonNode element : array) {
            JsonNode value = nodeAt(element, rest);
            if (rest.contains(EVERY_ELEMENT) && value.isArray()) {
                value.forEach(values::add);
            } else if (!value.isMissingNode()) {
                values.add(value);
            }
        }
        return values;
    }

    private static String toPointer(String path) {
        return path.replace("~", "~0").replace("/", "~1")
                .replaceAll("\\[(\\d+)\\]", "/$1").replace('.', '/');
    }

    String extractJsonPath(String jsonPath, String eventJson) {
        JsonNode node = extractNode(jsonPath, eventJson);
        if (node.isMissingNode() || node.isNull()) {
            return null;
        }
        return node.isString() ? JsonNodes.asText(node) : node.toString();
    }

    private Map<String, String> parametersFromBatchPayload(String payload) {
        Map<String, String> parameters = new LinkedHashMap<>();
        if (payload == null || payload.isBlank()) {
            return parameters;
        }
        try {
            JsonNode node = objectMapper.readTree(payload);
            JsonNode parametersNode = node.path("Parameters");
            if (parametersNode.isObject()) {
                parametersNode.properties().iterator().forEachRemaining(entry -> {
                    JsonNode value = entry.getValue();
                    parameters.put(entry.getKey(), value.isString() ? JsonNodes.asText(value) : value.toString());
                });
            }
        } catch (Exception e) {
            LOG.debugv("EventBridge Batch payload is not a JSON object with Parameters: {0}", e.getMessage());
        }
        return parameters;
    }

    /**
     * The EventBridge User Guide ("Sending and receiving events between AWS accounts in Amazon EventBridge"): "If a
     * receiver account sets up a rule that sends events received from a sender account on to a third account, these
     * events are not sent to the third account."
     */
    private static boolean sendsOnToAThirdAccount(String eventAccount, String ruleAccount, String busArn) {
        AwsArnUtils.Arn bus = AwsArnUtils.parse(busArn);
        return !eventAccount.isBlank() && ruleAccount != null && !eventAccount.equals(ruleAccount)
                && AwsArnUtils.isForeignAccount(bus, ruleAccount) && AwsArnUtils.isForeignAccount(bus, eventAccount);
    }

    /** The account of the rule {@code ruleArn}, or the request's when the delivery names no rule. */
    private String ruleAccount(String ruleArn) {
        if (ruleArn != null && AwsArnUtils.isArn(ruleArn)) {
            return AwsArnUtils.parse(ruleArn).accountId();
        }
        return regionResolver == null ? null : regionResolver.getAccountId();
    }

    /** A state machine's ARN, which may end in a version number or an alias name. */
    private static boolean isStateMachineArn(String arn) {
        return AwsArnUtils.isArnFor(arn, "states", StepFunctionsResourceType.STATE_MACHINE.stem());
    }

    // Failures are thrown, not just logged, so TargetDispatcher can retry the retryable ones and dead-letter the rest.
    private void deliverToApiDestination(Target target, String payload, String eventJson, String region,
                                         String ruleArn) {
        if (eventBridgeService == null) {
            LOG.warnv("EventBridge API Destination target missing EventBridge service: {0}", target.getArn());
            return;
        }
        String arn = target.getArn();
        ApiDestination destination = eventBridgeService.findApiDestinationByArn(arn, region);
        if (destination == null) {
            throw new AwsException("ResourceNotFoundException", "API destination " + arn + " does not exist.", 400);
        }
        targetAccess.requireApiDestination(ruleArn, ruleAccount(ruleArn), arn, target.getRoleArn(),
                AwsArnUtils.regionOrDefault(arn, region));
        acquireRatePermit(destination);

        Connection connection = eventBridgeService.findConnectionByArn(destination.getConnectionArn(), region);

        String rawUrl = destination.getInvocationEndpoint();
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new AwsException("InvalidParameterException",
                    "API destination " + destination.getName() + " has no InvocationEndpoint.", 400);
        }

        HttpParameters httpParameters = target.getHttpParameters();
        JsonNode authNode = readAuthParameters(connection);
        ConnectionHttpParameters connectionParameters = invocationHttpParameters(authNode);

        // The connection's parameters are applied last so a target cannot override what the connection configures
        Map<String, String> queryParams = new LinkedHashMap<>();
        if (httpParameters != null && httpParameters.getQueryStringParameters() != null) {
            httpParameters.getQueryStringParameters().forEach(
                    (name, value) -> queryParams.put(name, resolveDynamicParameter(value, eventJson)));
        }
        queryParams.putAll(connectionParameters.queryStringParameters());
        List<String> pathValues = httpParameters == null || httpParameters.getPathParameterValues() == null
                ? List.of()
                : httpParameters.getPathParameterValues().stream()
                        .map(value -> resolveDynamicParameter(value, eventJson))
                        .toList();
        String resolvedUrl = appendQueryParameters(substitutePathParameters(rawUrl, pathValues), queryParams);

        URI uri = parseDeliveryUri(resolvedUrl);

        Map<String, String> headers = new LinkedHashMap<>();
        if (httpParameters != null && httpParameters.getHeaderParameters() != null) {
            httpParameters.getHeaderParameters().forEach(
                    (name, value) -> putHeader(headers, name, resolveDynamicParameter(value, eventJson)));
        }
        connectionParameters.headers().forEach((name, value) -> putHeader(headers, name, value));
        applyConnectionAuth(connection, authNode, headers);

        String method = destination.getHttpMethod() != null ? destination.getHttpMethod().toUpperCase() : "POST";
        boolean hasBody = "POST".equals(method) || "PUT".equals(method) || "PATCH".equals(method);
        if (hasBody && !containsHeader(headers, "Content-Type")) {
            headers.put("Content-Type", "application/json; charset=utf-8");
        }
        String body = hasBody
                ? mergeBodyParameters(payload, connectionParameters.bodyParameters())
                : null;

        HttpRequest request;
        try {
            HttpRequest.Builder requestBuilder = HttpRequest.newBuilder()
                    .uri(uri)
                    .timeout(Duration.ofSeconds(5));
            applyHeaders(requestBuilder, headers);
            requestBuilder.method(method, hasBody
                    ? HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)
                    : HttpRequest.BodyPublishers.noBody());
            request = requestBuilder.build();
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidParameterException", "The request to " + describe(uri)
                    + " is not valid (" + e.getClass().getSimpleName() + ").", 400);
        }

        Answer response = send(request, body, uri);
        LOG.debugv("API Destination {0} response status: {1}", destination.getName(), response.statusCode());
        requireDelivered(response);
    }

    // AWS words the failure with the endpoint's answer and calls a 5xx UNKNOWN. TargetDispatcher retries that code
    // and a 429; any other non-2xx is permanent.
    private static void requireDelivered(Answer response) {
        int status = response.statusCode();
        if (status / 100 == 2) {
            return;
        }
        String failure = "ApiDestination returned HTTP status " + status;
        String answer = attributeText(response.body());
        String retryAfter = Objects.requireNonNullElse(response.retryAfter(), "");
        if (status == 429) {
            throw new EndpointAnswerException("ThrottlingException", failure, answer, 429, retryAfter);
        }
        if (status >= 500 || RETRIED_CLIENT_ERRORS.contains(status)) {
            throw new EndpointAnswerException(UNKNOWN_ERROR, failure, answer, 502, retryAfter);
        }
        throw new EndpointAnswerException("InvalidParameterException", failure, answer, 400, retryAfter);
    }

    /** An endpoint's answer is for the dead letter alone: it may repeat the connection's secret, so no log has it. */
    static final class EndpointAnswerException extends AwsException {
        private static final Pattern SECONDS = Pattern.compile("-?\\d{1,9}");

        private final String failure;
        private final String retryAfter;

        EndpointAnswerException(String errorCode, String failure, String answer, int httpStatus, String retryAfter) {
            super(errorCode, failure + " with payload: " + answer, httpStatus);
            this.failure = failure;
            this.retryAfter = retryAfter.strip();
        }

        /** The wait that the Retry-After header asks for: negative to stop, zero when there is none to read. */
        Duration retryAfter(Instant now) {
            if (SECONDS.matcher(retryAfter).matches()) {
                return Duration.ofSeconds(Long.parseLong(retryAfter));
            }
            try {
                Instant date = Instant.from(DateTimeFormatter.RFC_1123_DATE_TIME.parse(retryAfter));
                return date.isAfter(now) ? Duration.between(now, date) : Duration.ZERO;
            } catch (DateTimeException e) {
                return Duration.ZERO;
            }
        }

        String withoutAnswer() {
            return failure;
        }
    }

    // The start of an endpoint's answer, with every character SQS refuses replaced: a long or binary answer must not
    // cost the dead letter that quotes it.
    private static String attributeText(String answer) {
        String start = answer.substring(0, Math.min(answer.length(), MAX_QUOTED_ANSWER));
        StringBuilder text = new StringBuilder(start.length());
        start.codePoints().forEach(c -> text.appendCodePoint(XmlCharacters.allowed(c) ? c : 0xFFFD));
        return text.toString();
    }

    private record Answer(int statusCode, String body, String retryAfter) {
    }

    private Answer send(HttpRequest request, String body, URI uri) {
        try {
            if (forwardedHeaders != null && forwardedHeaders.carriesAny(request.headers().map().keySet())) {
                PinnedHttpClient.Response response = PinnedHttpClient.send(request,
                        body == null ? null : body.getBytes(StandardCharsets.UTF_8), httpClient.sslContext(),
                        forwardedHeaders);
                return new Answer(response.statusCode(), new String(response.body(),
                        OutboundHttpClient.charset(response.header("Content-Type"))), response.header("Retry-After"));
            }
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            return new Answer(response.statusCode(), response.body(),
                    response.headers().firstValue("Retry-After").orElse(null));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AwsException("ServiceUnavailableException", "Interrupted while calling " + describe(uri), 503);
        } catch (IOException e) {
            throw new AwsException("ServiceUnavailableException", "Could not reach " + describe(uri) + ": "
                    + e.getClass().getSimpleName(), 503);
        }
    }

    // Of an OAuth token request. TargetDispatcher retries a 429 and a 5xx; any other non-2xx is permanent.
    private static void requireSuccess(int status, String what, URI uri) {
        if (status / 100 == 2) {
            return;
        }
        if (status == 429) {
            throw new AwsException("ThrottlingException", what + " was throttled by " + describe(uri), 429);
        }
        if (status >= 500) {
            throw new AwsException("ServiceUnavailableException",
                    what + " got HTTP " + status + " from " + describe(uri), 502);
        }
        throw new AwsException("InvalidParameterException",
                what + " got HTTP " + status + " from " + describe(uri), 400);
    }

    // Fixed one-second window per destination; an event over the limit is throttled and retried with backoff
    void acquireRatePermit(ApiDestination destination) {
        Integer limit = destination.getInvocationRateLimitPerSecond();
        if (limit == null) {
            return;
        }
        long nowSecond = Instant.now().getEpochSecond();
        // Windows of deleted or idle destinations would otherwise pile up, so stale ones are swept once the map grows
        if (rateWindows.size() > MAX_IDLE_RATE_WINDOWS) {
            rateWindows.values().removeIf(stale -> nowSecond - stale.second() > 1);
        }
        // The whole check-and-count runs inside compute, which is atomic per key and also against the sweep above,
        // so no delivery can keep counting on a window that was removed from the map
        boolean[] allowed = new boolean[1];
        rateWindows.compute(destination.getArn(), (key, current) -> {
            RateWindow window = current == null || current.second() != nowSecond ? new RateWindow(nowSecond, 0) : current;
            if (window.used() >= limit) {
                return window;
            }
            allowed[0] = true;
            return new RateWindow(nowSecond, window.used() + 1);
        });
        if (!allowed[0]) {
            throw new AwsException("ThrottlingException", "API destination " + destination.getName()
                    + " exceeded its InvocationRateLimitPerSecond of " + limit + ".", 429);
        }
    }

    private record RateWindow(long second, int used) {
    }

    // Only substitutes '*' inside the path: a user-supplied value must not be able to change the host, query or fragment.
    static String substitutePathParameters(String url, List<String> values) {
        if (values == null || values.isEmpty()) {
            return url;
        }
        int authorityStart = url.indexOf("://");
        int pathStart = authorityStart < 0 ? -1 : url.indexOf('/', authorityStart + 3);
        if (pathStart < 0) {
            return url;
        }
        int pathEnd = url.length();
        for (int i = pathStart; i < url.length(); i++) {
            char c = url.charAt(i);
            if (c == '?' || c == '#') {
                pathEnd = i;
                break;
            }
        }
        StringBuilder path = new StringBuilder(url.substring(pathStart, pathEnd));
        int valueIndex = 0;
        int star = path.indexOf("*");
        while (star >= 0 && valueIndex < values.size()) {
            String value = values.get(valueIndex++);
            String encoded = value == null ? "" : URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
            path.replace(star, star + 1, encoded);
            star = path.indexOf("*", star + encoded.length());
        }
        return url.substring(0, pathStart) + path + url.substring(pathEnd);
    }

    static String appendQueryParameters(String url, Map<String, String> queryParams) {
        if (queryParams.isEmpty()) {
            return url;
        }
        // The query must precede any fragment, otherwise the parameters become part of the fragment and never reach the server
        int fragmentStart = url.indexOf('#');
        String base = fragmentStart < 0 ? url : url.substring(0, fragmentStart);
        String fragment = fragmentStart < 0 ? "" : url.substring(fragmentStart);
        StringBuilder sb = new StringBuilder(base);
        if (!base.contains("?")) {
            sb.append('?');
        } else if (!base.endsWith("?") && !base.endsWith("&")) {
            sb.append('&');
        }
        boolean first = true;
        for (Map.Entry<String, String> entry : queryParams.entrySet()) {
            if (!first) {
                sb.append('&');
            }
            first = false;
            sb.append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8))
                    .append('=')
                    .append(URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8));
        }
        return sb.append(fragment).toString();
    }

    // Throws a permanent error when the URL is unsafe to call; its message never carries the URL, which may hold secrets
    private URI parseDeliveryUri(String url) {
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidParameterException", "The resolved URL is not a valid URI.", 400);
        }
        String scheme = uri.getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            throw new AwsException("InvalidParameterException", "Unsupported URL scheme " + scheme + ".", 400);
        }
        String host = uri.getHost();
        if (host == null) {
            throw new AwsException("InvalidParameterException", "The resolved URL has no valid host.", 400);
        }
        try {
            SsrfProtection.rejectMetadataAddresses(InetAddress.getAllByName(host), host);
        } catch (UnknownHostException expected) {
            // httpClient.send reports the resolution failure itself. DNS is resolved again at send time,
            // so rebinding remains a residual risk: the JDK HttpClient cannot pin the address that was checked
        } catch (IOException e) {
            throw new AwsException("InvalidParameterException",
                    "Refusing to call " + describe(uri) + ": " + e.getMessage(), 400);
        }
        return uri;
    }

    private static String describe(URI uri) {
        String port = uri.getPort() >= 0 ? ":" + uri.getPort() : "";
        return uri.getScheme() + "://" + uri.getHost() + port + (uri.getRawPath() != null ? uri.getRawPath() : "");
    }

    private JsonNode readAuthParameters(Connection connection) {
        if (connection.getAuthParameters() == null) {
            return MissingNode.getInstance();
        }
        try {
            return objectMapper.readTree(connection.getAuthParameters());
        } catch (JacksonException e) {
            LOG.warnv("Failed to parse authParameters of connection {0}: {1}",
                    connection.getName(), e.getOriginalMessage());
            return MissingNode.getInstance();
        }
    }

    /**
     * The parameters a connection adds to a request it authorizes, with its authorization among the headers.
     * Callers apply them over their own: on a conflict, the connection's value wins.
     */
    public ConnectionHttpParameters connectionHttpParameters(String connectionArn, String region) {
        return connectionHttpParameters(eventBridgeService.findConnectionByArn(connectionArn, region));
    }

    public ConnectionHttpParameters connectionHttpParameters(Connection connection) {
        JsonNode authNode = readAuthParameters(connection);
        ConnectionHttpParameters parameters = invocationHttpParameters(authNode);
        applyConnectionAuth(connection, authNode, parameters.headers());
        return parameters;
    }

    /** What finds the connections a request names and the secret each one stores its credentials in, reading only. */
    public StoredResourceArns storedResourceArns() {
        return eventBridgeService;
    }

    private static ConnectionHttpParameters invocationHttpParameters(JsonNode authNode) {
        JsonNode invocationHttp = authNode.path("InvocationHttpParameters");
        return new ConnectionHttpParameters(readKeyValues(invocationHttp.path("HeaderParameters")),
                readKeyValues(invocationHttp.path("QueryStringParameters")),
                readKeyValues(invocationHttp.path("BodyParameters")));
    }

    public record ConnectionHttpParameters(Map<String, String> headers, Map<String, String> queryStringParameters,
                                           Map<String, String> bodyParameters) {
    }

    private static Map<String, String> readKeyValues(JsonNode params) {
        Map<String, String> result = new LinkedHashMap<>();
        for (JsonNode param : params) {
            String key = JsonNodes.asText(param.path("Key"), null);
            String value = JsonNodes.asText(param.path("Value"), null);
            if (key != null && value != null) {
                result.put(key, value);
            }
        }
        return result;
    }

    // Header names are case-insensitive: a later value replaces an earlier one that differs only by case
    private static void putHeader(Map<String, String> headers, String name, String value) {
        headers.keySet().removeIf(existing -> existing.equalsIgnoreCase(name));
        headers.put(name, value);
    }

    private static boolean containsHeader(Map<String, String> headers, String name) {
        return headers.keySet().stream().anyMatch(name::equalsIgnoreCase);
    }

    private static void applyHeaders(HttpRequest.Builder requestBuilder, Map<String, String> headers) {
        for (Map.Entry<String, String> header : headers.entrySet()) {
            String name = header.getKey();
            if (RESTRICTED_HEADERS.contains(name.toLowerCase())) {
                LOG.debugv("API Destination header {0} is managed by the HTTP client; skipping", name);
                continue;
            }
            try {
                requestBuilder.header(name, header.getValue());
            } catch (IllegalArgumentException e) {
                LOG.warnv("API Destination header {0} is not valid; skipping", name);
            }
        }
    }

    private String mergeBodyParameters(String payload, Map<String, String> bodyParams) {
        String body = payload != null ? payload : "";
        if (bodyParams.isEmpty()) {
            return body;
        }
        try {
            JsonNode parsed = body.isBlank() ? objectMapper.createObjectNode() : objectMapper.readTree(body);
            if (!(parsed instanceof ObjectNode objectNode)) {
                LOG.debug("API Destination body is not a JSON object; connection BodyParameters not applied");
                return body;
            }
            bodyParams.forEach(objectNode::put);
            return objectMapper.writeValueAsString(objectNode);
        } catch (JacksonException e) {
            LOG.debugv("API Destination body is not JSON; connection BodyParameters not applied: {0}",
                    e.getOriginalMessage());
            return body;
        }
    }

    // Throws when the Connection needs an Authorization that cannot be obtained, so the event is never sent unauthenticated
    private void applyConnectionAuth(Connection connection, JsonNode authNode, Map<String, String> headers) {
        String authType = connection.getAuthorizationType();
        if (authType == null) {
            return;
        }
        switch (authType) {
            case "BASIC" -> {
                JsonNode basic = authNode.path("BasicAuthParameters");
                if (!basic.isMissingNode()) {
                    putHeader(headers, "Authorization", basicAuthorization(
                            JsonNodes.asText(basic.path("Username"), ""), JsonNodes.asText(basic.path("Password"), "")));
                }
            }
            case "API_KEY" -> {
                JsonNode apiKey = authNode.path("ApiKeyAuthParameters");
                String name = JsonNodes.asText(apiKey.path("ApiKeyName"), null);
                String value = JsonNodes.asText(apiKey.path("ApiKeyValue"), null);
                if (name != null && value != null) {
                    putHeader(headers, name, value);
                }
            }
            case "OAUTH_CLIENT_CREDENTIALS" ->
                    putHeader(headers, "Authorization", fetchOAuthAuthorization(authNode.path("OAuthParameters")));
            default -> LOG.warnv("Unsupported connection authorization type: {0}", authType);
        }
    }

    private static String basicAuthorization(String user, String password) {
        return "Basic " + Base64.getEncoder().encodeToString(
                (user + ":" + password).getBytes(StandardCharsets.UTF_8));
    }

    // RFC 6749 client-credentials exchange; returns "<token_type> <access_token>" and throws when no token is obtained
    private String fetchOAuthAuthorization(JsonNode oauth) {
        String endpoint = JsonNodes.asText(oauth.path("AuthorizationEndpoint"), null);
        if (endpoint == null || endpoint.isBlank()) {
            throw new AwsException("InvalidParameterException", "The OAuth connection has no AuthorizationEndpoint.", 400);
        }
        JsonNode oauthHttp = oauth.path("OAuthHttpParameters");
        String method = JsonNodes.asText(oauth.path("HttpMethod"), "POST").toUpperCase();
        boolean hasBody = !"GET".equals(method);

        URI uri = parseDeliveryUri(appendQueryParameters(endpoint,
                readKeyValues(oauthHttp.path("QueryStringParameters"))));

        Map<String, String> headers = readKeyValues(oauthHttp.path("HeaderParameters"));
        if (!containsHeader(headers, "Authorization")) {
            JsonNode client = oauth.path("ClientParameters");
            headers.put("Authorization", basicAuthorization(
                    JsonNodes.asText(client.path("ClientID"), ""), JsonNodes.asText(client.path("ClientSecret"), "")));
        }
        if (hasBody && !containsHeader(headers, "Content-Type")) {
            headers.put("Content-Type", "application/x-www-form-urlencoded");
        }

        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "client_credentials");
        form.putAll(readKeyValues(oauthHttp.path("BodyParameters")));
        StringBuilder formBody = new StringBuilder();
        for (Map.Entry<String, String> entry : form.entrySet()) {
            if (!formBody.isEmpty()) {
                formBody.append('&');
            }
            formBody.append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8))
                    .append('=')
                    .append(URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8));
        }

        HttpRequest request;
        try {
            HttpRequest.Builder requestBuilder = HttpRequest.newBuilder()
                    .uri(uri)
                    .timeout(Duration.ofSeconds(5));
            applyHeaders(requestBuilder, headers);
            requestBuilder.method(method, hasBody
                    ? HttpRequest.BodyPublishers.ofString(formBody.toString(), StandardCharsets.UTF_8)
                    : HttpRequest.BodyPublishers.noBody());
            request = requestBuilder.build();
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidParameterException", "The OAuth token request to " + describe(uri)
                    + " is not valid (" + e.getClass().getSimpleName() + ").", 400);
        }

        Answer response = send(request, hasBody ? formBody.toString() : null, uri);
        requireSuccess(response.statusCode(), "The OAuth token request", uri);
        String accessToken;
        String tokenType;
        try {
            JsonNode token = objectMapper.readTree(response.body());
            accessToken = JsonNodes.asText(token.path("access_token"), null);
            tokenType = JsonNodes.asText(token.path("token_type"), "Bearer");
        } catch (JacksonException e) {
            throw new AwsException("InvalidParameterException",
                    "The OAuth token response from " + describe(uri) + " is not JSON.", 400);
        }
        if (accessToken == null || accessToken.isBlank()) {
            throw new AwsException("InvalidParameterException",
                    "The OAuth token response from " + describe(uri) + " has no access_token.", 400);
        }
        return tokenType + " " + accessToken;
    }
}
