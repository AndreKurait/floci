package io.floci.aws.services.iam.model;

/**
 * Where a simulator's identity or resource policy document came from, which is what it reports
 * for the statement that decided it or for a matching resource grant on an implicitly denied cross-account resource.
 *
 * <p>The {@code Statement} type a result carries names the policy twice over: {@code SourcePolicyId}
 * is "the identifier of the policy that was provided as an input", and {@code SourcePolicyType} is
 * "the type of the policy". Its published values are {@code user}, {@code group}, {@code role},
 * {@code aws-managed}, {@code user-managed}, {@code resource} and {@code none}, and AWS answers none of them: its
 * evaluation suite records {@code IAM Policy} for every identity policy, supplied, embedded or managed. The same
 * recordings name an embedded policy by the kind and the name of who holds it, {@code role_deployer_read-logs}, and a
 * managed one by its own name.
 * AWS's <a href="https://docs.aws.amazon.com/IAM/latest/APIReference/API_SimulatePrincipalPolicy.html#API_SimulatePrincipalPolicy_Example_3">cross-account simulation example</a>
 * names the supplied resource policy after its request parameter, {@code ResourcePolicy}, and reports
 * {@code Resource Policy} as its type.
 * The <a href="https://docs.aws.amazon.com/IAM/latest/APIReference/API_Statement.html">Statement data type</a>
 * lists {@code resource}, and Floci follows the example's response spelling, {@code Resource Policy}.
 *
 * <p>A document no identifier names carries neither member, which is what {@link #unnamed()} is: a grant
 * the account applies to an identity without attaching anything to it has no policy to name, and
 * AWS publishes no spelling for one.
 *
 * @param policyId   the identifier a result reports, or null when nothing names the document
 * @param policyType {@code IAM Policy} for an identity policy, {@code Resource Policy} for a resource policy, or
 *                   null when nothing names the document
 */
public record PolicySource(String policyId, String policyType) {

    /** A policy of an identity: one the request supplied, one embedded in its holder or a managed one. */
    public static final String TYPE_IDENTITY = "IAM Policy";
    /**
     * A policy attached to a resource, reported as {@code ResourcePolicy} of type {@code Resource Policy}
     * in AWS's cross-account simulation example.
     */
    public static final String TYPE_RESOURCE = "Resource Policy";

    /**
     * A document the request supplied, named by the position it arrived under in
     * {@code PolicyInputList}, which is the identifier AWS's own example reports for one:
     * {@code PolicyInputList.1}. The position is the member's own index as the request wrote it,
     * so a list numbered past a gap names the position it used.
     */
    public static PolicySource input(String position) {
        return new PolicySource("PolicyInputList." + position, TYPE_IDENTITY);
    }

    /** The supplied resource policy, named by its request parameter and the resource policy type. */
    public static PolicySource resource() {
        return new PolicySource("ResourcePolicy", TYPE_RESOURCE);
    }

    /**
     * A policy embedded in the entity holding it, {@code user_alice_read-logs}: the kind of the entity, {@code user},
     * {@code group} or {@code role}, its name and the policy's. AWS's evaluation suite records the form for a user
     * and a role; a group's is Floci's by the same form.
     */
    public static PolicySource inline(String policyName, String attachmentType, String attachmentName) {
        return new PolicySource(attachmentType + "_" + attachmentName + "_" + policyName, TYPE_IDENTITY);
    }

    /** A managed policy, AWS's own or the account's, named by its own name. */
    public static PolicySource managed(String policyName) {
        return new PolicySource(policyName, TYPE_IDENTITY);
    }

    /** A document nothing names, whose statements a result can still locate. */
    public static PolicySource unnamed() {
        return new PolicySource(null, null);
    }
}
