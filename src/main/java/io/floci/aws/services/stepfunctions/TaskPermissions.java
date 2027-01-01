package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsSdkActions;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PassedRoleLookups;
import io.floci.aws.core.common.RequestChecks;
import io.floci.aws.core.common.RequestConditionSpelling;
import io.floci.aws.core.common.RequestResources;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.dynamodb.DynamoDbConditionKeys;
import io.floci.aws.services.dynamodb.DynamoDbStoredResourceArns;
import io.floci.aws.services.dynamodb.DynamoDbTableNames;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.services.eventbridge.EventBridgeService;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.s3.S3ConditionKeys;
import io.floci.aws.services.s3.S3ObjectActions;
import io.floci.aws.services.s3.S3ResourceArns;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.stepfunctions.LambdaTaskAuthorizer.Permission;
import io.floci.aws.services.stepfunctions.model.StateMachine;
import jakarta.ws.rs.core.MultivaluedMap;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * What a task's call to its integrated service needs from IAM. A request that names no resource
 * needs no permission here: the integrated service refuses it with its own validation error.
 *
 * @param deniedError the error a refused permission fails the task with ({@link RefusedTaskError})
 * @param permissions the actions the call performs
 * @param operation   the operation the call is, as {@code <namespace>:<Operation>}, whose requests its
 *                    service makes to another as the role, on what the records of the resources it acts on
 *                    hold ({@link IamAuthorizedActions#heldUses}), the role needs as well; null where the
 *                    integration names none
 * @param request     the request the call sends for {@code operation}, by which the role also needs to have
 *                    its service create the service-linked roles it creates where the account has none yet
 *                    ({@code CreatedServiceLinkedRoles.due}); null where it creates none
 */
record TaskPermissions(String deniedError, List<Permission> permissions, String operation, JsonNode request) {

    private static final Logger LOG = Logger.getLogger(TaskPermissions.class);
    private static final String ANY_RESOURCE = "*";
    private static final String PUBLISH = IamAuthorizedActions.actionFor("sns", "Publish");
    private static final String PUT_OBJECT = IamAuthorizedActions.actionFor("s3", "PutObject");
    static final String RESULT_WRITER_SUCCEEDED = "SUCCEEDED_0.json";
    static final String RESULT_WRITER_FAILED = "FAILED_0.json";
    static final String RESULT_WRITER_MANIFEST = "manifest.json";
    private static final String DYNAMODB_OPTIMIZED_PREFIX = "DynamoDB.";
    private static final String DYNAMODB_SDK_PREFIX = "DynamoDb.";
    private static final String REDSHIFT_DATA_PREFIX = "RedshiftData.";
    private static final String RDS_DATA_PREFIX = "RdsData.";
    private static final String ECS_OPTIMIZED_PREFIX = "ECS.";
    private static final String ECS_SDK_PREFIX = "Ecs.";
    private static final String EMR_PREFIX = "EMR.";
    private static final String EMR_SERVERLESS_PREFIX = "EmrServerless.";
    private static final String LAMBDA_PREFIX = "Lambda.";
    private static final String SECRETS_MANAGER_PREFIX = "SecretsManager.";
    private static final String PUT_EVENTS = "events:PutEvents";
    private static final String PUT_EVENTS_ACTION = IamAuthorizedActions.actionFor("events", "PutEvents");
    private static final Set<String> DYNAMODB_OPTIMIZED =
            Set.of("putItem", "getItem", "deleteItem", "updateItem", "scan");
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String SCHEDULER_PREFIX = "Scheduler.";
    private static final String CLOUDFORMATION_PREFIX = "CloudFormation.";
    private static final String HTTP_PREFIX = "States.Http.";
    private static final String CONNECTION_REFUSED = "Events.ConnectionResource.AccessDenied";
    private static final String CONNECTION_REFUSED_CAUSE =
            "No permissions to call RetrieveConnectionCredentials on the connection resource.";
    private static final String SFN_SDK_PREFIX = "Sfn.";
    private static final String NESTED_PREFIX = "StepFunctions.";
    private static final Set<String> SCHEDULER = Set.of("createSchedule", "updateSchedule", "deleteSchedule");
    private static final Set<String> SFN_SDK = Set.of("startExecution", "startSyncExecution", "sendTaskSuccess",
            "sendTaskFailure", "describeMapRun");

    TaskPermissions(String deniedError, List<Permission> permissions) {
        this(deniedError, permissions, null, null);
    }

    /** These permissions, for a call that is {@code operation} ({@link #operation}). */
    TaskPermissions madeAs(String operation) {
        return madeAs(operation, null);
    }

    /** These permissions, for a call that is {@code operation} sending {@code request} ({@link #request}). */
    TaskPermissions madeAs(String operation, JsonNode request) {
        return new TaskPermissions(deniedError, permissions, operation, request);
    }

    /**
     * How the task fails when its role is refused {@code permission}, for {@code reason}. An HTTP task whose role may
     * not use the connection fails with an error of EventBridge's, whose text names neither the role nor its policies,
     * as the check http-task-role-without-retrieve-connection-credentials-rejected of
     * aws/aws-emulator-evaluation-suite records it.
     *
     * @param permission the refused one, or null for a request the task's service makes to another as the role
     */
    AslExecutor.FailStateException failure(Permission permission, String reason) {
        if (permission != null && deniedError.startsWith(HTTP_PREFIX)
                && AwsArnUtils.isArnFor(permission.resourceArn(), "events")) {
            LOG.debugv("The connection of an HTTP task is refused: {0}", reason);
            return new AslExecutor.FailStateException(CONNECTION_REFUSED, CONNECTION_REFUSED_CAUSE);
        }
        return new AslExecutor.FailStateException(deniedError, reason);
    }

    /** The permissions of an integration whose errors have this prefix ({@link RefusedTaskError#of}). */
    static TaskPermissions accessDenied(String errorPrefix, List<Permission> permissions) {
        return new TaskPermissions(RefusedTaskError.of(errorPrefix), permissions);
    }

    /**
     * What finds the resources of a control task's request, reading only.
     *
     * @param cloudFormation the stack or stack set a CloudFormation request names by its name, whose id CloudFormation
     *                       minted; without it one is the ARN its format gives the name, its id open
     * @param secrets        the secret a Secrets Manager request names, random suffix included; without it a secret is
     *                       the ARN its format gives the name
     * @param states         the state machine or activity whose task a callback's token names; without it a token
     *                       names nothing
     * @param scheduler      the schedule group a Scheduler request naming none acts on, Scheduler's default; without
     *                       it such a request's group is open
     * @param events         the secret an HTTP task's connection stores its credentials in; without it the secret's
     *                       permissions are not asked for
     * @param s3             the ACL an object has whatever a PutObject names; without it an object has none such
     */
    record ControlServices(StoredResourceArns cloudFormation, StoredResourceArns secrets,
                           StoredResourceArns states, StoredResourceArns scheduler, StoredResourceArns events,
                           StoredResourceArns s3) {

        ControlServices(StoredResourceArns cloudFormation, StoredResourceArns secrets, StoredResourceArns states,
                        StoredResourceArns scheduler, StoredResourceArns events) {
            this(cloudFormation, secrets, states, scheduler, events, null);
        }
    }

    /**
     * What finds what a task's request names beyond the resources it is checked on, as a direct request's is found,
     * reading only.
     *
     * @param roles  the roles IAM holds by name, an instance profile's roles and an ECS task definition's
     * @param tables the DynamoDB table of a name in the state machine's Region, null for none, whose partition key a
     *               request's {@code dynamodb:LeadingKeys} are read by; without it a request offers none
     * @param spellings the namespace's registered member spelling and execution defaults, or none without it
     * @param keys   the condition keys the same request made directly gives each of its checks, such as
     *               {@code ecs:cluster} on an {@code ecs:RunTask} naming its cluster by name; without it a
     *               check has only its own, the tags it carries and the keys its request's members give
     */
    record RequestLookups(PassedRoleLookups roles, Function<String, TableDefinition> tables,
                          Function<String, RequestConditionSpelling> spellings, CheckKeys keys) {

        /** Finds nothing: a role given by name is the account's of that name, a resource holding roles holds none. */
        static final RequestLookups NONE = new RequestLookups(new PassedRoleLookups(null, List.of()), null);

        RequestLookups {
            Objects.requireNonNull(roles);
        }

        RequestLookups(PassedRoleLookups roles, Function<String, TableDefinition> tables) {
            this(roles, tables, null, null);
        }

        RequestLookups(PassedRoleLookups roles, Function<String, TableDefinition> tables, CheckKeys keys) {
            this(roles, tables, null, keys);
        }

        RequestConditionSpelling spelling(String operation) {
            return spellings == null ? null : spellings.apply(operation);
        }

        TableDefinition table(String name) {
            return tables == null || name == null ? null : tables.apply(name);
        }

        /**
         * The sets of condition keys {@code check}, one of the checks of a request in {@code owner}'s Region, has. A
         * request naming something its service refuses to read, such as a DynamoDB table name shorter than three
         * characters, gives the check its own keys alone, as {@link TaskPermissions#dynamoDbTable} reads such a name as
         * naming no table: the integration answers the call.
         */
        List<Map<String, List<String>>> contexts(String operation, SentRequest request, AwsArnUtils.Arn owner,
                                                 RequestChecks.Check check) {
            if (keys == null) {
                return List.of(check.context());
            }
            try {
                return keys.of(operation, request, owner.region(), owner.accountId(), check);
            } catch (AwsException expected) {
                LOG.debugv("The {0} request names what its service refuses: {1}", operation, expected.getMessage());
                return List.of(check.context());
            }
        }
    }

    /**
     * The sets of condition keys the same request for {@code operation} made directly gives {@code check}, one of
     * its checks, in {@code region} of {@code accountId}: the keys the request carries for it and its own, its
     * resource's aside.
     */
    @FunctionalInterface
    interface CheckKeys {
        List<Map<String, List<String>>> of(String operation, SentRequest request, String region, String accountId,
                                           RequestChecks.Check check);
    }

    /** The permissions of a mapped integration, or nothing for one that is not checked. */
    static Optional<TaskPermissions> of(StatesIntegration integration, JsonNode input, StateMachine machine) {
        return of(integration, input, machine, null);
    }

    /**
     * The permissions of a mapped integration, or nothing for one that is not checked.
     *
     * @param redshiftData finds the workgroup or the session target a Data API request names; without it a
     *                     workgroup is any workgroup and a session names nothing
     */
    static Optional<TaskPermissions> of(StatesIntegration integration, JsonNode input, StateMachine machine,
                                        StoredResourceArns redshiftData) {
        return of(integration, input, machine, redshiftData, null, false);
    }

    /**
     * The permissions of a mapped integration, or nothing for one that is not checked.
     *
     * @param redshiftData finds the workgroup or the session target a Data API request names; without it a
     *                     workgroup is any workgroup and a session names nothing
     * @param ecs          finds the task definition revision a reference resolves to and the default cluster, reading
     *                     only; without it a family names any revision and a request naming no cluster any cluster
     * @param callback     whether the state's resource ended in {@code .waitForTaskToken}, which {@code integration}
     *                     no longer shows: EMR and EMR Serverless have no such form, so theirs stays unsupported
     */
    static Optional<TaskPermissions> of(StatesIntegration integration, JsonNode input, StateMachine machine,
                                        StoredResourceArns redshiftData, StoredResourceArns ecs, boolean callback) {
        return of(integration, input, machine, redshiftData, ecs, callback,
                new ControlServices(null, null, null, null, null));
    }

    /**
     * The permissions of a mapped integration, or nothing for one that is not checked.
     *
     * @param redshiftData finds the workgroup or the session target a Data API request names; without it a
     *                     workgroup is any workgroup and a session names nothing
     * @param ecs          finds the task definition revision a reference resolves to and the default cluster, reading
     *                     only; without it a family names any revision and a request naming no cluster any cluster
     * @param callback     whether the state's resource ended in {@code .waitForTaskToken}, which {@code integration}
     *                     no longer shows: EMR and EMR Serverless have no such form, so theirs stays unsupported
     * @param control      finds what a control task's request names
     */
    static Optional<TaskPermissions> of(StatesIntegration integration, JsonNode input, StateMachine machine,
                                        StoredResourceArns redshiftData, StoredResourceArns ecs, boolean callback,
                                        ControlServices control) {
        return of(integration, input, machine, redshiftData, ecs, callback, control, RequestLookups.NONE);
    }

    /**
     * The permissions of a mapped integration, or nothing for one that is not checked, for a task whose calls run in
     * the account of {@code machine}, which a {@code Credentials} role may have moved from the state machine's own.
     *
     * @param redshiftData   finds the workgroup or the session target a Data API request names; without it a
     *                       workgroup is any workgroup and a session names nothing
     * @param ecs            finds the task definition revision a reference resolves to and the default cluster,
     *                       reading only; without it a family names any revision and a request naming no cluster any
     *                       cluster
     * @param callback       whether the state's resource ended in {@code .waitForTaskToken}, which
     *                       {@code integration} no longer shows: EMR and EMR Serverless have no such form, so theirs
     *                       stays unsupported
     * @param control        finds what a control task's request names
     * @param lookups        finds what a request names beyond its resources
     */
    static Optional<TaskPermissions> of(StatesIntegration integration, JsonNode input, StateMachine machine,
                                        StoredResourceArns redshiftData, StoredResourceArns ecs, boolean callback,
                                        ControlServices control, RequestLookups lookups) {
        if (integration.isSdkService("scheduler") && SCHEDULER.contains(integration.api())) {
            return Optional.of(scheduler(integration.api(), input, machine, control.scheduler(), lookups));
        }
        if (integration.isSdkService("cloudformation") && servedByCloudFormation(integration.api())) {
            return Optional.of(cloudFormation(AslExecutor.capitalizeFirst(integration.api()), input, machine,
                    control.cloudFormation(), lookups));
        }
        if (integration.is("http", "invoke")) {
            return Optional.of(httpInvoke(input, machine, control.events()));
        }
        if (integration.isSdk("ec2", "describeRegions")) {
            return Optional.of(ec2DescribeRegions(input, machine, lookups));
        }
        if (integration.isSdkService("lambda") && SdkManagementTaskInvoker.supports(integration)) {
            return Optional.of(lambdaSdk(integration.api(), input, machine, lookups));
        }
        if (integration.isSdkService("secretsmanager") && SdkManagementTaskInvoker.supports(integration)) {
            return Optional.of(accessDenied(SECRETS_MANAGER_PREFIX,
                    namedChecks("secretsmanager:" + AslExecutor.capitalizeFirst(integration.api()), input,
                            machine, control.secrets(), lookups)));
        }
        if (integration.isSdkService("sfn") && SFN_SDK.contains(integration.api())) {
            return Optional.of(sfnSdk(AslExecutor.capitalizeFirst(integration.api()), input, machine, control.states(),
                    lookups));
        }
        if (integration.isAnySuffix("states", "startExecution")) {
            return Optional.of(nestedStartExecution(input, machine, lookups));
        }
        if (integration.isAnySuffix("ecs", "runTask")
                && (integration.suffix().isEmpty() || ".sync".equals(integration.suffix()))) {
            return Optional.of(accessDenied(ECS_OPTIMIZED_PREFIX, ecs("RunTask", input, machine, ecs, lookups)));
        }
        if (integration.isSdkService("ecs") && SdkManagementTaskInvoker.supports(integration)) {
            return Optional.of(accessDenied(ECS_SDK_PREFIX,
                    ecs(AslExecutor.capitalizeFirst(integration.api()), input, machine, ecs, lookups)));
        }
        if (!callback && integration.isOptimizedService("elasticmapreduce") && EmrTaskInvoker.serves(integration)) {
            return Optional.of(emr(integration.api(), input, machine, lookups));
        }
        if (!callback && integration.isOptimizedService("emr-serverless")
                && EmrServerlessTaskInvoker.serves(integration)) {
            return Optional.of(emrServerless(integration.api(), input, machine, lookups));
        }
        if (!callback && SageMakerTaskInvoker.serves(integration)) {
            return Optional.of(sageMaker(SageMakerTaskInvoker.BASE_ERROR, integration, input, machine, lookups));
        }
        if (SageMakerTaskInvoker.servesRuntime(integration)) {
            return Optional.of(sageMaker(SageMakerTaskInvoker.RUNTIME_BASE_ERROR, integration, input, machine, lookups));
        }
        if (integration.is("sqs", "sendMessage")) {
            return Optional.of(sqsSendMessage("SQS.", input, machine));
        }
        if (integration.isSdk("sqs", "sendMessage")) {
            return Optional.of(sqsSendMessage("Sqs.", input, machine));
        }
        if (integration.is("sns", "publish")) {
            return Optional.of(snsPublish("SNS.", input));
        }
        if (integration.isSdk("sns", "publish")) {
            return Optional.of(snsPublish("Sns.", input));
        }
        if (integration.is("events", "putEvents")) {
            return Optional.of(eventsPutEvents(input, machine, lookups));
        }
        if (integration.isOptimizedService("dynamodb") && DYNAMODB_OPTIMIZED.contains(integration.api())) {
            return Optional.of(dynamoDbOptimized(integration.api(), input, machine, lookups));
        }
        if (integration.isSdkService("dynamodb")) {
            return Optional.of(dynamoDbSdk(AslExecutor.capitalizeFirst(integration.api()), input, machine, lookups));
        }
        if (integration.is("s3", "putObject") || integration.isSdk("s3", "putObject")) {
            return Optional.of(s3PutObject(input, machine, control.s3(), lookups));
        }
        if (integration.isSdkService("redshiftdata") && integration.suffix().isEmpty()) {
            return Optional.of(redshiftData(AslExecutor.capitalizeFirst(integration.api()), input, machine,
                    redshiftData, lookups));
        }
        if (integration.isSdkService("rdsdata") && "executeStatement".equals(integration.api())) {
            return Optional.of(rdsData(AslExecutor.capitalizeFirst(integration.api()), input, machine, lookups));
        }
        return Optional.empty();
    }

    private static TaskPermissions sqsSendMessage(String errorPrefix, JsonNode input, StateMachine machine) {
        String queueUrl = named(input.path("QueueUrl"));
        if (queueUrl == null) {
            return accessDenied(errorPrefix, List.of());
        }
        AwsArnUtils.Arn owner = AwsArnUtils.parse(machine.getStateMachineArn());
        return accessDenied(errorPrefix, List.of(new Permission(
                IamAuthorizedActions.actionFor("sqs", "SendMessage"),
                SqsService.queueArn(queueUrl, owner.partition(), owner.region(), owner.accountId()))));
    }

    /**
     * What {@code Publish} sends to, read as its handler reads the members and in the order
     * {@code SnsService.publish} takes them: a phone number before a topic, and a topic before a target.
     * Sending an SMS has no resource to check. A value that is not an SNS ARN reaches nothing, as the
     * lookups need the ARN a topic or an endpoint is stored under, so SNS answers it. A refusal is SNS's
     * {@code AuthorizationError}, which its SDKs raise as {@code AuthorizationErrorException}.
     */
    private static TaskPermissions snsPublish(String errorPrefix, JsonNode input) {
        if (JsonNodes.asText(input.path("PhoneNumber"), null) != null) {
            return accessDenied(errorPrefix, List.of(new Permission(PUBLISH, ANY_RESOURCE)));
        }
        String topicArn = JsonNodes.asText(input.path("TopicArn"), null);
        String resourceArn = topicArn != null ? topicArn : JsonNodes.asText(input.path("TargetArn"), null);
        if (!AwsArnUtils.isArnFor(resourceArn, "sns")) {
            return accessDenied(errorPrefix, List.of());
        }
        return accessDenied(errorPrefix, List.of(new Permission(PUBLISH, resourceArn)));
    }

    /**
     * One permission for each entry, on the bus it reaches, read as {@code PutEvents}' handler reads the member: an
     * entry naming none goes to the default bus. An entry that is not an object or whose member is a malformed ARN
     * reaches no bus, so EventBridge answers it. A bus named by its ARN is the one of that ARN's account and Region
     * ({@link EventBridgeService#eventBusArn}), whose own policy then decides for another account. EventBridge
     * authorizes each entry on its own, as a direct request's are, so each permission carries the condition keys its
     * entry alone gives ({@link IamConditionContextResolver#requestConditionsOfEntries}: {@code events:source},
     * {@code events:detail-type}), and a policy allowing one source does not let an entry of another through beside
     * it. Entries reaching the same bus with the same keys need one permission.
     */
    private static TaskPermissions eventsPutEvents(JsonNode input, StateMachine machine, RequestLookups lookups) {
        AwsArnUtils.Arn owner = AwsArnUtils.parse(machine.getStateMachineArn());
        Set<Permission> permissions = new LinkedHashSet<>();
        JsonNode entries = input.path("Entries");
        if (entries.isArray()) {
            RequestConditionSpelling spelling = lookups.spelling(PUT_EVENTS);
            List<Map<String, List<String>>> entryKeys = IamConditionContextResolver.requestConditionsOfEntries(
                    PUT_EVENTS, input, spelling);
            // Never the whole request's keys for an entry, which would let one allowed source carry another. Not
            // reachable while the table gives PutEvents its Entries list: an array of entries makes the input an
            // object, and the table then reads one set for each entry, objects or not.
            if (entryKeys.size() != entries.size()) {
                throw new IllegalStateException("The request condition key table reads no PutEvents entry list");
            }
            for (int i = 0; i < entries.size(); i++) {
                JsonNode entry = entries.get(i);
                if (!entry.isObject()) {
                    continue;
                }
                Map<String, List<String>> keys = entryKeys.get(i);
                EventBridgeService.eventBusArn(JsonNodes.asText(entry.path("EventBusName"), null), owner.partition(),
                        owner.region(), owner.accountId())
                        .ifPresent(bus -> permissions.add(new Permission(PUT_EVENTS_ACTION, bus, keys)));
            }
        }
        return accessDenied("EventBridge.", List.copyOf(permissions));
    }

    /**
     * The action on the table the request names, as the request-resources table reads it, with the condition keys a
     * direct request offers ({@link #dynamoDbConditionKeys}), or nothing for a request naming none, which DynamoDB
     * answers.
     */
    private static TaskPermissions dynamoDbOptimized(String api, JsonNode input, StateMachine machine,
                                                     RequestLookups lookups) {
        String operation = "dynamodb:" + AslExecutor.capitalizeFirst(api);
        String action = IamAuthorizedActions.actionFor("dynamodb", AslExecutor.capitalizeFirst(api));
        AwsArnUtils.Arn owner = AwsArnUtils.parse(machine.getStateMachineArn());
        List<Map<String, List<String>>> contexts = dynamoDbConditionKeys(action, input, owner.region(), lookups);
        return accessDenied(DYNAMODB_OPTIMIZED_PREFIX, RequestResources.ofBody(operation, input, owner.partition(),
                owner.region(), owner.accountId(), null).stream()
                .filter(AwsArnUtils::isArn)
                .flatMap(resource -> contexts.stream().map(context -> new Permission(action, resource, context)))
                .toList()).madeAs(operation);
    }

    /**
     * The DynamoDB condition keys a direct request for {@code action} offers: {@code dynamodb:LeadingKeys} by the
     * partition key of the table it acts on ({@link DynamoDbConditionKeys#requestTable}), which a table DynamoDB does
     * not have leaves out, {@code dynamodb:Attributes} and {@code dynamodb:Select}, and those the generated table reads
     * from one member of the request, such as a single-item write's {@code dynamodb:ReturnValues}.
     */
    private static List<Map<String, List<String>>> dynamoDbConditionKeys(String action, JsonNode request,
                                                                         String region, RequestLookups lookups) {
        String table = DynamoDbConditionKeys.requestTable(action, request);
        return List.of(DynamoDbConditionKeys.extract(action, request,
                table == null ? null : dynamoDbTable(StringNode.valueOf(table), region, lookups)).conditionKeys());
    }

    /** The table a name or an ARN in {@code region} names; null when it names none DynamoDB has. */
    private static TableDefinition dynamoDbTable(JsonNode reference, String region, RequestLookups lookups) {
        String name = named(reference);
        if (name == null) {
            return null;
        }
        try {
            return lookups.table(DynamoDbTableNames.resolveWithRegion(name.trim(), region).name());
        } catch (AwsException expected) {
            LOG.debugv("The DynamoDB table {0} names no table: {1}", name, expected.getMessage());
            return null;
        }
    }

    /**
     * The check a direct request of the operation gets, as the request-resources table reads it: one whose request's
     * parts each take an action (a transaction's items, each PartiQL statement) by each part's action on what it names,
     * with the keys the generated table gives such a part, and anything else by its action on the resources it
     * names, every table of a batch. A request whose parts name nothing, or a value that is not an ARN where the
     * request names a resource by one, reaches nothing, so DynamoDB answers it. Each check offers the condition keys
     * the same direct request's does: a part's its own, a batch's each table's its entry gives, and any other
     * request's its whole body gives ({@link #dynamoDbConditionKeys}).
     */
    private static TaskPermissions dynamoDbSdk(String operation, JsonNode input, StateMachine machine,
                                               RequestLookups lookups) {
        AwsArnUtils.Arn owner = AwsArnUtils.parse(machine.getStateMachineArn());
        String namedAs = "dynamodb:" + operation;
        String action = IamAuthorizedActions.actionFor("dynamodb", operation);
        if (RequestResources.checkedByParts(namedAs)) {
            List<Permission> permissions = new ArrayList<>();
            for (RequestResources.Target target : RequestResources.targetsOfBody(namedAs, input, owner.partition(),
                    owner.region(), owner.accountId(), DynamoDbStoredResourceArns.STATEMENTS)) {
                Map<String, List<String>> context = target.element() == null
                        ? Map.copyOf(dynamoDbConditionKeys(target.action(), input, owner.region(), lookups).getFirst())
                        : Map.copyOf(DynamoDbConditionKeys.partConditionKeys(target.action(), operation,
                                target.element(), input, lookups::table, owner.region()));
                target.resources().stream()
                        .filter(resource -> ANY_RESOURCE.equals(resource) || AwsArnUtils.isArn(resource))
                        .forEach(resource -> permissions.add(new Permission(target.action(), resource, context)));
            }
            return accessDenied(DYNAMODB_SDK_PREFIX, permissions).madeAs(namedAs, input);
        }
        if (DynamoDbConditionKeys.batchTables(namedAs, input) != null) {
            List<Permission> permissions = new ArrayList<>();
            DynamoDbConditionKeys.batchTableRequests(namedAs, input).forEach((reference, single) -> {
                Map<String, List<String>> context = Map.copyOf(DynamoDbConditionKeys.extract(namedAs, single,
                        dynamoDbTable(StringNode.valueOf(reference), owner.region(), lookups)).conditionKeys());
                RequestResources.ofBody(namedAs, single, owner.partition(), owner.region(), owner.accountId(), null)
                        .stream().filter(AwsArnUtils::isArn)
                        .forEach(resource -> permissions.add(new Permission(action, resource, context)));
            });
            return accessDenied(DYNAMODB_SDK_PREFIX, permissions).madeAs(namedAs, input);
        }
        List<String> named = RequestResources.ofBody(namedAs, input, owner.partition(), owner.region(),
                owner.accountId(), null);
        List<String> checkedOn = named.isEmpty() ? List.of(ANY_RESOURCE) : named;
        List<Map<String, List<String>>> contexts = input.isObject()
                ? dynamoDbConditionKeys(namedAs, input, owner.region(), lookups) : List.of(Map.of());
        // What the same request made directly also needs (RequestChecks): the tags a CreateTable sends, as condition
        // keys of its own action, merged with DynamoDB's, and dynamodb:TagResource on the table it creates.
        // It may need its own action on another resource too: an UpdateTable changing a replica needs
        // dynamodb:UpdateTable on the table in the replica's Region, and an UpdateTimeToLive its own in the Region of
        // each replica.
        List<Permission> direct = input.isObject() ? requestChecks(namedAs, input, machine,
                DynamoDbStoredResourceArns.reading(lookups::table), lookups) : List.of();
        Predicate<Permission> own = check -> check.action().equals(action) && checkedOn.contains(check.resourceArn());
        List<Map<String, List<String>>> tagContexts = direct.stream().filter(own)
                .map(Permission::conditionKeys).distinct().toList();
        List<Map<String, List<String>>> merged = tagContexts.isEmpty() ? contexts : contexts.stream()
                .flatMap(context -> tagContexts.stream().map(tags -> {
                    Map<String, List<String>> both = new LinkedHashMap<>(context);
                    both.putAll(tags);
                    return Map.copyOf(both);
                }))
                .distinct()
                .toList();
        List<Permission> permissions = new ArrayList<>(checkedOn.stream()
                .filter(resource -> ANY_RESOURCE.equals(resource) || AwsArnUtils.isArn(resource))
                .flatMap(resource -> merged.stream().map(context -> new Permission(action, resource, context)))
                .toList());
        direct.stream().filter(own.negate()).forEach(permissions::add);
        return accessDenied(DYNAMODB_SDK_PREFIX, permissions).madeAs(namedAs, input);
    }

    /**
     * The checks the same {@code PutObject} request made directly gets ({@link #requestChecks}): {@code s3:PutObject}
     * on the object, in the state machine's partition (the authorizer moves it to the bucket's own), and what the
     * request sets beside it, such as {@code s3:PutObjectAcl} for an {@code ACL} or {@code s3:PutObjectTagging} for
     * {@code Tagging}, each with the condition keys its headers would carry. A request naming no bucket or key is
     * answered by the integration.
     */
    private static TaskPermissions s3PutObject(JsonNode input, StateMachine machine, StoredResourceArns s3,
                                               RequestLookups lookups) {
        String bucket = JsonNodes.asText(input.path("Bucket"), "");
        String key = JsonNodes.asText(input.path("Key"), null);
        if (bucket.isBlank() || key == null) {
            return accessDenied("S3.", List.of());
        }
        return accessDenied("S3.", requestChecks("s3:PutObject", input, machine, s3, lookups));
    }

    /**
     * What a Distributed Map's {@code ItemReader} needs to read one object: {@code s3:GetObject} on it, or
     * {@code s3:GetObjectVersion} offering {@code s3:versionid} when the reader names a {@code VersionId}, as S3
     * checks a direct read of a version. A request naming no bucket or key needs nothing, and is answered by the
     * reader or by S3.
     */
    static List<Permission> itemReaderGetObject(String bucket, String key, String versionId, StateMachine machine) {
        if (bucket == null || bucket.isBlank() || key == null) {
            return List.of();
        }
        String action = S3ObjectActions.forVersion(IamAuthorizedActions.actionFor("s3", "GetObject"), versionId);
        return List.of(new Permission(action, s3ObjectArn(machine, bucket, key),
                S3ObjectActions.versionConditions(action, versionId)));
    }

    /**
     * What a Distributed Map's {@code ItemReader} needs to list a bucket: {@code s3:ListBucket} on it, offering
     * {@code s3:prefix} when the request has a prefix, as a direct listing offers it. A request naming no bucket
     * needs nothing, and is answered by the reader or by S3.
     */
    static List<Permission> itemReaderListObjects(String bucket, String prefix, StateMachine machine) {
        if (bucket == null || bucket.isBlank()) {
            return List.of();
        }
        // The reader lists with ListObjectsV2 ("arn:aws:states:::s3:listObjectsV2"), checked as its action.
        return List.of(new Permission(IamAuthorizedActions.actionFor("s3", "ListObjectsV2"),
                s3BucketArn(machine, bucket),
                S3ConditionKeys.namedListing(prefix)));
    }

    /**
     * What a Distributed Map's {@code ResultWriter} needs to export: {@code s3:PutObject} on each object it writes,
     * all known before the first is. The failed file is written only when a child failed. A location naming no
     * bucket, or a prefix that is not a string, needs nothing, and is answered by the writer.
     *
     * @param location the resolved {@code Parameters} or {@code Arguments} of the writer
     */
    static List<Permission> resultWriterExport(JsonNode location, String mapRunId, boolean failedChildren,
                                               StateMachine machine) {
        String bucket = text(location.path("Bucket"));
        JsonNode prefix = location.path("Prefix");
        if (bucket == null || !(prefix.isMissingNode() || prefix.isString())) {
            return List.of();
        }
        String base = resultWriterBase(JsonNodes.asText(prefix, ""), mapRunId);
        List<String> files = failedChildren
                ? List.of(RESULT_WRITER_SUCCEEDED, RESULT_WRITER_FAILED, RESULT_WRITER_MANIFEST)
                : List.of(RESULT_WRITER_SUCCEEDED, RESULT_WRITER_MANIFEST);
        return files.stream()
                .map(file -> new Permission(PUT_OBJECT, s3ObjectArn(machine, bucket, base + file)))
                .toList();
    }

    /** The key every object of a Map run's export starts with: the run id keys it under the prefix given. */
    static String resultWriterBase(String prefix, String mapRunId) {
        return prefix.isEmpty() ? mapRunId + "/" : prefix + (prefix.endsWith("/") ? "" : "/") + mapRunId + "/";
    }

    /** A bucket's ARN in the state machine's partition: the authorizer moves it to the bucket's own. */
    private static String s3BucketArn(StateMachine machine, String bucket) {
        return S3ResourceArns.bucket(AwsArnUtils.parse(machine.getStateMachineArn()).partition(), bucket);
    }

    /** An object's ARN in the state machine's partition: the authorizer moves it to the bucket's own. */
    private static String s3ObjectArn(StateMachine machine, String bucket, String key) {
        return S3ResourceArns.object(AwsArnUtils.parse(machine.getStateMachineArn()).partition(), bucket, key);
    }

    /**
     * The check an EventBridge target of the Data API gets, on what the request names: its cluster, its workgroup
     * or its session's target, with the condition keys the same request made directly has, whose the session or the
     * statement it names is. An operation on no resource, as statement operations are in the service reference,
     * is checked on {@code *}. A request that names nothing it needs, or an operation the Data API does not
     * have, is answered by the service. A secret the request names is checked too; the temporary credentials the Data
     * API signs in with where it names none are checked by the service, as for any caller.
     */
    private static TaskPermissions redshiftData(String operation, JsonNode input, StateMachine machine,
                                                StoredResourceArns stored, RequestLookups lookups) {
        String namedAs = "redshift-data:" + operation;
        String action = IamAuthorizedActions.actionFor("redshift-data", operation);
        if (!input.isObject() || !RequestResources.reads(namedAs)) {
            return accessDenied(REDSHIFT_DATA_PREFIX, List.of());
        }
        AwsArnUtils.Arn owner = AwsArnUtils.parse(machine.getStateMachineArn());
        List<Permission> permissions = new ArrayList<>();
        Consumer<String> check = target -> lookups.contexts(namedAs, SentRequest.json(input), owner,
                        new RequestChecks.Check(action, target, Map.of()))
                .forEach(keys -> permissions.add(new Permission(action, target, Map.copyOf(keys))));
        if (RequestResources.actsOnNoResource(namedAs)) {
            check.accept(ANY_RESOURCE);
            return accessDenied(REDSHIFT_DATA_PREFIX, permissions);
        }
        for (String target : RequestResources.ofBody(namedAs, input, owner.partition(), owner.region(),
                owner.accountId(), stored)) {
            check.accept(target);
            // A secret named without its ARN has no resource to authorize against, and the Data API refuses it.
            String secret = text(input.path("SecretArn"));
            if (AwsArnUtils.isArn(secret)) {
                permissions.add(new Permission("secretsmanager:GetSecretValue", secret));
            }
        }
        return accessDenied(REDSHIFT_DATA_PREFIX, permissions);
    }

    /**
     * The checks the same Data API request made directly gets ({@link #requestChecks}): the operation's action on the
     * cluster it names and, as the Aurora user guide says the Data API reads the database's credentials as the caller
     * ("Data API transparently calls Secrets Manager, which allows (or denies) the user's request for the secret"),
     * {@code secretsmanager:GetSecretValue} on the secret it names. The members are read in either casing, as the
     * task's request is recased. A request naming no cluster is answered by the service.
     */
    private static TaskPermissions rdsData(String operation, JsonNode input, StateMachine machine,
                                           RequestLookups lookups) {
        return accessDenied(RDS_DATA_PREFIX, namedChecks("rds-data:" + operation,
                AslExecutor.recaseKeys(MAPPER, input, false), machine, null, lookups));
    }

    /**
     * The ECS call an API makes, checked as the same call made directly is ({@link #requestChecks}), on what its
     * request names, its members read in either casing as the integration recases them: {@code RunTask} on the
     * revision ECS resolves its task definition to, a family alone being its latest, and a service on the cluster the
     * request names, or the default one. {@code ListServices} acts on no resource type. The roles the call passes need
     * {@code iam:PassRole}: a task definition's task role and execution role, and a role override, which the CDK grants
     * for a {@code RunTask} task as well; and the tags a {@code RunTask} sends need {@code ecs:TagResource}, the call
     * itself being checked with them. A request that is no object, or that names nothing it can reach, is answered by
     * the service, whatever roles or tags it names.
     */
    private static List<Permission> ecs(String operation, JsonNode input, StateMachine machine,
                                        StoredResourceArns ecs, RequestLookups lookups) {
        return namedChecks("ecs:" + operation, AslExecutor.recaseKeys(MAPPER, input, false), machine, ecs, lookups);
    }

    /**
     * The checks the same request made directly needs, in the state machine's partition, Region and account
     * ({@link RequestChecks#of}): the operation's action on each resource the request names, {@code stored} finding the
     * ones only its service knows, or on any resource when it names none; {@code iam:PassRole} on each role it passes;
     * and the service's tagging action on what it creates, for the tags it carries, which the operation's own action
     * is checked with too where it takes them. Each is checked with every set of condition keys the same request gives
     * it ({@link RequestLookups#contexts}), such as {@code ecs:cluster}. An operation the table does not read needs
     * nothing here.
     */
    private static List<Permission> requestChecks(String operation, JsonNode request, StateMachine machine,
                                                  StoredResourceArns stored, RequestLookups lookups) {
        return requestChecks(operation, SentRequest.json(request), machine, stored, lookups);
    }

    /** The same checks of a JSON request or a Query request's form. */
    private static List<Permission> requestChecks(String operation, SentRequest request, StateMachine machine,
                                                  StoredResourceArns stored, RequestLookups lookups) {
        AwsArnUtils.Arn owner = AwsArnUtils.parse(machine.getStateMachineArn());
        return RequestChecks.of(operation, request, owner.partition(), owner.region(), owner.accountId(), stored,
                        lookups.roles(), null, lookups.spelling(operation)).stream()
                .flatMap(check -> lookups.contexts(operation, request, owner, check).stream()
                        .map(context -> new Permission(check.action(), check.resource(), Map.copyOf(context))))
                .toList();
    }

    /**
     * {@link #requestChecks}, for a request its service answers where it names nothing to check: one that is no
     * object, one naming no resource its operation acts on, {@code stored} finding the ones only its service knows,
     * and one of an operation the table does not read need nothing here. An operation that acts on no resource type is
     * checked on any resource.
     */
    private static List<Permission> namedChecks(String operation, JsonNode request, StateMachine machine,
                                                StoredResourceArns stored, RequestLookups lookups) {
        if (!request.isObject() || !RequestResources.reads(operation)) {
            return List.of();
        }
        AwsArnUtils.Arn owner = AwsArnUtils.parse(machine.getStateMachineArn());
        if (!RequestResources.actsOnNoResource(operation) && RequestResources.ofBody(operation, request,
                owner.partition(), owner.region(), owner.accountId(), stored).isEmpty()) {
            return List.of();
        }
        return requestChecks(operation, request, machine, stored, lookups);
    }

    /**
     * The EMR calls the API makes, in the order the Step Functions guide gives them
     * ({@link IamAuthorizedActions#stepFunctionsCalls}), each checked as the same call made directly is
     * ({@link #requestChecks}): a ByName API first lists the cluster's members ("At runtime the InstanceFleetId is
     * determined automatically by the service integration by calling ListInstanceFleets"). The integration finds the
     * cluster by {@code ClusterId} alone, and hands it to each call in the member that call names it by. A call acting
     * on no resource type, a {@code RunJobFlow}, is the task's own request whole: it passes the cluster's roles, which
     * need {@code iam:PassRole}, and needs {@code elasticmapreduce:AddTags} for the tags it sends, being checked with
     * them itself. A request naming no cluster is refused by the integration.
     */
    private static TaskPermissions emr(String api, JsonNode input, StateMachine machine, RequestLookups lookups) {
        String clusterId = text(input.path("ClusterId"));
        List<Permission> permissions = new ArrayList<>();
        for (String namedAs : IamAuthorizedActions.stepFunctionsCalls("elasticmapreduce", api)) {
            String operation = namedAs.substring(namedAs.indexOf(':') + 1);
            if (RequestResources.actsOnNoResource(namedAs)) {
                permissions.addAll(requestChecks(namedAs, input, machine, null, lookups));
                continue;
            }
            if (clusterId == null) {
                return accessDenied(EMR_PREFIX, List.of());
            }
            permissions.addAll(requestChecks(namedAs, emrRequest(operation, input, clusterId), machine, null, lookups));
        }
        return accessDenied(EMR_PREFIX, permissions);
    }

    /**
     * The checks the call cancelling a {@code .sync} task's job needs, {@code <namespace>:<Operation>} with the request
     * it sends, as the same call made directly does ({@link #requestChecks}): Step Functions makes it as the role the
     * task's calls run as. An operation the tables do not read needs nothing.
     */
    static List<Permission> cancelling(String operation, JsonNode request, StateMachine machine,
                                       StoredResourceArns stored, RequestLookups lookups) {
        return requestChecks(operation, request, machine, stored, lookups);
    }

    /**
     * {@code DescribeRegions}, checked as the vendored request resources check the same call made directly: it acts
     * on no resource type, so on any resource.
     */
    private static TaskPermissions ec2DescribeRegions(JsonNode input, StateMachine machine, RequestLookups lookups) {
        return accessDenied("Ec2.", namedChecks("ec2:DescribeRegions", input, machine, null, lookups));
    }

    /**
     * The EMR request the integration sends, as far as the tables read it: an {@code AddJobFlowSteps} request whole
     * ({@link EmrTaskInvoker#addStepRequest}), its step's {@code ExecutionRoleArn} included, and, for any other
     * operation, only the members naming the cluster.
     */
    private static JsonNode emrRequest(String operation, JsonNode input, String clusterId) {
        return switch (operation) {
            case "AddJobFlowSteps" -> EmrTaskInvoker.addStepRequest(input, clusterId);
            case "SetTerminationProtection", "TerminateJobFlows" -> {
                ObjectNode request = MAPPER.createObjectNode();
                request.putArray("JobFlowIds").add(clusterId);
                yield request;
            }
            default -> MAPPER.createObjectNode().put("ClusterId", clusterId);
        };
    }

    /**
     * The checks the request the integration sends EMR Serverless needs, as the same request made directly does
     * ({@link RequestChecks}), for each call the Step Functions guide gives the API
     * ({@link IamAuthorizedActions#stepFunctionsCalls}): its action on the application or job run it names,
     * {@code CreateApplication} on no resource; {@code iam:PassRole} on a job run's execution role; and
     * {@code emr-serverless:TagResource} on what a create or a job run tags, with the tags as condition keys of both. A
     * request missing an id the integration requires is refused by it.
     */
    private static TaskPermissions emrServerless(String api, JsonNode input, StateMachine machine,
                                                 RequestLookups lookups) {
        ObjectNode request = EmrServerlessTaskInvoker.apiRequest(api, input);
        if (!"createApplication".equals(api) && !request.has("applicationId")
                || "cancelJobRun".equals(api) && !request.has("jobRunId")) {
            return accessDenied(EMR_SERVERLESS_PREFIX, List.of());
        }
        List<Permission> permissions = new ArrayList<>();
        for (String operation : IamAuthorizedActions.stepFunctionsCalls("emr-serverless", api)) {
            permissions.addAll(requestChecks(operation, request, machine, null, lookups));
        }
        return accessDenied(EMR_SERVERLESS_PREFIX, permissions);
    }

    /**
     * The checks the same SageMaker request made directly gets ({@link #requestChecks}): its action on what it names,
     * {@code iam:PassRole} on the role a model, an endpoint configuration or a training job runs as, and
     * {@code sagemaker:AddTags} for the tags it sends. SageMaker models no access denied exception, so a refusal is
     * its SDK's base one.
     */
    private static TaskPermissions sageMaker(String deniedError, StatesIntegration integration, JsonNode input,
                                             StateMachine machine, RequestLookups lookups) {
        return new TaskPermissions(deniedError, input.isObject()
                ? requestChecks(AwsSdkActions.operation(integration.service(), integration.api()), input, machine, null,
                        lookups)
                : List.of());
    }

    /**
     * The check the same Scheduler request made directly gets ({@link #requestChecks}): its action on the schedule it
     * names, by its name and group, a group left out being the one {@code stored} gives as Scheduler's default, and
     * {@code iam:PassRole} on the role its target runs as, which the CDK grants. A schedule takes no tags. A request
     * naming no schedule is refused by Scheduler.
     */
    private static TaskPermissions scheduler(String api, JsonNode input, StateMachine machine,
                                             StoredResourceArns stored, RequestLookups lookups) {
        if (named(input.path("Name")) == null) {
            return accessDenied(SCHEDULER_PREFIX, List.of());
        }
        return accessDenied(SCHEDULER_PREFIX, requestChecks("scheduler:" + AslExecutor.capitalizeFirst(api), input,
                machine, stored, lookups));
    }

    /**
     * Every CloudFormation operation the vendored request resources read, which a direct request is checked as too;
     * one the handler does not serve is then its own {@code UnknownAction}.
     */
    private static boolean servedByCloudFormation(String api) {
        return RequestResources.reads("cloudformation:" + AslExecutor.capitalizeFirst(api));
    }

    /**
     * The checks the same call made directly gets ({@link #requestChecks}), read from the Query form the integration
     * sends ({@link AslExecutor#queryParams}), {@code stored} finding the stack or the stack set a name names. A
     * request naming none, one whose input is no object among them, is checked as a direct request naming none is. The
     * service role a stack operation names and a StackSet's administration role need {@code iam:PassRole}, and the
     * tags a stack or stack set operation sends need {@code cloudformation:TagResource}, the operation itself being
     * checked with them, as they do made directly.
     */
    private static TaskPermissions cloudFormation(String operation, JsonNode input, StateMachine machine,
                                                  StoredResourceArns stored, RequestLookups lookups) {
        MultivaluedMap<String, String> sent = AslExecutor.queryParams(input);
        sent.putSingle("Action", operation);
        return accessDenied(CLOUDFORMATION_PREFIX, requestChecks("cloudformation:" + operation,
                SentRequest.form(sent), machine, stored, lookups));
    }

    /**
     * The checks the Step Functions guide gives an HTTP Task's role
     * ({@link IamAuthorizedActions#stepFunctionsHttpChecks}: "Your state machine execution role must have the following
     * permissions for an HTTP Task to call an HTTPS API"),
     * each on what the task names of its type: the state machine, the resource the guide's policy scopes
     * {@code states:InvokeHTTPEndpoint} to, the connection the task authorizes its request with, and the secret
     * {@code events} finds the connection keeps its credentials in; a connection EventBridge does not hold has no
     * secret to ask for, and the integration answers it. Each condition key a check takes is read from the task's
     * field the guide gives it ({@code states:HTTPEndpoint} from {@code ApiEndpoint}). A request naming no endpoint is
     * refused by the integration.
     */
    private static TaskPermissions httpInvoke(JsonNode input, StateMachine machine, StoredResourceArns events) {
        if (text(input.path("ApiEndpoint")) == null) {
            return accessDenied(HTTP_PREFIX, List.of());
        }
        List<String> named = new ArrayList<>();
        named.add(machine.getStateMachineArn());
        String connection = text(input.path("InvocationConfig").path("ConnectionArn"));
        if (connection == null) {
            connection = text(input.path("Authentication").path("ConnectionArn"));
        }
        if (connection != null) {
            named.add(connection);
            if (events != null) {
                events.recorded(connection, "SecretArn").ifPresent(named::add);
            }
        }
        List<Permission> permissions = new ArrayList<>();
        for (IamAuthorizedActions.TaskCheck check : IamAuthorizedActions.stepFunctionsHttpChecks()) {
            Map<String, List<String>> keys = new LinkedHashMap<>();
            check.keys().forEach((key, field) -> {
                String value = text(input.path(field));
                if (value != null) {
                    keys.put(key, List.of(value));
                }
            });
            RequestResources.arnsOfTypes(check.action(), List.of(check.type()), named)
                    .forEach(resource -> permissions.add(new Permission(check.action(), resource, Map.copyOf(keys))));
        }
        return accessDenied(HTTP_PREFIX, permissions);
    }

    /**
     * The checks the same call made directly needs ({@link #requestChecks}), on the request the integration sends
     * ({@link SdkManagementTaskInvoker#lambdaRequest}): {@code ListEventSourceMappings} acts on no resource type, and
     * {@code UpdateEventSourceMapping} on the mapping its {@code UUID} names, checked with the function it names as
     * {@code lambda:FunctionArn}; a request naming no mapping is refused by the integration.
     */
    private static TaskPermissions lambdaSdk(String api, JsonNode input, StateMachine machine,
                                             RequestLookups lookups) {
        return accessDenied(LAMBDA_PREFIX, namedChecks("lambda:" + AslExecutor.capitalizeFirst(api),
                SdkManagementTaskInvoker.lambdaRequest(input), machine, null, lookups));
    }

    /**
     * The check a direct request of the operation gets, on what it names: the state machine it starts, checked with the
     * version or alias it names as {@code states:StateMachineQualifier}, the Map Run it describes, or the activity or
     * state machine waiting on the callback's token. A token naming no task, or anything that is not the ARN the
     * request needs, names nothing, so Step Functions answers it.
     */
    private static TaskPermissions sfnSdk(String operation, JsonNode input, StateMachine machine,
                                          StoredResourceArns stored, RequestLookups lookups) {
        return accessDenied(SFN_SDK_PREFIX, statesPermissions(operation, input, machine, stored, lookups));
    }

    /** {@code states:StartExecution} on the child. A request naming no state machine is refused by the integration. */
    private static TaskPermissions nestedStartExecution(JsonNode input, StateMachine machine, RequestLookups lookups) {
        return accessDenied(NESTED_PREFIX, statesPermissions("StartExecution", input, machine, null, lookups));
    }

    /**
     * What a nested execution's {@code Credentials} role needs to start it, {@code StartExecution} or
     * {@code StartSyncExecution}, as the same call made directly does ({@link #requestChecks}).
     */
    static List<Permission> startingNested(StatesIntegration integration, JsonNode input, StateMachine machine,
                                           RequestLookups lookups) {
        return requestChecks("states:" + AslExecutor.capitalizeFirst(integration.api()),
                AslExecutor.recaseKeys(MAPPER, input, false), machine, null, lookups);
    }

    private static List<Permission> statesPermissions(String operation, JsonNode input, StateMachine machine,
                                                      StoredResourceArns stored, RequestLookups lookups) {
        try {
            return namedChecks("states:" + operation, AslExecutor.recaseKeys(MAPPER, input, false), machine, stored,
                    lookups);
        } catch (AwsException expected) {
            LOG.debugv("The {0} request names no task: {1}", operation, expected.getMessage());
            return List.of();
        }
    }

    /**
     * The name a value gives a service that reads it as text, whatever scalar it is, such as a schedule named by a
     * number; null for none, or a blank one, which the service refuses.
     */
    private static String named(JsonNode value) {
        String name = JsonNodes.asText(value, null);
        return name == null || name.isBlank() ? null : name;
    }

    /** The value when it is the non-blank string an id has to be, as the integrations require of one. */
    private static String text(JsonNode value) {
        return value.isString() && !JsonNodes.asText(value).isBlank() ? JsonNodes.asText(value) : null;
    }
}
