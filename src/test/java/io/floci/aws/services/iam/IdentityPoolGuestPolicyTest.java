package io.floci.aws.services.iam;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.model.CallerContext;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** What the session policies an identity pool limits its guests with leave of a role's permissions. */
class IdentityPoolGuestPolicyTest {

    private static final String ALL = "{\"Statement\":{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\"}}";
    private final IamPolicyEvaluator evaluator = new IamPolicyEvaluator(JacksonConfig.jsonMapper());

    @Test
    void aGuestMayDoWhatItsRoleAndEitherSessionPolicyAllow() {
        IamAuthorizedActions.GuestSessionPolicy policy = IamAuthorizedActions.guestSessionPolicy();
        CallerContext guest = guest(List.of(ALL), policy.defaultRegions());
        for (String allowed : List.of("s3:GetObject", "kms:Encrypt", "rum:PutRumEvents", "textract:AnalyzeDocument")) {
            assertEquals(Decision.ALLOW, decision(guest, allowed), allowed);
        }
        assertEquals(Decision.DENY, decision(guest, "iam:GetRole"));
        assertEquals(Decision.DENY, decision(guest(List.of(ALL), policy.otherRegions()), "textract:AnalyzeDocument"));
        assertEquals(Decision.DENY, decision(guest(List.of(), policy.defaultRegions()), "s3:GetObject"));
    }

    private static CallerContext guest(List<String> rolePolicies, String inline) {
        String managed = AwsManagedPolicies.POLICIES.stream()
                .filter(policy -> policy.name().equals(IamAuthorizedActions.guestSessionPolicy().managedPolicy()))
                .findFirst().orElseThrow().document();
        return new CallerContext(rolePolicies, inline, null).withManagedSessionPolicies(List.of(managed));
    }

    private Decision decision(CallerContext caller, String action) {
        return evaluator.evaluate(caller, null, action, "*", Map.of());
    }
}
