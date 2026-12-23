package io.floci.aws.services.cloudformation;

import io.floci.aws.services.cloudformation.GetStackOutputRoleAuthorizer.ExecutionIdentity;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.PolicySource;
import io.floci.aws.services.iam.model.VerifiedIdentityContext;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

class CloudFormationExecutionScopeTest {

    private static ExecutionIdentity identity(boolean verified) {
        return new ExecutionIdentity(
                CallerArns.accountRoot("arn:aws:iam::123456789012:root", "123456789012"),
                CallerContext.of(List.of("{\"Statement\":[]}")), verified);
    }

    @Test
    void unsignedNestedScopeCannotBorrowVerifiedOuterIdentity() {
        ExecutionIdentity verified = identity(true);
        CloudFormationExecutionScope.run(verified, () -> {
            assertEquals(verified, CloudFormationExecutionScope.current().orElseThrow());
            CloudFormationExecutionScope.run(identity(false),
                    () -> assertTrue(CloudFormationExecutionScope.current().isEmpty()));
            assertEquals(verified, CloudFormationExecutionScope.current().orElseThrow());
        });
        assertTrue(CloudFormationExecutionScope.current().isEmpty());
    }

    /** An unverified identity limits a read, and gives a provider no authority. */
    @Test
    void anUnverifiedIdentityIsCheckedButNeverCurrent() {
        ExecutionIdentity unverified = identity(false);
        ExecutionIdentity verified = identity(true);
        assertTrue(CloudFormationExecutionScope.checked().isEmpty());
        CloudFormationExecutionScope.run(unverified, () -> {
            assertEquals(unverified, CloudFormationExecutionScope.checked().orElseThrow());
            assertTrue(CloudFormationExecutionScope.current().isEmpty());
            CloudFormationExecutionScope.run(verified, () -> {
                assertEquals(verified, CloudFormationExecutionScope.checked().orElseThrow());
                assertEquals(verified, CloudFormationExecutionScope.current().orElseThrow());
            });
            assertEquals(unverified, CloudFormationExecutionScope.checked().orElseThrow());
            assertTrue(CloudFormationExecutionScope.current().isEmpty());
        });
        assertTrue(CloudFormationExecutionScope.checked().isEmpty());
    }

    @Test
    void aScopeWithNoIdentityLeavesNothingCheckedAndRestoresTheOuterOne() {
        ExecutionIdentity outer = identity(false);
        CloudFormationExecutionScope.run(outer, () -> {
            CloudFormationExecutionScope.run(null,
                    () -> assertTrue(CloudFormationExecutionScope.checked().isEmpty()));
            assertEquals(outer, CloudFormationExecutionScope.checked().orElseThrow());
        });
    }

    @Test
    void executorReuseAfterFailureDoesNotRetainAuthority() throws Exception {
        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            assertThrows(Exception.class, () -> executor.submit(() ->
                    CloudFormationExecutionScope.run(identity(true), () -> {
                        assertTrue(CloudFormationExecutionScope.current().isPresent());
                        throw new IllegalStateException("Provider failure");
                    })).get());
            assertTrue(executor.submit(() -> CloudFormationExecutionScope.current().isEmpty()).get());
        }
    }

    @Test
    void childThreadsDoNotInheritProviderAuthority() throws Exception {
        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            CloudFormationExecutionScope.run(identity(true), () -> {
                try {
                    assertTrue(executor.submit(() -> CloudFormationExecutionScope.current().isEmpty()).get());
                } catch (Exception failure) {
                    throw new AssertionError(failure);
                }
            });
        }
    }

    @Test
    void permissionCeilingsAreCopiedAndLegacyIdentityIsNotVerified() {
        List<String> identityPolicies = new ArrayList<>(List.of("identity"));
        List<String> scp = new ArrayList<>(List.of("scp"));
        CallerContext policies = new CallerContext(identityPolicies, "session", "boundary",
                List.of(scp), "principal").withManagedSessionPolicies(List.of("managed-session"));
        ExecutionIdentity captured = new ExecutionIdentity(identity(true).caller(), policies, true);
        identityPolicies.clear();
        scp.clear();
        assertEquals(List.of("identity"), captured.policies().identityPolicies());
        assertEquals(List.of(List.of("scp")), captured.policies().scpLevels());
        assertEquals(List.of("managed-session", "session"), captured.policies().sessionPolicyDocuments());
        assertEquals("boundary", captured.policies().boundaryPolicyDocument());
        ExecutionIdentity legacy = new ExecutionIdentity(captured.caller(), captured.policies());
        assertFalse(legacy.signatureVerified());
        CloudFormationExecutionScope.run(legacy,
                () -> assertTrue(CloudFormationExecutionScope.current().isEmpty()));
    }

    @Test
    void capturedIdentityRetainsNamedPoliciesAndVerifiedClaims() {
        PolicySource source = PolicySource.input("1");
        VerifiedIdentityContext claims = new VerifiedIdentityContext(Map.of("aud", List.of("pool")));
        CallerContext policies = CallerContext.named(List.of("identity"), List.of(source), "boundary")
                .withManagedSessionPolicies(List.of("managed-session")).withVerifiedIdentityContext(claims);
        ExecutionIdentity captured = new ExecutionIdentity(identity(true).caller(), policies, true);
        assertEquals(source, captured.policies().identityPolicySource(0));
        assertEquals(claims, captured.policies().verifiedIdentityContext());
        assertEquals(List.of("managed-session"), captured.policies().sessionPolicyDocuments());
        assertEquals("boundary", captured.policies().boundaryPolicyDocument());
    }

    @Test
    void aCallReturnsWhatItsWorkReturnsAndRestoresTheOuterIdentityEvenWhenTheWorkFails() {
        ExecutionIdentity outer = identity(false);
        ExecutionIdentity inner = identity(true);
        CloudFormationExecutionScope.run(outer, () -> {
            String answer = CloudFormationExecutionScope.call(inner, () -> {
                assertEquals(inner, CloudFormationExecutionScope.checked().orElseThrow());
                return "done";
            });

            assertEquals("done", answer);
            assertEquals(outer, CloudFormationExecutionScope.checked().orElseThrow());
            assertThrows(IllegalStateException.class, () -> CloudFormationExecutionScope.call(inner, () -> {
                throw new IllegalStateException("work failed");
            }));
            assertEquals(outer, CloudFormationExecutionScope.checked().orElseThrow());
        });
        assertTrue(CloudFormationExecutionScope.checked().isEmpty());
    }

}
