package io.floci.aws.services.iam;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.ValidateSignaturesProfile;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.core.SdkResponse;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.PolicyNotAttachableException;

import java.net.URI;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestProfile(ValidateSignaturesProfile.class)
class IamServiceLinkedPolicyAttachabilityIntegrationTest {

    private static final String POLICY_ROOT = "arn:aws:iam::aws:policy/";
    private static final String TRUST = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"sts:AssumeRole",
            "Principal":{"Service":"lambda.amazonaws.com"}}]}
            """;

    private enum PrincipalKind { USER, GROUP, ROLE }

    @TestHTTPResource
    URI endpoint;

    static Stream<Arguments> linkedPoliciesAndPrincipals() {
        return Arrays.stream(PrincipalKind.values()).flatMap(kind -> Stream.of(
                Arguments.of(kind, "AWSSupportServiceRolePolicy"),
                Arguments.of(kind, "AWSEC2OrganizationsServiceRolePolicy")));
    }

    @ParameterizedTest
    @MethodSource("linkedPoliciesAndPrincipals")
    void manualAttachmentOfAServiceLinkedPolicyIsRejectedWithoutChangingAttachments(
            PrincipalKind kind, String policyName) {
        String name = "linked-policy-" + UUID.randomUUID();
        try (IamClient iam = client()) {
            create(iam, kind, name);
            try {
                PolicyNotAttachableException error = assertThrows(PolicyNotAttachableException.class,
                        () -> attach(iam, kind, name, linkedArn(policyName)));
                assertEquals(400, error.statusCode());
                assertEquals("PolicyNotAttachable", error.awsErrorDetails().errorCode());
                assertEquals(List.of(), attached(iam, kind, name));
            } finally {
                cleanup(iam, kind, name);
            }
        }
    }

    @ParameterizedTest
    @EnumSource(PrincipalKind.class)
    void anOrdinaryServiceRolePolicyStillAttachesToEveryPrincipalKind(PrincipalKind kind) {
        String name = "ordinary-policy-" + UUID.randomUUID();
        String arn = POLICY_ROOT + "AWSElasticLoadBalancingProxyBasicRole";
        try (IamClient iam = client()) {
            assertTrue(iam.getPolicy(r -> r.policyArn(arn)).policy().isAttachable());
            create(iam, kind, name);
            try {
                attach(iam, kind, name, arn);
                assertEquals(List.of(arn), attached(iam, kind, name));
            } finally {
                cleanup(iam, kind, name);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"AWSSupportServiceRolePolicy", "AWSEC2OrganizationsServiceRolePolicy"})
    void serviceLinkedPolicyDefaultVersionsRemainReadable(String policyName) {
        String arn = linkedArn(policyName);
        try (IamClient iam = client()) {
            String versionId = iam.getPolicy(r -> r.policyArn(arn)).policy().defaultVersionId();
            String document = iam.getPolicyVersion(r -> r.policyArn(arn).versionId(versionId))
                    .policyVersion().document();
            assertNotNull(document);
            assertFalse(document.isBlank());
            assertTrue(iam.listPolicyVersions(r -> r.policyArn(arn)).versions().stream()
                    .anyMatch(v -> versionId.equals(v.versionId()) && Boolean.TRUE.equals(v.isDefaultVersion())));
        }
    }

    private IamClient client() {
        return AwsTestClients.create(IamClient.builder(), "test", Region.US_EAST_1, endpoint);
    }

    private static String linkedArn(String name) {
        return POLICY_ROOT + "aws-service-role/" + name;
    }

    private static SdkResponse create(IamClient iam, PrincipalKind kind, String name) {
        return switch (kind) {
            case USER -> iam.createUser(r -> r.userName(name));
            case GROUP -> iam.createGroup(r -> r.groupName(name));
            case ROLE -> iam.createRole(r -> r.roleName(name).assumeRolePolicyDocument(TRUST));
        };
    }

    private static SdkResponse attach(IamClient iam, PrincipalKind kind, String name, String arn) {
        return switch (kind) {
            case USER -> iam.attachUserPolicy(r -> r.userName(name).policyArn(arn));
            case GROUP -> iam.attachGroupPolicy(r -> r.groupName(name).policyArn(arn));
            case ROLE -> iam.attachRolePolicy(r -> r.roleName(name).policyArn(arn));
        };
    }

    private static List<String> attached(IamClient iam, PrincipalKind kind, String name) {
        return switch (kind) {
            case USER -> iam.listAttachedUserPolicies(r -> r.userName(name)).attachedPolicies().stream()
                    .map(p -> p.policyArn()).toList();
            case GROUP -> iam.listAttachedGroupPolicies(r -> r.groupName(name)).attachedPolicies().stream()
                    .map(p -> p.policyArn()).toList();
            case ROLE -> iam.listAttachedRolePolicies(r -> r.roleName(name)).attachedPolicies().stream()
                    .map(p -> p.policyArn()).toList();
        };
    }

    private static void cleanup(IamClient iam, PrincipalKind kind, String name) {
        for (String arn : attached(iam, kind, name)) {
            switch (kind) {
                case USER -> iam.detachUserPolicy(r -> r.userName(name).policyArn(arn));
                case GROUP -> iam.detachGroupPolicy(r -> r.groupName(name).policyArn(arn));
                case ROLE -> iam.detachRolePolicy(r -> r.roleName(name).policyArn(arn));
            }
        }
        switch (kind) {
            case USER -> iam.deleteUser(r -> r.userName(name));
            case GROUP -> iam.deleteGroup(r -> r.groupName(name));
            case ROLE -> iam.deleteRole(r -> r.roleName(name));
        }
    }
}
