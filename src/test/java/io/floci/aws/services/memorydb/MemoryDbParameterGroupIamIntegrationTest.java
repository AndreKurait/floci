package io.floci.aws.services.memorydb;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.memorydb.MemoryDbGroupFixture.User;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.core.SdkResponse;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.memorydb.MemoryDbClient;
import software.amazon.awssdk.services.memorydb.model.CreateParameterGroupResponse;
import software.amazon.awssdk.services.memorydb.model.Tag;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.Credentials;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static io.floci.aws.services.memorydb.MemoryDbGroupFixture.allow;
import static io.floci.aws.services.memorydb.MemoryDbGroupFixture.assertDenied;
import static io.floci.aws.services.memorydb.MemoryDbGroupFixture.deny;
import static io.floci.aws.services.memorydb.MemoryDbGroupFixture.policy;
import static io.floci.aws.services.memorydb.MemoryDbGroupFixture.tag;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class MemoryDbParameterGroupIamIntegrationTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final Tag BLUE = tag("team", "blue");

    @RegisterExtension
    final MemoryDbGroupFixture groups = new MemoryDbGroupFixture(Region.US_EAST_1);
    private final String name = groups.name();
    private final String arn = groups.arn(name);

    @ParameterizedTest
    @ValueSource(strings = {"DescribeParameterGroups", "DescribeParameters", "UpdateParameterGroup",
            "ResetParameterGroup", "DeleteParameterGroup"})
    void namedGrantUsesCanonicalActualGroupAndDoesNotGrantAnotherGroup(String operation) {
        String other = groups.name();
        assertEquals(arn, groups.create(name).arn());
        groups.create(other);
        MemoryDbClient caller = groups.caller(allow("memorydb:" + operation, arn));
        assertDenied(operation, () -> invoke(caller, operation, other));
        assertTrue(groups.group(other).isPresent());
        invoke(caller, operation, name.toUpperCase(Locale.ROOT));
        assertEquals(!operation.equals("DeleteParameterGroup"), groups.group(name).isPresent());
    }

    @Test
    void primaryCreateRequiresWildcardAndTaggedCreateRequiresAdditionalTagPermission() {
        MemoryDbClient caller = groups.caller(allow("memorydb:CreateParameterGroup", "*"));
        assertDenied("TagResource", () -> create(caller, name, BLUE));
        assertTrue(groups.group(name).isEmpty());
        assertEquals(name, create(caller, name).parameterGroup().name());
    }

    @Test
    void taggedMixedCaseCreateChecksTheCanonicalCreatedArnAndRequestTags() {
        MemoryDbClient caller = groups.caller(allow("memorydb:CreateParameterGroup", "*"),
                allow("memorydb:TagResource", arn, Map.of("StringEquals", Map.of("aws:RequestTag/team", "blue"),
                        "ForAllValues:StringEquals", Map.of("aws:TagKeys", List.of("team")))));
        assertDenied("TagResource", () -> create(caller, name.toUpperCase(Locale.ROOT), tag("team", "red")));
        assertTrue(groups.group(name).isEmpty());
        assertEquals(arn, create(caller, name.toUpperCase(Locale.ROOT), BLUE).parameterGroup().arn());
        assertCreatedBlue();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void presignedTaggedCreateKeepsCallerIncludingBlankAuthorization(boolean blankAuthorization) throws Exception {
        User user = groups.user(allow("memorydb:CreateParameterGroup", "*"));
        byte[] body = MAPPER.writeValueAsBytes(Map.of("ParameterGroupName", name.toUpperCase(Locale.ROOT),
                "Family", "memorydb_redis6", "Tags", List.of(Map.of("Key", "team", "Value", "blue"))));
        URI signed = user.signer().presignedUri("POST", MemoryDbGroupFixture.endpoint(), Map.of(), body);
        HttpRequest.Builder request = HttpRequest.newBuilder(signed)
                .header("Content-Type", "application/x-amz-json-1.1")
                .header("X-Amz-Target", "AmazonMemoryDB.CreateParameterGroup")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        if (blankAuthorization) {
            request.header("Authorization", " ");
        }
        try (HttpClient http = HttpClient.newHttpClient()) {
            assertEquals(403, http.send(request.build(), HttpResponse.BodyHandlers.ofString()).statusCode());
            assertTrue(groups.group(name).isEmpty());
            groups.iam().putUserPolicy(put -> put.userName(user.name()).policyName("access").policyDocument(
                    policy(allow("memorydb:CreateParameterGroup", "*"), allow("memorydb:TagResource", arn))));
            HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode(), response.body());
            assertEquals(arn, MAPPER.readTree(response.body()).path("ParameterGroup").path("ARN").asString());
        }
        assertCreatedBlue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"DescribeParameterGroups", "DescribeParameters", "UpdateParameterGroup",
            "ResetParameterGroup"})
    void freshResourceTagsControlEachNamedReadOrMutation(String operation) {
        groups.create(name, BLUE);
        MemoryDbClient caller = groups.caller(allow("memorydb:" + operation, arn,
                Map.of("StringEquals", Map.of("aws:ResourceTag/team", "blue"))));
        invoke(caller, operation, name);
        tagGroup(tag("team", "red"));
        assertDenied(operation, () -> invoke(caller, operation, name));
        groups.root().untagResource(request -> request.resourceArn(arn).tagKeys("team"));
        assertDenied(operation, () -> invoke(caller, operation, name));
        tagGroup(BLUE);
        invoke(caller, operation, name);
    }

    @Test
    void explicitDeleteDenyFromCurrentTagsPreventsDeletion() {
        groups.create(name);
        tagGroup(tag("keep", "yes"));
        MemoryDbClient caller = groups.caller(allow("memorydb:DeleteParameterGroup", arn),
                deny("memorydb:DeleteParameterGroup", arn,
                        Map.of("StringEquals", Map.of("aws:ResourceTag/keep", "yes"))));
        assertDenied("DeleteParameterGroup", () -> invoke(caller, "DeleteParameterGroup", name));
        assertTrue(groups.group(name).isPresent());
        groups.root().untagResource(request -> request.resourceArn(arn).tagKeys("keep"));
        invoke(caller, "DeleteParameterGroup", name);
    }

    @Test
    void permissionBoundaryLimitsGroupMutation() {
        groups.create(name);
        User user = groups.user(allow("memorydb:*", arn));
        String boundary = groups.iam().createPolicy(request -> request.policyName(name).policyDocument(
                policy(allow("memorydb:DescribeParameters", arn)))).policy().arn();
        groups.afterwards(() -> groups.iam().deletePolicy(request -> request.policyArn(boundary)));
        groups.iam().putUserPermissionsBoundary(
                request -> request.userName(user.name()).permissionsBoundary(boundary));
        groups.afterwards(() -> groups.iam().deleteUserPermissionsBoundary(
                request -> request.userName(user.name())));
        assertReadsButCannotUpdate(user.client());
        assertEquals("0", groups.snapshot(name).orElseThrow().parameters().get("timeout").value());
    }

    @Test
    void actualStsSessionPolicyLimitsGroupMutation() {
        groups.create(name);
        String role = groups.iam().createRole(request -> request.roleName(name).assumeRolePolicyDocument("""
                {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Action": "sts:AssumeRole",
                  "Principal": {"AWS": "arn:aws:iam::000000000000:root"}}]}""")).role().arn();
        groups.afterwards(() -> groups.iam().deleteRole(request -> request.roleName(name)));
        groups.iam().putRolePolicy(request -> request.roleName(name).policyName("access")
                .policyDocument(policy(allow("memorydb:*", arn))));
        groups.afterwards(() -> groups.iam().deleteRolePolicy(
                request -> request.roleName(name).policyName("access")));
        Credentials session;
        try (StsClient sts = AwsTestClients.create(StsClient.builder(), "test", Region.US_EAST_1)) {
            session = sts.assumeRole(request -> request.roleArn(role).roleSessionName("memory-session")
                    .policy(policy(allow("memorydb:DescribeParameters", arn)))).credentials();
        }
        assertReadsButCannotUpdate(groups.client(AwsSessionCredentials.create(session.accessKeyId(),
                session.secretAccessKey(), session.sessionToken())));
    }

    private SdkResponse invoke(MemoryDbClient client, String operation, String name) {
        return MemoryDbGroupFixture.invoke(client, operation, name, arn);
    }

    private static CreateParameterGroupResponse create(MemoryDbClient client, String name, Tag... tags) {
        return client.createParameterGroup(request -> request.parameterGroupName(name).family("memorydb_redis6")
                .tags(tags));
    }

    private void tagGroup(Tag tag) {
        groups.root().tagResource(request -> request.resourceArn(arn).tags(tag));
    }

    private void assertCreatedBlue() {
        MemoryDbGroupFixture.Snapshot created = groups.snapshot(name).orElseThrow();
        assertEquals(name, created.group().name());
        assertEquals(Map.of("team", "blue"), created.tags());
    }

    private void assertReadsButCannotUpdate(MemoryDbClient caller) {
        assertFalse(caller.describeParameters(request -> request.parameterGroupName(name)).parameters().isEmpty());
        assertDenied("UpdateParameterGroup", () -> invoke(caller, "UpdateParameterGroup", name));
    }
}
