package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamResourceType;
import jakarta.ws.rs.core.MultivaluedMap;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The refusals IAM answers for an ARN member whose value parses as no ARN. The model declares a
 * length for those members and no pattern, so what AWS answers beyond the length is recorded
 * rather than published, and this is where the recordings are read.
 *
 * <p>{@code PolicyArn} is {@code arnType} on every operation that takes one, and
 * {@link IamRequestShapes} holds it to that length ahead of this check, which is the order #6402
 * settled. A value that clears 20 characters and is still no ARN is refused here rather than
 * reaching the lookup: a 400 {@code ValidationError} on both sides of an attachment, in two
 * sentences. Attaching names the value, {@code ARN <value> is not valid.}, recorded for a bare
 * policy name on 2026-11-03 and for a value that is no ARN at all on all three attach operations
 * on 2026-11-06. Everything else answers {@code Invalid ARN:  Could not be parsed!}, wholly fixed,
 * the value slot rendering empty so two spaces follow the colon: recorded on the three detach
 * operations on 2026-11-06, on {@code ListEntitiesForPolicy} on 2026-11-03 and on
 * {@code GetPolicy} on 2026-10-29.
 *
 * <p>The other operations that take the member carry no recording of their own and answer the
 * parse sentence with the eight that do, which is this emulator's reading under the standing
 * decision rather than a measurement: one member is read by one parser, and the attach side is the
 * exception the recordings name. An older recording disagrees about that side and is no longer
 * followed. LocalStack's AWS-validated snapshots have {@code AttachUserPolicy} and
 * {@code AttachRolePolicy} answering the parse sentence for the same two values, validated
 * 2025-03-06 and 2025-06-19, where all three 2026 recordings have the attach side naming the
 * value, so AWS looks to have reworded it between. {@code docs/services/iam.md} carries both and
 * says which is followed.
 *
 * <p>AWS's evaluation suite adds two cases. An ARN with a path or a name longer than IAM's own can be is
 * {@code Invalid ARN:  Could not be parsed!} on every side, attaching included, and on the ARN members of the role
 * templates, of the last accessed reports and of the delegation requests' owner. An ARN of something that is no
 * policy, a role's among them, is {@code ARN <value> is not valid.} everywhere: {@code ValidationError} where a
 * policy is attached, {@code InvalidInput} where one is read, tagged or detached.
 *
 * <p>{@code PolicySourceArn} is the same type on the two operations that resolve a principal from
 * one, and a value of {@code *} is refused ahead of the declared length rather than by it: AWS
 * answers that value with an entity sentence of its own where the length it publishes for the
 * member is 20, so its entity parse runs first. Recorded on {@code SimulatePrincipalPolicy} on
 * 2026-11-03; {@code GetContextKeysForPrincipalPolicy} takes the same member through the same
 * resolver and answers it the same way, which is a reading rather than a recording.
 */
final class IamArnShapes {

    /** The attach side, which AWS words with the value in it. */
    private static final Set<String> ATTACH_POLICY = Set.of(
            "AttachUserPolicy", "AttachGroupPolicy", "AttachRolePolicy");

    /** What IAM answers wherever it reports nothing it could parse, the value slot left empty. */
    private static final String UNPARSEABLE_ARN = "Invalid ARN:  Could not be parsed!";

    /** The member the two principal simulators resolve an entity from. */
    private static final String POLICY_SOURCE_ARN = "PolicySourceArn";

    /** What {@link #POLICY_SOURCE_ARN} can name. */
    private static final List<IamResourceType> IDENTITIES =
            List.of(IamResourceType.USER, IamResourceType.GROUP, IamResourceType.ROLE);

    private static final String POLICY_ARN = "PolicyArn";

    /** The operations whose ARN is parsed as a policy's is, with the member that carries it. */
    private static final Map<String, String> PARSED_ARNS = Map.of(
            "AcquireRole", "TemplateArn",
            "GetRoleTemplateVersion", "TemplateArn",
            "GenerateServiceLastAccessedDetails", "Arn",
            "ListDelegationRequests", "OwnerId");

    /** {@code pathType}'s and the longest name type's maximum. */
    private static final int MAX_PATH = 512;
    private static final int MAX_NAME = 128;

    private IamArnShapes() {
    }

    /**
     * Refuses an ARN that can name nothing the operation takes: a {@code PolicyArn} on every operation whose generated
     * input shape declares the member, and the members of {@link #PARSED_ARNS}. Runs after the declared constraints,
     * so a value too short to be any ARN keeps answering the length it breaks.
     */
    static void checkArns(String action, MultivaluedMap<String, String> params) {
        String parsed = PARSED_ARNS.get(action);
        String value = parsed == null ? null : params.getFirst(parsed);
        if (value != null && !(AwsArnUtils.isArn(value) && fits(AwsArnUtils.parse(value).resource()))) {
            throw unparseable();
        }
        if (IamRequestShapes.hasMember(action, POLICY_ARN) && params.getFirst(POLICY_ARN) != null) {
            checkPolicyArn(ATTACH_POLICY.contains(action), params.getFirst(POLICY_ARN));
        }
    }

    private static void checkPolicyArn(boolean attaching, String value) {
        if (!AwsArnUtils.isArn(value)) {
            throw attaching ? notValid("ValidationError", value) : unparseable();
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(value);
        if (!"iam".equals(arn.service()) || !arn.resource().startsWith(IamResourceType.POLICY.prefix())) {
            throw notValid(attaching ? "ValidationError" : "InvalidInput", value);
        }
        if (!fits(arn.resource())) {
            throw unparseable();
        }
    }

    /** Whether the path and the name of {@code resource}, {@code policy/team/name}, are no longer than IAM's can be. */
    private static boolean fits(String resource) {
        int name = resource.lastIndexOf('/') + 1;
        return resource.length() - name <= MAX_NAME && name - Math.max(0, resource.indexOf('/')) <= MAX_PATH;
    }

    private static AwsException unparseable() {
        return new AwsException("ValidationError", UNPARSEABLE_ARN, 400);
    }

    private static AwsException notValid(String code, String value) {
        return new AwsException(code, "ARN " + value + " is not valid.", 400);
    }

    /**
     * The kind of entity a {@code PolicySourceArn} names: a user, a group or a role. AWS's evaluation suite records one
     * sentence for every other value: no ARN at all, a policy's or an instance profile's, and a user's whose name is
     * longer than any can be.
     */
    static IamResourceType policySourceType(String value) {
        if (AwsArnUtils.isArn(value)) {
            AwsArnUtils.Arn arn = AwsArnUtils.parse(value);
            for (IamResourceType type : IDENTITIES) {
                if ("iam".equals(arn.service()) && arn.resource().startsWith(type.prefix()) && fits(arn.resource())) {
                    return type;
                }
            }
        }
        throw invalidPolicySource(value);
    }

    static AwsException invalidPolicySource(String value) {
        return new AwsException("InvalidInput", "Invalid ARN provided in the request: " + value, 400);
    }

    /**
     * Refuses a {@code PolicySourceArn} of {@code *}, which names no entity and is answered ahead
     * of the member's declared length. Every other value is left to the length and then to the
     * resolver, which refuses what parses as no ARN in the operation's own sentence.
     */
    static void checkPolicySourceArn(String action, MultivaluedMap<String, String> params) {
        if (!"SimulatePrincipalPolicy".equals(action)
                && !"GetContextKeysForPrincipalPolicy".equals(action)) {
            return;
        }
        if ("*".equals(params.getFirst(POLICY_SOURCE_ARN))) {
            throw anyEntity();
        }
    }

    /** What the simulators answer {@code *} with where they need one entity. */
    static AwsException anyEntity() {
        return new AwsException("InvalidInput",
                "Invalid Entity Arn: * does not clearly define entity type and name.", 400);
    }
}
