package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.signer.SignerService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Set;

/**
 * Provisions {@code AWS::Signer::ProfilePermission}, one statement of the policy of a signing profile. {@code Ref} is
 * {@code <StatementId>|<ProfileName>}. Every property is create-only: a change adds the new statement and removes the
 * old one once the update commits, so it needs a new {@code StatementId}, as a profile takes each once.
 *
 * <p>The statement says who else may use the profile, so it is added and removed only where the stack's service role,
 * or the caller of the operation, may do so through Signer ({@link CfnResourceAccess}).
 */
@ApplicationScoped
public class SignerProfilePermissionCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::Signer::ProfilePermission";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final SignerService signer;
    private final CfnResourceAccess access;

    @Inject
    public SignerProfilePermissionCfnProvisioner(SignerService signer, CfnResourceAccess access) {
        this.signer = signer;
        this.access = access;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public boolean requiresItsRequests(String resourceType) {
        return true;
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        boolean stub = CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        if (ctx.isUpdate() && !stub && !ctx.changes(TYPE, props).requiresReplacement()) {
            return;
        }
        String profileName = ctx.resolveOptional(props, "ProfileName");
        String statementId = ctx.resolveOptional(props, "StatementId");
        ObjectNode request = MAPPER.createObjectNode().put("profileName", profileName)
                .put("statementId", statementId)
                .put("action", ctx.resolveOptional(props, "Action"))
                .put("principal", ctx.resolveOptional(props, "Principal"));
        String profileVersion = ctx.resolveOptional(props, "ProfileVersion");
        if (profileVersion != null) {
            request.put("profileVersion", profileVersion);
        }
        access.require("signer:AddProfilePermission", request, ctx.region());
        signer.addProfilePermission(profileName, request, ctx.region());
        r.setPhysicalId(statementId + "|" + profileName);
    }

    /** A statement, or a profile, that is gone has nothing left to delete; a refusal keeps the resource. */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        int separator = physicalId.indexOf('|');
        if (separator < 0) {
            return;
        }
        String statementId = physicalId.substring(0, separator);
        String profileName = physicalId.substring(separator + 1);
        CfnDeletes.safeDelete("signing profile permission", physicalId, () -> {
            String revisionId = signer.getSigningProfile(profileName, region).getRevisionId();
            access.require("signer:RemoveProfilePermission", MAPPER.createObjectNode().put("profileName", profileName)
                    .put("statementId", statementId).put("revisionId", revisionId), region);
            signer.removeProfilePermission(profileName, statementId, revisionId, region);
        }, "ResourceNotFoundException");
    }

    @Override
    public boolean idPrefixCanNameParent(String resourceType) {
        return false;
    }
}
