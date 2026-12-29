package io.floci.aws.services.secretsmanager;

import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.secretsmanager.model.Secret;
import io.floci.core.storage.InMemoryStorage;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SecretsManagerJsonHandlerTest {

    private static final String REGION = "us-east-1";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String INVALID_NAME = "Invalid name. Must be a valid name containing alphanumeric characters, "
            + "or any of the following: -/_+=.@!";

    private static final String BOTH_VALUES =
            "You can't specify both a binary secret value and a string secret value in the same secret.";

    private SecretsManagerService service;
    private Requests handler;
    private SecretKeyAuthorizer keys;

    @AfterEach
    void shutdownRotationExecutor() {
        service.shutdown();
    }

    @BeforeEach
    void setUp() {
        service = new SecretsManagerService(new InMemoryStorage<>(), 30);
        keys = mock(SecretKeyAuthorizer.class);
        when(keys.requestAccess(any(), any())).thenReturn(SecretKeyAccess.UNCHECKED);
        handler = new Requests(new SecretsManagerJsonHandler(service, MAPPER, mock(IamEnforcementFilter.class),
                mock(RoleResourceAccessAuthorizer.class), mock(ServiceCallAuthorizer.class),
                mock(IamConditionContextResolver.class), keys, mock(SecretsManagerEventPublisher.class),
                new ResourcePolicyValidator(arn -> !arn.endsWith("/absent"))));
    }

    /** The handler as a signed request reaches it. */
    private record Requests(SecretsManagerJsonHandler handler) {

        Response handle(String action, JsonNode request, String region) {
            return handler.handle(action, request, region, Caller.signer("Credential=test"));
        }
    }

    private String getRandomPassword(ObjectNode request) {
        Response response = handler.handle("GetRandomPassword", request, REGION);
        assertThat(response.getStatus(), is(200));
        return ((ObjectNode) response.getEntity()).get("RandomPassword").asString();
    }

    @Test
    void defaultLengthIs32() {
        assertThat(getRandomPassword(MAPPER.createObjectNode()), hasLength(32));
    }

    @Test
    void customLength() {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("PasswordLength", 20);
        assertThat(getRandomPassword(request), hasLength(20));
    }

    /**
     * GetRandomPassword's flags are read as the request check passes them and as IAM reads a boolean: {@code "TRUE"} in
     * any case excludes the characters it names.
     */
    @Test
    void flagsGivenAsTextInAnyCaseAreRead() {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("PasswordLength", 256);
        request.put("ExcludeNumbers", "TRUE");
        request.put("ExcludeUppercase", "tRuE");
        request.put("ExcludePunctuation", "True");
        assertThat(getRandomPassword(request), matchesPattern("[a-z]+"));
    }

    @Test
    void lengthAbove4096Returns400() {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("PasswordLength", 4097);
        assertRefused("ValidationException", "GetRandomPassword", request);
    }

    @Test
    void lengthBelowOneReturns400() {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("PasswordLength", 0);
        assertRefused("ValidationException", "GetRandomPassword", request);
    }

    @Test
    void excludeLowercase() {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("ExcludeLowercase", true);
        assertThat(getRandomPassword(request), not(matchesPattern(".*[a-z].*")));
    }

    @Test
    void excludeUppercase() {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("ExcludeUppercase", true);
        assertThat(getRandomPassword(request), not(matchesPattern(".*[A-Z].*")));
    }

    @Test
    void excludeNumbers() {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("ExcludeNumbers", true);
        assertThat(getRandomPassword(request), not(matchesPattern(".*[0-9].*")));
    }

    @Test
    void excludePunctuation() {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("ExcludePunctuation", true);
        assertThat(getRandomPassword(request), not(matchesPattern(".*[!\"#$%&'()*+,\\-./:;<=>?@\\[\\\\\\]^_`{|}~].*")));
    }

    @Test
    void aSelectionWithoutATypeIsRefused() {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("IncludeSpace", true);
        request.put("ExcludeLowercase", true);
        request.put("ExcludeUppercase", true);
        request.put("ExcludeNumbers", true);
        request.put("ExcludePunctuation", true);
        assertRefusal("InvalidRequestException", "All characters have been excluded from selection.",
                "GetRandomPassword", request);
    }

    @Test
    void excludeCharacters() {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("ExcludeCharacters", "aeiouAEIOU");
        assertThat(getRandomPassword(request), not(matchesPattern(".*[aeiouAEIOU].*")));
    }

    @Test
    void requireEachIncludedTypeDefaultsTrue() {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("PasswordLength", 100);
        String password = getRandomPassword(request);
        assertThat(password, matchesPattern(".*[a-z].*"));
        assertThat(password, matchesPattern(".*[A-Z].*"));
        assertThat(password, matchesPattern(".*[0-9].*"));
        assertThat(password, hasLength(100));
    }

    @Test
    void requireEachIncludedTypeFalse() {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("ExcludeLowercase", true);
        request.put("ExcludeUppercase", true);
        request.put("ExcludePunctuation", true);
        request.put("RequireEachIncludedType", false);
        assertThat(getRandomPassword(request), matchesPattern("[0-9]+"));
    }

    @Test
    void describeSecretResponseIncludesKmsKeyId() {
        ObjectNode createReq = MAPPER.createObjectNode();
        createReq.put("Name", "kms-secret");
        createReq.put("KmsKeyId", "my-kms-key");
        handler.handle("CreateSecret", createReq, REGION);

        ObjectNode describeReq = MAPPER.createObjectNode();
        describeReq.put("SecretId", "kms-secret");
        Response response = handler.handle("DescribeSecret", describeReq, REGION);
        
        assertThat(response.getStatus(), is(200));
        ObjectNode body = (ObjectNode) response.getEntity();
        assertThat(body.get("KmsKeyId").asString(), is("my-kms-key"));
    }

    @Test
    void describeSecretOmitsRotationEnabledAndLastAccessedDateForAFreshSecret() {
        createSecret("fresh-secret");

        ObjectNode described = describe("fresh-secret");

        assertThat(described.has("RotationEnabled"), is(false));
        assertThat(described.has("LastAccessedDate"), is(false));
    }

    @Test
    void describeSecretReturnsLastAccessedDateAfterGetSecretValue() {
        createSecret("read-secret");
        ObjectNode getReq = MAPPER.createObjectNode();
        getReq.put("SecretId", "read-secret");
        long before = Instant.now().truncatedTo(ChronoUnit.DAYS).getEpochSecond();
        handler.handle("GetSecretValue", getReq, REGION);
        long after = Instant.now().truncatedTo(ChronoUnit.DAYS).getEpochSecond();

        // AWS stamps the UTC day, truncated to midnight, not the read time.
        double accessed = describe("read-secret").get("LastAccessedDate").asDouble();
        assertThat(accessed == before || accessed == after, is(true));
    }

    @Test
    void listSecretsOmitsRotationEnabledForASecretNeverConfiguredForRotation() {
        createSecret("list-fresh");
        createSecret("list-rotating");
        enableRotation("list-rotating");

        ObjectNode body = (ObjectNode) handler.handle("ListSecrets", MAPPER.createObjectNode(), REGION).getEntity();

        for (JsonNode entry : body.get("SecretList")) {
            if ("list-fresh".equals(entry.get("Name").asString())) {
                assertThat(entry.has("RotationEnabled"), is(false));
            } else {
                assertThat(entry.get("RotationEnabled").asBoolean(), is(true));
            }
        }
    }

    @Test
    void targetAttachmentOwnershipIsNotExposedByPublicResponses() {
        ObjectNode createReq = MAPPER.createObjectNode();
        createReq.put("Name", "attached-secret");
        handler.handle("CreateSecret", createReq, REGION);
        service.claimTargetAttachment("attached-secret", "stack/Attachment", REGION);

        ObjectNode describeReq = MAPPER.createObjectNode();
        describeReq.put("SecretId", "attached-secret");
        ObjectNode described = (ObjectNode) handler
                .handle("DescribeSecret", describeReq, REGION)
                .getEntity();
        ObjectNode listed = (ObjectNode) ((ObjectNode) handler
                .handle("ListSecrets", MAPPER.createObjectNode(), REGION)
                .getEntity())
                .path("SecretList")
                .path(0);

        assertThat(described.has("targetAttachmentOwner"), is(false));
        assertThat(described.has("TargetAttachmentOwner"), is(false));
        assertThat(listed.has("targetAttachmentOwner"), is(false));
        assertThat(listed.has("TargetAttachmentOwner"), is(false));
    }

    @Test
    void owningServiceIsReportedByDescribeAndList() {
        service.createSecret("rds!db-1234", "value", null, null, null, null, "rds", REGION);

        ObjectNode describeReq = MAPPER.createObjectNode();
        describeReq.put("SecretId", "rds!db-1234");
        ObjectNode described = (ObjectNode) handler
                .handle("DescribeSecret", describeReq, REGION)
                .getEntity();
        ObjectNode listed = (ObjectNode) ((ObjectNode) handler
                .handle("ListSecrets", MAPPER.createObjectNode(), REGION)
                .getEntity())
                .path("SecretList")
                .path(0);

        assertThat(described.get("OwningService").asString(), is("rds"));
        assertThat(listed.get("OwningService").asString(), is("rds"));
    }

    // Catches: a Type that CreateSecret or UpdateSecret takes and the answers leave out, and one longer than AWS takes.
    @Test
    void typeIsReportedByDescribeAndListAndChangedByUpdate() {
        ObjectNode create = MAPPER.createObjectNode().put("Name", "partner").put("SecretString", "s");
        handler.handle("CreateSecret", create.put("Type", "SnowflakePat"), REGION);
        ObjectNode named = MAPPER.createObjectNode().put("SecretId", "partner");
        assertThat(type(handler.handle("DescribeSecret", named, REGION)), is("SnowflakePat"));

        handler.handle("UpdateSecret", named.deepCopy().put("Description", "d"), REGION);
        assertThat(type(handler.handle("DescribeSecret", named, REGION)), is("SnowflakePat"));
        handler.handle("UpdateSecret", named.deepCopy().put("Type", "DatadogApiKey"), REGION);
        assertThat(type(handler.handle("DescribeSecret", named, REGION)), is("DatadogApiKey"));
        JsonNode list = (JsonNode) handler.handle("ListSecrets", MAPPER.createObjectNode(), REGION).getEntity();
        assertThat(list.path("SecretList").path(0).path("Type").asString(), is("DatadogApiKey"));

        createSecret("plain");
        ObjectNode plain = MAPPER.createObjectNode().put("SecretId", "plain");
        assertThat(((JsonNode) handler.handle("DescribeSecret", plain, REGION).getEntity()).has("Type"), is(false));
        assertThrows(AwsException.class,
                () -> handler.handle("UpdateSecret", plain.deepCopy().put("Type", "x".repeat(257)), REGION));
    }

    private static String type(Response described) {
        return ((JsonNode) described.getEntity()).path("Type").asString();
    }

    @Test
    void listSecretsFiltersByOwningService() {
        service.createSecret("rds!db-1234", "value", null, null, null, null, "rds", REGION);
        ObjectNode createReq = MAPPER.createObjectNode();
        createReq.put("Name", "ordinary-secret");
        handler.handle("CreateSecret", createReq, REGION);

        ObjectNode listReq = MAPPER.createObjectNode();
        listReq.putArray("Filters").addObject().put("Key", "owning-service").putArray("Values").add("rds");
        ObjectNode owned = (ObjectNode) handler.handle("ListSecrets", listReq, REGION).getEntity();

        assertThat(owned.get("SecretList").size(), is(1));
        assertThat(owned.get("SecretList").get(0).get("Name").asString(), is("rds!db-1234"));

        // A leading "!" negates a filter, so this selects the secrets no service owns.
        ObjectNode negatedReq = MAPPER.createObjectNode();
        negatedReq.putArray("Filters").addObject().put("Key", "owning-service").putArray("Values").add("!rds");
        ObjectNode unowned = (ObjectNode) handler.handle("ListSecrets", negatedReq, REGION).getEntity();

        assertThat(unowned.get("SecretList").size(), is(1));
        assertThat(unowned.get("SecretList").get(0).get("Name").asString(), is("ordinary-secret"));
    }

    @Test
    void ownerlessSecretsOmitOwningService() {
        ObjectNode createReq = MAPPER.createObjectNode();
        createReq.put("Name", "ordinary-secret");
        handler.handle("CreateSecret", createReq, REGION);

        ObjectNode describeReq = MAPPER.createObjectNode();
        describeReq.put("SecretId", "ordinary-secret");
        ObjectNode described = (ObjectNode) handler
                .handle("DescribeSecret", describeReq, REGION)
                .getEntity();

        assertThat(described.has("OwningService"), is(false));
    }

    @Test
    void rotateServiceManagedSecretSucceedsOverTheWire() {
        service.createSecret("rds!db-5678", "value", null, null, null, null, "rds", REGION);

        // The call terraform's aws_secretsmanager_secret_rotation makes for a managed secret:
        // rotation rules, no RotationLambdaARN.
        ObjectNode rotateReq = MAPPER.createObjectNode();
        rotateReq.put("SecretId", "rds!db-5678");
        rotateReq.putObject("RotationRules").put("AutomaticallyAfterDays", 7);
        Response response = handler.handle("RotateSecret", rotateReq, REGION);

        assertThat(response.getStatus(), is(200));
        assertThat(((ObjectNode) response.getEntity()).get("Name").asString(), is("rds!db-5678"));

        ObjectNode describeReq = MAPPER.createObjectNode();
        describeReq.put("SecretId", "rds!db-5678");
        ObjectNode described = (ObjectNode) handler
                .handle("DescribeSecret", describeReq, REGION)
                .getEntity();
        assertThat(described.get("RotationEnabled").asBoolean(), is(true));
        assertThat(described.path("RotationRules").get("AutomaticallyAfterDays").asInt(), is(7));
        assertThat(described.has("RotationLambdaARN"), is(false));
    }

    @Test
    void rotateServiceManagedSecretReturnsAVersionThatResolves() {
        service.createSecret("rds!db-9012", "value", null, null, null, null, "rds", REGION);

        ObjectNode rotateReq = MAPPER.createObjectNode();
        rotateReq.put("SecretId", "rds!db-9012");
        rotateReq.putObject("RotationRules").put("AutomaticallyAfterDays", 7);
        ObjectNode rotated = (ObjectNode) handler.handle("RotateSecret", rotateReq, REGION).getEntity();

        // Nothing stages a version for the request token here, so the reported VersionId has to be
        // one a caller can actually read back.
        ObjectNode getReq = MAPPER.createObjectNode();
        getReq.put("SecretId", "rds!db-9012");
        getReq.put("VersionId", rotated.get("VersionId").asString());
        Response response = handler.handle("GetSecretValue", getReq, REGION);

        assertThat(response.getStatus(), is(200));
        assertThat(((ObjectNode) response.getEntity()).get("SecretString").asString(), is("value"));
    }

    @Test
    void listSecretsResponseIncludesKmsKeyId() {
        ObjectNode createReq = MAPPER.createObjectNode();
        createReq.put("Name", "list-kms-secret");
        createReq.put("KmsKeyId", "list-kms-key");
        handler.handle("CreateSecret", createReq, REGION);

        Response response = handler.handle("ListSecrets", MAPPER.createObjectNode(), REGION);
        
        assertThat(response.getStatus(), is(200));
        ObjectNode body = (ObjectNode) response.getEntity();
        ObjectNode secret = (ObjectNode) body.get("SecretList").get(0);
        assertThat(secret.get("KmsKeyId").asString(), is("list-kms-key"));
        assertThat(secret.has("CreatedDate"), is(true));
    }

    private void createSecret(String name) {
        ObjectNode req = MAPPER.createObjectNode();
        req.put("Name", name);
        req.put("SecretString", "value");
        handler.handle("CreateSecret", req, REGION);
    }

    @Test
    void listSecretsHonorsMaxResultsAndPaginatesWithNextToken() {
        for (int i = 1; i <= 5; i++) {
            createSecret("secret-" + i);
        }

        ObjectNode pageReq = MAPPER.createObjectNode();
        pageReq.put("MaxResults", 2);
        ObjectNode page1 = (ObjectNode) handler.handle("ListSecrets", pageReq, REGION).getEntity();
        assertThat(page1.get("SecretList").size(), is(2));
        assertThat(page1.has("NextToken"), is(true));

        // Walk the remaining pages via NextToken; every secret appears exactly once.
        int total = page1.get("SecretList").size();
        String nextToken = page1.get("NextToken").asString();
        while (nextToken != null) {
            ObjectNode req = MAPPER.createObjectNode();
            req.put("MaxResults", 2);
            req.put("NextToken", nextToken);
            ObjectNode page = (ObjectNode) handler.handle("ListSecrets", req, REGION).getEntity();
            assertThat(page.get("SecretList").size(), lessThanOrEqualTo(2));
            total += page.get("SecretList").size();
            nextToken = page.has("NextToken") ? page.get("NextToken").asString() : null;
        }
        assertThat(total, is(5));
    }

    @Test
    void listSecretsWithoutMaxResultsReturnsAllAndNoNextToken() {
        for (int i = 1; i <= 3; i++) {
            createSecret("secret-" + i);
        }

        ObjectNode body = (ObjectNode) handler.handle("ListSecrets", MAPPER.createObjectNode(), REGION).getEntity();
        assertThat(body.get("SecretList").size(), is(3));
        assertThat(body.has("NextToken"), is(false));
    }

    @Test
    void listSecretsRejectsMaxResultsOutOfRange() {
        assertMaxResultsRefused("ListSecrets", MAPPER.createObjectNode(), 100);
    }

    @Test
    void batchGetSecretValueRejectsMaxResultsOutOfRange() {
        ObjectNode req = MAPPER.createObjectNode();
        req.putArray("Filters").addObject().put("Key", "name").putArray("Values").add("any");
        assertRefusal("InvalidRequestException", "Max results must not exceed 20.", "BatchGetSecretValue",
                req.put("MaxResults", 21));
        assertRefusal("ValidationException", "1 validation error detected: Value '0' at 'maxResults' failed to satisfy "
                + "constraint: Member must have value greater than or equal to 1", "BatchGetSecretValue",
                req.put("MaxResults", 0));
        assertThat(handler.handle("BatchGetSecretValue", req.put("MaxResults", 20), REGION).getStatus(), is(200));
    }

    private void assertMaxResultsRefused(String action, ObjectNode request, int limit) {
        request.put("MaxResults", limit + 1);
        AwsException refused = assertThrows(AwsException.class, () -> handler.handle(action, request, REGION));
        assertThat(refused.getErrorCode(), is("ValidationException"));
        assertThat(refused.getHttpStatus(), is(400));
        assertThat(refused.getMessage(), is("1 validation error detected: Value '" + (limit + 1) + "' at 'maxResults' "
                + "failed to satisfy constraint: Member must have value less than or equal to " + limit));
        request.put("MaxResults", 0);
        assertRefused("ValidationException", action, request);
    }

    @Test
    void listSecretsRejectsInvalidNextToken() {
        ObjectNode req = MAPPER.createObjectNode();
        req.put("NextToken", "not-a-number");
        assertRefusal("InvalidNextTokenException", "The pagination token is no longer valid.", "ListSecrets", req);
    }

    /**
     * The Filter reference constrains a filter key to "description | name | tag-key | tag-value |
     * primary-region | owning-service | all". Breaking a model constraint is what ValidationException is
     * for, and Secrets Manager lists it among the errors common to every action ("The input fails to
     * satisfy the constraints specified by the service"), so an unlisted key answers Smithy's enum
     * violation under the member path. Before this a key outside the set matched nothing, and a caller
     * filtering on {@code rotation-status} was told the account holds no secrets rather than that the key
     * is wrong.
     */
    @Test
    void listSecretsRejectsAFilterKeyOutsideTheDocumentedSet() {
        createSecret("secret-1");

        ObjectNode req = MAPPER.createObjectNode();
        req.putArray("Filters").addObject().put("Key", "rotation-status").putArray("Values").add("true");
        AwsException ex = assertThrows(AwsException.class, () -> handler.handle("ListSecrets", req, REGION));
        assertThat(ex.getErrorCode(), is("ValidationException"));
        assertThat(ex.getMessage(),
                containsString("Value 'rotation-status' at 'filters.1.member.key' failed to satisfy constraint: "
                        + "Member must satisfy enum value set: [all, owning-service, name, tag-key, description, "
                        + "tag-value, primary-region]"));
    }

    /** AWS numbers the offending member within {@code Filters}, so the second filter names itself. */
    @Test
    void listSecretsReportsThePositionOfTheFilterKeyItRejects() {
        ObjectNode req = MAPPER.createObjectNode();
        ArrayNode filters = req.putArray("Filters");
        filters.addObject().put("Key", "tag-key").putArray("Values").add("Env");
        filters.addObject().put("Key", "tag-values").putArray("Values").add("prod");
        AwsException ex = assertThrows(AwsException.class, () -> handler.handle("ListSecrets", req, REGION));
        assertThat(ex.getErrorCode(), is("ValidationException"));
        assertThat(ex.getMessage(), containsString("at 'filters.2.member.key'"));
    }

    /** A filter that carries no key is an invalid parameter name, which ListSecrets does model. */
    @Test
    void listSecretsRejectsAFilterWithoutAKey() {
        ObjectNode req = MAPPER.createObjectNode();
        req.putArray("Filters").addObject().putArray("Values").add("x");
        AwsException ex = assertThrows(AwsException.class, () -> handler.handle("ListSecrets", req, REGION));
        assertThat(ex.getErrorCode(), is("InvalidParameterException"));
    }

    /**
     * A JSON null is how a caller sends a key it has none of, and the reader this handler uses answers a
     * missing or null node as no value, so {@code "Key": null} is the missing key rather than a key whose
     * name is the word null, which the enum check would have reported as an unlisted value.
     */
    @Test
    void listSecretsRejectsANullFilterKeyAsAMissingOne() {
        ObjectNode req = MAPPER.createObjectNode();
        req.putArray("Filters").addObject().putNull("Key").putArray("Values").add("x");
        AwsException ex = assertThrows(AwsException.class, () -> handler.handle("ListSecrets", req, REGION));
        assertThat(ex.getErrorCode(), is("InvalidParameterException"));
    }

    /** An empty key is a value the request does carry, and the Filter reference holds no such value. */
    @Test
    void listSecretsRejectsAnEmptyFilterKeyAsAnUnlistedOne() {
        ObjectNode req = MAPPER.createObjectNode();
        req.putArray("Filters").addObject().put("Key", "").putArray("Values").add("x");
        AwsException ex = assertThrows(AwsException.class, () -> handler.handle("ListSecrets", req, REGION));
        assertThat(ex.getErrorCode(), is("ValidationException"));
        assertThat(ex.getMessage(), containsString("Value '' at 'filters.1.member.key'"));
    }

    @Test
    void batchGetSecretValue() {
        ObjectNode createReq1 = MAPPER.createObjectNode();
        createReq1.put("Name", "secret1");
        createReq1.put("SecretString", "value1");
        handler.handle("CreateSecret", createReq1, REGION);

        ObjectNode createReq2 = MAPPER.createObjectNode();
        createReq2.put("Name", "secret2");
        createReq2.put("SecretString", "value2");
        handler.handle("CreateSecret", createReq2, REGION);

        ObjectNode batchReq = MAPPER.createObjectNode();
        batchReq.putArray("SecretIdList").add("secret1").add("secret2");
        Response response = handler.handle("BatchGetSecretValue", batchReq, REGION);

        assertThat(response.getStatus(), is(200));
        ObjectNode body = (ObjectNode) response.getEntity();
        assertThat(body.get("SecretValues").size(), is(2));
        assertThat(body.get("SecretValues").get(0).get("Name").asString(), anyOf(is("secret1"), is("secret2")));
    }

    @Test
    void batchGetSecretValueMissingParameters() {
        assertBatchRefused("You must specify a list of Secret IDs or a filter value.", MAPPER.createObjectNode());
    }

    @Test
    void batchGetSecretValueMutuallyExclusiveParameters() {
        ObjectNode batchReq = MAPPER.createObjectNode();
        batchReq.putArray("SecretIdList").add("secret1");
        batchReq.putArray("Filters").addObject().put("Key", "name").putArray("Values").add("secret1");
        assertBatchRefused("You can't specify a secret ID list and filters in the same request.", batchReq);
        batchReq.remove("Filters");
        assertBatchRefused("Max results can only be used with filters.", batchReq.put("MaxResults", 1));
    }

    /** BatchGetSecretValue takes the Filter type ListSecrets takes, but answers for one in words of its own. */
    @Test
    void batchGetSecretValueRejectsAFilterInItsOwnWords() {
        ObjectNode unlisted = MAPPER.createObjectNode();
        unlisted.putArray("Filters").addObject().put("Key", "tag_value").putArray("Values").add("Env");
        assertBatchRefused("Invalid filter Key: tag_value", unlisted);

        ObjectNode empty = MAPPER.createObjectNode();
        empty.putArray("Filters").addObject().put("Key", "name").putArray("Values");
        assertBatchRefused("Invalid filter values for key: name", empty);

        ObjectNode tooLong = MAPPER.createObjectNode();
        tooLong.putArray("Filters").addObject().put("Key", "name").putArray("Values").add("v".repeat(513));
        assertBatchRefused("Filter value length cannot exceed 512.", tooLong);

        ObjectNode malformed = MAPPER.createObjectNode();
        malformed.putArray("Filters").addObject().put("Key", "tag-key").putArray("Values").add("ok").add("team#");
        assertBatchRefused("Invalid filter values format: team#", malformed);

        ObjectNode tooMany = MAPPER.createObjectNode();
        ArrayNode values = tooMany.putArray("Filters").addObject().put("Key", "name").putArray("Values");
        for (int i = 0; i < 10; i++) {
            values.add("value-" + i);
        }
        assertThat(handler.handle("BatchGetSecretValue", tooMany, REGION).getStatus(), is(200));
        values.add("value-10");
        assertBatchRefused("The filter list has too many filters. You can include up to 10 filters.", tooMany);
    }

    private void assertBatchRefused(String message, ObjectNode request) {
        AwsException ex = expectAwsException("BatchGetSecretValue", request);
        assertThat(ex.getErrorCode(), is("InvalidParameterException"));
        assertThat(ex.getMessage(), is(message));
    }

    /** The second of two ids of one secret is named, be it missing or named by its name and by its ARN. */
    @Test
    void batchGetSecretValueRefusesToReadASecretTwice() {
        String arn = createSecretReturningArn("twice");
        createSecret("other");
        for (List<String> ids : List.of(List.of("twice", "twice"), List.of("no-such", "other", "no-such"),
                List.of("twice", arn), List.of(arn, "twice"))) {
            ObjectNode request = MAPPER.createObjectNode();
            ids.forEach(request.putArray("SecretIdList")::add);
            assertRefusal("InvalidRequestException", "Duplicate secret ID encountered: " + ids.getLast()
                    + ". You cannot enter duplicate secrets in the secret ID list.", "BatchGetSecretValue", request);
        }
        ObjectNode request = MAPPER.createObjectNode();
        request.putArray("SecretIdList").add("other").add(arn);
        assertThat(answer("BatchGetSecretValue", request).get("SecretValues").size(), is(2));
    }

    @Test
    void batchGetSecretValueAnswersForAMalformedIdBesideTheOthers() {
        createSecret("real");
        ObjectNode request = MAPPER.createObjectNode();
        request.putArray("SecretIdList").add("has spaces").add("real");
        ObjectNode body = answer("BatchGetSecretValue", request);
        assertThat(body.get("SecretValues").size(), is(1));
        JsonNode error = body.get("Errors").get(0);
        assertThat(error.get("SecretId").asString(), is("has spaces"));
        assertThat(error.get("ErrorCode").asString(), is("ValidationException"));
        assertThat(error.get("Message").asString(), is(INVALID_NAME));
    }

    @Test
    void anOperationOnASecretRefusesAnIdThatIsNoName() {
        ObjectNode request = MAPPER.createObjectNode().put("SecretId", "has spaces");
        for (String action : List.of("DescribeSecret", "GetSecretValue", "DeleteSecret", "GetResourcePolicy")) {
            AwsException ex = expectAwsException(action, request);
            assertThat(ex.getErrorCode(), is("ValidationException"));
            assertThat(ex.getMessage(), is(INVALID_NAME));
        }
        request.put("SecretId", "no-such-secret");
        assertRefused("ResourceNotFoundException", "DescribeSecret", request);
    }

    /** An earlier version took more characters in a name, and a secret with one is still reached by it. */
    @Test
    void aSecretStoredUnderANameOutsideTheRulesIsStillFound() {
        String arn = service.createSecret("team:db", "value", null, null, null, null, null, null, REGION).getArn();
        for (String secretId : List.of("team:db", arn)) {
            ObjectNode request = MAPPER.createObjectNode().put("SecretId", secretId);
            assertThat(answer("GetSecretValue", request).get("SecretString").asString(), is("value"));
        }
        ObjectNode batch = MAPPER.createObjectNode();
        batch.putArray("SecretIdList").add("team:db");
        assertThat(answer("BatchGetSecretValue", batch).get("SecretValues").size(), is(1));
    }

    @Test
    void untagResourceWithoutAKeyChangesNothing() {
        ObjectNode create = MAPPER.createObjectNode().put("Name", "tagged");
        create.putArray("Tags").addObject().put("Key", "team").put("Value", "core");
        handler.handle("CreateSecret", create, REGION);
        ObjectNode untag = MAPPER.createObjectNode().put("SecretId", "tagged");
        untag.putArray("TagKeys");
        assertThat(handler.handle("UntagResource", untag, REGION).getStatus(), is(200));
        assertThat(describe("tagged").get("Tags").size(), is(1));
    }

    @Test
    void batchGetSecretValueWithFilters() {
        // Create matching/non-matching secrets
        ObjectNode createReq1 = MAPPER.createObjectNode();
        createReq1.put("Name", "prod-db-url");
        createReq1.put("Description", "Production Database URL");
        createReq1.put("SecretString", "postgres://prod");
        createReq1.putArray("Tags").addObject().put("Key", "Env").put("Value", "Production");
        handler.handle("CreateSecret", createReq1, REGION);

        ObjectNode createReq2 = MAPPER.createObjectNode();
        createReq2.put("Name", "dev-db-url");
        createReq2.put("Description", "Development Database URL");
        createReq2.put("SecretString", "postgres://dev");
        createReq2.putArray("Tags").addObject().put("Key", "Env").put("Value", "Development");
        handler.handle("CreateSecret", createReq2, REGION);

        // Filter by name (begins with)
        ObjectNode filterReq = MAPPER.createObjectNode();
        filterReq.putArray("Filters").addObject().put("Key", "name").putArray("Values").add("prod");
        Response response = handler.handle("BatchGetSecretValue", filterReq, REGION);
        assertThat(response.getStatus(), is(200));
        ObjectNode body = (ObjectNode) response.getEntity();
        assertThat(body.get("SecretValues").size(), is(1));
        assertThat(body.get("SecretValues").get(0).get("Name").asString(), is("prod-db-url"));

        // Filter by description (case-insensitive)
        filterReq = MAPPER.createObjectNode();
        filterReq.putArray("Filters").addObject().put("Key", "description").putArray("Values").add("production");
        response = handler.handle("BatchGetSecretValue", filterReq, REGION);
        assertThat(response.getStatus(), is(200));
        body = (ObjectNode) response.getEntity();
        assertThat(body.get("SecretValues").size(), is(1));
        assertThat(body.get("SecretValues").get(0).get("Name").asString(), is("prod-db-url"));

        // Filter by tag-key
        filterReq = MAPPER.createObjectNode();
        filterReq.putArray("Filters").addObject().put("Key", "tag-key").putArray("Values").add("Env");
        response = handler.handle("BatchGetSecretValue", filterReq, REGION);
        assertThat(response.getStatus(), is(200));
        body = (ObjectNode) response.getEntity();
        assertThat(body.get("SecretValues").size(), is(2));

        // Filter by tag-value negation
        filterReq = MAPPER.createObjectNode();
        filterReq.putArray("Filters").addObject().put("Key", "tag-value").putArray("Values").add("!Production");
        response = handler.handle("BatchGetSecretValue", filterReq, REGION);
        assertThat(response.getStatus(), is(200));
        body = (ObjectNode) response.getEntity();
        assertThat(body.get("SecretValues").size(), is(1));
        assertThat(body.get("SecretValues").get(0).get("Name").asString(), is("dev-db-url"));
    }

    @Test
    void batchGetSecretValueWithFiltersPagination() {
        for (int i = 0; i < 5; i++) {
            ObjectNode createReq = MAPPER.createObjectNode();
            createReq.put("Name", "paged-secret-" + i);
            createReq.put("SecretString", "val-" + i);
            handler.handle("CreateSecret", createReq, REGION);
        }

        // Fetch page 1 (MaxResults = 2)
        ObjectNode filterReq = MAPPER.createObjectNode();
        filterReq.putArray("Filters").addObject().put("Key", "name").putArray("Values").add("paged-");
        filterReq.put("MaxResults", 2);
        Response response = handler.handle("BatchGetSecretValue", filterReq, REGION);
        assertThat(response.getStatus(), is(200));
        ObjectNode body = (ObjectNode) response.getEntity();
        assertThat(body.get("SecretValues").size(), is(2));
        assertThat(body.has("NextToken"), is(true));
        String nextToken = body.get("NextToken").asString();

        // Fetch page 2
        filterReq = MAPPER.createObjectNode();
        filterReq.putArray("Filters").addObject().put("Key", "name").putArray("Values").add("paged-");
        filterReq.put("MaxResults", 2);
        filterReq.put("NextToken", nextToken);
        response = handler.handle("BatchGetSecretValue", filterReq, REGION);
        assertThat(response.getStatus(), is(200));
        body = (ObjectNode) response.getEntity();
        assertThat(body.get("SecretValues").size(), is(2));
        assertThat(body.has("NextToken"), is(true));
        nextToken = body.get("NextToken").asString();

        // Fetch page 3 (remaining 1)
        filterReq = MAPPER.createObjectNode();
        filterReq.putArray("Filters").addObject().put("Key", "name").putArray("Values").add("paged-");
        filterReq.put("MaxResults", 2);
        filterReq.put("NextToken", nextToken);
        response = handler.handle("BatchGetSecretValue", filterReq, REGION);
        assertThat(response.getStatus(), is(200));
        body = (ObjectNode) response.getEntity();
        assertThat(body.get("SecretValues").size(), is(1));
        assertThat(body.has("NextToken"), is(false));
    }

    @Test
    void batchGetSecretValueRejectsNegativeNextToken() {
        // A negative offset is an invalid token, not a valid query with no results.
        ObjectNode filterReq = MAPPER.createObjectNode();
        filterReq.putArray("Filters").addObject().put("Key", "name").putArray("Values").add("any");
        for (String token : List.of("-1", "Q".repeat(4097))) {
            assertRefusal("InvalidNextTokenException", "The pagination token is no longer valid.",
                    "BatchGetSecretValue", filterReq.put("NextToken", token));
        }
    }

    @Test
    void listSecretsWithFilters() {
        ObjectNode createReq1 = MAPPER.createObjectNode();
        createReq1.put("Name", "test-secret-a");
        createReq1.put("SecretString", "valA");
        handler.handle("CreateSecret", createReq1, REGION);

        ObjectNode createReq2 = MAPPER.createObjectNode();
        createReq2.put("Name", "test-secret-b");
        createReq2.put("SecretString", "valB");
        handler.handle("CreateSecret", createReq2, REGION);

        ObjectNode listReq = MAPPER.createObjectNode();
        listReq.putArray("Filters").addObject().put("Key", "name").putArray("Values").add("test-secret-a");
        Response response = handler.handle("ListSecrets", listReq, REGION);
        assertThat(response.getStatus(), is(200));
        ObjectNode body = (ObjectNode) response.getEntity();
        assertThat(body.get("SecretList").size(), is(1));
        assertThat(body.get("SecretList").get(0).get("Name").asString(), is("test-secret-a"));
    }

    @Test
    void batchGetSecretValuePartialMissingReturns200WithErrorsList() {
        String existingSecretName = "exists-secret";
        String missingSecretName = "does-not-exist";

        ObjectNode createReq = MAPPER.createObjectNode();
        createReq.put("Name", existingSecretName);
        createReq.put("SecretString", "val");
        handler.handle("CreateSecret", createReq, REGION);

        ObjectNode batchReq = MAPPER.createObjectNode();
        batchReq.putArray("SecretIdList").add(existingSecretName).add(missingSecretName);

        Response response = handler.handle("BatchGetSecretValue", batchReq, REGION);

        assertThat(response.getStatus(), is(200));
        ObjectNode body = (ObjectNode) response.getEntity();
        assertThat(body.get("SecretValues").size(), is(1));
        assertThat(body.get("SecretValues").get(0).get("Name").asString(), is(existingSecretName));
        assertThat(body.get("Errors").size(), is(1));
        assertThat(body.get("Errors").get(0).get("SecretId").asString(), is(missingSecretName));
        assertThat(body.get("Errors").get(0).get("ErrorCode").asString(), is("ResourceNotFoundException"));
    }

    @Test
    void batchGetSecretValueAllMissingReturns200WithEmptyValuesAndErrors() {
        ObjectNode batchReq = MAPPER.createObjectNode();
        batchReq.putArray("SecretIdList").add("no-such-secret-1").add("no-such-secret-2");

        Response response = handler.handle("BatchGetSecretValue", batchReq, REGION);

        assertThat(response.getStatus(), is(200));
        ObjectNode body = (ObjectNode) response.getEntity();
        assertThat(body.get("SecretValues").size(), is(0));
        assertThat(body.get("Errors").size(), is(2));
    }

    @Test
    void rotateSecretParsesRotationRules() {
        ObjectNode createReq = MAPPER.createObjectNode();
        createReq.put("Name", "rotate-test-secret");
        handler.handle("CreateSecret", createReq, REGION);

        ObjectNode rotateReq = MAPPER.createObjectNode();
        rotateReq.put("SecretId", "rotate-test-secret");
        rotateReq.put("RotationLambdaARN", "arn:aws:lambda:us-east-1:000000000000:function:rotate");
        ObjectNode rules = MAPPER.createObjectNode();
        rules.put("ScheduleExpression", "cron(0 16 ? * 2 *)");
        rotateReq.set("RotationRules", rules);

        Response response = handler.handle("RotateSecret", rotateReq, REGION);
        assertThat(response.getStatus(), is(200));
        
        ObjectNode describeReq = MAPPER.createObjectNode();
        describeReq.put("SecretId", "rotate-test-secret");
        Response describeResponse = handler.handle("DescribeSecret", describeReq, REGION);
        ObjectNode body = (ObjectNode) describeResponse.getEntity();
        assertThat(body.has("RotationRules"), is(true));
        assertThat(body.get("RotationRules").get("ScheduleExpression").asString(), is("cron(0 16 ? * 2 *)"));
        assertThat(body.get("RotationRules").get("AutomaticallyAfterDays").asInt(), is(7));
    }

    @Test
    void rotateSecretFailsWithMutuallyExclusiveRotationRules() {
        ObjectNode createReq = MAPPER.createObjectNode();
        createReq.put("Name", "rotate-test-secret-2");
        handler.handle("CreateSecret", createReq, REGION);

        ObjectNode rotateReq = MAPPER.createObjectNode();
        rotateReq.put("SecretId", "rotate-test-secret-2");
        rotateReq.put("RotationLambdaARN", "arn:aws:lambda:us-east-1:000000000000:function:rotate");
        ObjectNode rules = MAPPER.createObjectNode();
        rules.put("AutomaticallyAfterDays", 30);
        rules.put("ScheduleExpression", "cron(0 16 ? * 2 *)");
        rotateReq.set("RotationRules", rules);

        AwsException ex = assertThrows(
                AwsException.class,
                () -> handler.handle("RotateSecret", rotateReq, REGION)
        );
        assertThat(ex.getErrorCode(), is("InvalidParameterException"));
    }

    @Test
    void rotateSecretParsesAllPascalCaseRules() {
        ObjectNode createReq = MAPPER.createObjectNode();
        createReq.put("Name", "rotate-test-secret-all-pascal");
        handler.handle("CreateSecret", createReq, REGION);

        ObjectNode rotateReq = MAPPER.createObjectNode();
        rotateReq.put("SecretId", "rotate-test-secret-all-pascal");
        rotateReq.put("RotationLambdaARN", "arn:aws:lambda:us-east-1:000000000000:function:rotate");
        rotateReq.put("RotateImmediately", false);
        
        ObjectNode rules = MAPPER.createObjectNode();
        rules.put("AutomaticallyAfterDays", 45);
        rules.put("Duration", "2h");
        rotateReq.set("RotationRules", rules);

        Response response = handler.handle("RotateSecret", rotateReq, REGION);
        assertThat(response.getStatus(), is(200));

        ObjectNode describeReq = MAPPER.createObjectNode();
        describeReq.put("SecretId", "rotate-test-secret-all-pascal");
        Response describeResponse = handler.handle("DescribeSecret", describeReq, REGION);
        ObjectNode body = (ObjectNode) describeResponse.getEntity();
        
        assertThat(body.has("RotationRules"), is(true));
        assertThat(body.get("RotationRules").get("AutomaticallyAfterDays").asInt(), is(45));
        assertThat(body.get("RotationRules").get("Duration").asString(), is("2h"));
    }

    // ─── Resource policy ─────────────────────────────────────────────────────

    private static final String RESOURCE_POLICY =
            "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Principal\":{\"AWS\":\"*\"},\"Action\":\"secretsmanager:GetSecretValue\",\"Resource\":\"*\"}]}";

    /** The same grant, with the wildcard written as one of a list of principals. */
    private static final String LIST_RESOURCE_POLICY =
            "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Principal\":{\"AWS\":[\"arn:aws:iam::123456789012:root\",\"*\"]},"
            + "\"Action\":\"secretsmanager:GetSecretValue\",\"Resource\":\"*\"}]}";

    private String createSecretReturningArn(String name) {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("Name", name);
        request.put("SecretString", "value");
        Response response = handler.handle("CreateSecret", request, REGION);
        assertThat(response.getStatus(), is(200));
        return ((ObjectNode) response.getEntity()).get("ARN").asString();
    }

    @Test
    void putResourcePolicyReturnsArnAndNameAndRoundTripsThroughGet() {
        // Address the secret by full ARN: the terraform provider always sends secret_arn as
        // SecretId, and uses the ARN echoed back by PutResourcePolicy as the resource id.
        String arn = createSecretReturningArn("policy-secret");

        // A scoped principal, because BlockPublicPolicy is now enforced: the terraform provider
        // sends block_public_policy, and a wildcard principal under it is refused.
        ObjectNode put = MAPPER.createObjectNode();
        put.put("SecretId", arn);
        put.put("ResourcePolicy", SCOPED_RESOURCE_POLICY);
        put.put("BlockPublicPolicy", true);
        Response putResponse = handler.handle("PutResourcePolicy", put, REGION);
        assertThat(putResponse.getStatus(), is(200));
        ObjectNode putBody = (ObjectNode) putResponse.getEntity();
        assertThat(putBody.get("ARN").asString(), is(arn));
        assertThat(putBody.get("Name").asString(), is("policy-secret"));

        ObjectNode get = MAPPER.createObjectNode();
        get.put("SecretId", arn);
        Response getResponse = handler.handle("GetResourcePolicy", get, REGION);
        assertThat(getResponse.getStatus(), is(200));
        ObjectNode getBody = (ObjectNode) getResponse.getEntity();
        assertThat(getBody.get("ARN").asString(), is(arn));
        assertThat(getBody.get("Name").asString(), is("policy-secret"));
        assertThat(getBody.get("ResourcePolicy").asString(), is(SCOPED_RESOURCE_POLICY_RETURNED));
    }

    @Test
    void getResourcePolicyOmitsResourcePolicyWhenNoneAttached() {
        createSecretReturningArn("no-policy-secret");

        ObjectNode get = MAPPER.createObjectNode();
        get.put("SecretId", "no-policy-secret");
        Response response = handler.handle("GetResourcePolicy", get, REGION);
        assertThat(response.getStatus(), is(200));
        ObjectNode body = (ObjectNode) response.getEntity();
        // AWS omits the member entirely when no policy is attached; the terraform provider
        // reads the absent field as "no policy", not as an error.
        assertThat(body.has("ResourcePolicy"), is(false));
        assertThat(body.get("Name").asString(), is("no-policy-secret"));
    }

    @Test
    void deleteResourcePolicyClearsPolicyAndReturnsArnAndName() {
        String arn = createSecretReturningArn("delete-policy-secret");

        ObjectNode put = MAPPER.createObjectNode();
        put.put("SecretId", arn);
        put.put("ResourcePolicy", RESOURCE_POLICY);
        assertThat(handler.handle("PutResourcePolicy", put, REGION).getStatus(), is(200));

        ObjectNode delete = MAPPER.createObjectNode();
        delete.put("SecretId", arn);
        Response deleteResponse = handler.handle("DeleteResourcePolicy", delete, REGION);
        assertThat(deleteResponse.getStatus(), is(200));
        ObjectNode deleteBody = (ObjectNode) deleteResponse.getEntity();
        assertThat(deleteBody.get("ARN").asString(), is(arn));
        assertThat(deleteBody.get("Name").asString(), is("delete-policy-secret"));

        ObjectNode get = MAPPER.createObjectNode();
        get.put("SecretId", arn);
        ObjectNode getBody = (ObjectNode) handler.handle("GetResourcePolicy", get, REGION).getEntity();
        assertThat(getBody.has("ResourcePolicy"), is(false));
    }

    @Test
    void theDefaultPolicyIsTheOneListedAndNamed() {
        String arn = createSecretReturningArn("listed-policy-secret");
        ObjectNode request = MAPPER.createObjectNode().put("SecretId", arn);
        assertThat(answer("ListResourcePolicies", request).get("ResourcePolicies").size(), is(0));

        ObjectNode put = request.deepCopy().put("ResourcePolicy", SCOPED_RESOURCE_POLICY).put("PolicyName", "default");
        assertThat(answer("PutResourcePolicy", put).get("PolicyName").asString(), is("default"));
        ObjectNode listed = answer("ListResourcePolicies", request.deepCopy().put("MaxResults", 1));
        assertThat(listed.get("ResourcePolicies").size(), is(1));
        assertThat(listed.get("ResourcePolicies").get(0).get("PolicyName").asString(), is("default"));
        assertThat(listed.has("NextToken"), is(false));
        assertThat(answer("GetResourcePolicy", request).get("PolicyName").asString(), is("default"));

        ObjectNode other = put.deepCopy().put("PolicyName", "other");
        assertRefused("InvalidParameterException", "PutResourcePolicy", other);
        assertRefusal("InvalidParameterException", "Resource policy name is not valid for DeleteResourcePolicy.",
                "DeleteResourcePolicy", other);
        assertRefusal("ResourceNotFoundException",
                "Secrets Manager can't find the specified policy for PolicyName: other", "GetResourcePolicy", other);
        assertMaxResultsRefused("ListResourcePolicies", request.deepCopy(), 100);
        assertRefused("InvalidNextTokenException", "ListResourcePolicies", request.deepCopy().put("NextToken", "x"));

        assertThat(answer("DeleteResourcePolicy", request).get("PolicyName").asString(), is("default"));
        assertThat(answer("ListResourcePolicies", request).get("ResourcePolicies").size(), is(0));
    }

    private ObjectNode answer(String action, ObjectNode request) {
        return (ObjectNode) handler.handle(action, request, REGION).getEntity();
    }

    private void assertRefusal(String code, String message, String action, ObjectNode request) {
        AwsException refused = expectAwsException(action, request);
        assertThat(refused.getErrorCode(), is(code));
        assertThat(refused.getMessage(), is(message));
    }

    private static ObjectNode request(String json) {
        return (ObjectNode) MAPPER.readTree(json.replace('\'', '"'));
    }

    private void assertRefused(String code, String action, ObjectNode request) {
        assertThat(assertThrows(AwsException.class, () -> handler.handle(action, request, REGION)).getErrorCode(),
                is(code));
    }

    @Test
    void deleteResourcePolicyWithoutPolicyAttachedSucceeds() {
        String arn = createSecretReturningArn("never-had-policy-secret");

        ObjectNode delete = MAPPER.createObjectNode();
        delete.put("SecretId", arn);
        Response response = handler.handle("DeleteResourcePolicy", delete, REGION);
        assertThat(response.getStatus(), is(200));
        assertThat(((ObjectNode) response.getEntity()).get("ARN").asString(), is(arn));
    }

    @Test
    void putResourcePolicyRejectsMissingOrEmptyPolicy() {
        String arn = createSecretReturningArn("missing-policy-secret");

        ObjectNode missing = MAPPER.createObjectNode();
        missing.put("SecretId", arn);
        assertRefused("ValidationException", "PutResourcePolicy", missing);

        ObjectNode empty = MAPPER.createObjectNode();
        empty.put("SecretId", arn);
        empty.put("ResourcePolicy", "");
        assertRefused("ValidationException", "PutResourcePolicy", empty);
    }

    /** Each policy and the text AWS was recorded refusing it with, by PutResourcePolicy or ValidateResourcePolicy. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "not-a-json-policy | syntax",
            "[] | syntax",
            "{'Version':'2099-01-01','Statement':[{'Effect':'Allow','Principal':'*','Action':'*','Resource':'*'}]} | syntax",
            "{'Version':20121017,'Statement':[{'Effect':'Allow','Principal':'*','Action':'*','Resource':'*'}]} | syntax",
            "{'Statement':[{'Effect':'Allow','Action':'secretsmanager:GetSecretValue','Resource':'*'}]} | syntax",
            "{'Statement':{'Effect':'Allow','Action':'secretsmanager:GetSecretValue','Resource':'*'}} | syntax",
            "{'Statement':[{'Effect':'Allow','Principal':{'AWS':'arn:aws:iam::*:root'},'Action':'*','Resource':'*'}]}"
                    + " | syntax",
            "{'Statement':[{'Effect':'Allow','Principal':{'AWS':['*','not-an-arn']},'Action':'*','Resource':'*'}]}"
                    + " | principal",
            "{'Statement':[{'Effect':'Deny','Principal':{'AWS':'arn:aws:iam::123456789012:role/absent'},'Action':'*',"
                    + "'Resource':'*'}]} | principal",
            "{'Statement':[{'Effect':'Allow','Principal':'*','Action':['secretsmanager:GetSecretValue','s3:GetObject'],"
                    + "'Resource':'*'}]} | action",
            "{'Statement':[{'Effect':'Allow','Principal':'*','Action':'secretsmanager:GetSecretValue'}]} | element"})
    void aPolicySecretsManagerDoesNotTakeIsRefused(String policy, String refusal) {
        createSecret("policy-secret");
        String message = switch (refusal) {
            case "syntax" -> "This resource policy contains a syntax error.";
            case "principal" -> "This resource policy contains an unsupported principal.";
            case "action" -> "The Action element can contain only * or secretsmanager actions.";
            default -> "A required element is missing from the policy.";
        };
        ObjectNode request = MAPPER.createObjectNode().put("SecretId", "policy-secret")
                .put("ResourcePolicy", policy.replace('\'', '"'));
        assertRefusal("MalformedPolicyDocumentException", message, "PutResourcePolicy", request);
        assertRefusal("MalformedPolicyDocumentException", message, "ValidateResourcePolicy", request);
        assertThat(answer("GetResourcePolicy", MAPPER.createObjectNode().put("SecretId", "policy-secret"))
                .has("ResourcePolicy"), is(false));
    }

    @ParameterizedTest
    @ValueSource(strings = {"'*'", "{'AWS':'123456789012'}", "{'AWS':123456789012}",
            "{'AWS':['arn:aws:iam::123456789012:role/app','arn:aws:iam::210987654321:user/team/ann']}",
            "{'AWS':'arn:aws:sts::123456789012:assumed-role/app/session'}", "{'AWS':'AROAEXAMPLEEXAMPLE1'}",
            "{'Service':'lambda.amazonaws.com'}", "{'Federated':'cognito-identity.amazonaws.com'}"})
    void aPolicyMayNameEveryKindOfPrincipal(String principal) {
        createSecret("policy-secret");
        String policy = ("{'Statement':[{'Effect':'Deny','Principal':" + principal
                + ",'Action':['*','SecretsManager:GetSecretValue'],'Resource':'*'}]}").replace('\'', '"');
        assertThat(putResourcePolicy("policy-secret", policy, true).getStatus(), is(200));
    }

    /** As recorded: a condition's operators come back in another order than they were put in. */
    @Test
    void getResourcePolicyGivesThePolicyBackInAwsForm() {
        createSecret("policy-secret");
        putResourcePolicy("policy-secret", """
                {"Statement":[{"Condition":{"StringEquals":{"aws:PrincipalTag/Team":["a","b"]},\
                "IpAddress":{"aws:SourceIp":["203.0.113.0/24"]},"DateGreaterThan":{"aws:CurrentTime":\
                "2023-01-01T00:00:00Z"},"Bool":{"aws:SecureTransport":"true"}},"Resource":"*",\
                "Action":["secretsmanager:GetSecretValue","secretsmanager:DescribeSecret"],\
                "Principal":"*","Effect":"deny","Sid":"One"}],"Version":"2012-10-17"}""", null);
        String returned = answer("GetResourcePolicy", MAPPER.createObjectNode().put("SecretId", "policy-secret"))
                .get("ResourcePolicy").asString();
        assertThat(returned, is("""
                {
                  "Version" : "2012-10-17",
                  "Statement" : [ {
                    "Sid" : "One",
                    "Effect" : "Deny",
                    "Principal" : "*",
                    "Action" : [ "secretsmanager:GetSecretValue", "secretsmanager:DescribeSecret" ],
                    "Resource" : "*",
                    "Condition" : {
                      "StringEquals" : {
                        "aws:PrincipalTag/Team" : [ "a", "b" ]
                      },
                      "Bool" : {
                        "aws:SecureTransport" : "true"
                      },
                      "DateGreaterThan" : {
                        "aws:CurrentTime" : "2023-01-01T00:00:00Z"
                      },
                      "IpAddress" : {
                        "aws:SourceIp" : [ "203.0.113.0/24" ]
                      }
                    }
                  } ]
                }"""));
    }

    @Test
    void resourcePolicyOpsOnUnknownSecretThrowResourceNotFound() {
        for (String action : new String[] { "GetResourcePolicy", "DeleteResourcePolicy" }) {
            ObjectNode request = MAPPER.createObjectNode();
            request.put("SecretId", "missing-secret");
            AwsException ex = assertThrows(
                    AwsException.class,
                    () -> handler.handle(action, request, REGION));
            assertThat(ex.getErrorCode(), is("ResourceNotFoundException"));
        }

        ObjectNode put = MAPPER.createObjectNode();
        put.put("SecretId", "missing-secret");
        put.put("ResourcePolicy", RESOURCE_POLICY);
        AwsException ex = assertThrows(
                AwsException.class,
                () -> handler.handle("PutResourcePolicy", put, REGION));
        assertThat(ex.getErrorCode(), is("ResourceNotFoundException"));
    }

    @Test
    void resourcePolicyOpsOnSecretMarkedForDeletionThrowInvalidRequest() {
        String arn = createSecretReturningArn("pending-deletion-policy-secret");
        ObjectNode deleteSecret = MAPPER.createObjectNode();
        deleteSecret.put("SecretId", arn);
        assertThat(handler.handle("DeleteSecret", deleteSecret, REGION).getStatus(), is(200));

        // The message substring is a compatibility contract: the terraform provider matches
        // "marked for deletion" on GetResourcePolicy to treat the policy as gone.
        for (String action : new String[] { "GetResourcePolicy", "DeleteResourcePolicy" }) {
            ObjectNode request = MAPPER.createObjectNode();
            request.put("SecretId", arn);
            AwsException ex = assertThrows(
                    AwsException.class,
                    () -> handler.handle(action, request, REGION));
            assertThat(ex.getErrorCode(), is("InvalidRequestException"));
            assertThat(ex.getMessage(), containsString("marked for deletion"));
        }

        ObjectNode put = MAPPER.createObjectNode();
        put.put("SecretId", arn);
        put.put("ResourcePolicy", RESOURCE_POLICY);
        AwsException ex = assertThrows(
                AwsException.class,
                () -> handler.handle("PutResourcePolicy", put, REGION));
        assertThat(ex.getErrorCode(), is("InvalidRequestException"));
        assertThat(ex.getMessage(), containsString("marked for deletion"));
    }

    // ─── CancelRotateSecret ────────────────────────────────────────────────────

    private static final String LAMBDA_ARN =
            "arn:aws:lambda:us-east-1:000000000000:function:rotate";

    /**
     * Turns rotation on without starting one: with no rotation Lambda wired into the service
     * under test and no AWSPENDING version staged, the {@code RotateImmediately: false} path
     * runs its background task as a no-op, so the stored state is settled when this returns.
     */
    private void enableRotation(String secretName) {
        ObjectNode rotate = MAPPER.createObjectNode();
        rotate.put("SecretId", secretName);
        rotate.put("RotationLambdaARN", LAMBDA_ARN);
        rotate.put("RotateImmediately", false);
        ObjectNode rules = rotate.putObject("RotationRules");
        rules.put("AutomaticallyAfterDays", 14);
        assertThat(handler.handle("RotateSecret", rotate, REGION).getStatus(), is(200));
    }

    private ObjectNode describe(String secretName) {
        return describe(secretName, REGION);
    }

    private ObjectNode describe(String secretName, String region) {
        ObjectNode req = MAPPER.createObjectNode();
        req.put("SecretId", secretName);
        return (ObjectNode) handler.handle("DescribeSecret", req, region).getEntity();
    }

    @Test
    void cancelRotateSecretTurnsRotationOffAndReturnsArnAndName() {
        createSecret("cancel-me");
        enableRotation("cancel-me");
        assertThat(describe("cancel-me").get("RotationEnabled").asBoolean(), is(true));

        ObjectNode req = MAPPER.createObjectNode();
        req.put("SecretId", "cancel-me");
        Response response = handler.handle("CancelRotateSecret", req, REGION);

        assertThat(response.getStatus(), is(200));
        ObjectNode body = (ObjectNode) response.getEntity();
        assertThat(body.get("Name").asString(), is("cancel-me"));
        assertThat(body.get("ARN").asString(), startsWith("arn:aws:secretsmanager:"));
        assertThat(describe("cancel-me").get("RotationEnabled").asBoolean(), is(false));
    }

    @Test
    void cancelRotateSecretKeepsTheRotationRulesForLaterReEnabling() {
        // AWS: "If the secret previously had rotation turned on, but it is now turned off, this
        // field shows the previous rotation schedule and rotation function."
        createSecret("cancel-keeps-rules");
        enableRotation("cancel-keeps-rules");

        ObjectNode req = MAPPER.createObjectNode();
        req.put("SecretId", "cancel-keeps-rules");
        handler.handle("CancelRotateSecret", req, REGION);

        ObjectNode described = describe("cancel-keeps-rules");
        assertThat(described.get("RotationEnabled").asBoolean(), is(false));
        assertThat(described.get("RotationLambdaARN").asString(), is(LAMBDA_ARN));
        assertThat(described.get("RotationRules").get("AutomaticallyAfterDays").asInt(), is(14));
    }

    @Test
    void cancelRotateSecretOmitsVersionIdWhenNoRotationIsInProgress() {
        createSecret("cancel-no-pending");
        enableRotation("cancel-no-pending");

        ObjectNode req = MAPPER.createObjectNode();
        req.put("SecretId", "cancel-no-pending");
        ObjectNode body = (ObjectNode) handler.handle("CancelRotateSecret", req, REGION).getEntity();

        assertThat(body.has("VersionId"), is(false));
    }

    @Test
    void cancelRotateSecretReportsThePartiallyCreatedPendingVersion() {
        // AWS returns the id of the version the cancelled rotation created so the caller can
        // strip AWSPENDING from it; a stale AWSPENDING blocks every future rotation.
        createSecret("cancel-with-pending");
        String pendingToken = "a1b2c3d4-e5f6-7890-abcd-ef1234567890";
        service.putSecretValue("cancel-with-pending", "half-rotated", null,
                pendingToken, REGION, List.of("AWSPENDING"));

        ObjectNode req = MAPPER.createObjectNode();
        req.put("SecretId", "cancel-with-pending");
        ObjectNode body = (ObjectNode) handler.handle("CancelRotateSecret", req, REGION).getEntity();

        assertThat(body.get("VersionId").asString(), is(pendingToken));
    }

    @Test
    void cancelRotateSecretOnAServiceManagedSecretThrows() {
        // Outside callers can't turn off rotation the owning service performs. Enforced on the
        // wire rather than in the service, so RDS can still manage its own secret internally.
        service.createSecret("rds!db-managed", "value", null, null, null, null, "rds", REGION);

        ObjectNode req = MAPPER.createObjectNode();
        req.put("SecretId", "rds!db-managed");
        assertThat(expectAwsException("CancelRotateSecret", req).getErrorCode(),
                is("InvalidRequestException"));
    }

    // The answers are what AWS gave for the secret of an RDS, a Redshift Serverless and an EventBridge resource.
    @ParameterizedTest
    @ValueSource(strings = {"rds", "redshift", "redshift-serverless", "events"})
    void aSecretAnotherServiceOwnsIsDeletedWithARecoveryWindowAlone(String owner) {
        String name = owner + "!owned";
        service.createSecret(name, "the-only-copy", null, null, null, null, owner, REGION);

        assertRefusal("InvalidRequestException", "Operation is not allowed on secret owned by " + owner,
                "DeleteSecret", request("{'SecretId':'" + name + "','ForceDeleteWithoutRecovery':true}"));
        assertThat(service.getSecretValue(name, null, null, REGION).getSecretString(), is("the-only-copy"));

        assertThat(handler.handle("DeleteSecret", request("{'SecretId':'" + name + "','RecoveryWindowInDays':7}"),
                REGION).getStatus(), is(200));
        assertThat(service.describeSecret(name, REGION).getDeletedDate(), is(notNullValue()));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "rds | This secret is managed by Amazon RDS (service ID: rds), and you must use that service to update it. "
                    + "For more information, see "
                    + "https://docs.aws.amazon.com/secretsmanager/latest/userguide/service-linked-secrets.html.",
            "redshift | The secret is managed by another service, and you must use that service to update it."})
    void aSecretAnotherServiceOwnsTakesItsValueFromThatServiceAlone(String owner, String refusal) {
        String name = owner + "!owned";
        service.createSecret(name, "the-backends-password", null, null, null, null, owner, REGION);

        assertRefusal("InvalidRequestException", refusal, "PutSecretValue",
                request("{'SecretId':'" + name + "','SecretString':'another'}"));

        assertThat(service.getSecretValue(name, null, null, REGION).getSecretString(), is("the-backends-password"));
        assertThat(service.describeSecret(name, REGION).getVersions().size(), is(1));
    }

    @Test
    void cancelRotateSecretOnUnknownSecretThrowsResourceNotFound() {
        ObjectNode req = MAPPER.createObjectNode();
        req.put("SecretId", "nope");
        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("CancelRotateSecret", req, REGION));
        assertThat(ex.getErrorCode(), is("ResourceNotFoundException"));
    }

    // ─── DeleteSecret recovery-window validation ───────────────────────────────

    private void assertDeleteSecretRejected(ObjectNode request) {
        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("DeleteSecret", request, REGION));
        assertThat(ex.getErrorCode(), is("InvalidParameterException"));
    }

    @Test
    void deleteSecretRejectsRecoveryWindowBelowSevenDays() {
        createSecret("short-window");
        ObjectNode req = MAPPER.createObjectNode();
        req.put("SecretId", "short-window");
        req.put("RecoveryWindowInDays", 6);
        assertDeleteSecretRejected(req);
    }

    @Test
    void deleteSecretRejectsRecoveryWindowAboveThirtyDays() {
        createSecret("long-window");
        ObjectNode req = MAPPER.createObjectNode();
        req.put("SecretId", "long-window");
        req.put("RecoveryWindowInDays", 31);
        assertDeleteSecretRejected(req);
    }

    @Test
    void deleteSecretRejectsRecoveryWindowOfZero() {
        // Zero used to be accepted as a synonym for ForceDeleteWithoutRecovery; AWS rejects it.
        createSecret("zero-window");
        ObjectNode req = MAPPER.createObjectNode();
        req.put("SecretId", "zero-window");
        req.put("RecoveryWindowInDays", 0);
        assertDeleteSecretRejected(req);
    }

    @Test
    void deleteSecretRejectsForceDeleteCombinedWithRecoveryWindow() {
        createSecret("both-params");
        ObjectNode req = MAPPER.createObjectNode();
        req.put("SecretId", "both-params");
        req.put("RecoveryWindowInDays", 7);
        req.put("ForceDeleteWithoutRecovery", true);
        assertDeleteSecretRejected(req);
    }

    @Test
    void deleteSecretAcceptsTheBoundaryRecoveryWindows() {
        for (int window : new int[] { 7, 30 }) {
            String name = "boundary-" + window;
            createSecret(name);
            ObjectNode req = MAPPER.createObjectNode();
            req.put("SecretId", name);
            req.put("RecoveryWindowInDays", window);
            Response response = handler.handle("DeleteSecret", req, REGION);
            assertThat(response.getStatus(), is(200));
            assertThat(((ObjectNode) response.getEntity()).has("DeletionDate"), is(true));
        }
    }

    @Test
    void deleteSecretStillForceDeletesWithoutARecoveryWindow() {
        createSecret("force-me");
        ObjectNode req = MAPPER.createObjectNode();
        req.put("SecretId", "force-me");
        req.put("ForceDeleteWithoutRecovery", true);
        assertThat(handler.handle("DeleteSecret", req, REGION).getStatus(), is(200));

        ObjectNode list = (ObjectNode) handler.handle("ListSecrets", MAPPER.createObjectNode(), REGION).getEntity();
        assertThat(list.get("SecretList").size(), is(0));
    }

    /**
     * The window is named before the two members that exclude each other, whether or not there is such a secret, and
     * whoever owns it.
     */
    @Test
    void deleteSecretNamesTheWindowFirst() {
        createSecret("window-first");
        service.createSecret("rds!window-first", "value", null, null, null, null, "rds", REGION);
        for (String name : List.of("window-first", "no-such-secret", "rds!window-first")) {
            ObjectNode request = MAPPER.createObjectNode().put("SecretId", name).put("RecoveryWindowInDays", 3)
                    .put("ForceDeleteWithoutRecovery", true);
            assertThat(expectAwsException("DeleteSecret", request).getMessage(),
                    is("The RecoveryWindowInDays value must be between 7 and 30 days (inclusive)."));
            assertThat(expectAwsException("DeleteSecret", request.put("RecoveryWindowInDays", 7)).getMessage(),
                    is("You can't use ForceDeleteWithoutRecovery in conjunction with RecoveryWindowInDays."));
        }
    }

    /** DeletionDate is the end of the window, DeletedDate the time of the request; a restore takes both away. */
    @Test
    void aScheduledSecretTellsWhenItWasDeletedAndWhenItGoes() {
        createSecret("dated");
        Instant before = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        JsonNode deleted = (JsonNode) handler.handle("DeleteSecret",
                MAPPER.createObjectNode().put("SecretId", "dated").put("RecoveryWindowInDays", 7), REGION).getEntity();
        double weekLater = before.plus(7, ChronoUnit.DAYS).getEpochSecond();
        assertThat(deleted.get("DeletionDate").asDouble(), is(closeTo(weekLater, 60)));
        assertThat(describe("dated").get("DeletedDate").asDouble(), is(closeTo(before.getEpochSecond(), 60)));

        handler.handle("RestoreSecret", MAPPER.createObjectNode().put("SecretId", "dated"), REGION);
        assertThat(describe("dated").has("DeletedDate"), is(false));
    }

    /** A forced delete of a secret that isn't there succeeds, so that it can be repeated, and leaves nothing behind. */
    @Test
    void aForcedDeleteOfAMissingSecretAnswersItsNameAndAnArn() {
        String arn = "arn:aws:secretsmanager:us-east-1:000000000000:secret:";
        for (String secretId : List.of("ghost", arn + "ghost-AbCdEf", arn + "ghost")) {
            ObjectNode request = MAPPER.createObjectNode().put("SecretId", secretId)
                    .put("ForceDeleteWithoutRecovery", true);
            JsonNode answer = (JsonNode) handler.handle("DeleteSecret", request, REGION).getEntity();
            assertThat(answer.get("Name").asString(), is("ghost"));
            assertThat(answer.get("ARN").asString(), matchesPattern(arn + "ghost-[A-Za-z0-9]{6}"));
            assertThat(answer.has("DeletionDate"), is(true));
        }
        ObjectNode all = MAPPER.createObjectNode().put("IncludePlannedDeletion", true);
        assertThat(listSecrets(all).get("SecretList").size(), is(0));

        // Without force and for another account's or Region's ARN it stays not found.
        assertThat(expectAwsException("DeleteSecret", MAPPER.createObjectNode().put("SecretId", "ghost"))
                .getErrorCode(), is("ResourceNotFoundException"));
        for (String secretId : List.of("arn:aws:secretsmanager:us-east-1:111111111111:secret:ghost-AbCdEf",
                "arn:aws:secretsmanager:eu-west-1:000000000000:secret:ghost-AbCdEf")) {
            assertThat(secretId, expectAwsException("DeleteSecret", MAPPER.createObjectNode().put("SecretId", secretId)
                    .put("ForceDeleteWithoutRecovery", true)).getErrorCode(), is("ResourceNotFoundException"));
        }
    }

    // ─── ListSecrets fidelity ──────────────────────────────────────────────────

    private ObjectNode listSecrets(ObjectNode request) {
        Response response = handler.handle("ListSecrets", request, REGION);
        assertThat(response.getStatus(), is(200));
        return (ObjectNode) response.getEntity();
    }

    @Test
    void listSecretsIncludesVersionStagesAndRotationFields() {
        createSecret("rich-entry");
        enableRotation("rich-entry");

        ObjectNode entry = (ObjectNode) listSecrets(MAPPER.createObjectNode()).get("SecretList").get(0);

        assertThat(entry.get("RotationLambdaARN").asString(), is(LAMBDA_ARN));
        assertThat(entry.get("RotationRules").get("AutomaticallyAfterDays").asInt(), is(14));
        // SecretVersionsToStages appears in AWS's own ListSecrets example response.
        ObjectNode stages = (ObjectNode) entry.get("SecretVersionsToStages");
        assertThat(stages.size(), is(1));
        assertThat(stages.values().iterator().next().get(0).asString(), is("AWSCURRENT"));
        assertThat(entry.has("NextRotationDate"), is(true));
    }

    @Test
    void listSecretsOmitsSecretsPendingDeletionByDefault() {
        createSecret("staying");
        createSecret("going");
        ObjectNode delete = MAPPER.createObjectNode();
        delete.put("SecretId", "going");
        handler.handle("DeleteSecret", delete, REGION);

        ObjectNode list = listSecrets(MAPPER.createObjectNode());
        assertThat(list.get("SecretList").size(), is(1));
        assertThat(list.get("SecretList").get(0).get("Name").asString(), is("staying"));
    }

    @Test
    void listSecretsIncludesPlannedDeletionWhenAsked() {
        createSecret("staying");
        createSecret("going");
        ObjectNode delete = MAPPER.createObjectNode();
        delete.put("SecretId", "going");
        handler.handle("DeleteSecret", delete, REGION);

        ObjectNode req = MAPPER.createObjectNode();
        req.put("IncludePlannedDeletion", true);
        ObjectNode list = listSecrets(req);

        assertThat(list.get("SecretList").size(), is(2));
        ObjectNode deleted = null;
        for (JsonNode node : list.get("SecretList")) {
            if ("going".equals(node.get("Name").asString())) {
                deleted = (ObjectNode) node;
            }
        }
        assertThat(deleted, is(notNullValue()));
        assertThat(deleted.has("DeletedDate"), is(true));
    }

    @Test
    void listSecretsSortsByNameDescending() {
        createSecret("secret-a");
        createSecret("secret-b");
        createSecret("secret-c");

        ObjectNode req = MAPPER.createObjectNode();
        req.put("SortBy", "name");
        req.put("SortOrder", "desc");
        ObjectNode list = listSecrets(req);

        assertThat(list.get("SecretList").get(0).get("Name").asString(), is("secret-c"));
        assertThat(list.get("SecretList").get(1).get("Name").asString(), is("secret-b"));
        assertThat(list.get("SecretList").get(2).get("Name").asString(), is("secret-a"));
    }

    @Test
    void listSecretsSortsByNameAscending() {
        createSecret("secret-c");
        createSecret("secret-a");
        createSecret("secret-b");

        ObjectNode req = MAPPER.createObjectNode();
        req.put("SortBy", "name");
        ObjectNode list = listSecrets(req);

        assertThat(list.get("SecretList").get(0).get("Name").asString(), is("secret-a"));
        assertThat(list.get("SecretList").get(2).get("Name").asString(), is("secret-c"));
    }

    /** The whole message is fixed by {@code SmithyValidationErrors}, so it is pinned exactly. */
    @Test
    void listSecretsRejectsUnknownSortBy() {
        ObjectNode req = MAPPER.createObjectNode();
        req.put("SortBy", "sideways");
        AwsException ex = expectAwsException("ListSecrets", req);
        assertThat(ex.getErrorCode(), is("ValidationException"));
        assertThat(ex.getMessage(), is("1 validation error detected: Value 'sideways' at 'sortBy' failed to "
                + "satisfy constraint: Member must satisfy enum value set: [created-date, last-accessed-date, "
                + "last-changed-date, name]"));
    }

    @Test
    void listSecretsRejectsUnknownSortOrder() {
        ObjectNode req = MAPPER.createObjectNode();
        req.put("SortOrder", "sideways");
        AwsException ex = expectAwsException("ListSecrets", req);
        assertThat(ex.getErrorCode(), is("ValidationException"));
        assertThat(ex.getMessage(), is("1 validation error detected: Value 'sideways' at 'sortOrder' failed to "
                + "satisfy constraint: Member must satisfy enum value set: [asc, desc]"));
    }

    /** A null sort member leaves the request without a value, so unlike a filter key it is no violation. */
    @Test
    void listSecretsTreatsANullSortMemberAsUnspecified() {
        createSecret("sort-default-secret");

        ObjectNode req = MAPPER.createObjectNode();
        req.putNull("SortBy");
        req.putNull("SortOrder");
        ObjectNode list = listSecrets(req);

        assertThat(list.get("SecretList").get(0).get("Name").asString(), is("sort-default-secret"));
    }

    @Test
    void listSecretsRejectsMoreThanTenFilters() {
        ObjectNode req = MAPPER.createObjectNode();
        ArrayNodeBuilder filters = new ArrayNodeBuilder(req.putArray("Filters"));
        for (int i = 0; i < 11; i++) {
            filters.addNameFilter("secret-" + i);
        }
        assertRefused("ValidationException", "ListSecrets", req);
    }

    /** Small helper so the filter-cap test stays readable. */
    private static final class ArrayNodeBuilder {
        private final ArrayNode array;

        ArrayNodeBuilder(ArrayNode array) {
            this.array = array;
        }

        void addNameFilter(String value) {
            ObjectNode filter = array.addObject();
            filter.put("Key", "name");
            filter.putArray("Values").add(value);
        }
    }

    // ─── CreateSecret ClientRequestToken ───────────────────────────────────────

    @Test
    void createSecretUsesClientRequestTokenAsTheVersionId() {
        // AWS: "This value becomes the VersionId of the new version."
        String token = "a1b2c3d4-e5f6-7890-abcd-ef1234567890";
        ObjectNode req = MAPPER.createObjectNode();
        req.put("Name", "tokened");
        req.put("SecretString", "value");
        req.put("ClientRequestToken", token);

        ObjectNode body = (ObjectNode) handler.handle("CreateSecret", req, REGION).getEntity();
        assertThat(body.get("VersionId").asString(), is(token));

        // The version is addressable by that id, which is what a rotation Lambda relies on.
        ObjectNode get = MAPPER.createObjectNode();
        get.put("SecretId", "tokened");
        get.put("VersionId", token);
        ObjectNode value = (ObjectNode) handler.handle("GetSecretValue", get, REGION).getEntity();
        assertThat(value.get("SecretString").asString(), is("value"));
    }

    @Test
    void createSecretWithoutClientRequestTokenStillGetsAGeneratedVersionId() {
        ObjectNode req = MAPPER.createObjectNode();
        req.put("Name", "untokened");
        req.put("SecretString", "value");

        ObjectNode body = (ObjectNode) handler.handle("CreateSecret", req, REGION).getEntity();
        assertThat(body.get("VersionId").asString(), is(not(emptyString())));
    }

    // ─── CreateSecret / UpdateSecret validation ────────────────────────────────

    private AwsException expectAwsException(
            String action, ObjectNode request) {
        return assertThrows(
                AwsException.class,
                () -> handler.handle(action, request, REGION));
    }

    @Test
    void createSecretRejectsBothSecretStringAndSecretBinary() {
        ObjectNode req = MAPPER.createObjectNode();
        req.put("Name", "both-values");
        req.put("SecretString", "value");
        req.put("SecretBinary", "dmFsdWU=");
        assertRefusal("InvalidParameterException", BOTH_VALUES, "CreateSecret", req);
    }

    /** The name is looked at before the values. */
    @Test
    void createSecretRefusesATakenNameFirst() {
        createSecret("taken-first");
        createSecret("going");
        service.deleteSecret("going", 7, false, REGION);

        assertRefusal("ResourceExistsException", "The operation failed because the secret taken-first already exists.",
                "CreateSecret", request("{'Name':'taken-first','SecretString':'s','SecretBinary':'c2Vj'}"));
        assertRefusal("InvalidRequestException", "You can't create this secret because a secret with this name is "
                        + "already scheduled for deletion.",
                "CreateSecret", request("{'Name':'going','SecretString':'s','SecretBinary':'c2Vj'}"));
    }

    @Test
    void createSecretRejectsNamesWithCharactersAwsDoesNotAllow() {
        // AWS allows ASCII letters, numbers and /_+=.@- only.
        for (String name : new String[] { "bad name", "bad#name", "bad$name", "bad:name" }) {
            ObjectNode req = MAPPER.createObjectNode();
            req.put("Name", name);
            req.put("SecretString", "value");
            AwsException refused = expectAwsException("CreateSecret", req);
            assertThat("name " + name + " should be rejected", refused.getErrorCode(), is("ValidationException"));
            assertThat(refused.getMessage(), is(INVALID_NAME));
        }
    }

    /** Another service's secret may have a {@code !} in its name, a request's may not. */
    @Test
    void createSecretRejectsANameLikeAManagedSecrets() {
        AwsException refused = expectAwsException("CreateSecret",
                MAPPER.createObjectNode().put("Name", "rds!db").put("SecretString", "value"));
        assertThat(refused.getErrorCode(), is("InvalidParameterException"));
        assertThat(refused.getMessage(), is("You provided an invalid name for the secret."));
    }

    @Test
    void createSecretAcceptsEveryCharacterClassAwsAllows() {
        ObjectNode req = MAPPER.createObjectNode();
        req.put("Name", "path/to_my+secret=v1.0@prod-1");
        req.put("SecretString", "value");
        assertThat(handler.handle("CreateSecret", req, REGION).getStatus(), is(200));
    }

    @Test
    void createSecretRejectsANameLongerThan512Characters() {
        ObjectNode req = MAPPER.createObjectNode();
        req.put("Name", "a".repeat(513));
        req.put("SecretString", "value");
        assertThat(expectAwsException("CreateSecret", req).getErrorCode(), is("ValidationException"));
    }

    @Test
    void updateSecretOnAServiceManagedSecretThrows() {
        // AWS: "The secret is managed by another service, and you must use that service to
        // update it." RotateSecret already guarded this; UpdateSecret did not.
        service.createSecret("rds!db-managed", "value", null, null, null, null, "rds", REGION);

        ObjectNode req = MAPPER.createObjectNode();
        req.put("SecretId", "rds!db-managed");
        req.put("Description", "hijacked");
        assertThat(expectAwsException("UpdateSecret", req).getErrorCode(), is("InvalidRequestException"));
    }

    @Test
    void updateSecretRejectsBothSecretStringAndSecretBinary() {
        createSecret("update-both");
        ObjectNode req = MAPPER.createObjectNode();
        req.put("SecretId", "update-both");
        req.put("SecretString", "value");
        req.put("SecretBinary", "dmFsdWU=");
        assertRefusal("InvalidParameterException", BOTH_VALUES, "UpdateSecret", req);
    }

    /** The API model counts a value's characters, the quota its bytes. */
    @ParameterizedTest
    @ValueSource(strings = {"CreateSecret", "UpdateSecret", "PutSecretValue"})
    void aValueHasNoMoreThan65536Bytes(String operation) {
        String most = "\u00e9".repeat(32_768);
        ObjectNode req = request("{'SecretId':'sized','Name':'sized','SecretString':'" + most + "\u00e9'}");
        if (!"CreateSecret".equals(operation)) {
            createSecret("sized");
        }
        assertRefusal("LimitExceededException", "The secure secret must be between 1 and 65536 bytes in size.",
                operation, req);
        assertThat(handler.handle(operation, req.put("SecretString", most), REGION).getStatus(), is(200));
    }

    /** The one length a rotation token has, whatever its characters; the API model takes 36 to 256 of them. */
    @Test
    void putSecretValueTakesARotationTokenOfTheLengthOfAUuid() {
        createSecret("rotated");
        ObjectNode req = request("{'SecretId':'rotated','SecretString':'v'}");
        for (String token : List.of(UUID.randomUUID().toString(), "-".repeat(36))) {
            assertThat(handler.handle("PutSecretValue", req.put("RotationToken", token), REGION).getStatus(), is(200));
        }
        for (String token : List.of("a".repeat(37), "a".repeat(64), "a".repeat(256))) {
            assertRefusal("InvalidParameterException", "Invalid rotation token value format.", "PutSecretValue",
                    req.put("RotationToken", token));
        }
        assertRefusal("InvalidParameterException", "Invalid rotation token value format.", "PutSecretValue",
                req.put("SecretId", "missing"));
    }

    /** The secret is looked for, and its deletion looked at, before the value is. */
    @Test
    void putSecretValueRefusesTheSecretFirst() {
        createSecret("leaving");
        service.deleteSecret("leaving", 7, false, REGION);
        for (String values : List.of("", ",'SecretString':'s','SecretBinary':'c2Vj'")) {
            assertRefusal("ResourceNotFoundException", "Secrets Manager can't find the specified secret.",
                    "PutSecretValue", request("{'SecretId':'missing'" + values + "}"));
            assertRefusal("InvalidRequestException", SecretsManagerService.SCHEDULED_DELETION_ERROR_MESSAGE,
                    "PutSecretValue", request("{'SecretId':'leaving'" + values + "}"));
        }
    }

    @Test
    void getSecretValueNamesTheVersionItCannotFind() {
        createSecret("versioned");
        String missing = UUID.randomUUID().toString();
        assertRefusal("ResourceNotFoundException",
                "Secrets Manager can't find the specified secret value for VersionId: " + missing,
                "GetSecretValue", request("{'SecretId':'versioned','VersionId':'" + missing + "'}"));
    }

    @Test
    void updateSecretVersionStageRefusesToTakeALabelFromAVersionThatHasNone() {
        createSecret("labelled");
        String version = service.getSecretValue("labelled", null, null, REGION).getVersionId();
        ObjectNode req = request("{'SecretId':'labelled','VersionStage':'AWSPENDING'}")
                .put("RemoveFromVersionId", version);
        String message = "Staging label AWSPENDING isn't currently attached to version " + version + ".";
        assertRefusal("InvalidParameterException", message, "UpdateSecretVersionStage", req);
        assertRefusal("InvalidParameterException", message, "UpdateSecretVersionStage",
                req.put("MoveToVersionId", version));
    }

    /** Twenty labels of one's own over all versions; those Secrets Manager moves itself don't count. */
    @Test
    void aSecretHasUpToTwentyLabelsOfItsOwn() {
        createSecret("many-labels");
        String first = service.getSecretValue("many-labels", null, null, REGION).getVersionId();
        service.putSecretValue("many-labels", "two", null, UUID.randomUUID().toString(), REGION, List.of("l00"));
        for (int label = 1; label < 20; label++) {
            service.updateSecretVersionStage("many-labels", first, null, "l" + label, REGION);
        }
        ObjectNode req = request("{'SecretId':'many-labels'}").put("MoveToVersionId", first);
        assertRefusal("LimitExceededException", "You exceeded the maximum number of staging labels allowed on a secret.",
                "UpdateSecretVersionStage", req.put("VersionStage", "l20"));
        assertThat(handler.handle("UpdateSecretVersionStage", req.put("VersionStage", "AWSPENDING"), REGION).getStatus(),
                is(200));
        assertThat(handler.handle("UpdateSecretVersionStage", req.put("VersionStage", "l1")
                .put("RemoveFromVersionId", first), REGION).getStatus(), is(200));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
            "TagResource   | 'Tags':[{'Key':'AWS:x','Value':'v'}]        | AWS:x",
            "TagResource   | 'Tags':[{'Key':'Aws:mixed','Value':'v'}]    | Aws:mixed",
            "UntagResource | 'TagKeys':['aws:reserved']                  | aws:reserved",
            "UntagResource | 'TagKeys':['keep','AWS:Foo']                | AWS:Foo"})
    void aSystemTagIsNotAUsersToChange(String action, String member, String key) {
        createSecret("tagged");
        assertRefusal("InvalidParameterException", "You can't modify system tags. Tag key: '" + key + "'.", action,
                request("{'SecretId':'tagged'," + member + "}"));
    }

    /** Recorded for CreateSecret and TagResource; tags AWS gives don't count (Tag Editor User Guide). */
    @Test
    void aSecretHasFiftyTagsAtMost() {
        createSecret("capped");
        ObjectNode fill = request("{'SecretId':'capped'}");
        fillTags(fill, 50);
        assertThat(handler.handle("TagResource", fill, REGION).getStatus(), is(200));
        assertRefusal("InvalidRequestException", "The request included too many tags.", "TagResource",
                request("{'SecretId':'capped','Tags':[{'Key':'extra','Value':'v'}]}"));
        assertThat(describe("capped").get("Tags").size(), is(50));
        assertThat(handler.handle("TagResource",
                request("{'SecretId':'capped','Tags':[{'Key':'k0','Value':'changed'}]}"), REGION).getStatus(), is(200));
        service.tagResource("capped", List.of(new Secret.Tag("aws:cloudformation:stack-name", "s")), REGION);
        assertThat(describe("capped").get("Tags").size(), is(51));

        ObjectNode create = request("{'Name':'refused','SecretString':'v'}");
        fillTags(create, 51);
        assertRefusal("InvalidRequestException", "The request included too many tags.", "CreateSecret", create);
        assertRefusal("InvalidParameterException", "Duplicate tag keys in request", "CreateSecret",
                request("{'Name':'refused','Tags':[{'Key':'env','Value':'a'},{'Key':'env','Value':'b'}]}"));
        assertRefusal("InvalidParameterException", "You can't modify system tags. Tag key: 'aws:owner'.",
                "CreateSecret", request("{'Name':'refused','Tags':[{'Key':'aws:owner','Value':'v'}]}"));
        assertRefused("ResourceNotFoundException", "DescribeSecret", request("{'SecretId':'refused'}"));
    }

    private static void fillTags(ObjectNode request, int count) {
        ArrayNode tags = request.putArray("Tags");
        for (int i = 0; i < count; i++) {
            tags.addObject().put("Key", "k" + i).put("Value", "v");
        }
    }

    @ParameterizedTest
    @CsvSource({"bad#key,v", "pct%key,v", "okkey,bad#value", "okkey,star*value"})
    void tagResourceRefusesACharacterTagsDoNotTake(String key, String value) {
        createSecret("tagged");
        ObjectNode req = request("{'SecretId':'tagged'}");
        req.putArray("Tags").addObject().put("Key", "a+b=c.d_e:f/g@h -i").put("Value", "\u00e9 1");
        assertThat(handler.handle("TagResource", req, REGION).getStatus(), is(200));
        ((ArrayNode) req.get("Tags")).addObject().put("Key", key).put("Value", value);
        assertRefusal("InvalidRequestException", "Request rejected by the downstream tagging service. Please check "
                + "that you're only using allowed characters.", "TagResource", req);
    }

    @Test
    void describeSecretOmitsVersionsThatNoLongerCarryStagingLabels() {
        // AWS: "A list of the versions of the secret that have staging labels attached.
        // Versions that don't have staging labels are considered deprecated."
        createSecret("deprecating");
        String pendingToken = "a1b2c3d4-e5f6-7890-abcd-ef1234567890";
        service.putSecretValue("deprecating", "pending", null, pendingToken, REGION,
                List.of("AWSPENDING"));
        service.updateSecretVersionStage("deprecating", null, pendingToken, "AWSPENDING", REGION);

        ObjectNode stages = (ObjectNode) describe("deprecating").get("VersionIdsToStages");
        assertThat(stages.has(pendingToken), is(false));
        assertThat(stages.size(), is(1));
    }

    // ─── Replication over the wire ─────────────────────────────────────────────

    private static final String REPLICA_REGION = "eu-west-1";

    private ObjectNode replicateOverWire(String name, String targetRegion, boolean force) {
        ObjectNode req = MAPPER.createObjectNode();
        req.put("SecretId", name);
        ObjectNode target = req.putArray("AddReplicaRegions").addObject();
        target.put("Region", targetRegion);
        if (force) {
            req.put("ForceOverwriteReplicaSecret", true);
        }
        Response response = handler.handle("ReplicateSecretToRegions", req, REGION);
        assertThat(response.getStatus(), is(200));
        return (ObjectNode) response.getEntity();
    }

    /**
     * ForceOverwriteReplicaSecret is read as IAM reads {@code secretsmanager:ForceOverwriteReplicaSecret}, on
     * ReplicateSecretToRegions and on CreateSecret: {@code "TRUE"} replaces the unrelated secret holding the name.
     */
    @Test
    void forceOverwriteReplicaSecretIsReadAsIamReadsIt() {
        for (String operation : List.of("ReplicateSecretToRegions", "CreateSecret")) {
            String name = "clash-" + operation;
            ObjectNode unrelated = MAPPER.createObjectNode().put("Name", name).put("SecretString", "theirs");
            handler.handle("CreateSecret", unrelated, REPLICA_REGION);
            ObjectNode req = MAPPER.createObjectNode().put("ForceOverwriteReplicaSecret", "TRUE");
            if ("CreateSecret".equals(operation)) {
                req.put("Name", name).put("SecretString", "ours");
            } else {
                createSecret(name);
                req.put("SecretId", name);
            }
            req.putArray("AddReplicaRegions").addObject().put("Region", REPLICA_REGION);

            ObjectNode body = (ObjectNode) handler.handle(operation, req, REGION).getEntity();
            assertThat(operation, body.get("ReplicationStatus").get(0).get("Status").asString(), is("InProgress"));
            assertThat(operation, describe(name).get("ReplicationStatus").get(0).get("Status").asString(),
                    is("InSync"));
        }
    }

    @Test
    void replicateSecretToRegionsReturnsPrimaryArnAndReplicationStatus() {
        createSecret("wire-multi");
        ObjectNode body = replicateOverWire("wire-multi", REPLICA_REGION, false);

        assertThat(body.get("ARN").asString(), containsString(REGION));
        assertThat(body.get("ReplicationStatus").size(), is(1));
        ObjectNode status = (ObjectNode) body.get("ReplicationStatus").get(0);
        assertThat(status, is(MAPPER.createObjectNode().put("Region", REPLICA_REGION)
                .put("KmsKeyId", "alias/aws/secretsmanager").put("Status", "InProgress")));
        // Asked again for the same Region, and twice in one request, it answers once.
        ObjectNode again = MAPPER.createObjectNode().put("SecretId", "wire-multi");
        again.putArray("AddReplicaRegions").addObject().put("Region", REPLICA_REGION);
        again.withArray("AddReplicaRegions").addObject().put("Region", REPLICA_REGION);
        ObjectNode repeated = (ObjectNode) handler.handle("ReplicateSecretToRegions", again, REGION).getEntity();
        assertThat(repeated.get("ReplicationStatus"), is(body.get("ReplicationStatus")));
    }

    /** The key a replication names is given as it names it; one that fails is reported in the answer itself. */
    @Test
    void aReplicationReportsItsKeyAndAFailureAtOnce() {
        createSecret("wire-key");
        ObjectNode request = MAPPER.createObjectNode().put("SecretId", "wire-key");
        request.putArray("AddReplicaRegions").addObject().put("Region", REPLICA_REGION).put("KmsKeyId", "alias/mine");
        handler.handle("ReplicateSecretToRegions", request, REGION);
        assertThat(describe("wire-key").get("ReplicationStatus").get(0).get("KmsKeyId").asString(), is("alias/mine"));
        assertThat(describe("wire-key", REPLICA_REGION).get("KmsKeyId").asString(), is("alias/mine"));

        ObjectNode theirs = MAPPER.createObjectNode().put("Name", "taken").put("SecretString", "theirs");
        handler.handle("CreateSecret", theirs, REPLICA_REGION);
        createSecret("taken");
        JsonNode failed = replicateOverWire("taken", REPLICA_REGION, false).get("ReplicationStatus").get(0);
        assertThat(failed.get("Status").asString(), is("Failed"));
        assertThat(failed.get("StatusMessage").asString(),
                is("A secret with this name already exists in this region."));
    }

    @Test
    void describeSecretReportsReplicationStatusAndPrimaryRegion() {
        createSecret("wire-multi");
        replicateOverWire("wire-multi", REPLICA_REGION, false);

        ObjectNode primary = describe("wire-multi");
        assertThat(primary.get("PrimaryRegion").asString(), is(REGION));
        assertThat(primary.has("KmsKeyId"), is(false));
        assertThat(primary.get("ReplicationStatus").size(), is(1));
        assertThat(primary.get("ReplicationStatus").get(0), is(MAPPER.createObjectNode().put("Region", REPLICA_REGION)
                .put("KmsKeyId", "alias/aws/secretsmanager").put("Status", "InSync")
                .put("StatusMessage", "Replication succeeded")));

        ObjectNode replica = describe("wire-multi", REPLICA_REGION);
        assertThat(replica.get("KmsKeyId").asString(), is("alias/aws/secretsmanager"));
        // Seen from the replica, PrimaryRegion points back at the primary.
        assertThat(replica.get("PrimaryRegion").asString(), is(REGION));
        assertThat(replica.has("ReplicationStatus"), is(false));
    }

    @Test
    void createSecretReplicatesWhenAddReplicaRegionsIsGiven() {
        ObjectNode req = MAPPER.createObjectNode();
        req.put("Name", "born-replicated");
        req.put("SecretString", "value");
        req.putArray("AddReplicaRegions").addObject().put("Region", REPLICA_REGION);

        ObjectNode body = (ObjectNode) handler.handle("CreateSecret", req, REGION).getEntity();
        assertThat(body.get("ReplicationStatus").size(), is(1));
        assertThat(body.get("ReplicationStatus").get(0).get("Status").asString(), is("InProgress"));

        ObjectNode get = MAPPER.createObjectNode();
        get.put("SecretId", "born-replicated");
        ObjectNode value = (ObjectNode) handler.handle("GetSecretValue", get, REPLICA_REGION).getEntity();
        assertThat(value.get("SecretString").asString(), is("value"));
    }

    /** Recorded: replication-unknown-own-region-and-pending-secret and its neighbours. Nothing is left behind. */
    @Test
    void aReplicaRegionIsAnotherOneThatExists() {
        for (String region : List.of(REGION, "xx-nowhere-1")) {
            ObjectNode create = MAPPER.createObjectNode().put("Name", "born-refused").put("SecretString", "v");
            create.putArray("AddReplicaRegions").addObject().put("Region", REPLICA_REGION);
            create.withArray("AddReplicaRegions").addObject().put("Region", region);
            assertInvalidReplicaRegion("CreateSecret", create);
            for (String held : List.of(REGION, REPLICA_REGION)) {
                assertThat(region, assertThrows(AwsException.class, () -> describe("born-refused", held))
                        .getErrorCode(), is("ResourceNotFoundException"));
            }
        }

        handler.handle("CreateSecret",
                MAPPER.createObjectNode().put("Name", "wire-multi").put("SecretString", "v"), REGION);
        for (String region : List.of(REGION, "xx-nowhere-1")) {
            ObjectNode add = MAPPER.createObjectNode().put("SecretId", "wire-multi");
            add.putArray("AddReplicaRegions").addObject().put("Region", REPLICA_REGION);
            add.withArray("AddReplicaRegions").addObject().put("Region", region);
            assertInvalidReplicaRegion("ReplicateSecretToRegions", add);
            assertThat(region, describe("wire-multi").has("ReplicationStatus"), is(false));
        }

        replicateOverWire("wire-multi", REPLICA_REGION, false);
        for (String region : List.of(REGION, "xx-nowhere-1")) {
            ObjectNode remove = MAPPER.createObjectNode().put("SecretId", "wire-multi");
            remove.putArray("RemoveReplicaRegions").add(REPLICA_REGION).add(region);
            assertInvalidReplicaRegion("RemoveRegionsFromReplication", remove);
            assertThat(region, describe("wire-multi").get("ReplicationStatus").size(), is(1));
        }
        // A Region that holds no replica is no error.
        ObjectNode remove = MAPPER.createObjectNode().put("SecretId", "wire-multi");
        remove.putArray("RemoveReplicaRegions").add("eu-central-1");
        assertThat(((ObjectNode) handler.handle("RemoveRegionsFromReplication", remove, REGION).getEntity())
                .get("ReplicationStatus").size(), is(1));
    }

    private void assertInvalidReplicaRegion(String operation, ObjectNode request) {
        AwsException refused = assertThrows(AwsException.class, () -> handler.handle(operation, request, REGION));
        assertThat(operation, refused.getErrorCode(), is("InvalidParameterException"));
        assertThat(operation, refused.getMessage(), is("Invalid replica region."));
    }

    @Test
    void createSecretWithoutReplicasOmitsReplicationStatus() {
        ObjectNode req = MAPPER.createObjectNode();
        req.put("Name", "solo");
        req.put("SecretString", "value");
        ObjectNode body = (ObjectNode) handler.handle("CreateSecret", req, REGION).getEntity();
        assertThat(body.has("ReplicationStatus"), is(false));
    }

    @Test
    void removeRegionsFromReplicationReturnsTheRemainingReplicas() {
        createSecret("wire-multi");
        replicateOverWire("wire-multi", REPLICA_REGION, false);

        ObjectNode req = MAPPER.createObjectNode();
        req.put("SecretId", "wire-multi");
        req.putArray("RemoveReplicaRegions").add(REPLICA_REGION);
        ObjectNode body = (ObjectNode) handler.handle("RemoveRegionsFromReplication", req, REGION).getEntity();

        assertThat(body.get("ReplicationStatus").size(), is(0));
        assertThat(body.get("ARN").asString(), containsString(REGION));
    }

    @Test
    void stopReplicationToReplicaReturnsThePromotedReplicaArn() {
        createSecret("wire-multi");
        replicateOverWire("wire-multi", REPLICA_REGION, false);

        ObjectNode req = MAPPER.createObjectNode();
        req.put("SecretId", "wire-multi");
        Response response = handler.handle("StopReplicationToReplica", req, REPLICA_REGION);

        assertThat(response.getStatus(), is(200));
        ObjectNode body = (ObjectNode) response.getEntity();
        assertThat(body.get("ARN").asString(), containsString(REPLICA_REGION));
    }

    @Test
    void listSecretsGivesThePrimaryRegionButNoReplicationStatus() {
        createSecret("wire-multi");
        replicateOverWire("wire-multi", REPLICA_REGION, false);

        ObjectNode entry = (ObjectNode) listSecrets(MAPPER.createObjectNode()).get("SecretList").get(0);
        assertThat(entry.get("PrimaryRegion").asString(), is(REGION));
        // SecretListEntry has no such member.
        assertThat(entry.has("ReplicationStatus"), is(false));
    }

    /** A secret has a primary Region only once it is replicated; its own Region alone does not match the filter. */
    @Test
    void thePrimaryRegionFilterMatchesReplicatedSecretsAlone() {
        createSecret("wire-multi");
        createSecret("wire-alone");
        replicateOverWire("wire-multi", REPLICA_REGION, false);

        assertThat(namesListed("primary-region", REGION, REGION), contains("wire-multi"));
        assertThat(namesListed("primary-region", "us-", REGION), contains("wire-multi"));
        assertThat(namesListed("primary-region", REGION.toUpperCase(Locale.ROOT), REGION), empty());
        // A replica's is that of its primary, not the one it is in.
        assertThat(namesListed("primary-region", REGION, REPLICA_REGION), contains("wire-multi"));
        assertThat(namesListed("primary-region", REPLICA_REGION, REPLICA_REGION), empty());
        assertThat(namesListed("primary-region", "!" + REGION, REPLICA_REGION), empty());
    }

    /** The filter values and secrets AWS was asked for, with what it found. */
    @Test
    void theDescriptionFilterMatchesFromTheStartOfAWord() {
        describedSecret("one", "alpha beta-gamma delta.epsilon");
        describedSecret("two", "Zeta_eta theta:iota");
        createSecret("three");

        for (String found : List.of("alpha", "beta", "gamma", "delta", "epsilon", "ALPHA", "alpha beta", "beta-gamma",
                "alpha beta-g")) {
            assertThat(found, namesListed("description", found, REGION), contains("one"));
        }
        for (String found : List.of("eta", "iota", "zeta")) {
            assertThat(found, namesListed("description", found, REGION), contains("two"));
        }
        for (String missing : List.of("lph", "beta alpha", "alp beta")) {
            assertThat(missing, namesListed("description", missing, REGION), empty());
        }
        assertThat(namesListed("description", "!alpha", REGION), containsInAnyOrder("two", "three"));
    }

    private void describedSecret(String name, String description) {
        handler.handle("CreateSecret", MAPPER.createObjectNode().put("Name", name).put("SecretString", "v")
                .put("Description", description), REGION);
    }

    private List<String> namesListed(String key, String value, String region) {
        ObjectNode request = MAPPER.createObjectNode();
        request.putArray("Filters").addObject().put("Key", key).putArray("Values").add(value);
        return ((ObjectNode) handler.handle("ListSecrets", request, region).getEntity()).get("SecretList")
                .valueStream().map(entry -> entry.get("Name").asString()).toList();
    }

    /** Only what has a value is answered: no tags where there never were any, but an empty list once all are gone. */
    @Test
    void emptyMembersAreLeftOutAndTagsOnceRemovedAreAnEmptyList() {
        ObjectNode create = MAPPER.createObjectNode().put("Name", "bare").put("Description", "").put("Type", "");
        handler.handle("CreateSecret", create, REGION);
        for (String member : List.of("Description", "Type", "Tags", "KmsKeyId")) {
            assertThat(member, describe("bare").has(member), is(false));
            assertThat(member, listSecrets(MAPPER.createObjectNode()).get("SecretList").get(0).has(member), is(false));
        }

        ObjectNode tag = MAPPER.createObjectNode().put("SecretId", "bare");
        tag.putArray("Tags").addObject().put("Key", "k").put("Value", "v");
        handler.handle("TagResource", tag, REGION);
        assertThat(describe("bare").get("Tags").size(), is(1));
        ObjectNode untag = MAPPER.createObjectNode().put("SecretId", "bare");
        untag.putArray("TagKeys").add("k");
        handler.handle("UntagResource", untag, REGION);
        assertThat(describe("bare").get("Tags"), is(MAPPER.createArrayNode()));

        handler.handle("UpdateSecret", MAPPER.createObjectNode().put("SecretId", "bare").put("Description", "set"),
                REGION);
        assertThat(describe("bare").get("Description").asString(), is("set"));
        handler.handle("UpdateSecret", MAPPER.createObjectNode().put("SecretId", "bare").put("Description", ""),
                REGION);
        assertThat(describe("bare").has("Description"), is(false));
    }

    /** AWS answers DefaultEncryptionKey for its managed key; another is the one the version is encrypted with. */
    @Test
    void listSecretVersionIdsNamesTheKeysOfEachVersion() {
        createSecret("on-default");
        assertThat(versionKeys("on-default"), is(MAPPER.createArrayNode().add("DefaultEncryptionKey")));

        handler.handle("CreateSecret", MAPPER.createObjectNode().put("Name", "on-own").put("SecretString", "v")
                .put("KmsKeyId", "my-kms-key"), REGION);
        assertThat(versionKeys("on-own"), is(MAPPER.createArrayNode().add("my-kms-key")));
        // Re-encrypted with a new key, a version can be read with either.
        handler.handle("UpdateSecret", MAPPER.createObjectNode().put("SecretId", "on-own").put("KmsKeyId", "next-key"),
                REGION);
        assertThat(versionKeys("on-own"), is(MAPPER.createArrayNode().add("next-key").add("my-kms-key")));
    }

    private JsonNode versionKeys(String secretName) {
        ObjectNode request = MAPPER.createObjectNode().put("SecretId", secretName);
        return ((ObjectNode) handler.handle("ListSecretVersionIds", request, REGION).getEntity()).get("Versions")
                .get(0).get("KmsKeyIds");
    }

    /** Beside a schedule expression the days between two of its rotations are answered, one at the least. */
    @Test
    void aScheduleExpressionIsAnsweredWithTheDaysBetweenItsRotations() {
        for (Map.Entry<String, Integer> days : Map.of("rate(10 days)", 10, "rate(4 hours)", 1,
                "cron(0 18 * * ? *)", 1, "cron(0 8 ? * MON *)", 7).entrySet()) {
            String name = "scheduled-" + UUID.randomUUID();
            createSecret(name);
            ObjectNode rotate = MAPPER.createObjectNode().put("SecretId", name).put("RotationLambdaARN", LAMBDA_ARN);
            rotate.putObject("RotationRules").put("ScheduleExpression", days.getKey());
            assertThat(handler.handle("RotateSecret", rotate, REGION).getStatus(), is(200));
            assertThat(describe(name).get("RotationRules"), is(MAPPER.createObjectNode()
                    .put("AutomaticallyAfterDays", days.getValue()).put("ScheduleExpression", days.getKey())));
        }
    }

    @Test
    void cancellingARotationThatWasNeverOnReportsItOff() {
        createSecret("never-on");
        assertThat(describe("never-on").has("RotationEnabled"), is(false));
        handler.handle("CancelRotateSecret", MAPPER.createObjectNode().put("SecretId", "never-on"), REGION);
        assertThat(describe("never-on").get("RotationEnabled").asBoolean(), is(false));
        assertThat(describe("never-on").has("RotationRules"), is(false));
    }

    @Test
    void replicateSecretToRegionsRequiresAtLeastOneRegion() {
        createSecret("wire-multi");
        ObjectNode req = MAPPER.createObjectNode();
        req.put("SecretId", "wire-multi");
        assertRefused("ValidationException", "ReplicateSecretToRegions", req);
    }

    // ─── Required parameters that were silently no-ops ─────────────────────────

    @Test
    void tagResourceRequiresTags() {
        createSecret("tagless");
        ObjectNode req = MAPPER.createObjectNode();
        req.put("SecretId", "tagless");
        assertRefused("ValidationException", "TagResource", req);
        req.putArray("Tags");
        Response response = handler.handle("TagResource", req, REGION);
        assertThat(response.getStatus(), is(400));
        assertThat(((AwsErrorResponse) response.getEntity()).type(), is("InvalidParameterException"));
    }

    @Test
    void untagResourceRequiresTagKeys() {
        createSecret("keyless");
        ObjectNode req = MAPPER.createObjectNode();
        req.put("SecretId", "keyless");
        assertRefused("ValidationException", "UntagResource", req);
    }

    // ─── BlockPublicPolicy ─────────────────────────────────────────────────────

    private Response putResourcePolicy(String secretName, String policy, Boolean blockPublic) {
        ObjectNode req = MAPPER.createObjectNode();
        req.put("SecretId", secretName);
        req.put("ResourcePolicy", policy);
        if (blockPublic != null) {
            req.put("BlockPublicPolicy", blockPublic);
        }
        return handler.handle("PutResourcePolicy", req, REGION);
    }

    @Test
    void putResourcePolicyBlocksAWildcardPrincipalWhenBlockPublicPolicyIsSet() {
        createSecret("blocked-policy");
        assertPublicPolicyRefused("blocked-policy", RESOURCE_POLICY);
    }

    @Test
    void putResourcePolicyBlocksAWildcardPrincipalWrittenAsAList() {
        // The principal may be written as a list of principals, and a wildcard among them
        // is everyone.
        createSecret("blocked-list-policy");
        assertPublicPolicyRefused("blocked-list-policy", LIST_RESOURCE_POLICY);
    }

    private void assertPublicPolicyRefused(String secretName, String policy) {
        assertRefusal("PublicPolicyException", PUBLIC_ACCESS, "PutResourcePolicy", MAPPER.createObjectNode()
                .put("SecretId", secretName).put("ResourcePolicy", policy).put("BlockPublicPolicy", true));
    }

    /**
     * BlockPublicPolicy is read as IAM reads {@code secretsmanager:BlockPublicPolicy}: {@code "TRUE"} is true, and a
     * number, which IAM gives no key, is refused before the policy is looked at.
     */
    @Test
    void putResourcePolicyReadsBlockPublicPolicyAsIamReadsIt() {
        createSecret("blocked-string-policy");
        ObjectNode req = MAPPER.createObjectNode();
        req.put("SecretId", "blocked-string-policy");
        req.put("ResourcePolicy", RESOURCE_POLICY);
        req.put("BlockPublicPolicy", "TRUE");
        assertRefusal("PublicPolicyException", PUBLIC_ACCESS, "PutResourcePolicy", req);

        req.put("BlockPublicPolicy", 1);
        AwsException refused = assertThrows(AwsException.class,
                () -> handler.handle("PutResourcePolicy", req, REGION));
        assertThat(refused.getErrorCode(), is("SerializationException"));
        assertThat(refused.getMessage(), is("NUMBER_VALUE can not be converted to a Boolean"));
    }

    @Test
    void putResourcePolicyAllowsAWildcardPrincipalByDefault() {
        // AWS: "By default, public policies aren't blocked."
        createSecret("open-policy");
        assertThat(putResourcePolicy("open-policy", RESOURCE_POLICY, null).getStatus(), is(200));
        assertThat(putResourcePolicy("open-policy", RESOURCE_POLICY, false).getStatus(), is(200));
    }

    @Test
    void putResourcePolicyAcceptsAScopedPolicyWithBlockPublicPolicySet() {
        createSecret("scoped-policy");
        assertThat(putResourcePolicy("scoped-policy", SCOPED_RESOURCE_POLICY, true).getStatus(), is(200));
    }

    @Test
    void putResourcePolicyRejectsAPolicyLongerThan20480Characters() {
        createSecret("huge-policy");
        String huge = "{\"Version\":\"2012-10-17\",\"Statement\":[],\"Pad\":\"" + "a".repeat(20480) + "\"}";
        assertRefused("ValidationException", "PutResourcePolicy", MAPPER.createObjectNode()
                .put("SecretId", "huge-policy").put("ResourcePolicy", huge));
    }

    // ─── Empty VersionStages is omitted, not sent as [] ────────────────────────

    @Test
    void getSecretValueOmitsVersionStagesForADeprecatedVersion() {
        // AWS models VersionStages with "Array Members: Minimum number of 1 item", so an empty
        // array is not a shape it ever emits - the field is simply absent.
        createSecret("deprecated-read");
        String token = "a1b2c3d4-e5f6-7890-abcd-ef1234567890";
        service.putSecretValue("deprecated-read", "pending", null, token, REGION,
                List.of("AWSPENDING"));
        service.updateSecretVersionStage("deprecated-read", null, token, "AWSPENDING", REGION);

        ObjectNode req = MAPPER.createObjectNode();
        req.put("SecretId", "deprecated-read");
        req.put("VersionId", token);
        ObjectNode body = (ObjectNode) handler.handle("GetSecretValue", req, REGION).getEntity();

        assertThat(body.get("SecretString").asString(), is("pending"));
        assertThat(body.has("VersionStages"), is(false));
    }

    @Test
    void getSecretValueStillReportsStagesForACurrentVersion() {
        createSecret("current-read");
        ObjectNode req = MAPPER.createObjectNode();
        req.put("SecretId", "current-read");
        ObjectNode body = (ObjectNode) handler.handle("GetSecretValue", req, REGION).getEntity();

        assertThat(body.get("VersionStages").get(0).asString(), is("AWSCURRENT"));
    }

    // ─── GetRandomPassword input caps ──────────────────────────────────────────

    @Test
    void getRandomPasswordRejectsExcludeCharactersLongerThan4096() {
        ObjectNode req = MAPPER.createObjectNode();
        req.put("ExcludeCharacters", "a".repeat(4097));
        assertRefused("ValidationException", "GetRandomPassword", req);
    }

    // ─── BatchGetSecretValue caps ──────────────────────────────────────────────

    @Test
    void batchGetSecretValueRejectsMoreThanTwentySecretIds() {
        // AWS caps SecretIdList at 20. Returning 25 results here would let code pass against
        // floci and then fail against AWS, which is the one outcome an emulator must avoid.
        ObjectNode req = MAPPER.createObjectNode();
        ArrayNode ids = req.putArray("SecretIdList");
        for (int i = 0; i < 21; i++) {
            ids.add("secret-" + i);
        }
        assertBatchRefused("The secret ID list has too many IDs. You can include up to 20 secret IDs.", req);
    }

    @Test
    void batchGetSecretValueAcceptsExactlyTwentySecretIds() {
        ObjectNode req = MAPPER.createObjectNode();
        ArrayNode ids = req.putArray("SecretIdList");
        for (int i = 0; i < 20; i++) {
            ids.add("secret-" + i);
        }
        assertThat(handler.handle("BatchGetSecretValue", req, REGION).getStatus(), is(200));
    }

    @Test
    void batchGetSecretValueRejectsMoreThanTenFilters() {
        ObjectNode req = MAPPER.createObjectNode();
        ArrayNodeBuilder filters = new ArrayNodeBuilder(req.putArray("Filters"));
        for (int i = 0; i < 11; i++) {
            filters.addNameFilter("secret-" + i);
        }
        assertRefusal("ValidationException", "1 validation error detected: Value '[Filter(key=name, values=[secret-0]), "
                + "Filter(key=name, values=[s ...' at 'filters' failed to satisfy constraint: Member must have "
                + "length less than or equal to 10", "BatchGetSecretValue", req);
    }

    // ─── PutSecretValue / UpdateSecret value rules ─────────────────────────────

    @Test
    void putSecretValueRequiresOneOfSecretStringOrSecretBinary() {
        // AWS: "You must include SecretBinary or SecretString, but not both." Neither is as
        // invalid as both - it would otherwise store a valueless version.
        createSecret("needs-a-value");
        ObjectNode req = MAPPER.createObjectNode();
        req.put("SecretId", "needs-a-value");
        assertRefusal("InvalidRequestException", "You must provide either SecretString or SecretBinary.",
                "PutSecretValue", req);
    }

    @Test
    void putSecretValueRejectsBothValueForms() {
        createSecret("not-both");
        ObjectNode req = MAPPER.createObjectNode();
        req.put("SecretId", "not-both");
        req.put("SecretString", "text");
        req.put("SecretBinary", "YmluYXJ5");
        assertRefusal("InvalidParameterException", BOTH_VALUES, "PutSecretValue", req);
    }

    /**
     * An UpdateSecret sent again with its token and value is answered as the first one was, as Secrets Manager was
     * recorded to; with another value "the operation results in an error", as the API reference says of any.
     */
    @Test
    void updateSecretTakesTheTokenOfAVersionWithItsValueAlone() {
        String token = "a1b2c3d4-e5f6-7890-abcd-ef1234567890";
        ObjectNode create = MAPPER.createObjectNode();
        create.put("Name", "update-token");
        create.put("SecretString", "v1");
        create.put("ClientRequestToken", token);
        handler.handle("CreateSecret", create, REGION);

        ObjectNode update = MAPPER.createObjectNode();
        update.put("SecretId", "update-token");
        update.put("SecretString", "v1");
        update.put("ClientRequestToken", token);
        update.put("Description", "sent again");
        assertThat(answer("UpdateSecret", update).get("VersionId").asString(), is(token));
        assertThat(describe("update-token").get("Description").asString(), is("sent again"));
        assertThat(describe("update-token").get("VersionIdsToStages").size(), is(1));

        String inUse = "You can't use ClientRequestToken " + token + " because that value is already in use for a "
                + "version of secret " + describe("update-token").get("ARN").asString() + ".";
        update.put("Description", "refused");
        for (String action : List.of("UpdateSecret", "PutSecretValue")) {
            ObjectNode other = update.deepCopy().put("SecretString", "v2");
            if ("PutSecretValue".equals(action)) {
                other.remove("Description");
            }
            assertRefusal("ResourceExistsException", inUse, action, other);
        }
        assertThat(service.getSecretValue("update-token", null, null, REGION).getSecretString(), is("v1"));
        assertThat(describe("update-token").get("Description").asString(), is("sent again"));
    }

    @Test
    void updateSecretWithAFreshClientRequestTokenCreatesThatVersion() {
        String token = "b1b2c3d4-e5f6-7890-abcd-ef1234567890";
        createSecret("update-fresh");

        ObjectNode update = MAPPER.createObjectNode();
        update.put("SecretId", "update-fresh");
        update.put("SecretString", "v2");
        update.put("ClientRequestToken", token);
        ObjectNode body = (ObjectNode) handler.handle("UpdateSecret", update, REGION).getEntity();

        assertThat(body.get("VersionId").asString(), is(token));
    }

    @Test
    void updateSecretWithAnEmptyKmsKeyIdFallsBackToTheAwsManagedKey() {
        // AWS: "If you set this to an empty string, Secrets Manager uses the AWS managed key
        // aws/secretsmanager" - and DescribeSecret omits KmsKeyId for the managed key.
        ObjectNode create = MAPPER.createObjectNode();
        create.put("Name", "kms-cleared");
        create.put("SecretString", "v1");
        create.put("KmsKeyId", "some-key");
        handler.handle("CreateSecret", create, REGION);

        ObjectNode update = MAPPER.createObjectNode();
        update.put("SecretId", "kms-cleared");
        update.put("KmsKeyId", "");
        handler.handle("UpdateSecret", update, REGION);

        assertThat(describe("kms-cleared").has("KmsKeyId"), is(false));
    }

    // ─── PrimaryRegion is a multi-region-only field ────────────────────────────

    @Test
    void describeSecretOmitsPrimaryRegionForASecretThatIsNotReplicated() {
        // AWS "only returns fields that have a value", and its DescribeSecret example - a plain
        // secret with rotation configured - carries no PrimaryRegion. The field shows up only
        // once a secret is part of a multi-region set.
        createSecret("standalone");
        assertThat(describe("standalone").has("PrimaryRegion"), is(false));
    }

    @Test
    void listSecretsOmitsPrimaryRegionForASecretThatIsNotReplicated() {
        createSecret("standalone");
        ObjectNode entry = (ObjectNode) listSecrets(MAPPER.createObjectNode()).get("SecretList").get(0);
        assertThat(entry.has("PrimaryRegion"), is(false));
    }

    // ─── RotationRules validation ──────────────────────────────────────────────

    private ObjectNode rotateRequest(String secretId, Consumer<ObjectNode> rules) {
        ObjectNode req = MAPPER.createObjectNode();
        req.put("SecretId", secretId);
        req.put("RotationLambdaARN", LAMBDA_ARN);
        req.put("RotateImmediately", false);
        rules.accept(req.putObject("RotationRules"));
        return req;
    }

    @Test
    void rotateSecretRejectsAutomaticallyAfterDaysOutsideOneToAThousand() {
        createSecret("rot-days");
        for (int days : new int[] { 0, -1, 1001 }) {
            ObjectNode req = rotateRequest("rot-days", r -> r.put("AutomaticallyAfterDays", days));
            assertThat("days " + days, expectAwsException("RotateSecret", req).getErrorCode(),
                    is("ValidationException"));
        }
    }

    @Test
    void rotateSecretAcceptsTheAutomaticallyAfterDaysBoundaries() {
        for (int days : new int[] { 1, 1000 }) {
            String name = "rot-bound-" + days;
            createSecret(name);
            ObjectNode req = rotateRequest(name, r -> r.put("AutomaticallyAfterDays", days));
            assertThat(handler.handle("RotateSecret", req, REGION).getStatus(), is(200));
        }
    }

    @Test
    void rotateSecretRejectsADurationThatIsNotHours() {
        createSecret("rot-duration");
        for (String duration : new String[] { "3", "3d", "300h", "h" }) {
            ObjectNode req = rotateRequest("rot-duration", r -> {
                r.put("AutomaticallyAfterDays", 7);
                r.put("Duration", duration);
            });
            assertThat("duration " + duration,
                    expectAwsException("RotateSecret", req).getErrorCode(), is("ValidationException"));
        }
    }

    @Test
    void rotateSecretAcceptsAnHoursDuration() {
        createSecret("rot-duration-ok");
        ObjectNode req = rotateRequest("rot-duration-ok", r -> {
            r.put("AutomaticallyAfterDays", 7);
            r.put("Duration", "3h");
        });
        assertThat(handler.handle("RotateSecret", req, REGION).getStatus(), is(200));
    }

    @Test
    void rotateSecretRejectsARateFasterThanFourHours() {
        // AWS: "You can rotate a secret as often as every four hours."
        createSecret("rot-fast");
        ObjectNode req = rotateRequest("rot-fast", r -> r.put("ScheduleExpression", "rate(1 hours)"));
        assertThat(expectAwsException("RotateSecret", req).getErrorCode(), is("InvalidParameterException"));
    }

    @Test
    void rotateSecretRejectsRateUnitsSecretsManagerDoesNotSupport() {
        // Secrets Manager rate() is hours or days only, unlike EventBridge Scheduler.
        createSecret("rot-units");
        for (String expression : new String[] { "rate(30 minutes)", "rate(2 weeks)" }) {
            ObjectNode req = rotateRequest("rot-units", r -> r.put("ScheduleExpression", expression));
            assertThat("expression " + expression,
                    expectAwsException("RotateSecret", req).getErrorCode(), is("InvalidParameterException"));
        }
    }

    @Test
    void rotateSecretAcceptsAFourHourRate() {
        createSecret("rot-four");
        ObjectNode req = rotateRequest("rot-four", r -> r.put("ScheduleExpression", "rate(4 hours)"));
        assertThat(handler.handle("RotateSecret", req, REGION).getStatus(), is(200));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "rate(3 hours) | | Rate in hour should be least 4 and less than 24.",
            "rate(24 hours) | | Rate in hour should be least 4 and less than 24.",
            "rate(4 hours) | 5h | Duration cannot be greater than Rate in hour.",
            "rate(10 hours) | 11h | Duration cannot be greater than Rate in hour.",
            "rate(4 hours) | 0h | Duration must be at least 1 hour, at most 24 hour.",
            "rate(10 days) | 25h | Duration must be at least 1 hour, at most 24 hour.",
            "cron(0 22 * * ? *) | 4h | Starting hour and duration must be within a day.",
            "rate(0 days) | | Rate in day should be greater than 0 and less than 1000.",
            "rate(30 minutes) | | Invalid schedule expression.",
            "rate(2 weeks) | | Invalid schedule expression.",
            "at(2030-01-01) | | Invalid schedule expression.",
            "cron(0 16 1,15 * ?) | | Invalid schedule expression.",
            "cron(0 8 1 * * *) | | Invalid schedule expression.",
            "cron(0 * * * ? *) | | Invalid schedule expression.",
            "cron(30 8 * * ? *) | | Invalid schedule expression.",
            "cron(0 8 * * ? 2030) | | Invalid schedule expression.",
            " | 2h | You must provide a schedule expression or rotation frequency when using the duration option."})
    void rotateSecretRefusesRulesSecretsManagerDoesNotTake(String expression, String duration, String message) {
        createSecret("rules");
        AwsException refused = expectAwsException("RotateSecret", rotateRequest("rules", rules -> {
            if (expression != null) {
                rules.put("ScheduleExpression", expression);
            }
            if (duration != null) {
                rules.put("Duration", duration);
            }
        }));
        assertThat(refused.getErrorCode(), is("InvalidParameterException"));
        assertThat(refused.getMessage(), is(message));
        assertThat(describe("rules").has("RotationRules"), is(false));
    }

    /** The bounds AWS takes, and the examples of the User Guide's "Rotation schedules". */
    @ParameterizedTest
    @ValueSource(strings = {"rate(4 hours)", "rate(23 hours)", "rate(1 day)", "rate(999 days)", "rate(1000 days)",
            "cron(0 4 ? * MON *)", "cron(0 /8 * * ? *)", "cron(0 8/8 * * ? *)", "cron(0 2/10 * * ? *)",
            "cron(0 10 * * ? *)", "cron(0 18 ? * SAT *)", "cron(0 8 1 * ? *)", "cron(0 1 ? 1/3 SUN#1 *)",
            "cron(0 17 L * ? *)", "cron(0 8 ? * MON-FRI *)", "cron(0 16 1,15 * ? *)", "cron(0 0 ? * SUN#1 *)",
            "cron(0 0 ? 1/11 2#1 *)"})
    void rotateSecretTakesTheSchedulesOfTheUserGuide(String expression) {
        createSecret("scheduled");
        ObjectNode req = rotateRequest("scheduled", rules -> rules.put("ScheduleExpression", expression)
                .put("Duration", "1h"));
        assertThat(handler.handle("RotateSecret", req, REGION).getStatus(), is(200));
        assertThat(describe("scheduled").has("NextRotationDate"), is(true));
    }

    @Test
    void rotateSecretTakesDaysOrAScheduleExpressionNotBoth() {
        createSecret("both");
        assertRefusal("InvalidParameterException",
                "You cannot specify both rotation frequency and schedule expression together.", "RotateSecret",
                rotateRequest("both", rules -> rules.put("AutomaticallyAfterDays", 30)
                        .put("ScheduleExpression", "rate(10 days)")));
    }

    @Test
    void aWindowEndsWithItsDayAndIsReportedAsTheNextRotationDate() {
        createSecret("window");
        ObjectNode req = rotateRequest("window", rules -> rules.put("ScheduleExpression", "cron(0 20 * * ? *)")
                .put("Duration", "4h"));
        assertThat(handler.handle("RotateSecret", req, REGION).getStatus(), is(200));

        Instant closes = Instant.ofEpochSecond(describe("window").get("NextRotationDate").asLong());
        assertThat(closes.atOffset(ZoneOffset.UTC).toLocalTime(), is(LocalTime.of(23, 59, 59)));
    }

    /** The first recorded by AWS, whose others are only known to lie within the window. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "cron(0 17 L * ? *) | | | 2026-12-31T23:59:59Z",
            "cron(0 16 ? * SAT *) | | 3h | 2027-01-02T18:59:59Z",
            "cron(0 /8 ? * SAT *) | | | 2027-01-02T00:59:59Z",
            "cron(0 0 ? * SUN#1 *) | | | 2027-01-03T23:59:59Z",
            "rate(4 hours) | | | 2026-12-29T17:59:59Z",
            "rate(10 days) | | | 2027-01-08T23:59:59Z",
            " | 30 | | 2027-01-28T23:59:59Z",
            " | 30 | 12h | 2027-01-28T23:59:59Z"})
    void aRotationIsDueBeforeTheEndOfItsWindow(String expression, Integer days, String duration, Instant closes) {
        Secret.RotationRules rules = new Secret.RotationRules(days, duration, expression);
        Instant due = SecretsManagerService.computeNextRotationDate(rules, Instant.parse("2026-12-29T13:00:00Z"));

        assertThat(SecretsManagerService.rotationWindowEnd(rules, due), is(closes));
    }

    // ─── CreateSecret idempotency ──────────────────────────────────────────────

    @Test
    void repeatingCreateSecretWithTheSameTokenAndValueIsIgnored() {
        // AWS: "If a version with this value already exists and the version SecretString and
        // SecretBinary values are the same as those in the request, then the request is ignored."
        String token = "a1b2c3d4-e5f6-7890-abcd-ef1234567890";
        ObjectNode req = MAPPER.createObjectNode();
        req.put("Name", "idempotent");
        req.put("SecretString", "value");
        req.put("ClientRequestToken", token);

        ObjectNode first = (ObjectNode) handler.handle("CreateSecret", req, REGION).getEntity();
        ObjectNode second = (ObjectNode) handler.handle("CreateSecret", req, REGION).getEntity();

        assertThat(second.get("ARN").asString(), is(first.get("ARN").asString()));
        assertThat(second.get("VersionId").asString(), is(token));
    }

    @Test
    void repeatingCreateSecretWithTheSameTokenButADifferentValueFails() {
        String token = "a1b2c3d4-e5f6-7890-abcd-ef1234567890";
        ObjectNode first = MAPPER.createObjectNode();
        first.put("Name", "idempotent-conflict");
        first.put("SecretString", "value");
        first.put("ClientRequestToken", token);
        handler.handle("CreateSecret", first, REGION);

        ObjectNode second = first.deepCopy();
        second.put("SecretString", "different");
        assertThat(expectAwsException("CreateSecret", second).getErrorCode(), is("ResourceExistsException"));
    }

    @Test
    void recreatingAnExistingNameWithoutATokenStillFails() {
        createSecret("taken");
        ObjectNode req = MAPPER.createObjectNode();
        req.put("Name", "taken");
        req.put("SecretString", "value");
        assertThat(expectAwsException("CreateSecret", req).getErrorCode(), is("ResourceExistsException"));
    }

    // ─── ListSecretVersionIds ──────────────────────────────────────────────────

    /** Leaves {@code deprecated} staged nowhere, alongside the AWSCURRENT version. */
    private String stageThenDeprecate(String secretName) {
        String token = "a1b2c3d4-e5f6-7890-abcd-ef1234567890";
        service.putSecretValue(secretName, "pending", null, token, REGION,
                List.of("AWSPENDING"));
        service.updateSecretVersionStage(secretName, null, token, "AWSPENDING", REGION);
        return token;
    }

    @Test
    void listSecretVersionIdsExcludesDeprecatedVersionsByDefault() {
        // AWS: "By default, versions without staging labels aren't included."
        createSecret("versioned");
        String deprecated = stageThenDeprecate("versioned");

        ObjectNode req = MAPPER.createObjectNode();
        req.put("SecretId", "versioned");
        ObjectNode body = (ObjectNode) handler.handle("ListSecretVersionIds", req, REGION).getEntity();

        assertThat(body.get("Versions").size(), is(1));
        assertThat(body.get("Versions").get(0).get("VersionId").asString(), is(not(deprecated)));
    }

    @Test
    void listSecretVersionIdsIncludesDeprecatedVersionsWhenAsked() {
        createSecret("versioned");
        String deprecated = stageThenDeprecate("versioned");

        ObjectNode req = MAPPER.createObjectNode();
        req.put("SecretId", "versioned");
        req.put("IncludeDeprecated", true);
        ObjectNode body = (ObjectNode) handler.handle("ListSecretVersionIds", req, REGION).getEntity();

        assertThat(body.get("Versions").size(), is(2));
        ObjectNode deprecatedEntry = null;
        for (JsonNode node : body.get("Versions")) {
            if (deprecated.equals(node.get("VersionId").asString())) {
                deprecatedEntry = (ObjectNode) node;
            }
        }
        assertThat(deprecatedEntry, is(notNullValue()));
        // AWS's example omits VersionStages entirely for a version that has none.
        assertThat(deprecatedEntry.has("VersionStages"), is(false));
    }

    @Test
    void listSecretVersionIdsOmitsValuelessPendingVersionButDescribeSecretKeepsIt() {
        // AWS: "ListSecretVersionIds only returns versions that contain a secret value."
        createSecret("rotating");
        String pendingToken = "a1b2c3d4-e5f6-7890-abcd-ef1234567890";
        service.putSecretValue("rotating", null, null, pendingToken, REGION, List.of("AWSPENDING"));

        ObjectNode req = MAPPER.createObjectNode();
        req.put("SecretId", "rotating");
        req.put("IncludeDeprecated", true);
        ObjectNode body = (ObjectNode) handler.handle("ListSecretVersionIds", req, REGION).getEntity();

        assertThat(body.get("Versions").size(), is(1));
        assertThat(body.get("Versions").get(0).get("VersionId").asString(), is(not(pendingToken)));
        assertThat(describe("rotating").get("VersionIdsToStages").has(pendingToken), is(true));
    }

    /** The value a rotation function puts under its token has none to be compared with, so none is decrypted. */
    @Test
    void onlyAVersionHoldingAValueIsReadAsItsTokenIsRepeated() {
        createSecret("rotating");
        String pendingToken = "a1b2c3d4-e5f6-7890-abcd-ef1234567890";
        service.putSecretValue("rotating", null, null, pendingToken, REGION, List.of("AWSPENDING"));
        SecretKeyAccess refusing = mock(SecretKeyAccess.class);
        doThrow(new AwsException("AccessDeniedException", "kms:Decrypt", 400)).when(refusing).decrypt(any());
        when(keys.requestAccess(any(), eq("PutSecretValue"))).thenReturn(refusing);
        ObjectNode put = MAPPER.createObjectNode();
        put.put("SecretId", "rotating");
        put.put("SecretString", "rotated");
        put.put("ClientRequestToken", pendingToken);

        assertThat(handler.handle("PutSecretValue", put, REGION).getStatus(), is(200));
        assertThat(expectAwsException("PutSecretValue", put).getErrorCode(), is("AccessDeniedException"));
    }

    @Test
    void listSecretVersionIdsPaginates() {
        createSecret("versioned");
        for (int i = 1; i <= 3; i++) {
            service.putSecretValue("versioned", "v" + i, null, null, REGION,
                    List.of("stage-" + i));
        }

        ObjectNode req = MAPPER.createObjectNode();
        req.put("SecretId", "versioned");
        req.put("MaxResults", 2);
        ObjectNode page1 = (ObjectNode) handler.handle("ListSecretVersionIds", req, REGION).getEntity();
        assertThat(page1.get("Versions").size(), is(2));
        assertThat(page1.has("NextToken"), is(true));

        ObjectNode next = MAPPER.createObjectNode();
        next.put("SecretId", "versioned");
        next.put("MaxResults", 2);
        next.put("NextToken", page1.get("NextToken").asString());
        ObjectNode page2 = (ObjectNode) handler.handle("ListSecretVersionIds", next, REGION).getEntity();
        assertThat(page2.get("Versions").size(), is(2));
        assertThat(page2.has("NextToken"), is(false));
    }

    @Test
    void listSecretVersionIdsRejectsMaxResultsOutOfRange() {
        createSecret("versioned");
        ObjectNode req = MAPPER.createObjectNode();
        req.put("SecretId", "versioned");
        assertMaxResultsRefused("ListSecretVersionIds", req, 100);
    }

    // ─── ValidateResourcePolicy ────────────────────────────────────────────────

    /** Named principal, unlike {@code RESOURCE_POLICY}, which deliberately uses a wildcard. */
    private static final String SCOPED_RESOURCE_POLICY = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",\
            "Principal":{"AWS":"arn:aws:iam::123456789012:root"},\
            "Action":"secretsmanager:GetSecretValue","Resource":"*"}]}""";
    private static final String SCOPED_RESOURCE_POLICY_RETURNED = """
            {
              "Version" : "2012-10-17",
              "Statement" : [ {
                "Effect" : "Allow",
                "Principal" : {
                  "AWS" : "arn:aws:iam::123456789012:root"
                },
                "Action" : "secretsmanager:GetSecretValue",
                "Resource" : "*"
              } ]
            }""";
    private static final String PUBLIC_ACCESS =
            "You can not attach a resource policy that grants Public access to your secret.";

    @Test
    void validateResourcePolicyPassesAScopedPolicy() {
        createSecret("policy-target");
        ObjectNode req = MAPPER.createObjectNode();
        req.put("SecretId", "policy-target");
        req.put("ResourcePolicy", SCOPED_RESOURCE_POLICY);

        Response response = handler.handle("ValidateResourcePolicy", req, REGION);
        assertThat(response.getStatus(), is(200));
        ObjectNode body = (ObjectNode) response.getEntity();
        assertThat(body.get("PolicyValidationPassed").asBoolean(), is(true));
        assertThat(body.get("ValidationErrors").size(), is(0));
    }

    @Test
    void validateResourcePolicyFailsAWildcardPrincipal() {
        ObjectNode req = MAPPER.createObjectNode();
        req.put("ResourcePolicy", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",\
                "Principal":"*","Action":"secretsmanager:GetSecretValue","Resource":"*"}]}""");

        ObjectNode body = (ObjectNode) handler.handle("ValidateResourcePolicy", req, REGION).getEntity();
        assertThat(body.get("PolicyValidationPassed").asBoolean(), is(false));
        assertThat(body.get("ValidationErrors").size(), is(1));
        assertThat(body.get("ValidationErrors").get(0).get("CheckName").asString(), is("BlockPublicPolicyCheck"));
        assertThat(body.get("ValidationErrors").get(0).get("ErrorMessage").asString(), is(PUBLIC_ACCESS));
    }

    @Test
    void validateResourcePolicyFindsAStatementWithoutAnAction() {
        ObjectNode body = answer("ValidateResourcePolicy", MAPPER.createObjectNode().put("ResourcePolicy",
                SCOPED_RESOURCE_POLICY.replace("\"Action\":\"secretsmanager:GetSecretValue\",", "")));
        assertThat(body.get("PolicyValidationPassed").asBoolean(), is(false));
        assertThat(body.get("ValidationErrors").toString(),
                is("[{\"CheckName\":\"MalformedCheck\",\"ErrorMessage\":\"Missing required field Action\"}]"));
    }

    @Test
    void validateResourcePolicyFailsAWildcardAwsPrincipal() {
        ObjectNode req = MAPPER.createObjectNode();
        req.put("ResourcePolicy", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",\
                "Principal":{"AWS":"*"},"Action":"secretsmanager:GetSecretValue","Resource":"*"}]}""");

        ObjectNode body = (ObjectNode) handler.handle("ValidateResourcePolicy", req, REGION).getEntity();
        assertThat(body.get("PolicyValidationPassed").asBoolean(), is(false));
    }

    @Test
    void validateResourcePolicyRequiresAPolicy() {
        assertRefused("ValidationException", "ValidateResourcePolicy", MAPPER.createObjectNode());
    }

    /** AWS was recorded passing a policy for a secret that does not exist, and for one pending deletion. */
    @Test
    void validateResourcePolicyReadsThePolicyAlone() {
        createSecret("deleted-secret");
        answer("DeleteSecret", MAPPER.createObjectNode().put("SecretId", "deleted-secret"));
        for (String secretId : List.of("nope", "deleted-secret")) {
            ObjectNode request = MAPPER.createObjectNode().put("SecretId", secretId)
                    .put("ResourcePolicy", SCOPED_RESOURCE_POLICY);
            assertThat(answer("ValidateResourcePolicy", request).get("PolicyValidationPassed").asBoolean(), is(true));
        }
    }

    @Test
    void createSecretRejectsAClientRequestTokenOutsideThe32To64Range() {
        ObjectNode req = MAPPER.createObjectNode();
        req.put("Name", "bad-token");
        req.put("SecretString", "value");
        req.put("ClientRequestToken", "too-short");

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("CreateSecret", req, REGION));
        assertThat(ex.getErrorCode(), is("ValidationException"));
    }

    @Test
    void listSecretsAllFilterSplitsValueIntoWords() {
        ObjectNode createReq = MAPPER.createObjectNode();
        createReq.put("Name", "database");
        createReq.put("Description", "production credentials");
        handler.handle("CreateSecret", createReq, REGION);
        ObjectNode otherReq = MAPPER.createObjectNode();
        otherReq.put("Name", "unrelated");
        handler.handle("CreateSecret", otherReq, REGION);

        ObjectNode listReq = MAPPER.createObjectNode();
        listReq.putArray("Filters").addObject().put("Key", "all").putArray("Values").add("database production");
        ObjectNode listed = (ObjectNode) handler.handle("ListSecrets", listReq, REGION).getEntity();

        assertThat(listed.get("SecretList").size(), is(1));
        assertThat(listed.get("SecretList").get(0).get("Name").asString(), is("database"));
    }

    @Test
    void describeSecretReportsWhenTheSecretWasLastRead() {
        ObjectNode createReq = MAPPER.createObjectNode();
        createReq.put("Name", "read-secret");
        createReq.put("SecretString", "value");
        handler.handle("CreateSecret", createReq, REGION);
        ObjectNode secretId = MAPPER.createObjectNode();
        secretId.put("SecretId", "read-secret");
        handler.handle("GetSecretValue", secretId, REGION);

        ObjectNode body = (ObjectNode) handler.handle("DescribeSecret", secretId, REGION).getEntity();

        assertThat(body.has("LastAccessedDate"), is(true));
    }
}
