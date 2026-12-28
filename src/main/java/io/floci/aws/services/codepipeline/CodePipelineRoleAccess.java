package io.floci.aws.services.codepipeline;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.codepipeline.model.CodePipelinePipeline;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.RoleAssumptionAuthorizer;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.s3.S3ObjectActions;
import io.floci.aws.services.s3.S3ResourceArns;
import io.floci.aws.services.s3.S3Service;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Decides what the actions and the condition rules of a pipeline may do, only under IAM enforcement. The API reference
 * has the pipeline's role "either perform actions with no actionRoleArn, or [...] assume roles for actions with an
 * actionRoleArn": CodePipeline assumes the pipeline's role, which has to trust it for the pipeline, and that role the
 * one an action names, whose trust policy and, across accounts, the pipeline role's own policies have to let it. A
 * rule names a "pipeline role", so CodePipeline assumes that one itself.
 *
 * <p>Every method runs in the request scope of the account and the Region the call is made in, which the caller sets.
 */
@ApplicationScoped
public class CodePipelineRoleAccess {

    private static final String GET_OBJECT = "s3:GetObject";
    private static final String ACCESS_DENIED = "AccessDeniedException";
    /** The categories of action that use what is in the pipeline's Region, whatever Region they name. */
    private static final Set<String> IN_THE_PIPELINES_REGION = Set.of("Source", "Approval");

    private final EmulatorConfig config;
    private final ServiceRoleAuthorizer serviceRoles;
    private final RoleAssumptionAuthorizer roleAssumptions;
    private final RoleResourceAccessAuthorizer roleAccess;
    private final IamConditionContextResolver conditions;
    private final IamService iam;
    private final S3Service s3;

    @Inject
    public CodePipelineRoleAccess(EmulatorConfig config, ServiceRoleAuthorizer serviceRoles,
                                  RoleAssumptionAuthorizer roleAssumptions, RoleResourceAccessAuthorizer roleAccess,
                                  IamConditionContextResolver conditions, IamService iam, S3Service s3) {
        this.config = config;
        this.serviceRoles = serviceRoles;
        this.roleAssumptions = roleAssumptions;
        this.roleAccess = roleAccess;
        this.conditions = conditions;
        this.iam = iam;
        this.s3 = s3;
    }

    /**
     * Refuses {@code request}, the request for {@code operation} as {@code <namespace>:<Operation>} that
     * {@code declared}, an action or a rule of {@code pipeline}, sends, unless its role may make it.
     */
    void require(CodePipelinePipeline pipeline, JsonNode declared, String operation, JsonNode request) {
        if (!config.services().iam().enforcementEnabled()) {
            return;
        }
        String role = requireAssumable(pipeline, declared);
        String partition = AwsArnUtils.parse(pipeline.getArn()).partition();
        refuse(roleAccess.requestRefusal(role, operation, SentRequest.json(request), partition,
                regionOf(pipeline, declared), accountOf(pipeline, declared)));
    }

    /**
     * Refuses {@code declared} the object {@code key} of {@code bucket}, or its version {@code versionId}, null for
     * the current one, unless its role may read it. Returns the session S3 asks AWS KMS for the object's key as, or
     * empty with enforcement off.
     */
    Optional<Caller.Session> requireRead(CodePipelinePipeline pipeline, JsonNode declared, String bucket, String key,
                                         String versionId) {
        if (!config.services().iam().enforcementEnabled()) {
            return Optional.empty();
        }
        String role = requireAssumable(pipeline, declared);
        String action = S3ObjectActions.forVersion(GET_OBJECT, versionId);
        String object = S3ResourceArns.object(s3.bucketPartition(bucket), bucket, key);
        Map<String, List<String>> keys = conditions.withResourceContext(
                conditions.objectVersionConditions(action, object, versionId), action, object);
        refuse(roleAccess.refusal(role, action, object, regionOf(pipeline, declared),
                keys == null ? Map.of() : keys));
        return roleAccess.role(role).map(this::session);
    }

    static boolean isRefusal(AwsException error) {
        return ACCESS_DENIED.equals(error.getErrorCode());
    }

    /** The role {@code declared} makes its calls as: the one it names, else the pipeline's. */
    static String roleOf(CodePipelinePipeline pipeline, JsonNode declared) {
        String own = JsonNodes.asText(declared.path("roleArn"), null);
        return own == null || own.isBlank() ? pipelineRole(pipeline) : own;
    }

    /**
     * The account {@code declared} makes its calls in: that of the role an action names when it is another than the
     * account of the pipeline's role, else the pipeline's. The user guide has an action with a role of account B in a
     * pipeline of account A use "the CodeDeploy resources created in AccountB"
     * (pipelines-create-cross-account.html). CodePipeline assumes a rule's role itself, so that is one of the
     * pipeline's account.
     */
    static String accountOf(CodePipelinePipeline pipeline, JsonNode declared) {
        String own = JsonNodes.asText(declared.path("roleArn"), null);
        if (declared.has("ruleTypeId") || !AwsArnUtils.isArn(own)) {
            return pipeline.getAccountId();
        }
        String account = AwsArnUtils.parse(own).accountId();
        String assuming = pipelineRole(pipeline);
        boolean another = !account.isBlank()
                && !(AwsArnUtils.isArn(assuming) && AwsArnUtils.parse(assuming).accountId().equals(account));
        return another ? account : pipeline.getAccountId();
    }

    /**
     * The Region {@code declared} makes its calls in: the one an action or a rule names, else the pipeline's. The user
     * guide has "the AWS resources created for this action" in the Region it names (reference-pipeline-structure.html).
     * It has no source action in another Region than the pipeline's (actions-create-cross-region.html), and wants the
     * topic of an approval in the pipeline's (approvals.html).
     *
     * @throws AwsException it names no Region of the pipeline's partition, where the roles are
     */
    static String regionOf(CodePipelinePipeline pipeline, JsonNode declared) {
        String own = JsonNodes.asText(declared.path("region"), null);
        String category = JsonNodes.asText(declared.path("actionTypeId").path("category"), "");
        if (own == null || own.isBlank() || own.equals(pipeline.getRegion())
                || IN_THE_PIPELINES_REGION.contains(category)) {
            return pipeline.getRegion();
        }
        String partition = AwsRegions.partitionFor(pipeline.getRegion());
        if (!AwsRegions.advertised(partition).contains(own)) {
            throw new AwsException("InvalidActionDeclarationException",
                    own + " is not a Region of the partition " + partition, 400);
        }
        return own;
    }

    private static String pipelineRole(CodePipelinePipeline pipeline) {
        return JsonNodes.asText(pipeline.getDeclaration().path("roleArn"), null);
    }

    private String requireAssumable(CodePipelinePipeline pipeline, JsonNode declared) {
        String role = roleOf(pipeline, declared);
        String assumedByCodePipeline = declared.has("ruleTypeId") ? role : pipelineRole(pipeline);
        refuse(RequestScopes.callAsService(pipeline.getAccountId(), pipeline.getRegion(), () -> serviceRoles
                .refusal(assumedByCodePipeline, pipeline.getAccountId(), ServicePrincipals.of("codepipeline"),
                        pipeline.getArn(), List.of())
                .or(() -> role.equals(assumedByCodePipeline) ? Optional.empty() : roleAssumptions.refusal(
                        assumedByCodePipeline, "sts:AssumeRole", role, pipeline.getRegion(), Map.of()))));
        return role;
    }

    private Caller.Session session(IamRole role) {
        return new Caller.Session(iam.resolvePrincipalContext(role.getArn()), roleAccess.serviceSession(role));
    }

    private static void refuse(Optional<String> refusal) {
        refusal.ifPresent(reason -> {
            throw new AwsException(ACCESS_DENIED, reason, 403);
        });
    }
}
