package io.floci.aws.services.iam;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.model.CallerContext;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A grant on another account's key authorizes on its own, but never past an explicit deny or an SCP ceiling. */
class KmsGrantPolicyCeilingsTest {
    private static final String RESOURCE = "arn:aws:kms:us-east-1:000000000311:key/example";
    private static final String DENY = """
            {"Statement":[{"Effect":"Deny","Action":"kms:Encrypt","Resource":"*"}]}""";
    private static final String DENY_OTHER_ACTION = """
            {"Statement":[{"Effect":"Deny","Action":"kms:Decrypt","Resource":"*"}]}""";
    private static final String OTHER = """
            {"Statement":[{"Effect":"Allow","Action":"s3:*","Resource":"*"}]}""";
    private static final String ALLOW_ALL = """
            {"Statement":[{"Effect":"Allow","Action":"*","Resource":"*"}]}""";
    private final IamPolicyEvaluator evaluator = new IamPolicyEvaluator(JacksonConfig.jsonMapper());

    @Test
    void grantDoesNotNeedAnIdentityPolicyAllowForTheForeignKey() {
        assertFalse(denied(new CallerContext(List.of(OTHER), null, null, null)));
        assertFalse(denied(new CallerContext(List.of(), null, null, null)));
    }

    @Test
    void explicitIdentitySessionAndBoundaryDeniesEachWin() {
        assertTrue(denied(new CallerContext(List.of(DENY), null, null, null)));
        assertTrue(denied(new CallerContext(List.of(), DENY, null, null)));
        assertTrue(denied(new CallerContext(List.of(), null, DENY, null)));
    }

    @Test
    void aDenyOfAnotherActionDoesNotRefuseTheGrantsAction() {
        assertFalse(denied(new CallerContext(List.of(DENY_OTHER_ACTION), DENY_OTHER_ACTION, DENY_OTHER_ACTION, null)));
    }

    @Test
    void scpWithholdingTheOperationOrExplicitlyDenyingItWins() {
        assertTrue(denied(new CallerContext(List.of(), null, null, List.of(List.of(OTHER)))));
        assertTrue(denied(new CallerContext(List.of(), null, null, List.of(List.of(DENY)))));
    }

    @Test
    void everyScpLevelMustLetTheOperationThrough() {
        assertFalse(denied(new CallerContext(List.of(), null, null, List.of(List.of(ALLOW_ALL)))));
        assertFalse(denied(new CallerContext(List.of(), null, null, List.of(List.of(ALLOW_ALL), List.of(ALLOW_ALL)))));
        assertTrue(denied(new CallerContext(List.of(), null, null, List.of(List.of(ALLOW_ALL), List.of(OTHER)))));
        assertTrue(denied(new CallerContext(List.of(), null, null, List.of(List.of(OTHER), List.of(ALLOW_ALL)))));
        assertTrue(denied(new CallerContext(List.of(), null, null, List.of(List.of(ALLOW_ALL, DENY)))));
    }

    @Test
    void anUnreadableScpDocumentDeniesInsteadOfLettingTheOperationThrough() {
        assertTrue(denied(new CallerContext(List.of(), null, null, List.of(List.of("{not json")))));
    }

    private boolean denied(CallerContext caller) {
        return evaluator.deniesExplicitly(caller, "kms:Encrypt", RESOURCE, Map.of());
    }
}
