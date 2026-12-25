package io.floci.aws.services.ssm;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.ssm.model.SsmDocument;
import io.floci.aws.services.ssm.session.SsmSessionService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * IAM's lookups of what Systems Manager holds, for the {@code ssm} namespace: the resources a request names, the tags
 * of a parameter, document, association or session, and what a document records.
 */
@ApplicationScoped
public class SsmStoredResourceArns implements StoredResourceArns {

    private static final String DOCUMENT_TYPE = "DocumentType";

    private final SsmService ssm;
    private final SsmPatchBaselineService patchBaselines;
    private final SsmSessionService sessions;
    /** The sessions of agents on this service's own message channels, stored beside the message gateway's. */
    private final io.floci.aws.services.ssm.SsmSessionService agentSessions;

    @Inject
    public SsmStoredResourceArns(SsmService ssm, SsmPatchBaselineService patchBaselines, SsmSessionService sessions,
                                 io.floci.aws.services.ssm.SsmSessionService agentSessions) {
        this.ssm = ssm;
        this.patchBaselines = patchBaselines;
        this.sessions = sessions;
        this.agentSessions = agentSessions;
    }

    @Override
    public String namespace() {
        return "ssm";
    }

    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return ssm.find(type, names, region);
    }

    /**
     * The association {@code Name} holds on {@code InstanceId}, which a request naming both and no
     * {@code AssociationId} acts on (DeleteAssociation), as Systems Manager holds it; none for a pair it holds no
     * association for, or for a request that leaves one of them out, which the handler refuses.
     */
    @Override
    public Optional<String> findByMembers(String type, List<String> members, List<String> names, String region) {
        int name = members.indexOf("Name");
        int instance = members.indexOf("InstanceId");
        if (!SsmResourceType.ASSOCIATION.stem().equals(type) || members.size() != 2 || names.size() != 2
                || name < 0 || instance < 0) {
            return findByMembers(type, names, region);
        }
        String associationName = names.get(name);
        String instanceId = names.get(instance);
        if (associationName == null || associationName.isEmpty() || instanceId == null || instanceId.isEmpty()) {
            return Optional.empty();
        }
        return ssm.associationArnOf(associationName, instanceId, region);
    }

    @Override
    public Optional<String> resolveNamedForOperation(String operation, String type, String name, String region) {
        return ssm.resolveNamedForOperation(operation, type, name, region);
    }

    /** The document a session runs, or the patch baseline a request is answered with, when it names none. */
    @Override
    public Optional<String> findDefault(String type, String region) {
        return SsmResourceType.PATCH_BASELINE.stem().equals(type)
                ? patchBaselines.defaultArn(SsmPatchBaselineService.DEFAULT_OPERATING_SYSTEM, region)
                : ssm.findDefault(type, region);
    }

    /** As {@link SsmService#through}, and the caller's default patch baseline for an {@code OperatingSystem}. */
    @Override
    public List<String> through(String member, String value, String region) {
        return "OperatingSystem".equals(member) ? patchBaselines.defaultArn(value, region).stream().toList()
                : ssm.through(member, value, region);
    }

    @Override
    public boolean reachedInItsAccount(String arn, String accountId) {
        return ssm.reachedInItsAccount(arn, accountId);
    }

    /** The tags held on the resource {@code arn} names; a session's are those Session Manager applied to it. */
    @Override
    public Map<String, String> storedTags(String arn) {
        Map<String, String> session = ssm.resourceArn(arn).map(this::sessionTags).orElse(Map.of());
        return session.isEmpty() ? ssm.storedTags(arn) : session;
    }

    private Map<String, String> sessionTags(AwsArnUtils.Arn arn) {
        Map<String, String> tags = sessions.storedTags(arn);
        return tags.isEmpty() ? agentSessions.storedTags(arn) : tags;
    }

    /**
     * What the document {@code arn} names, or the one an automation definition of that name runs, records in each of
     * {@code members}, as botocore names those members of a {@code DocumentDescription}: its {@code DocumentType}. No
     * document Floci holds records a {@code CategoryEnum}: the user guide says "Categories are only supported for
     * documents owned by Amazon", and Floci has no category for the Amazon documents it serves.
     */
    @Override
    public Map<String, List<String>> recordedValues(String arn, Collection<String> members) {
        if (!members.contains(DOCUMENT_TYPE)) {
            return Map.of();
        }
        return ssm.storedDocument(arn).map(SsmDocument::getDocumentType)
                .map(type -> Map.of(DOCUMENT_TYPE, List.of(type)))
                .orElse(Map.of());
    }
}
