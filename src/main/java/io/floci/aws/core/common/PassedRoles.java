package io.floci.aws.core.common;

import io.floci.aws.services.apigateway.ApiGatewayResourceType;
import io.floci.aws.services.apigateway.ExecuteApiResourceType;
import io.floci.aws.services.ec2.model.LaunchTemplate;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.services.ecs.EcsResourceType;
import io.floci.aws.services.iam.IamActionRegistry;
import io.floci.aws.services.iam.ServiceLinkedRoles;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The IAM roles a request passes to a service, which the caller also needs {@code iam:PassRole} on.
 * The IAM user guide: "To pass a role (and its permissions) to an AWS service, a user must have
 * permissions to pass the role to the service." AWS's Service Reference names, for each operation
 * that passes one, the service the role goes to, which the check offers as {@code iam:PassedToService};
 * where the request carries the role differs per operation.
 *
 * <p>Most operations name their roles in plain request members, which {@link PassedRoleMembers} reads
 * from a table generated from the Service Reference and botocore's models. A member that takes a role
 * by name is read as the role IAM holds under that name, or else the one the name gives in the
 * request's account, and a role the Service Reference passes to no named service is checked with no
 * {@code iam:PassedToService}. The operations below are read here instead, since their roles are not
 * such a member.
 *
 * <p>An EC2 request names an instance profile rather than a role, and passes the roles the profile
 * holds. A direct RunInstances call also passes the profile inherited from its selected launch
 * template version, unless the request overrides it. The EC2 guide's warning about unchecked
 * later launches concerns fleets fulfilling capacity without another caller request.
 *
 * <p>IAM's {@code AddRoleToInstanceProfile} passes the role it adds to {@code ec2.amazonaws.com}, since
 * every instance running with the profile then gets that role's credentials: "The caller of this
 * operation must be granted the PassRole permission on the IAM role by a permissions policy." The
 * request names the role without its path, so it is checked on the ARN IAM holds the role under.
 *
 * <p>An Auto Scaling group is different: the EC2 Auto Scaling user guide has the permission "needed on
 * the IAM identity (user or role) that creates or updates an Auto Scaling group using a launch template
 * that specifies an instance profile", and names StartInstanceRefresh among the calls that check it. The table
 * reads each launch template a group request names by its id, name and version, and passes the roles of the
 * template's instance profile to {@code ec2.amazonaws.com}; a refresh's desired template is merged with the group's,
 * as Auto Scaling applies it. A launch configuration passes its profile's roles where it is created, the one it
 * names or else the one of the instance it is made from. A service-linked role the request names and a lifecycle
 * hook's role go to {@code autoscaling.amazonaws.com}, except the default service-linked role: the permission is
 * "Needed when a nondefault service-linked role, an IAM role for a lifecycle hook, or a launch
 * template that specifies an instance profile ... is provided". The vendored Auto Scaling role source gives each.
 *
 * <p>An ECS request that starts tasks from a task definition passes the definition's task role and
 * task execution role: the ECS developer guide has the role EventBridge runs scheduled tasks with
 * hold {@code iam:PassRole} "for each task execution role, task role, or task role override". The
 * table reads that member as naming a task definition ({@code taskDefinition}), as the vendored ECS
 * role source gives it, and its overrides as well, not instead, since Floci runs a task with its
 * definition's task role. Each role goes to the service the trust policies on its guide page name:
 * {@code ecs.amazonaws.com} for an infrastructure, load balancer or lifecycle hook role,
 * {@code ecs-tasks.amazonaws.com} for a task role.
 *
 * <p>A container instance registered with Floci's own attribute {@code floci.iam-instance-profile} serves the tasks
 * on it the credentials of that profile's role, as an EC2 instance launched with the profile does. So the
 * registration passes the role to {@code ec2.amazonaws.com}, as the launch does; the attribute is Floci's, so the
 * table has nothing on it.
 *
 * <p>EKS's cluster, node group, Fargate profile, add-on and Pod Identity association roles are read from the
 * table, a cluster's {@code roleArn} going to {@code eks.amazonaws.com} and its EKS Auto Mode
 * {@code computeConfig.nodeRoleArn} to {@code ec2.amazonaws.com}, as the vendored EKS role source gives them, and
 * an association's {@code roleArn} to {@code pods.eks.amazonaws.com}. The association's target role is not passed
 * but assumed with its role, as that source gives it. An access entry passes its principal to
 * {@code ec2.amazonaws.com} for the node types alone, read from the table while its {@code type} is one of them, as
 * the same source gives it: "If you create an access entry with type EC2_LINUX or EC2_WINDOWS, the IAM principal
 * creating the access entry must have the iam:PassRole permission."
 *
 * <p>An EMR cluster's service and automatic scaling roles, given by name or ARN, and the roles of the instance
 * profile its {@code JobFlowRole} names are read from the table, to the services the vendored EMR role source gives
 * them: {@code elasticmapreduce.amazonaws.com}, {@code application-autoscaling.amazonaws.com} and
 * {@code ec2.amazonaws.com}.
 *
 * <p>API Gateway's roles are read from the table for the operation its route resolves to: credentials members, the
 * value of a REST API update's patch operation whose path names one ({@code [path=/credentials]}), and the API Gateway
 * extensions of an import's OpenAPI definition, JSON or YAML, read as its service reads it
 * ({@link Lookups#openApiDefinitions}).
 *
 * <p>A CloudWatch telemetry pipeline's roles are read from the configuration its request carries, YAML as the
 * Observability Admin API reference has it ("The configuration is specified in YAML format"), at the parameters the
 * table gives of its source and its extension, as the guide's pipeline pages name them ("aws.sts_role_arn: The ARN
 * of the IAM role to assume"): the CloudWatch user guide has "The IAM principal that calls CreateTelemetryPipeline
 * needs iam:PassRole permission for any roles referenced in the pipeline configuration". They go to the service the
 * table gives the pipeline's source type, the one its source role's trust policy names, and also to the one the
 * guide gives for a lookup processor or a conditional route: "For third-party pipelines that use a lookup processor
 * or conditional routing, also allow logs.amazonaws.com in iam:PassedToService".
 *
 * <p>A CloudFormation stack's service role is checked where a request names it, and not on later
 * operations that reuse it: CloudFormation "uses this role even if the users don't have permission
 * to pass it". A self-managed StackSet that names no administration role passes the default one, as the table reads
 * it from the vendored CloudFormation role source: "Even when you don't specify the AdministrationRoleARN parameter,
 * the IAM principal calling CreateStackSet or UpdateStackSet must have iam:PassRole permission for the
 * AWSCloudFormationStackSetAdministrationRole role." An update goes by the StackSet's own permission model, which
 * Floci keeps whatever the request names, and one of a StackSet that does not exist passes nothing.
 *
 * <p>A Redshift request's roles are read from the table, which passes the roles it associates with a cluster to
 * {@code redshift.amazonaws.com} and, as the vendored Redshift role source gives them, not the roles it
 * disassociates, the one it names as the cluster's default or the system-defined roles of its identity
 * configuration. A Redshift Serverless namespace's roles and a scheduled action's role go to
 * {@code redshift-serverless.amazonaws.com}, and so does a namespace's default, which Floci keeps whether or not
 * the namespace's roles hold it, but not the system-defined roles of its identity configuration. Redshift takes a
 * role only under the ARN IAM holds it under, path included, so the ARN as the request names it is the role it
 * passes.
 *
 * <p>An RDS request's roles are read from the table, every role it names for the instance or cluster going to
 * {@code rds.amazonaws.com}: the role it adds or removes, a proxy's role, an export task's role, the Enhanced
 * Monitoring role (the RDS user guide: "The user that enables Enhanced Monitoring must be granted the PassRole
 * permission."), the directory role it names by name and a cluster's associated roles. The reference also lists
 * {@code rds-preview.amazonaws.com}, which the vendored RDS role source gives as the service of the Database Preview
 * environment, served at an endpoint of its own. The role an option takes in its {@code IAM_ROLE_ARN} setting, as
 * SQL Server's audit and native backup options do, is the setting's {@code Value}, read beside its {@code Name} as the
 * vendored RDS role source gives it, and goes to {@code rds.amazonaws.com} too.
 *
 * <p>An SNS topic's delivery status roles are attributes, which "are used to give Amazon SNS write access
 * to use CloudWatch Logs on your behalf": {@code <ENDPOINT>SuccessFeedbackRoleArn} and
 * {@code <ENDPOINT>FailureFeedbackRoleArn} for each kind of endpoint. So are a platform application's
 * {@code SuccessFeedbackRoleArn} and {@code FailureFeedbackRoleArn}, a Firehose subscription's
 * {@code SubscriptionRoleArn} and the SMS {@code DeliveryStatusIAMRole}; all go to {@code sns.amazonaws.com}.
 * The table reads each as a key of the attributes map, or as {@code AttributeValue} beside the
 * {@code AttributeName} naming it, as the vendored SNS role source gives them.
 * A CloudWatch Logs subscription filter policy names its role in its document: "To perform a
 * PutAccountPolicy subscription filter operation for any destination except a Lambda function, you must
 * also have the iam:PassRole permission." The table reads the document's {@code RoleArn} while the policy's type
 * is that one, as the vendored CloudWatch Logs role source gives it.
 *
 * <p>A Service Catalog launch constraint names its launch role in its parameters document, by
 * {@code RoleArn} or by {@code LocalRoleName}, which names the role without its path, so it is checked on
 * the ARN IAM holds the role under. The table reads both keys of a launch constraint's parameters, as the vendored
 * Service Catalog role source gives them, by the type a create names or, for an update, the constraint's own.
 *
 * <p>An Automation runbook's content names the role it runs with: "Constant ARN assumeRole at creation. An
 * authorization check is performed to verify that the calling user is permitted to pass the given assumeRole." The
 * table reads the content's {@code assumeRole} while the document created is an Automation one, as JSON, or as YAML
 * while its {@code DocumentFormat} is YAML ("JSON is the default format"), as the vendored Systems Manager role source
 * gives it; a runbook parameter there is no role ARN, so it passes none until the runbook runs.
 */
final class PassedRoles {

    private static final Logger LOG = Logger.getLogger(PassedRoles.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    /**
     * Reads a whole text as one JSON value, refusing what follows it, so YAML opening with a quoted key ({@code
     * "assumeRole": ...}) is not taken for the JSON string that key is.
     */
    private static final ObjectReader WHOLE_JSON = MAPPER.readerFor(JsonNode.class)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    /** Reads the CBOR bodies the RPC v2 path carries, which name the role in the same member JSON does. */
    private static final ObjectMapper CBOR_MAPPER = JacksonConfig.cborMapper();
    /** The body a request sends, kept by {@link #sentJsonBody}. */
    private static final String SENT_JSON_BODY = "floci.sentJsonBody";
    /** The fields of an OpenAPI Path Item that hold its Operation objects, one for each HTTP method. */
    private static final Set<String> OPENAPI_OPERATIONS =
            Set.of("get", "put", "post", "delete", "options", "head", "patch", "trace");

    /** An IAM role ARN, the only resource {@code iam:PassRole} acts on. */
    private static final Pattern ROLE_ARN = Pattern.compile("^arn:[a-z0-9-]+:iam::\\d{12}:" // partition-literal[arn-regex]: accepts any partition id
            + IamResourceType.ROLE.prefix() + ".+");

    private static final Pattern V2_API = Pattern.compile(
            "^/v2"
            + Pattern.quote(ApiGatewayResourceType.API.prefix())
            + "[^/]+$");
    private static final Pattern REST_API = Pattern.compile(
            "^"
            + Pattern.quote(ApiGatewayResourceType.REST_API.prefix())
            + "[^/]+$");
    private static final Pattern REST_INTEGRATION = Pattern.compile(
            "^"
            + Pattern.quote(ApiGatewayResourceType.REST_API.prefix())
            + "[^/]+/resources/[^/]+/methods/[^/]+/integration$");
    private static final Pattern REST_AUTHORIZERS = Pattern.compile(
            "^"
            + Pattern.quote(ApiGatewayResourceType.REST_API.prefix())
            + "[^/]+"
            + Pattern.quote(ExecuteApiResourceType.AUTHORIZER.stem())
            + "$");
    private static final Pattern REST_AUTHORIZER = Pattern.compile(
            "^"
            + Pattern.quote(ApiGatewayResourceType.REST_API.prefix())
            + "[^/]+"
            + Pattern.quote(ExecuteApiResourceType.AUTHORIZER.prefix())
            + "[^/]+$");
    private static final Pattern V2_INTEGRATIONS = Pattern.compile(
            "^/v2"
            + Pattern.quote(ApiGatewayResourceType.API.prefix())
            + "[^/]+/integrations$");
    private static final Pattern V2_INTEGRATION = Pattern.compile(
            "^/v2"
            + Pattern.quote(ApiGatewayResourceType.API.prefix())
            + "[^/]+/integrations/[^/]+$");
    private static final Pattern V2_AUTHORIZERS = Pattern.compile(
            "^/v2"
            + Pattern.quote(ApiGatewayResourceType.API.prefix())
            + "[^/]+"
            + Pattern.quote(ExecuteApiResourceType.AUTHORIZER.stem())
            + "$");
    private static final Pattern V2_AUTHORIZER = Pattern.compile(
            "^/v2"
            + Pattern.quote(ApiGatewayResourceType.API.prefix())
            + "[^/]+"
            + Pattern.quote(ExecuteApiResourceType.AUTHORIZER.prefix())
            + "[^/]+$");
    private static final String API_GATEWAY = ServicePrincipals.of("apigateway");

    private static final String LAMBDA = ServicePrincipals.of("lambda");
    private static final String EC2 = ServicePrincipals.of("ec2");
    private static final String VPC_FLOW_LOGS = ServicePrincipals.of("vpc-flow-logs");
    private static final String ECS = ServicePrincipals.of("ecs");
    private static final String ECS_TASKS = ServicePrincipals.of("ecs-tasks");
    private static final String EVENTS = ServicePrincipals.of("events");
    private static final String SCHEDULER = ServicePrincipals.of("scheduler");
    private static final String PIPES = ServicePrincipals.of("pipes");
    private static final String EKS_PODS = ServicePrincipals.of("pods.eks");
    private static final String CLOUDFORMATION = ServicePrincipals.of("cloudformation");
    private static final String AUTOSCALING = ServicePrincipals.of("autoscaling");
    private static final String REDSHIFT = ServicePrincipals.of("redshift");
    private static final String REDSHIFT_SERVERLESS = ServicePrincipals.of("redshift-serverless");
    private static final String RDS = ServicePrincipals.of("rds");
    private static final String DMS = ServicePrincipals.of("dms");
    private static final String SNS = ServicePrincipals.of("sns");
    private static final String LOGS = ServicePrincipals.of("logs");
    private static final String SERVICE_CATALOG = ServicePrincipals.of("servicecatalog");
    private static final String SWF = ServicePrincipals.of("swf");

    /** The topic attributes that name a delivery status role, a success and a failure one per kind of endpoint. */
    private static final Set<String> SNS_TOPIC_ROLES = Set.of(
            "ApplicationSuccessFeedbackRoleArn", "ApplicationFailureFeedbackRoleArn",
            "FirehoseSuccessFeedbackRoleArn", "FirehoseFailureFeedbackRoleArn",
            "HTTPSuccessFeedbackRoleArn", "HTTPFailureFeedbackRoleArn",
            "LambdaSuccessFeedbackRoleArn", "LambdaFailureFeedbackRoleArn",
            "SQSSuccessFeedbackRoleArn", "SQSFailureFeedbackRoleArn");
    private static final Set<String> SNS_SUBSCRIPTION_ROLES = Set.of("SubscriptionRoleArn");
    private static final Set<String> SNS_PLATFORM_ROLES = Set.of("SuccessFeedbackRoleArn", "FailureFeedbackRoleArn");
    private static final Set<String> SNS_SMS_ROLES = Set.of("DeliveryStatusIAMRole");
    private static final String SUBSCRIPTION_FILTER_POLICY = "SUBSCRIPTION_FILTER_POLICY";
    private static final String LAUNCH_CONSTRAINT = "LAUNCH";
    /** The SWF decisions that start a workflow execution, and the member each carries its attributes in. */
    private static final Map<String, String> SWF_EXECUTION_DECISIONS = Map.of(
            "ContinueAsNewWorkflowExecution", "continueAsNewWorkflowExecutionDecisionAttributes",
            "StartChildWorkflowExecution", "startChildWorkflowExecutionDecisionAttributes");

    /** The RDS operations whose request takes a {@code MonitoringRoleArn}. */
    private static final Set<String> RDS_MONITORING_ROLE = Set.of("rds:CreateDBCluster", "rds:CreateDBInstance",
            "rds:CreateDBInstanceReadReplica", "rds:ModifyDBCluster", "rds:ModifyDBInstance",
            "rds:RestoreDBClusterFromSnapshot", "rds:RestoreDBClusterToPointInTime");
    /** The RDS operations whose request takes a cluster's {@code AssociatedRoles}. */
    private static final Set<String> RDS_ASSOCIATED_ROLES = Set.of("rds:CreateDBCluster",
            "rds:RestoreDBClusterFromSnapshot", "rds:RestoreDBClusterToPointInTime");
    /** An associated role's ARN, in either list form the RDS handler reads, at any index. */
    private static final Pattern ASSOCIATED_ROLE =
            Pattern.compile("AssociatedRoles\\.(DBClusterAssociatedRole|member)\\.\\d+\\.RoleArn");
    /** The option setting SQL Server's backup and audit options take their role in. */
    private static final String OPTION_ROLE_SETTING = "IAM_ROLE_ARN";
    private static final String DMS_SERVICE_ACCESS_ROLE = "ServiceAccessRoleArn";
    private static final String DMS_SECRETS_ROLE = "SecretsManagerAccessRoleArn";
    /**
     * The role members of each DMS endpoint settings structure, as the DMS model gives them. Every structure
     * here is one the DMS handler stores; the others ({@code KafkaSettings}, {@code RedisSettings},
     * {@code TimestreamSettings}) name no role.
     */
    private static final Map<String, List<String>> DMS_SETTINGS_ROLES = Map.ofEntries(
            Map.entry("DynamoDbSettings", List.of(DMS_SERVICE_ACCESS_ROLE)),
            Map.entry("S3Settings", List.of(DMS_SERVICE_ACCESS_ROLE)),
            Map.entry("DmsTransferSettings", List.of(DMS_SERVICE_ACCESS_ROLE)),
            Map.entry("KinesisSettings", List.of(DMS_SERVICE_ACCESS_ROLE)),
            Map.entry("ElasticsearchSettings", List.of(DMS_SERVICE_ACCESS_ROLE)),
            Map.entry("NeptuneSettings", List.of(DMS_SERVICE_ACCESS_ROLE)),
            Map.entry("RedshiftSettings", List.of(DMS_SERVICE_ACCESS_ROLE, DMS_SECRETS_ROLE)),
            Map.entry("PostgreSQLSettings", List.of(DMS_SERVICE_ACCESS_ROLE, DMS_SECRETS_ROLE)),
            Map.entry("MySQLSettings", List.of(DMS_SERVICE_ACCESS_ROLE, DMS_SECRETS_ROLE)),
            Map.entry("MongoDbSettings", List.of(DMS_SECRETS_ROLE)),
            Map.entry("OracleSettings", List.of(DMS_SECRETS_ROLE, "SecretsManagerOracleAsmAccessRoleArn")),
            Map.entry("SybaseSettings", List.of(DMS_SECRETS_ROLE)),
            Map.entry("MicrosoftSQLServerSettings", List.of(DMS_SECRETS_ROLE)),
            Map.entry("IBMDb2Settings", List.of(DMS_SECRETS_ROLE)),
            Map.entry("DocDbSettings", List.of(DMS_SECRETS_ROLE)),
            Map.entry("GcpMySQLSettings", List.of(DMS_SECRETS_ROLE)));

    /** The attribute of a RegisterContainerInstance request that names the instance profile its tasks get. */
    private static final String INSTANCE_PROFILE_ATTRIBUTE = "floci.iam-instance-profile";
    private static final String STACK_SET_ADMINISTRATION_ROLE = "AWSCloudFormationStackSetAdministrationRole";
    private static final String SERVICE_MANAGED = "SERVICE_MANAGED";
    /** The end of the default Auto Scaling service-linked role's ARN; passing that role needs no permission. */
    private static final String DEFAULT_AUTOSCALING_ROLE =
            ":" + IamResourceType.SERVICE_LINKED_ROLE.resource(AUTOSCALING + "/AWSServiceRoleForAutoScaling");
    // A runbook parameter as a runbook's assumeRole names it, "{{ AutomationAssumeRole }}".
    private static final Pattern RUNBOOK_PARAMETER = Pattern.compile("\\{\\{\\s*([A-Za-z0-9_]+)\\s*}}");

    /** A role a request passes, and the service principal it is passed to; null when AWS names none. */
    record PassedRole(String roleArn, String passedToService) {
    }

    /** What a request names that holds the roles it passes, looked up in the request's account and Region. */
    interface Lookups {

        /** Execution roles assigned by an HTTP API import in the request account and region. */
        default List<String> importedHttpApiRoles(String document) {
            return List.of();
        }

        default List<String> importedRestApiRoles(String document) {
            return List.of();
        }


        /** The ARNs of the roles an EC2 instance profile holds, looked up by its name or its ARN. */
        List<String> instanceProfileRoleArns(String profileName, String profileArn);

        /**
         * The content, JSON or YAML, of the Automation runbook {@code name} (its name or ARN) at {@code version} (its
         * default for null), as its service holds it; empty when it holds no such runbook.
         */
        Optional<String> runbook(String name, String version);

        /**
         * The task role and task execution role of the ECS task definition of {@code kind} ({@code task-definition} or
         * {@code daemon-task-definition}) that {@code reference} names.
         */
        List<String> taskDefinitionRoles(String kind, String reference);

        /**
         * The instance profile, by its ARN or else its name, of the launch template version an Auto Scaling
         * group launches from when it names this template and version; empty when there is none.
         */
        Optional<String> launchTemplateInstanceProfile(String templateId, String templateName, String version);

        /** The instance profile, by its ARN, a launch configuration made from this EC2 instance takes from it. */
        Optional<String> launchConfigurationInstanceProfile(String instanceId);

        /**
         * The instance profile of the launch template version the group launches from once an instance
         * refresh applies this desired configuration, each part as the request gives it or null.
         */
        Optional<String> instanceRefreshInstanceProfile(String groupName, String templateId, String templateName,
                                                        String version);

        /**
         * The ARN of the role {@code roleName}, a name with any path, names in the request's account: Batch's
         * {@code /foo/bar} is the role {@code bar} of the path {@code /foo/}.
         */
        String roleArn(String roleName);

        /** The account the request is made in. */
        String accountId();

        /** The partition the request is made in. */
        String partition();

        /**
         * The ARN, path included, of the role IAM holds under {@code roleName}, or under the name a path prefixes with
         * that path; empty when it holds none.
         */
        Optional<String> heldRoleArn(String roleName);

        /**
         * What the member {@code member} of the resource a request for {@code operation} names {@code resource} holds,
         * as a Service Catalog constraint holds its type and a StackSet its permission model; empty when there is no
         * such resource or it holds nothing there.
         */
        Optional<String> held(String operation, String resource, String member);

        default Optional<String> stackSetPermissionModel(String stackSetName) {
            return held("cloudformation:UpdateStackSet", stackSetName, "PermissionModel");
        }

        default Optional<String> serviceCatalogConstraintType(String constraintId) {
            return held("servicecatalog:UpdateConstraint", constraintId, "Type");
        }

        /**
         * The OpenAPI definitions a request for {@code operation} can import from its {@code body}, as its service takes
         * them and reads them before it reads the roles they name: API Gateway resolves a REST API definition's
         * {@code ${AWS::Region}}, {@code ${AWS::AccountId}} and {@code ${AWS::Partition}}, and takes an HTTP API's from
         * its body's {@code body} or {@code Body}, or else from the whole body. Empty for an operation whose service
         * says nothing, whose definition is then read where the table locates it.
         */
        default List<String> openApiDefinitions(String operation, String body) {
            return List.of();
        }
    }

    private PassedRoles() {
    }

    /**
     * The action checked on each role a request passes, as the Service Reference gives it: the one action an
     * operation's authorized actions carry the context key naming the service the role is passed to with.
     */
    static String action() {
        return PassedRoleMembers.passing().action();
    }

    /** The condition key naming the service a role is passed to ({@link PassedRole#passedToService()}). */
    static String passedToServiceKey() {
        return PassedRoleMembers.passing().serviceKey();
    }

    /**
     * The roles a request for {@code operation}, as {@code <namespace>:<Operation>}, passes; empty when the operation
     * passes none or the request names none.
     */
    static List<PassedRole> of(String operation, ContainerRequestContext ctx, Lookups lookups) {
        if (operation.startsWith("apigateway:") && ctx.getUriInfo() != null
                && ctx.getUriInfo().getRequestUri() != null) {
            String path = IamActionRegistry.routedPath(ctx);
            String method = switch (operation) {
                case "apigateway:CreateApi" -> "/v2/apis".equals(path) ? "POST" : null;
                case "apigateway:ImportApi", "apigateway:ReimportApi" ->
                        "/v2/apis".equals(path) || V2_API.matcher(path).matches() ? "PUT" : null;
                case "apigateway:ImportRestApi" -> "/restapis".equals(path) ? "POST" : null;
                case "apigateway:PutRestApi" -> REST_API.matcher(path).matches() ? "PUT" : null;
                default -> null;
            };
            if (method != null) {
                // The owning importer knows which assignments it consumes; the model also contains
                // credentials in ignored extensions and quick-create requests with no AWS target.
                return apiGatewayRoles("apigateway:" + method, ctx, lookups);
            }
        }
        // API Gateway importers and captured launch-template state require their owning service's view.
        // Other requests use the generated rules, including their conditions, defaults and role exclusions.
        return switch (operation) {
            case "apigateway:POST", "apigateway:PUT", "apigateway:PATCH" -> apiGatewayRoles(operation, ctx, lookups);
            case "ec2:RunInstances" -> {
                Map<String, String> form = IamConditionContextResolver.formParameters(ctx);
                if (form.isEmpty() || blankToNull(form.get("IamInstanceProfile.Name")) != null
                        || blankToNull(form.get("IamInstanceProfile.Arn")) != null) {
                    yield fromTable(operation, PassedRoleMembers.of(operation), ctx, lookups);
                }
                yield runInstancesProfile(ctx, lookups);
            }
            case "ecs:RegisterContainerInstance" -> containerInstanceProfile(jsonBody(ctx), lookups);
            default -> fromTable(operation, PassedRoleMembers.of(operation), ctx, lookups);
        };
    }

    /**
     * The roles a request for {@code action} passes, for an operation read here rather than from the table;
     * null for any other.
     */
    static List<PassedRole> byHand(String action, ContainerRequestContext ctx, Lookups lookups) {
        return switch (action) {
            case "apigateway:POST", "apigateway:PUT", "apigateway:PATCH" -> apiGatewayRoles(action, ctx, lookups);
            case "lambda:CreateWebFunction" ->
                    fromJson(ctx, LAMBDA, "revisionConfig", "serviceConfig", "executionRoleArn");
            case "lambda:CreateWebFunctionRevision" -> fromJson(ctx, LAMBDA, "serviceConfig", "executionRoleArn");
            case "ec2:RunInstances" -> runInstancesProfile(ctx, lookups);
            case "ec2:AssociateIamInstanceProfile", "ec2:ReplaceIamInstanceProfileAssociation" ->
                    fromInstanceProfile(ctx, lookups, "IamInstanceProfile");
            case "ec2:RequestSpotInstances" ->
                    fromInstanceProfile(ctx, lookups, "LaunchSpecification.IamInstanceProfile");
            case "ec2:CreateLaunchTemplate", "ec2:CreateLaunchTemplateVersion" ->
                    fromInstanceProfile(ctx, lookups, "LaunchTemplateData.IamInstanceProfile");
            case "ec2:CreateFlowLogs" -> fromForm(ctx, VPC_FLOW_LOGS, "DeliverLogsPermissionArn");
            case "iam:AddRoleToInstanceProfile" -> instanceProfileRole(ctx, lookups);
            case "ecs:RegisterTaskDefinition", "ecs:RunTask", "ecs:StartTask", "ecs:CreateService", "ecs:UpdateService",
                 "ecs:CreateTaskSet", "ecs:CreateCapacityProvider", "ecs:UpdateCapacityProvider",
                 "scheduler:CreateSchedule", "scheduler:UpdateSchedule" -> byHandOfBody(action, jsonBody(ctx), lookups);
            case "events:PutTargets" -> fromJson(ctx, EVENTS, "Targets", "[]", "RoleArn");
            case "pipes:CreatePipe", "pipes:UpdatePipe" -> fromJson(ctx, PIPES, "RoleArn");
            case "eks:CreatePodIdentityAssociation", "eks:UpdatePodIdentityAssociation" ->
                    fromJson(ctx, EKS_PODS, "roleArn");
            case "eks:CreateAccessEntry" -> eksNodeAccessEntry(jsonBody(ctx));
            case "cloudformation:CreateStack", "cloudformation:UpdateStack", "cloudformation:DeleteStack",
                 "cloudformation:CreateChangeSet", "cloudformation:ContinueUpdateRollback" ->
                    fromForm(ctx, CLOUDFORMATION, "RoleARN");
            case "cloudformation:CreateStackSet", "cloudformation:UpdateStackSet" -> {
                Map<String, String> form = IamConditionContextResolver.formParameters(ctx);
                yield stackSetAdministrationRole(form.get("AdministrationRoleARN"), form.get("PermissionModel"),
                        form.get("StackSetName"), lookups, "cloudformation:UpdateStackSet".equals(action));
            }
            case "autoscaling:CreateLaunchConfiguration" -> launchConfiguration(ctx, lookups);
            case "autoscaling:CreateAutoScalingGroup", "autoscaling:UpdateAutoScalingGroup" ->
                    autoScalingGroup(ctx, lookups);
            case "autoscaling:StartInstanceRefresh" -> instanceRefresh(ctx, lookups);
            case "redshift:CreateCluster", "redshift:RestoreFromClusterSnapshot" -> redshiftRoles(ctx, "IamRoles");
            case "redshift:ModifyClusterIamRoles" -> redshiftRoles(ctx, "AddIamRoles");
            case "redshift-serverless:CreateNamespace", "redshift-serverless:UpdateNamespace" -> namespaceRoles(ctx);
            case "redshift-serverless:CreateScheduledAction", "redshift-serverless:UpdateScheduledAction" ->
                    fromJson(ctx, REDSHIFT_SERVERLESS, "roleArn");
            case "rds:AddRoleToDBCluster", "rds:AddRoleToDBInstance", "rds:RemoveRoleFromDBCluster",
                 "rds:RemoveRoleFromDBInstance", "rds:CreateDBProxy", "rds:ModifyDBProxy" ->
                    fromForm(ctx, RDS, "RoleArn");
            case "rds:StartExportTask" -> fromForm(ctx, RDS, "IamRoleArn");
            case "rds:CreateDBInstance", "rds:CreateDBInstanceReadReplica", "rds:ModifyDBInstance",
                 "rds:RestoreDBInstanceFromDBSnapshot", "rds:RestoreDBInstanceToPointInTime", "rds:CreateDBCluster",
                 "rds:ModifyDBCluster", "rds:RestoreDBClusterFromSnapshot", "rds:RestoreDBClusterToPointInTime" ->
                    rdsDatabaseRoles(action, ctx, lookups);
            case "rds:ModifyOptionGroup" -> optionGroupRoles(ctx);
            case "dms:CreateEndpoint", "dms:ModifyEndpoint" -> dmsEndpointRoles(jsonBody(ctx));
            case "dms:CreateReplicationInstance", "dms:ModifyReplicationInstance" ->
                    fromJson(ctx, DMS, "KerberosAuthenticationSettings", "KeyCacheSecretIamArn");
            case "sns:CreateTopic" -> snsAttributeRoles(ctx, "Attributes", SNS_TOPIC_ROLES);
            case "sns:SetTopicAttributes" -> snsAttributeRole(ctx, SNS_TOPIC_ROLES);
            case "sns:Subscribe" -> snsAttributeRoles(ctx, "Attributes", SNS_SUBSCRIPTION_ROLES);
            case "sns:SetSubscriptionAttributes" -> snsAttributeRole(ctx, SNS_SUBSCRIPTION_ROLES);
            case "sns:CreatePlatformApplication", "sns:SetPlatformApplicationAttributes" ->
                    snsAttributeRoles(ctx, "Attributes", SNS_PLATFORM_ROLES);
            case "sns:SetSMSAttributes" -> snsAttributeRoles(ctx, "attributes", SNS_SMS_ROLES);
            case "logs:PutAccountPolicy" -> subscriptionFilterPolicyRole(jsonBody(ctx));
            case "servicecatalog:CreateConstraint" -> launchConstraintRoles(jsonBody(ctx), lookups, false);
            case "servicecatalog:UpdateConstraint" -> launchConstraintRoles(jsonBody(ctx), lookups, true);
            case "swf:RespondDecisionTaskCompleted" -> swfDecisionRoles(jsonBody(ctx));
            default -> null;
        };
    }

    /**
     * The roles a JSON request for an operation read here passes, for one that is not an HTTP request of its own (a
     * state machine's task to its integrated service), read from the members a direct request's are read from: the
     * same body for an ECS or a Scheduler request, and for a CloudFormation request the members its form parameters
     * carry. Null for any other operation.
     */
    private static List<PassedRole> byHandOfBody(String operation, JsonNode body, Lookups lookups) {
        return switch (operation) {
            case "ecs:RegisterTaskDefinition" -> ecsTaskDefinition(body, lookups);
            case "ecs:RunTask", "ecs:StartTask" -> ecsTask(body, lookups);
            case "ecs:CreateService", "ecs:UpdateService" -> ecsService(body, lookups);
            case "ecs:CreateTaskSet" -> ecsTaskDefinitionRoles(body, lookups);
            case "ecs:CreateCapacityProvider", "ecs:UpdateCapacityProvider" ->
                    ecsRoles(values(body, "managedInstancesProvider", "infrastructureRoleArn"), ECS, lookups);
            case "scheduler:CreateSchedule", "scheduler:UpdateSchedule" ->
                    passed(values(body, "Target", "RoleArn"), SCHEDULER);
            case "cloudformation:CreateStack", "cloudformation:UpdateStack", "cloudformation:DeleteStack",
                 "cloudformation:CreateChangeSet", "cloudformation:ContinueUpdateRollback" ->
                    passed(values(body, "RoleARN"), CLOUDFORMATION);
            case "cloudformation:CreateStackSet", "cloudformation:UpdateStackSet" ->
                    stackSetAdministrationRole(text(body, "AdministrationRoleARN"), text(body, "PermissionModel"),
                            text(body, "StackSetName"), lookups, "cloudformation:UpdateStackSet".equals(operation));
            default -> null;
        };
    }

    /**
     * The roles a request names in the members the table gives for its operation: from its form parameters
     * when it comes in the Query protocol, from its JSON or CBOR body, and from its XML body when it comes in the
     * REST-XML protocol (S3's {@code PutBucketReplication}, its {@code ReplicationConfiguration}'s {@code Role}).
     */
    private static List<PassedRole> fromTable(String operation, List<PassedRoleMembers.Member> members,
                                              ContainerRequestContext ctx, Lookups lookups) {
        if (members == null) {
            return List.of();
        }
        UnaryOperator<String> named = named(lookups);
        BiFunction<PassedRoleMembers.Member, String, List<String>> held = (member, value) -> heldRoles(lookups, member,
                value, named);
        Map<String, String> form = IamConditionContextResolver.formParameters(ctx);
        JsonNode body = form.isEmpty() ? jsonBody(ctx) : null;
        // An OpenAPI definition is read from the body's text, JSON or YAML, as the service importing it takes it.
        String raw = form.isEmpty() && members.stream().anyMatch(member -> member.openApi() != null)
                ? IamConditionContextResolver.bodyText(ctx) : null;
        if (form.isEmpty() && body == null && raw == null) {
            return fromXml(members, IamConditionContextResolver.bodyText(ctx), named, held);
        }
        return fromTable(operation, members, form, body, raw,
                raw == null ? List.of() : lookups.openApiDefinitions(operation, raw), lookups);
    }

    /** The role a name gives: the one IAM holds under it, or else the one the name gives in the account. */
    private static UnaryOperator<String> named(Lookups lookups) {
        return name -> lookups.heldRoleArn(name).orElseGet(() -> lookups.roleArn(name));
    }

    /**
     * The roles an XML body names in the members the table gives, read as a REST-XML request's condition keys are
     * ({@link XmlParser#valuesAt}): each member at the elements its path names below the document element, by the
     * names they are serialized under, a list's elements under the name its shape gives them or as {@code member}.
     * An element's text is read without the whitespace around it, which S3 keeps in a {@code Role} it accepts. None
     * when the body does not parse, which its operation refuses.
     */
    private static List<PassedRole> fromXml(List<PassedRoleMembers.Member> members, String xml,
                                            UnaryOperator<String> named,
                                            BiFunction<PassedRoleMembers.Member, String, List<String>> held) {
        Map<PassedRoleMembers.Member, String> paths = new LinkedHashMap<>();
        for (PassedRoleMembers.Member member : members) {
            // A pipeline configuration comes in a JSON body, never an XML one.
            if (member.pipeline() == null) {
                xmlPath(member.steps()).ifPresent(path -> paths.put(member, path));
            }
        }
        Map<String, List<String>> read = paths.isEmpty() ? null : XmlParser.valuesAt(xml, paths.values());
        if (read == null) {
            return List.of();
        }
        List<PassedRole> passed = new ArrayList<>();
        paths.forEach((member, path) -> {
            List<String> values = read.getOrDefault(path, List.of()).stream().map(String::strip).toList();
            passed.addAll(memberRoles(member, values, false, named, held));
        });
        return passed;
    }

    /**
     * The elements a member path names in an XML body, joined by dots; empty for one stepping into a map, or into the
     * elements of a list's elements, which {@code regen_iam_passed_roles.py} gives no REST-XML operation, as it gives
     * none a flattened list.
     */
    static Optional<String> xmlPath(List<PassedRoleMembers.Step> steps) {
        List<String> elements = new ArrayList<>();
        for (PassedRoleMembers.Step step : steps) {
            if (step.name() == null || step.into() == PassedRoleMembers.Into.MAP
                    || step.into() == PassedRoleMembers.Into.KEY || step.into() == PassedRoleMembers.Into.MATCH) {
                return Optional.empty();
            }
            elements.add(step.name());
            if (step.into() == PassedRoleMembers.Into.LIST) {
                elements.add(step.key().isEmpty() ? "member" : step.key());
            }
        }
        return Optional.of(String.join(".", elements));
    }

    /**
     * The roles a JSON request for {@code operation} passes, for a call that is not an HTTP request of its own (a
     * state machine's task to its integrated service), read as a direct request's are: from the members the table
     * gives the operation, a role given by name being the one IAM holds under it, or else the one the name gives in
     * the account, and an instance profile passing the roles it holds.
     */
    static List<PassedRole> ofBody(String operation, JsonNode body, Lookups lookups) {
        return ofRequest(operation, SentRequest.json(body), lookups);
    }

    /**
     * As {@link #ofBody}, for a JSON request or a Query request's form ({@link SentRequest}), read from the form as a
     * direct Query request's are: an SNS Subscribe passes the role its {@code SubscriptionRoleArn} attribute names.
     */
    static List<PassedRole> ofRequest(String operation, SentRequest request, Lookups lookups) {
        if ("ecs:RegisterContainerInstance".equals(operation)) {
            return containerInstanceProfile(request.body(), lookups);
        }
        List<PassedRoleMembers.Member> members = PassedRoleMembers.of(operation);
        if (members == null) {
            return List.of();
        }
        if (!request.form().isEmpty()) {
            return fromTable(operation, members, request.form(), null, null, List.of(), lookups);
        }
        String raw = request.body() == null ? null : request.body().toString();
        return fromTable(operation, members, Map.of(), request.body(), raw,
                raw == null ? List.of() : lookups.openApiDefinitions(operation, raw), lookups);
    }

    /** The same generated role members, read from a Query request's original parameter names. */
    static List<PassedRole> ofForm(String operation, Map<String, String> form, Lookups lookups) {
        List<PassedRoleMembers.Member> members = PassedRoleMembers.of(operation);
        return members == null ? List.of() : fromTable(operation, members, form, null, null, List.of(), lookups);
    }

    /**
     * The roles the members the table gives name in a form, a JSON body or, for a member holding an OpenAPI
     * definition, each definition its service says the request's body carries ({@code served}), read once for all
     * such members, or else the definition the member holds, the whole body ({@code raw}) where it is the payload.
     * A role two members pass to the same service, as a Redshift Serverless namespace's default and its roles can,
     * is passed once.
     */
    private static List<PassedRole> fromTable(String operation, List<PassedRoleMembers.Member> members,
                                              Map<String, String> form, JsonNode body, String raw, List<String> served,
                                              Lookups lookups) {
        UnaryOperator<String> named = named(lookups);
        BiFunction<PassedRoleMembers.Member, String, List<String>> held = (member, value) -> heldRoles(lookups, member,
                value, named);
        List<PassedRole> passed = new ArrayList<>();
        boolean servedRead = false;
        for (PassedRoleMembers.Member member : members) {
            if (member.pipeline() != null) {
                List<String> texts = new ArrayList<>();
                collect(form.isEmpty() ? body : null, member.steps(), 0, texts);
                passed.addAll(pipelineRoles(member.pipeline(), texts));
                continue;
            }
            if (member.openApi() != null) {
                List<String> texts = new ArrayList<>();
                if (!served.isEmpty()) {
                    if (servedRead) {
                        continue;
                    }
                    servedRead = true;
                    texts.addAll(served);
                } else if (member.payload()) {
                    texts.add(raw);
                } else {
                    collect(form.isEmpty() ? body : null, member.steps(), 0, texts);
                }
                passed.addAll(openApiRoles(member, texts.stream()
                        .map(text -> document(text, "OpenAPI definition")).toList()));
                importedRoles(operation, texts, lookups).stream().filter(role -> !passed.contains(role))
                        .forEach(passed::add);
                continue;
            }
            if (!whenHolds(operation, member, form, body, lookups) || namesAny(member.unless(), form, body)) {
                continue;
            }
            if (member.launchTemplate() != null) {
                passed.addAll(passed(launchTemplateRoles(member, form, body, lookups),
                        member.passedTo() == null ? null : ServicePrincipals.of(member.passedTo())));
                continue;
            }
            if (member.runbook() != null) {
                passed.addAll(passed(runbookRoles(member, form.isEmpty() ? body : null, lookups),
                        member.passedTo() == null ? null : ServicePrincipals.of(member.passedTo())));
                continue;
            }
            List<String> roles = new ArrayList<>();
            if (!form.isEmpty()) {
                if (member.queryKeys() != null) {
                    List<String> keys = member.steps().stream()
                            .filter(step -> step.into() == PassedRoleMembers.Into.KEY)
                            .map(PassedRoleMembers.Step::key).toList();
                    form.forEach((key, value) -> {
                        Matcher matcher = member.queryKeys().matcher(key);
                        if (matcher.matches() && keyed(form, matcher, keys) && (!member.inHolder()
                                || holds(member.when(), other -> form.get(holder(member, key) + other)))) {
                            roles.add(value);
                        }
                    });
                }
            } else if (member.inHolder()) {
                List<PassedRoleMembers.Step> steps = member.steps();
                collect(body, steps.subList(0, steps.size() - 1), 0, (Consumer<JsonNode>) holder -> {
                    if (holds(member.when(), other -> JsonNodes.asText(holder.path(other), null))) {
                        collect(holder, steps, steps.size() - 1, texts(member, roles));
                    }
                });
            } else {
                collect(body, member.steps(), 0, texts(member, roles));
            }
            if (member.fallback() != null && roles.stream().allMatch(role -> blankToNull(role) == null)) {
                passed.addAll(passed(defaultRoles(operation, member, form, body, lookups),
                        member.passedTo() == null ? null : ServicePrincipals.of(member.passedTo())));
                continue;
            }
            boolean yaml = !member.documentYamlWhen().isEmpty()
                    && holds(member.documentYamlWhen(), other -> topLevel(other, form, body));
            passed.addAll(memberRoles(member, roles, yaml, named, held));
        }
        return new ArrayList<>(new LinkedHashSet<>(passed));
    }

    /**
     * The roles a member's values pass, to the service the table gives it: a member naming an instance profile, an
     * instance or a task definition passes the roles of the one each value names, as {@code held} finds them; one
     * taking a role by name the role {@code named} gives for a name; any other the role ARNs it holds; none of them a
     * role whose name the member's {@code exceptRoles} gives. A member holding a document reads it as YAML where
     * {@code yaml} says the request gives it so, and as JSON otherwise, each key's value without the whitespace around
     * it, as a YAML block scalar ends in a line break the role does not have.
     */
    private static List<PassedRole> memberRoles(PassedRoleMembers.Member member, List<String> values, boolean yaml,
                                                UnaryOperator<String> named,
                                                BiFunction<PassedRoleMembers.Member, String, List<String>> held) {
        List<String> roles;
        if (!member.document().isEmpty()) {
            roles = new ArrayList<>();
            for (String value : values) {
                JsonNode document = yaml ? embeddedYaml(value) : embeddedJson(value);
                for (PassedRoleMembers.DocumentKey key : document == null ? List.<PassedRoleMembers.DocumentKey>of()
                        : member.document()) {
                    List<String> found = new ArrayList<>();
                    collect(document, key.steps(), 0, found);
                    found.replaceAll(String::strip);
                    roles.addAll(key.byName() ? heldOrNamedRoles(found, named) : found);
                }
            }
        } else if (member.instanceProfile() || member.instance() || member.taskDefinition() != null) {
            roles = new ArrayList<>();
            for (String value : values) {
                roles.addAll(held.apply(member, value));
            }
        } else {
            roles = member.byName() ? heldOrNamedRoles(values, named) : values;
        }
        if (!member.exceptRoles().isEmpty() && member.passedTo() != null) {
            // A role exceptRoles names is the service's default service-linked role, under the service-linked path of
            // the service the member's role goes to; a role of that name under any other path is passed as any other.
            String path = ":role" + ServiceLinkedRoles.PATH + ServicePrincipals.of(member.passedTo()) + "/";
            roles = roles.stream()
                    .filter(role -> role == null || member.exceptRoles().stream().noneMatch(name -> role.endsWith(path + name)))
                    .toList();
        }
        return passed(roles, member.passedTo() == null ? null : ServicePrincipals.of(member.passedTo()));
    }

    /**
     * Whether each map entry a form parameter's name passes through, captured as {@code key0}, {@code key1} and on,
     * holds the key its step names: {@code Attributes.entry.2.value} is the topic's {@code SQSSuccessFeedbackRoleArn}
     * only where {@code Attributes.entry.2.key} is that name.
     */
    private static boolean keyed(Map<String, String> form, Matcher matcher, List<String> keys) {
        for (int index = 0; index < keys.size(); index++) {
            if (!keys.get(index).equals(form.get(matcher.group("key" + index) + ".key"))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether each other member of the request the member's {@code when} names holds one of the values it gives, read
     * from the form or the JSON body, as SNS's {@code AttributeValue} names a role only beside an {@code AttributeName}
     * that is a delivery status role, or, for a member with {@code heldBy}, the one of the resource the request names
     * there, as an update of a launch constraint goes by the constraint's type, and never for no such resource. A member
     * with no condition always holds, and so does one read beside the structure holding it ({@link PassedRoleMembers.Member#inHolder}), whose
     * condition is read value by value.
     */
    private static boolean whenHolds(String operation, PassedRoleMembers.Member member, Map<String, String> form,
                                     JsonNode body, Lookups lookups) {
        if (member.when().isEmpty() || member.inHolder()) {
            return true;
        }
        Optional<Map<String, String>> held = heldValues(operation, member, member.when().keySet(), form, body, lookups);
        if (held.isEmpty()) {
            return false;
        }
        return holds(operation, member.when(), held.get()::get);
    }

    /**
     * Whether each member a condition names holds one of the values it gives, as {@code held} reads them. A value is
     * matched in any case, as Floci keeps one as given.
     */
    private static boolean holds(Map<String, Set<String>> when, UnaryOperator<String> held) {
        return holds(null, when, held);
    }

    /**
     * Whether each member of the operation's request a condition names holds one of the values it gives, as
     * {@code held} reads them: matched in any case, or, for a member naming a resource by its id, given as the ARN that
     * id names ({@link RequestResources#namesFilled}), as SSM takes a service setting's {@code SettingId} either way.
     */
    private static boolean holds(String operation, Map<String, Set<String>> when, UnaryOperator<String> held) {
        for (Map.Entry<String, Set<String>> condition : when.entrySet()) {
            String value = held.apply(condition.getKey());
            if (value == null || condition.getValue().stream().noneMatch(expected -> value.equalsIgnoreCase(expected)
                    || operation != null && RequestResources.namesFilled(operation, condition.getKey(), expected,
                    value))) {
                return false;
            }
        }
        return true;
    }

    /**
     * The value each of {@code names} holds for a member's condition or default: the request's own, read from the
     * form or the JSON body, or, for a member with {@code heldBy}, the one of the resource the request names there, as
     * an update of a launch constraint goes by the constraint's type; null for a name holding none, or a resource that
     * does not exist. Empty when the member has {@code heldBy} and the request names no resource there. Each caller
     * matches the values its own way.
     */
    private static Optional<Map<String, String>> heldValues(String operation, PassedRoleMembers.Member member,
                                                            Set<String> names, Map<String, String> form,
                                                            JsonNode body, Lookups lookups) {
        String resource = member.heldBy() == null ? null : blankToNull(topLevel(member.heldBy(), form, body));
        if (member.heldBy() != null && resource == null) {
            return Optional.empty();
        }
        Map<String, String> values = new LinkedHashMap<>();
        for (String name : names) {
            values.put(name, resource != null ? lookups.held(operation, resource, name).orElse(null)
                    : topLevel(name, form, body));
        }
        return Optional.of(values);
    }

    /**
     * The name a form parameter of a member read beside the structure holding it gives that structure, a dot ending
     * it: {@code OptionsToInclude.OptionConfiguration.1.OptionSettings.OptionSetting.2.} for the second setting's
     * {@code Value}.
     */
    private static String holder(PassedRoleMembers.Member member, String key) {
        return key.substring(0, key.length() - member.steps().get(member.steps().size() - 1).name().length());
    }

    /**
     * The role a member's default passes where the request names none at the member: none while a member of the
     * request the default gives holds one of its values, read on an update from the resource the request names in the
     * member's {@code heldBy} instead ({@link #heldValues}), and none when there is no such resource. A value is matched
     * as given, so one in another case still passes the role, where a condition's is matched in any case: either way
     * the role is checked rather than skipped on a spelling.
     */
    private static List<String> defaultRoles(String operation, PassedRoleMembers.Member member,
                                             Map<String, String> form, JsonNode body, Lookups lookups) {
        PassedRoleMembers.Default fallback = member.fallback();
        Optional<Map<String, String>> held = heldValues(operation, member, fallback.unlessHolds().keySet(), form, body,
                lookups);
        if (held.isEmpty()) {
            return List.of();
        }
        for (Map.Entry<String, Set<String>> unless : fallback.unlessHolds().entrySet()) {
            String value = held.get().get(unless.getKey());
            // A resource the request names that does not exist passes nothing.
            if ((value == null && member.heldBy() != null) || (value != null && unless.getValue().contains(value))) {
                return List.of();
            }
        }
        return List.of(lookups.roleArn(fallback.role()));
    }

    /**
     * Whether the request names anything in one of the members given, as a launch configuration made from an instance
     * names its own instance profile, which overrides the instance's.
     */
    private static boolean namesAny(Set<String> others, Map<String, String> form, JsonNode body) {
        return others.stream().anyMatch(other -> blankToNull(topLevel(other, form, body)) != null);
    }

    /** What a member of the request itself holds, read from the form or the JSON body; null when it holds nothing. */
    private static String topLevel(String member, Map<String, String> form, JsonNode body) {
        return !form.isEmpty() ? form.get(member) : body == null ? null : JsonNodes.asText(body.path(member), null);
    }

    /**
     * The roles of the instance profile of each launch template a member names, by the keys of the structure naming it,
     * at the version it names; what the structure leaves out is taken from the template of the resource the request's
     * {@code appliedTo} member names, as a refresh's desired configuration is applied to its group.
     */
    private static List<String> launchTemplateRoles(PassedRoleMembers.Member member, Map<String, String> form,
                                                    JsonNode body, Lookups lookups) {
        PassedRoleMembers.LaunchTemplate keys = member.launchTemplate();
        List<UnaryOperator<String>> templates = new ArrayList<>();
        if (!form.isEmpty()) {
            Set<String> holders = new LinkedHashSet<>();
            for (String key : member.queryKeys() == null ? Set.<String>of() : form.keySet()) {
                Matcher matcher = member.queryKeys().matcher(key);
                if (matcher.matches()) {
                    holders.add(matcher.group("holder"));
                }
            }
            holders.forEach(holder -> templates.add(field -> form.get(holder + "." + field)));
        } else {
            List<JsonNode> nodes = new ArrayList<>();
            collect(body, member.steps(), 0, nodes::add);
            nodes.forEach(node -> templates.add(field -> JsonNodes.asText(node.path(field), null)));
        }
        String applied = keys.appliedTo() == null ? null : blankToNull(topLevel(keys.appliedTo(), form, body));
        List<String> roles = new ArrayList<>();
        for (UnaryOperator<String> template : templates) {
            String id = blankToNull(template.apply(keys.id()));
            String name = blankToNull(template.apply(keys.name()));
            String version = blankToNull(template.apply(keys.version()));
            Optional<String> profile = keys.appliedTo() != null
                    ? applied == null ? Optional.empty()
                    : lookups.instanceRefreshInstanceProfile(applied, id, name, version)
                    : id == null && name == null ? Optional.empty()
                    : lookups.launchTemplateInstanceProfile(id, name, version);
            profile.ifPresent(found -> roles.addAll(instanceProfileRoles(lookups, found)));
        }
        return roles;
    }

    /**
     * The role each Automation runbook a member names runs with, its {@code assumeRole}, which starting the automation
     * passes, as the Systems Manager guide's troubleshooting page has it ("The user attempting to start the automation
     * doesn't have PassRole permission for the assume role"): a constant ARN, or the runbook parameter it names
     * ({@code {{ AutomationAssumeRole }}}), as the parameters beside the member give it, or else as the runbook's own
     * default does. A runbook AWS owns, by its name or an ARN of it with no account, passes the role the parameters
     * give the parameter the table says names its role, and none where they give none ("If no role is specified,
     * Systems Manager Automation uses the permissions of the user that starts this runbook"); such a name is AWS's
     * runbook whatever its service holds under it, as AWS reserves its prefixes ("You can't use the following strings
     * as document name prefixes. These are reserved by AWS for use as document name prefixes"). Any other runbook its
     * service does not hold, or one giving its role any other way, passes none. Each Automation system variable the
     * table gives the account or the partition as stands in the role for the request's own.
     */
    private static List<String> runbookRoles(PassedRoleMembers.Member member, JsonNode body, Lookups lookups) {
        PassedRoleMembers.Runbook keys = member.runbook();
        List<PassedRoleMembers.Step> steps = member.steps();
        List<String> roles = new ArrayList<>();
        collect(body, steps.subList(0, steps.size() - 1), 0, (Consumer<JsonNode>) holder -> {
            String name = blankToNull(JsonNodes.asText(holder.path(steps.getLast().name()), null));
            if (name == null) {
                return;
            }
            UnaryOperator<String> given = parameter -> {
                List<String> values = new ArrayList<>();
                collect(holder.path(keys.parameters()).path(parameter), keys.values(), 0,
                        (Consumer<JsonNode>) found -> {
                            if (found.isArray()) {
                                found.forEach(value -> addScalar(value, values));
                            } else {
                                addScalar(found, values);
                            }
                        });
                return values.isEmpty() ? null : blankToNull(values.getFirst());
            };
            Optional<String> owned = PassedRoleMembers.ownedRunbookRoleParameter(
                    RequestResourceMembers.awsOwnedName(name).orElse(name));
            (owned.isPresent() ? owned.map(given)
                    : lookups.runbook(name, blankToNull(JsonNodes.asText(holder.path(keys.version()), null)))
                            .flatMap(content -> assumeRole(content, given)))
                    .map(role -> withRunbookVariables(role, lookups))
                    .ifPresent(roles::add);
        });
        return roles;
    }

    /**
     * The role with the request's account and partition in place of each Automation system variable the table gives
     * them as, as the Automation variables page describes those ("The AWS account ID of the user or role in which
     * Automation runs").
     */
    private static String withRunbookVariables(String role, Lookups lookups) {
        String resolved = role;
        for (Map.Entry<String, String> variable : PassedRoleMembers.runbookVariables().entrySet()) {
            String value = switch (variable.getKey()) {
                case "account" -> lookups.accountId();
                case "partition" -> lookups.partition();
                default -> null;
            };
            if (value != null) {
                resolved = Pattern.compile("\\{\\{\\s*" + Pattern.quote(variable.getValue()) + "\\s*}}")
                        .matcher(resolved).replaceAll(Matcher.quoteReplacement(value));
            }
        }
        return resolved;
    }

    /**
     * The role a runbook's {@code assumeRole} gives: a constant ARN, or the runbook parameter it names, as
     * {@code given} gives it or else the runbook's default; empty for none, or a runbook that does not parse.
     */
    private static Optional<String> assumeRole(String content, UnaryOperator<String> given) {
        JsonNode runbook = document(content, "Automation runbook");
        String role = runbook == null ? null : blankToNull(JsonNodes.asText(runbook.path("assumeRole"), null));
        if (role == null) {
            return Optional.empty();
        }
        Matcher parameter = RUNBOOK_PARAMETER.matcher(role.strip());
        if (!parameter.matches()) {
            return AwsArnUtils.isArn(role.strip()) ? Optional.of(role.strip()) : Optional.empty();
        }
        String value = blankToNull(given.apply(parameter.group(1)));
        return Optional.ofNullable(value != null ? value : blankToNull(JsonNodes.asText(
                runbook.path("parameters").path(parameter.group(1)).path("default"), null)));
    }

    static void collect(JsonNode node, List<PassedRoleMembers.Step> steps, int index, List<String> found) {
        collect(node, steps, index, (Consumer<JsonNode>) reached -> addScalar(reached, found));
    }

    /** Each node the steps reach from {@code node}, a structure as well as a scalar. */
    static void collect(JsonNode node, List<PassedRoleMembers.Step> steps, int index, Consumer<JsonNode> found) {
        if (node == null) {
            return;
        }
        if (index == steps.size()) {
            found.accept(node);
            return;
        }
        PassedRoleMembers.Step step = steps.get(index);
        JsonNode value = step.name() == null ? node : node.get(step.name());
        switch (step.into()) {
            case NONE -> collect(value, steps, index + 1, found);
            case KEY -> collect(value == null ? null : value.get(step.key()), steps, index + 1, found);
            case MATCH -> {
                if (value != null && value.isArray()) {
                    int equals = step.key().indexOf('=');
                    String field = step.key().substring(0, equals);
                    String held = step.key().substring(equals + 1);
                    for (JsonNode element : value) {
                        if (held.equals(JsonNodes.asText(element.path(field), null))) {
                            collect(element, steps, index + 1, found);
                        }
                    }
                }
            }
            case LIST, MAP -> {
                if (value != null && (step.into() == PassedRoleMembers.Into.LIST ? value.isArray() : value.isObject())) {
                    for (JsonNode element : value) {
                        collect(element, steps, index + 1, found);
                    }
                }
            }
        }
    }

    /**
     * A document a request carries as text, JSON or YAML: an OpenAPI definition, as API Gateway takes one ("Currently,
     * only OpenAPI definition JSON/YAML files are supported"), or a pipeline configuration; null for one that does not
     * parse, which its operation refuses. It is JSON only when the whole text is one JSON value.
     */
    private static JsonNode document(String text, String what) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return WHOLE_JSON.readValue(text);
        } catch (JacksonException expected) {
            // Not JSON, which YAML would also take but for JSON indented with tabs: read as YAML.
            try {
                return YamlHolder.MAPPER.readTree(text);
            } catch (JacksonException e) {
                LOG.debugv(e, "{0} does not parse, so it passes no role", what);
                return null;
            }
        }
    }

    /**
     * Whether an OpenAPI definition the request for {@code operation} imports, JSON or YAML, read as its service reads
     * it ({@link Lookups#openApiDefinitions}), gives a value under {@code key} of its own: an ImportRestApi's
     * {@code x-amazon-apigateway-policy}, the REST API's resource policy. False for a request importing none.
     */
    static boolean importedDefinitionHolds(String operation, String key, ContainerRequestContext ctx,
                                           Lookups lookups) {
        String raw = IamConditionContextResolver.formParameters(ctx).isEmpty()
                ? IamConditionContextResolver.bodyText(ctx) : null;
        if (raw == null) {
            return false;
        }
        for (String text : lookups.openApiDefinitions(operation, raw)) {
            JsonNode definition = document(text, "OpenAPI definition");
            if (definition != null && definition.isObject() && definition.hasNonNull(key)) {
                return true;
            }
        }
        return false;
    }

    /** The YAML reader, made when a definition first needs it rather than when the class is. */
    private static final class YamlHolder {
        static final ObjectMapper MAPPER = JacksonConfig.yamlMapper();
    }

    /**
     * The roles the API Gateway extensions of each OpenAPI definition name, where API Gateway reads them: an
     * extension of each Operation object, a Path Item's operations and the ANY method's, and an extension of each
     * security scheme, OpenAPI 2's security definitions and OpenAPI 3's {@code components.securitySchemes}.
     */
    private static List<PassedRole> openApiRoles(PassedRoleMembers.Member member, List<JsonNode> documents) {
        PassedRoleMembers.OpenApi openApi = member.openApi();
        List<String> roles = new ArrayList<>();
        for (JsonNode document : documents) {
            if (document == null || !document.isObject()) {
                continue;
            }
            for (JsonNode pathItem : document.path("paths")) {
                pathItem.properties().forEach(operation -> {
                    if (OPENAPI_OPERATIONS.contains(operation.getKey())
                            || operation.getKey().equals(openApi.anyMethod())) {
                        openApi.operation().forEach((extension, property) ->
                                addScalar(operation.getValue().path(extension).path(property), roles));
                    }
                });
            }
            for (JsonNode schemes : List.of(document.path("securityDefinitions"),
                    document.path("components").path("securitySchemes"))) {
                for (JsonNode scheme : schemes) {
                    openApi.securityScheme().forEach((extension, property) ->
                            addScalar(scheme.path(extension).path(property), roles));
                }
            }
        }
        return passed(roles, member.passedTo() == null ? null : ServicePrincipals.of(member.passedTo()));
    }

    /**
     * The roles the import of a REST API gives its methods and authorizers, found with the parser it uses, so a role
     * that parser alone finds in a definition is not passed unasked.
     */
    private static List<PassedRole> importedRoles(String operation, List<String> definitions, Lookups lookups) {
        if (!"apigateway:ImportRestApi".equals(operation) && !"apigateway:PutRestApi".equals(operation)) {
            return List.of();
        }
        return definitions.stream().filter(Objects::nonNull)
                .flatMap(definition -> passed(lookups.importedRestApiRoles(definition), API_GATEWAY).stream())
                .toList();
    }

    /**
     * The roles each pipeline configuration names, read as CloudWatch pipelines lay one out: its {@code pipeline}
     * holds its {@code source}, keyed by the source's type ("Each pipeline must have exactly one source"), its
     * {@code processor} and its {@code sink}, each a list of entries keyed by their type, and its {@code extension}
     * sits beside it. The roles of a source's parameters and of the extension's go to the service the table gives the
     * source's type, and also to its {@code alsoPassedTo} when a processor is its {@code alsoProcessor} or a sink sets
     * its {@code alsoRouteKey}; a source type with no source role passes none. A configuration that does not parse
     * passes none, as the operation refuses it.
     */
    private static List<PassedRole> pipelineRoles(PassedRoleMembers.Pipeline pipeline, List<String> texts) {
        List<PassedRole> passed = new ArrayList<>();
        for (String text : texts) {
            JsonNode configuration = document(text, "Pipeline configuration");
            if (configuration == null || !configuration.isObject()) {
                continue;
            }
            JsonNode definition = configuration.path("pipeline");
            List<String> extensionRoles = new ArrayList<>();
            for (List<PassedRoleMembers.Step> steps : pipeline.extensionRoles()) {
                collect(configuration.path("extension"), steps, 0, extensionRoles);
            }
            boolean also = pipeline.alsoPassedTo() != null && (entries(definition.path("processor")).stream()
                    .anyMatch(processor -> processor.has(pipeline.alsoProcessor()))
                    || entries(definition.path("sink")).stream().anyMatch(sink -> sink.valueStream()
                            .anyMatch(settings -> settings.has(pipeline.alsoRouteKey()))));
            definition.path("source").properties().forEach(source -> {
                String service = pipeline.sources().get(source.getKey());
                if (service == null && !pipeline.withoutRole().contains(source.getKey())) {
                    service = pipeline.otherSources();
                }
                if (service == null) {
                    return;
                }
                List<String> roles = new ArrayList<>(extensionRoles);
                for (List<PassedRoleMembers.Step> steps : pipeline.sourceRoles()) {
                    collect(source.getValue(), steps, 0, roles);
                }
                passed.addAll(passed(roles, ServicePrincipals.of(service)));
                if (also && !pipeline.alsoPassedTo().equals(service)) {
                    passed.addAll(passed(roles, ServicePrincipals.of(pipeline.alsoPassedTo())));
                }
            });
        }
        return passed;
    }

    /** The entries of a list of a pipeline configuration, or the one entry a section gives as an object. */
    private static List<JsonNode> entries(JsonNode section) {
        List<JsonNode> entries = new ArrayList<>();
        if (section.isArray()) {
            section.forEach(entries::add);
        } else if (section.isObject()) {
            entries.add(section);
        }
        return entries;
    }

    /** Roles given by ARN or by name, a name being the role {@code named} gives for it. */
    private static List<String> heldOrNamedRoles(List<String> roles, UnaryOperator<String> named) {
        List<String> arns = new ArrayList<>();
        for (String role : roles) {
            if (!role.isBlank()) {
                arns.add(AwsArnUtils.looksLikeArn(role) ? role : named.apply(role));
            }
        }
        return arns;
    }

    /**
     * Each value a member holds, as text: a member holding a JSON document as a JSON value rather than as a string, as
     * a Marketplace change's {@code DetailsDocument} holds what its {@code Details} would as a string, gives the JSON
     * text that string would carry.
     */
    private static Consumer<JsonNode> texts(PassedRoleMembers.Member member, List<String> found) {
        return node -> {
            if (!member.document().isEmpty() && node.isObject()) {
                found.add(node.toString());
            } else {
                addScalar(node, found);
            }
        };
    }

    /** The YAML document a string member holds; null when the member holds no YAML. */
    private static JsonNode embeddedYaml(String member) {
        if (member == null) {
            return null;
        }
        try {
            return YamlHolder.MAPPER.readTree(member);
        } catch (JacksonException e) {
            // A document that is not YAML has no member to name a role in.
            LOG.debugv(e, "Embedded document is not YAML, so it passes no role");
            return null;
        }
    }

    /** The JSON document a string member holds; null when the member holds no JSON. */
    private static JsonNode embeddedJson(String member) {
        if (member == null) {
            return null;
        }
        try {
            return MAPPER.readTree(member);
        } catch (JacksonException e) {
            // A document that is not JSON has no member to name a role in.
            LOG.debugv(e, "Embedded document is not JSON, so it passes no role");
            return null;
        }
    }

    /** Direct integration and authorizer credential assignments, as the API Gateway service references list. */
    private static List<PassedRole> apiGatewayRoles(String action, ContainerRequestContext ctx, Lookups lookups) {
        String path = IamActionRegistry.routedPath(ctx);
        boolean importRequest = "apigateway:POST".equals(action) && "/restapis".equals(path)
                && ctx.getUriInfo().getQueryParameters() != null
                && "import".equals(ctx.getUriInfo().getQueryParameters().getFirst("mode"));
        boolean replaceRequest = "apigateway:PUT".equals(action) && REST_API.matcher(path).matches();
        if (importRequest || replaceRequest) {
            byte[] body = IamConditionContextResolver.bufferEntity(ctx);
            return body == null ? List.of() : passed(lookups.importedRestApiRoles(
                    new String(body, StandardCharsets.UTF_8)), API_GATEWAY);
        }
        if ("apigateway:PUT".equals(action)
                && ("/v2/apis".equals(path) || V2_API.matcher(path).matches())) {
            byte[] body = IamConditionContextResolver.bufferEntity(ctx);
            if (body == null) {
                return List.of();
            }
            String document = new String(body, StandardCharsets.UTF_8);
            JsonNode envelope = jsonBody(ctx);
            if (envelope != null && envelope.path("body").isString()) {
                document = JsonNodes.asText(envelope.path("body"));
            }
            return passed(lookups.importedHttpApiRoles(document), API_GATEWAY);
        }
        return switch (action) {
            case "apigateway:PUT" -> REST_INTEGRATION.matcher(path).matches()
                    ? fromJson(ctx, API_GATEWAY, "credentials") : List.of();
            case "apigateway:POST" -> {
                if ("/v2/apis".equals(path)) {
                    JsonNode body = jsonBody(ctx);
                    if (body != null && (!body.has("protocolType") || "HTTP".equals(JsonNodes.asText(body.path("protocolType"))))
                            && JsonNodes.asText(body.path("target")).startsWith("arn:")) { // partition-literal: match quick-create's legacy ARN prefix.
                        yield passed(values(body, "credentialsArn"), API_GATEWAY);
                    }
                    yield List.of();
                }
                if (REST_AUTHORIZERS.matcher(path).matches()) {
                    yield fromJson(ctx, API_GATEWAY, "authorizerCredentials");
                }
                if (V2_INTEGRATIONS.matcher(path).matches()) {
                    yield fromJson(ctx, API_GATEWAY, "credentialsArn");
                }
                yield V2_AUTHORIZERS.matcher(path).matches()
                        ? fromJson(ctx, API_GATEWAY, "authorizerCredentialsArn") : List.of();
            }
            case "apigateway:PATCH" -> {
                if ("/account".equals(path)) {
                    yield patchedRoles(ctx, "/cloudwatchRoleArn");
                }
                if (REST_INTEGRATION.matcher(path).matches()) {
                    yield patchedRoles(ctx, "/credentials");
                }
                if (REST_AUTHORIZER.matcher(path).matches()) {
                    yield patchedRoles(ctx, "/authorizerCredentials");
                }
                if (V2_INTEGRATION.matcher(path).matches()) {
                    yield fromJson(ctx, API_GATEWAY, "credentialsArn");
                }
                yield V2_AUTHORIZER.matcher(path).matches()
                        ? fromJson(ctx, API_GATEWAY, "authorizerCredentialsArn") : List.of();
            }
            default -> List.of();
        };
    }

    private static List<PassedRole> patchedRoles(ContainerRequestContext ctx, String credentialPath) {
        JsonNode body = jsonBody(ctx);
        JsonNode operations = body == null ? null : body.get("patchOperations");
        if (operations == null || !operations.isArray()) {
            return List.of();
        }
        List<String> roles = new ArrayList<>();
        for (JsonNode operation : operations) {
            String op = JsonNodes.asText(operation.path("op"));
            if (("add".equals(op) || "replace".equals(op))
                    && credentialPath.equals(JsonNodes.asText(operation.path("path")))) {
                roles.addAll(values(operation, "value"));
            }
        }
        return passed(roles, API_GATEWAY);
    }

    /**
     * A member's value as the text a handler's {@code asText()} reads it as, a number or a Boolean included, as the
     * request resources and condition keys read a body's values: a handler that takes {@code 123456} as the name
     * {@code "123456"} acts on that name. A null or a structure names nothing.
     */
    private static void addScalar(JsonNode node, List<String> found) {
        if (node.isValueNode() && !node.isNull()) {
            found.add(JsonNodes.asText(node));
        }
    }

    /** The strings at {@code path} in {@code node}, where a {@code []} step takes each element of an array. */
    static List<String> values(JsonNode node, String... path) {
        List<String> found = new ArrayList<>();
        collect(node, path, 0, found);
        return found;
    }

    private static void collect(JsonNode node, String[] path, int step, List<String> found) {
        if (node == null) {
            return;
        }
        if (step == path.length) {
            addScalar(node, found);
            return;
        }
        if ("[]".equals(path[step])) {
            if (node.isArray()) {
                for (JsonNode element : node) {
                    collect(element, path, step + 1, found);
                }
            }
            return;
        }
        collect(node.get(path[step]), path, step + 1, found);
    }

    private static List<PassedRole> fromForm(ContainerRequestContext ctx, String service, String parameter) {
        String roleArn = IamConditionContextResolver.formParameters(ctx).get(parameter);
        return roleArn == null ? List.of() : passed(List.of(roleArn), service);
    }

    /** A request override wins over the instance profile in the captured launch-template version. */
    private static List<PassedRole> runInstancesProfile(ContainerRequestContext ctx, Lookups lookups) {
        Map<String, String> form = IamConditionContextResolver.formParameters(ctx);
        if (blankToNull(form.get("IamInstanceProfile.Name")) != null
                || blankToNull(form.get("IamInstanceProfile.Arn")) != null) {
            return fromInstanceProfile(ctx, lookups, "IamInstanceProfile");
        }
        LaunchTemplate template = Ec2LaunchAuthorization.capturedTemplate(ctx);
        if (template == null) {
            return launchTemplateRoles(form, "LaunchTemplate.", lookups);
        }
        LaunchTemplateData.IamInstanceProfile profile = template.getData().getIamInstanceProfile();
        return profile == null ? List.of()
                : passed(lookups.instanceProfileRoleArns(profile.getName(), profile.getArn()), EC2);
    }

    /** The roles of the instance profile named by {@code prefix}.Name or {@code prefix}.Arn. */
    private static List<PassedRole> fromInstanceProfile(ContainerRequestContext ctx, Lookups lookups, String prefix) {
        Map<String, String> form = IamConditionContextResolver.formParameters(ctx);
        String name = blankToNull(form.get(prefix + ".Name"));
        String arn = blankToNull(form.get(prefix + ".Arn"));
        if (name == null && arn == null) {
            return List.of();
        }
        return passed(lookups.instanceProfileRoleArns(name, arn), EC2);
    }

    /** The roles of the instance profile {@code profile}, given by its name or its ARN. */
    /**
     * The roles the resource a member's {@code value} names holds: an instance profile's, by its name or its ARN, an
     * instance's profile's, or a task definition's, which takes a role by its name as well ("The short name or full Amazon Resource Name (ARN) of
     * the IAM role"), a name being the role {@code named} gives for it.
     */
    private static List<String> heldRoles(Lookups lookups, PassedRoleMembers.Member member, String value,
                                          UnaryOperator<String> named) {
        if (member.instance()) {
            return blankToNull(value) == null ? List.of() : lookups.launchConfigurationInstanceProfile(value)
                    .map(profile -> instanceProfileRoles(lookups, profile)).orElse(List.of());
        }
        if (member.taskDefinition() == null) {
            return instanceProfileRoles(lookups, value);
        }
        return value == null || value.isBlank() ? List.of()
                : heldOrNamedRoles(lookups.taskDefinitionRoles(member.taskDefinition(), value), named);
    }

    /** The role ARNs of the instance profile {@code profile}, given by its name or its ARN; none for no profile. */
    private static List<String> instanceProfileRoles(Lookups lookups, String profile) {
        if (profile == null || profile.isBlank()) {
            return List.of();
        }
        boolean arn = AwsArnUtils.isArn(profile);
        return lookups.instanceProfileRoleArns(arn ? null : profile, arn ? profile : null);
    }

    /** The roles that are IAM role ARNs; anything else is left for the operation to refuse. */
    static List<PassedRole> passed(List<String> roleArns, String service) {
        List<PassedRole> passed = new ArrayList<>();
        for (String roleArn : roleArns) {
            if (roleArn != null && ROLE_ARN.matcher(roleArn).matches()) {
                passed.add(new PassedRole(roleArn, service));
            }
        }
        return passed;
    }

    /**
     * The request's JSON or CBOR body, read once and kept where the other request readers look for it.
     * A gzip-encoded body is decompressed first, as {@code AwsJsonCborController} decompresses it before
     * running the request.
     */
    static JsonNode jsonBody(ContainerRequestContext ctx) {
        if (ctx.getProperty(IamConditionContextResolver.BUFFERED_JSON_BODY) instanceof JsonNode cached) {
            return cached;
        }
        if (IamConditionContextResolver.sendsNoJsonBody(ctx)) {
            return null;
        }
        JsonNode node = parsed(ctx, IamConditionContextResolver.bufferEntity(ctx));
        if (node != null) {
            ctx.setProperty(IamConditionContextResolver.BUFFERED_JSON_BODY, node);
        }
        return node;
    }

    /**
     * The JSON or CBOR body the request sends, read once, whatever its members are read as: a request a route a page
     * documents takes reads as naming none ({@link IamConditionContextResolver#readNoMembers}), yet its route may
     * locate one at a position of its body.
     */
    static JsonNode sentJsonBody(ContainerRequestContext ctx) {
        if (ctx.getProperty(SENT_JSON_BODY) instanceof JsonNode cached) {
            return cached;
        }
        if (IamConditionContextResolver.sendsNoJsonBody(ctx)) {
            return null;
        }
        JsonNode node = parsed(ctx, IamConditionContextResolver.sentEntity(ctx));
        if (node != null) {
            ctx.setProperty(SENT_JSON_BODY, node);
        }
        return node;
    }

    /** A JSON or CBOR body, decompressed first where gzip-encoded; none for an empty one or one that is neither. */
    private static JsonNode parsed(ContainerRequestContext ctx, byte[] body) {
        if (body == null || body.length == 0) {
            return null;
        }
        try {
            String encoding = ctx.getHeaderString(HttpHeaders.CONTENT_ENCODING);
            if (!Boolean.TRUE.equals(ctx.getProperty(AwsJsonGzipBody.DECODED_PROPERTY))
                    && encoding != null && AwsJsonCborController.isGZipped(List.of(encoding))) {
                body = AwsJsonCborController.decodeBody(body);
            }
            MediaType mediaType = ResteasyRequests.mediaType(ctx);
            return (ResteasyRequests.isCbor(mediaType) ? CBOR_MAPPER : MAPPER).readTree(body);
        } catch (JacksonException | AwsException e) {
            // The operation refuses a body it cannot decompress or parse itself; nothing here names a role.
            LOG.debugv(e, "Request body cannot be read, so it passes no role");
            return null;
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    /**
     * The roles an XML body names in the members the table gives, read as a REST-XML request's condition keys are
     * ({@link XmlParser#valuesAt}): each member at the elements its path names below the document element, by the
     * names they are serialized under, a list's elements under the name its shape gives them or as {@code member}.
     * An element's text is read without the whitespace around it, which S3 keeps in a {@code Role} it accepts. None
     * when the body does not parse, which its operation refuses.
     */
    private static List<PassedRole> fromXml(List<PassedRoleMembers.Member> members, String xml, UnaryOperator<String> named, Function<String, List<String>> profiles) {
        Map<PassedRoleMembers.Member, String> paths = new LinkedHashMap<>();
        for (PassedRoleMembers.Member member : members) {
            xmlPath(member.steps()).ifPresent(path -> paths.put(member, path));
        }
        Map<String, List<String>> read = paths.isEmpty() ? null : XmlParser.valuesAt(xml, paths.values());
        if (read == null) {
            return List.of();
        }
        List<PassedRole> passed = new ArrayList<>();
        paths.forEach((member, path) -> {
            List<String> values = read.getOrDefault(path, List.of()).stream().map(String::strip).toList();
            passed.addAll(memberRoles(member, values, named, profiles));
        });
        return passed;
    }

    /**
     * The roles the members the table gives name in a form, a JSON body or, for a member holding an OpenAPI
     * definition, each definition its service says the request's body carries ({@code served}), read once for all
     * such members, or else the definition the member holds, the whole body ({@code raw}) where it is the payload.
     */
    private static List<PassedRole> fromTable(List<PassedRoleMembers.Member> members, Map<String, String> form, JsonNode body, String raw, List<String> served, UnaryOperator<String> named, Function<String, List<String>> profiles) {
        List<PassedRole> passed = new ArrayList<>();
        boolean servedRead = false;
        for (PassedRoleMembers.Member member : members) {
            if (member.openApi() != null) {
                List<String> texts = new ArrayList<>();
                if (!served.isEmpty()) {
                    if (servedRead) {
                        continue;
                    }
                    servedRead = true;
                    texts.addAll(served);
                } else if (member.payload()) {
                    texts.add(raw);
                } else {
                    collect(form.isEmpty() ? body : null, member.steps(), 0, texts);
                }
                passed.addAll(openApiRoles(member, texts.stream().map(PassedRoles::openApiDocument).toList()));
                continue;
            }
            List<String> roles = new ArrayList<>();
            if (!form.isEmpty()) {
                if (member.queryKeys() != null) {
                    form.forEach((key, value) -> {
                        if (member.queryKeys().matcher(key).matches()) {
                            roles.add(value);
                        }
                    });
                }
            } else {
                collect(body, member.steps(), 0, roles);
            }
            passed.addAll(memberRoles(member, roles, named, profiles));
        }
        return passed;
    }

    /**
     * The roles a member's values pass, to the service the table gives it: a member naming an instance profile passes
     * the roles of the profile each value names, by its name or its ARN, as {@code profiles} finds them; one taking a
     * role by name the role {@code named} gives for a name; any other the role ARNs it holds.
     */
    private static List<PassedRole> memberRoles(PassedRoleMembers.Member member, List<String> values, UnaryOperator<String> named, Function<String, List<String>> profiles) {
        List<String> roles;
        if (member.instanceProfile()) {
            roles = new ArrayList<>();
            for (String profile : values) {
                roles.addAll(profiles.apply(profile));
            }
        } else {
            roles = member.byName() ? heldOrNamedRoles(values, named) : values;
        }
        return passed(roles, member.passedTo() == null ? null : ServicePrincipals.of(member.passedTo()));
    }

    /**
     * An OpenAPI definition, JSON or YAML, as API Gateway takes one ("Currently, only OpenAPI definition JSON/YAML
     * files are supported"); null for one that does not parse, which the import refuses.
     */
    private static JsonNode openApiDocument(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return MAPPER.readTree(text);
        } catch (JacksonException expected) {
            // Not JSON, which YAML would also take but for JSON indented with tabs: read as YAML.
            try {
                return YamlHolder.MAPPER.readTree(text);
            } catch (JacksonException e) {
                LOG.debugv(e, "OpenAPI definition does not parse, so it passes no role");
                return null;
            }
        }
    }

    /**
     * The roles among an SNS request's attributes {@code map}, read as the SNS handlers read the map: from a
     * form, each {@code map.entry.N} from 1 up to the first with no key, the last value of a key named twice;
     * from a JSON body, the {@code map} object.
     */
    private static List<PassedRole> snsAttributeRoles(ContainerRequestContext ctx, String map, Set<String> roleAttributes) {
        Map<String, String> form = IamConditionContextResolver.formParameters(ctx);
        Map<String, String> attributes = new LinkedHashMap<>();
        if (!form.isEmpty()) {
            for (int i = 1; form.get(map + ".entry." + i + ".key") != null; i++) {
                attributes.put(form.get(map + ".entry." + i + ".key"), form.get(map + ".entry." + i + ".value"));
            }
        } else {
            JsonNode body = jsonBody(ctx);
            JsonNode values = body == null ? null : body.get(map);
            if (values != null && values.isObject()) {
                values.properties().forEach(entry -> attributes.put(entry.getKey(), JsonNodes.asText(entry.getValue(), null)));
            }
        }
        List<String> roles = new ArrayList<>();
        attributes.forEach((name, value) -> {
            if (roleAttributes.contains(name)) {
                roles.add(value);
            }
        });
        return passed(roles, SNS);
    }

    /**
     * The role an SNS {@code AttributeValue} names, when its {@code AttributeName} is one that names a role; a
     * request with no value names none, and is left to SNS to answer.
     */
    private static List<PassedRole> snsAttributeRole(ContainerRequestContext ctx, Set<String> roleAttributes) {
        Map<String, String> form = IamConditionContextResolver.formParameters(ctx);
        String name;
        String value;
        if (!form.isEmpty()) {
            name = form.get("AttributeName");
            value = form.get("AttributeValue");
        } else {
            JsonNode body = jsonBody(ctx);
            name = body == null ? null : JsonNodes.asText(body.path("AttributeName"), null);
            value = body == null ? null : JsonNodes.asText(body.path("AttributeValue"), null);
        }
        if (name == null || value == null || !roleAttributes.contains(name)) {
            return List.of();
        }
        return passed(List.of(value), SNS);
    }

    /**
     * The role a CloudWatch Logs subscription filter policy's document names; another policy names none.
     */
    private static List<PassedRole> subscriptionFilterPolicyRole(JsonNode body) {
        if (body == null || !SUBSCRIPTION_FILTER_POLICY.equals(JsonNodes.asText(body.path("policyType"), null))) {
            return List.of();
        }
        return passed(values(embeddedJson(body.get("policyDocument")), "RoleArn"), LOGS);
    }

    /**
     * The launch role a Service Catalog launch constraint names in its {@code Parameters}, a JSON document,
     * by {@code RoleArn} or by {@code LocalRoleName}, which names the role of that name in the caller's
     * account without its path. A constraint of another type names no launch role. An update is read by
     * the type Floci keeps for the constraint, since its request names none. The type is matched in any
     * case, since Floci keeps it as given.
     */
    private static List<PassedRole> launchConstraintRoles(JsonNode body, Lookups lookups, boolean update) {
        JsonNode parameters = body == null ? null : embeddedJson(body.get("Parameters"));
        if (parameters == null) {
            return List.of();
        }
        String type;
        if (update) {
            String id = blankToNull(JsonNodes.asText(body.path("Id"), null));
            type = id == null ? null : lookups.serviceCatalogConstraintType(id).orElse(null);
        } else {
            type = JsonNodes.asText(body.path("Type"), null);
        }
        if (!LAUNCH_CONSTRAINT.equalsIgnoreCase(type)) {
            return List.of();
        }
        List<String> roles = new ArrayList<>(values(parameters, "RoleArn"));
        for (String name : values(parameters, "LocalRoleName")) {
            if (!name.isBlank()) {
                roles.add(lookups.heldRoleArn(name).orElseGet(() -> lookups.roleArn(name)));
            }
        }
        return passed(roles, SERVICE_CATALOG);
    }

    /**
     * The roles of the decisions that start a workflow execution, each read from the attributes its
     * {@code decisionType} names, as the SWF handler reads a decision.
     */
    private static List<PassedRole> swfDecisionRoles(JsonNode body) {
        JsonNode decisions = body == null ? null : body.get("decisions");
        if (decisions == null || !decisions.isArray()) {
            return List.of();
        }
        List<String> roles = new ArrayList<>();
        for (JsonNode decision : decisions) {
            String attributes = SWF_EXECUTION_DECISIONS.get(JsonNodes.asText(decision.path("decisionType"), ""));
            if (attributes != null) {
                roles.addAll(values(decision, attributes, "lambdaRole"));
            }
        }
        return passed(roles, SWF);
    }

    /**
     * The JSON document a string member holds; null when the member holds no JSON.
     */
    private static JsonNode embeddedJson(JsonNode member) {
        if (member == null || !member.isString()) {
            return null;
        }
        try {
            return MAPPER.readTree(JsonNodes.asText(member));
        } catch (JacksonException e) {
            // A document that is not JSON has no member to name a role in.
            LOG.debugv(e, "Embedded document is not JSON, so it passes no role");
            return null;
        }
    }

    /**
     * The role AddRoleToInstanceProfile adds, which {@code RoleName} names without its path: the ARN IAM
     * holds it under, or else the one the name gives, so a role IAM does not hold is checked as named.
     */
    private static List<PassedRole> instanceProfileRole(ContainerRequestContext ctx, Lookups lookups) {
        String name = blankToNull(IamConditionContextResolver.formParameters(ctx).get("RoleName"));
        return name == null ? List.of() : passed(List.of(lookups.heldRoleArn(name).orElseGet(() -> lookups.roleArn(name))), EC2);
    }

    private static List<PassedRole> ecsTaskDefinition(JsonNode body, Lookups lookups) {
        List<String> roles = new ArrayList<>(values(body, "taskRoleArn"));
        roles.addAll(values(body, "executionRoleArn"));
        return ecsRoles(roles, ECS_TASKS, lookups);
    }

    /**
     * RunTask and StartTask: the task definition's roles and its overrides to the task, and the volumes' infrastructure role.
     */
    private static List<PassedRole> ecsTask(JsonNode body, Lookups lookups) {
        List<String> taskRoles = new ArrayList<>(taskDefinitionRoles(body, lookups));
        taskRoles.addAll(values(body, "overrides", "taskRoleArn"));
        taskRoles.addAll(values(body, "overrides", "executionRoleArn"));
        List<PassedRole> passed = new ArrayList<>(ecsRoles(taskRoles, ECS_TASKS, lookups));
        passed.addAll(ecsRoles(values(body, "volumeConfigurations", "[]", "managedEBSVolume", "roleArn"), ECS, lookups));
        return passed;
    }

    /**
     * CreateService and UpdateService: the task definition's roles, and the infrastructure roles the service uses.
     */
    private static List<PassedRole> ecsService(JsonNode body, Lookups lookups) {
        List<String> infrastructure = new ArrayList<>(values(body, "role"));
        infrastructure.addAll(values(body, "loadBalancers", "[]", "advancedConfiguration", "roleArn"));
        infrastructure.addAll(values(body, "deploymentConfiguration", "lifecycleHooks", "[]", "roleArn"));
        infrastructure.addAll(values(body, "serviceConnectConfiguration", "services", "[]", "tls", "roleArn"));
        infrastructure.addAll(values(body, "volumeConfigurations", "[]", "managedEBSVolume", "roleArn"));
        infrastructure.addAll(values(body, "vpcLatticeConfigurations", "[]", "roleArn"));
        List<PassedRole> passed = new ArrayList<>(ecsTaskDefinitionRoles(body, lookups));
        passed.addAll(ecsRoles(infrastructure, ECS, lookups));
        return passed;
    }

    private static List<PassedRole> ecsTaskDefinitionRoles(JsonNode body, Lookups lookups) {
        return ecsRoles(taskDefinitionRoles(body, lookups), ECS_TASKS, lookups);
    }

    /**
     * The roles of the task definition the request names; none when it names none.
     */
    private static List<String> taskDefinitionRoles(JsonNode body, Lookups lookups) {
        List<String> reference = values(body, "taskDefinition");
        return reference.isEmpty() || reference.get(0).isBlank() ? List.of()
                : lookups.taskDefinitionRoles(EcsResourceType.TASK_DEFINITION.stem(), reference.get(0));
    }

    /**
     * ECS takes a role by its name as well as by its ARN ({@code taskRoleArn} is "The short name or
     * full Amazon Resource Name (ARN) of the IAM role"), and a name is the role in the request's account.
     */
    private static List<PassedRole> ecsRoles(List<String> roles, String service, Lookups lookups) {
        List<String> arns = new ArrayList<>();
        for (String role : roles) {
            if (!role.isBlank()) {
                arns.add(AwsArnUtils.looksLikeArn(role) ? role : lookups.roleArn(role));
            }
        }
        return passed(arns, service);
    }

    /**
     * An EKS access entry's principal, when its type is one whose nodes run as that role.
     */
    private static List<PassedRole> eksNodeAccessEntry(JsonNode body) {
        List<String> type = values(body, "type");
        return type.contains("EC2_LINUX") || type.contains("EC2_WINDOWS") ? passed(values(body, "principalArn"), EC2) : List.of();
    }

    /**
     * The administration role a StackSet operation passes: the one it names, or else, unless the
     * StackSet uses service-managed permissions, the default one. An update goes by the StackSet's
     * own permission model, which Floci keeps whatever the request names, and one of a StackSet that
     * does not exist passes nothing.
     */
    private static List<PassedRole> stackSetAdministrationRole(String administrationRole, String permissionModel, String stackSetName, Lookups lookups, boolean update) {
        String named = blankToNull(administrationRole);
        if (named != null) {
            return passed(List.of(named), CLOUDFORMATION);
        }
        String model = blankToNull(permissionModel);
        if (update) {
            String name = blankToNull(stackSetName);
            Optional<String> stored = name == null ? Optional.empty() : lookups.stackSetPermissionModel(name);
            if (stored.isEmpty()) {
                return List.of();
            }
            model = stored.get();
        }
        return SERVICE_MANAGED.equals(model) ? List.of() : passed(List.of(lookups.roleArn(STACK_SET_ADMINISTRATION_ROLE)), CLOUDFORMATION);
    }

    /**
     * The roles of the profile a launch configuration names, or else takes from the instance it is made from.
     */
    private static List<PassedRole> launchConfiguration(ContainerRequestContext ctx, Lookups lookups) {
        Map<String, String> form = IamConditionContextResolver.formParameters(ctx);
        String profile = blankToNull(form.get("IamInstanceProfile"));
        String instanceId = blankToNull(form.get("InstanceId"));
        if (profile == null && instanceId != null) {
            profile = lookups.launchConfigurationInstanceProfile(instanceId).orElse(null);
        }
        return fromInstanceProfile(lookups, profile);
    }

    /**
     * StartInstanceRefresh: the roles of the launch template the group launches from once the desired
     * configuration is applied to it, which may name only a version of the group's template or keep the
     * group's version for a template it names, and those of its mixed instances policy's templates.
     */
    private static List<PassedRole> instanceRefresh(ContainerRequestContext ctx, Lookups lookups) {
        Map<String, String> form = IamConditionContextResolver.formParameters(ctx);
        String desired = "DesiredConfiguration.LaunchTemplate.";
        List<PassedRole> passed = new ArrayList<>();
        String group = blankToNull(form.get("AutoScalingGroupName"));
        if (group != null) {
            lookups.instanceRefreshInstanceProfile(group, form.get(desired + "LaunchTemplateId"), form.get(desired + "LaunchTemplateName"), form.get(desired + "Version")).ifPresent(profile -> passed.addAll(fromInstanceProfile(lookups, profile)));
        }
        passed.addAll(mixedInstancesPolicyRoles(form, "DesiredConfiguration.", lookups));
        return passed;
    }

    /**
     * CreateAutoScalingGroup and UpdateAutoScalingGroup: the roles of the launch templates' instance
     * profiles, and a service-linked role and the lifecycle hooks' roles.
     */
    private static List<PassedRole> autoScalingGroup(ContainerRequestContext ctx, Lookups lookups) {
        Map<String, String> form = IamConditionContextResolver.formParameters(ctx);
        List<String> roles = new ArrayList<>();
        String serviceLinkedRole = blankToNull(form.get("ServiceLinkedRoleARN"));
        if (serviceLinkedRole != null && !serviceLinkedRole.endsWith(DEFAULT_AUTOSCALING_ROLE)) {
            roles.add(serviceLinkedRole);
        }
        for (String hook : members(form, "LifecycleHookSpecificationList")) {
            roles.add(form.get(hook + "RoleARN"));
        }
        List<PassedRole> passed = new ArrayList<>(launchTemplateRoles(form, "LaunchTemplate.", lookups));
        passed.addAll(mixedInstancesPolicyRoles(form, "", lookups));
        passed.addAll(passed(roles, AUTOSCALING));
        return passed;
    }

    /**
     * The roles of the mixed instances policy's launch template under {@code prefix}, and of each override's.
     */
    private static List<PassedRole> mixedInstancesPolicyRoles(Map<String, String> form, String prefix, Lookups lookups) {
        String mixed = prefix + "MixedInstancesPolicy.LaunchTemplate.";
        List<PassedRole> passed = new ArrayList<>(launchTemplateRoles(form, mixed + "LaunchTemplateSpecification.", lookups));
        for (String override : members(form, mixed + "Overrides")) {
            passed.addAll(launchTemplateRoles(form, override + "LaunchTemplateSpecification.", lookups));
        }
        return passed;
    }

    /**
     * The roles of the instance profile in the launch template a request names under {@code template}.
     */
    private static List<PassedRole> launchTemplateRoles(Map<String, String> form, String template, Lookups lookups) {
        String id = blankToNull(form.get(template + "LaunchTemplateId"));
        String name = blankToNull(form.get(template + "LaunchTemplateName"));
        if (id == null && name == null) {
            return List.of();
        }
        return lookups.launchTemplateInstanceProfile(id, name, blankToNull(form.get(template + "Version"))).map(profile -> fromInstanceProfile(lookups, profile)).orElse(List.of());
    }

    /**
     * The prefix of each {@code list}.member.N, from 1 up to the first N the form holds nothing under,
     * as the handlers read numbered members.
     */
    private static List<String> members(Map<String, String> form, String list) {
        List<String> members = new ArrayList<>();
        for (int i = 1; ; i++) {
            String member = list + ".member." + i + ".";
            if (form.keySet().stream().noneMatch(key -> key.startsWith(member))) {
                return members;
            }
            members.add(member);
        }
    }

    /**
     * The roles a Redshift request lists under {@code list}, every member the Redshift handler reads: the
     * list's shape names them {@code IamRoleArn}.
     */
    private static List<PassedRole> redshiftRoles(ContainerRequestContext ctx, String list) {
        Pattern member = AwsQueryLists.memberKeys(list, "IamRoleArn");
        List<String> roles = new ArrayList<>();
        IamConditionContextResolver.formParameters(ctx).forEach((key, value) -> {
            if (member.matcher(key).matches()) {
                roles.add(value);
            }
        });
        return passed(roles, REDSHIFT);
    }

    /**
     * A Redshift Serverless namespace's roles, and its default when they do not hold it.
     */
    private static List<PassedRole> namespaceRoles(ContainerRequestContext ctx) {
        JsonNode body = jsonBody(ctx);
        List<String> roles = new ArrayList<>(values(body, "iamRoles", "[]"));
        for (String defaultRole : values(body, "defaultIamRoleArn")) {
            if (!roles.contains(defaultRole)) {
                roles.add(defaultRole);
            }
        }
        return passed(roles, REDSHIFT_SERVERLESS);
    }

    /**
     * The roles an RDS instance or cluster request names: the directory role {@code DomainIAMRoleName}
     * names without its path, which is checked on the ARN IAM holds it under as
     * {@link #instanceProfileRole} checks a role name; and the {@code MonitoringRoleArn} and the
     * {@code AssociatedRoles} where the operation takes them, every associated role at any index, as the RDS
     * handler reads them.
     */
    private static List<PassedRole> rdsDatabaseRoles(String action, ContainerRequestContext ctx, Lookups lookups) {
        Map<String, String> form = IamConditionContextResolver.formParameters(ctx);
        List<String> roles = new ArrayList<>();
        String directoryRole = blankToNull(form.get("DomainIAMRoleName"));
        if (directoryRole != null) {
            roles.add(lookups.heldRoleArn(directoryRole).orElseGet(() -> lookups.roleArn(directoryRole)));
        }
        if (RDS_MONITORING_ROLE.contains(action)) {
            roles.add(form.get("MonitoringRoleArn"));
        }
        if (RDS_ASSOCIATED_ROLES.contains(action)) {
            form.forEach((key, value) -> {
                if (ASSOCIATED_ROLE.matcher(key).matches()) {
                    roles.add(value);
                }
            });
        }
        return passed(roles, RDS);
    }

    /**
     * The role each option of a ModifyOptionGroup request takes in its {@code IAM_ROLE_ARN} setting, read
     * as the RDS handler reads {@code OptionsToInclude}: in either list form, each option from 1 up to the
     * first with no {@code OptionName}, each setting up to the first with no {@code Name}, and of an option
     * naming the setting twice the last.
     */
    private static List<PassedRole> optionGroupRoles(ContainerRequestContext ctx) {
        Map<String, String> form = IamConditionContextResolver.formParameters(ctx);
        List<String> roles = new ArrayList<>();
        for (String options : List.of("OptionsToInclude.OptionConfiguration.", "OptionsToInclude.member.")) {
            for (int option = 1; form.get(options + option + ".OptionName") != null; option++) {
                String role = null;
                for (String settings : List.of(".OptionSettings.OptionSetting.", ".OptionSettings.member.")) {
                    String setting = options + option + settings;
                    for (int index = 1; form.get(setting + index + ".Name") != null; index++) {
                        if (OPTION_ROLE_SETTING.equals(form.get(setting + index + ".Name"))) {
                            role = form.get(setting + index + ".Value");
                        }
                    }
                }
                roles.add(role);
            }
        }
        return passed(roles, RDS);
    }

    /**
     * A DMS endpoint's service access role, and the role members of each engine's settings structure it sets.
     */
    private static List<PassedRole> dmsEndpointRoles(JsonNode body) {
        List<String> roles = new ArrayList<>(values(body, DMS_SERVICE_ACCESS_ROLE));
        if (body != null) {
            for (Map.Entry<String, JsonNode> member : body.properties()) {
                for (String role : DMS_SETTINGS_ROLES.getOrDefault(member.getKey(), List.of())) {
                    roles.addAll(values(member.getValue(), role));
                }
            }
        }
        return passed(roles, DMS);
    }

    private static List<PassedRole> fromJson(ContainerRequestContext ctx, String service, String... path) {
        return passed(values(jsonBody(ctx), path), service);
    }

    /** The roles of each instance profile the attributes of a RegisterContainerInstance request name. */
    private static List<PassedRole> containerInstanceProfile(JsonNode body, Lookups lookups) {
        if (body == null) {
            return List.of();
        }
        List<PassedRole> passed = new ArrayList<>();
        for (JsonNode attribute : body.path("attributes")) {
            if (INSTANCE_PROFILE_ATTRIBUTE.equals(text(attribute, "name"))) {
                passed.addAll(fromInstanceProfile(lookups, text(attribute, "value")));
            }
        }
        return passed;
    }

    /**
     * The roles of the instance profile {@code profile}, given by its name or its ARN.
     */
    private static List<PassedRole> fromInstanceProfile(Lookups lookups, String profile) {
        return passed(instanceProfileRoles(lookups, profile), EC2);
    }

    /**
     * The string {@code member} of {@code body}; null when it is none.
     */
    private static String text(JsonNode body, String member) {
        List<String> found = values(body, member);
        return found.isEmpty() ? null : found.getFirst();
    }
}
