package io.floci.aws.services.lambda;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.LambdaException;
import software.amazon.awssdk.services.lambda.model.ResourceNotFoundException;
import software.amazon.awssdk.services.lambda.model.Runtime;
import software.amazon.awssdk.services.lambda.model.UpdateFunctionCodeResponse;
import software.amazon.awssdk.services.s3.model.BucketVersioningStatus;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.List;

import static io.floci.aws.testing.UniqueNames.Hex8.suffix;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A caller who may create or update functions but not read an S3 object cannot have Lambda take it as their code,
 * whichever policy keeps the object from it, nor learn from a dry run that it could. No page of the Lambda guide names
 * the principal the read needs, so a function is held to what it says of a layer version, which {@link
 * LambdaLayerS3ReadIamIntegrationTest} tests case by case.
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class LambdaFunctionS3ReadIamIntegrationTest extends LambdaS3ReadIamTestSupport {

    private static final byte[] INLINE = LambdaCodeFixtures.nodeJsZip("exports.handler = async () => 'inline';");
    private static final byte[] NEWER = LambdaCodeFixtures.nodeJsZip("exports.handler = async () => 'newer';");

    @Test
    void aCallerThatMayNotReadTheObjectCreatesNoFunctionFromIt() {
        String bucket = bucketWithPackage(ACCOUNT);

        assertCreateRefused(user(policy(ALLOW_PUBLISH)), bucket, null, "s3:GetObject on resource");
        assertCreateRefused(session(policy(ALLOW_PUBLISH, ALLOW_READ), policy(ALLOW_PUBLISH)), bucket, null,
                "s3:GetObject on resource");

        assertCreated(user(policy(ALLOW_PUBLISH, ALLOW_READ)), bucket, null, PACKAGE);
        assertCreated(AwsBasicCredentials.create(ACCOUNT, "test"), bucket, null, PACKAGE);

        bucketPolicy(ACCOUNT, bucket, statement("Deny", "\"*\"", "s3:GetObject", object(bucket)));
        assertCreateRefused(user(policy(ALLOW_PUBLISH, ALLOW_READ)), bucket, null, "s3:GetObject on resource");
    }

    @Test
    void anUpdateAndItsDryRunNeedTheObjectToo() {
        String bucket = bucketWithPackage(ACCOUNT);
        String function = inlineFunction(ACCOUNT);

        assertUpdateRefused(user(policy(ALLOW_PUBLISH)), ACCOUNT, function, bucket, "s3:GetObject on resource");
        assertUpdated(user(policy(ALLOW_PUBLISH, ALLOW_READ)), function, bucket);
    }

    @Test
    void theVersionARequestNamesIsReadAndNeedsBothActions() {
        String bucket = bucketWithPackage(ACCOUNT);
        String version = versionBeforeNewer(bucket);
        AwsCredentials reader = user(policy(ALLOW_PUBLISH, ALLOW_READ));

        assertCreateRefused(reader, bucket, version, "s3:GetObjectVersion on resource");
        assertCreated(user(policy(ALLOW_PUBLISH, ALLOW_READ, ALLOW_READ_VERSION)), bucket, version, PACKAGE);
        assertCreated(reader, bucket, null, NEWER);
    }

    @Test
    void anObjectEncryptedWithAKmsKeyNeedsTheKeyToo() {
        String bucket = bucketWithEncryptedPackage();
        String function = inlineFunction(ACCOUNT);
        AwsCredentials reader = user(policy(ALLOW_PUBLISH, ALLOW_READ));

        assertCreateRefused(reader, bucket, null, "kms:Decrypt on resource");
        assertUpdateRefused(reader, ACCOUNT, function, bucket, "kms:Decrypt on resource");
        assertUpdated(user(policy(ALLOW_PUBLISH, ALLOW_READ, ALLOW_KMS)), function, bucket);
    }

    @Test
    void anotherAccountsFunctionTakesOnlyWhatItsCallerMayRead() {
        String function = inlineFunction(OTHER_ACCOUNT);
        try (LambdaClient owner = lambda(AwsBasicCredentials.create(OTHER_ACCOUNT, "test"))) {
            owner.addPermission(r -> r.functionName(function).statementId("deployers")
                    .action("lambda:UpdateFunctionCode").principal(ACCOUNT));
        }
        String ownersBucket = bucketWithPackage(OTHER_ACCOUNT);
        String callersBucket = bucketWithPackage(ACCOUNT);
        AwsCredentials deployer = user(policy(ALLOW_PUBLISH));
        AwsCredentials reader = user(policy(ALLOW_PUBLISH, ALLOW_READ));

        assertUpdateRefused(reader, OTHER_ACCOUNT, function, ownersBucket, OUTSIDE_REFUSAL);
        assertUpdateRefused(deployer, OTHER_ACCOUNT, function, callersBucket, "s3:GetObject on resource");

        bucketPolicy(OTHER_ACCOUNT, ownersBucket, statement("Allow", "{\"AWS\":\"" + ACCOUNT + "\"}", "s3:GetObject",
                object(ownersBucket)));
        assertUpdateRefused(deployer, OTHER_ACCOUNT, function, ownersBucket, OUTSIDE_REFUSAL);
        assertUpdated(reader, function, ownersBucket);
        assertUpdated(reader, function, callersBucket);
    }

    /** The caller has a function with the package, from which the updated one can take it. */
    @Test
    void anotherAccountsFunctionOffersItsOwnerTheZipItsCallerGaveIt() throws Exception {
        String function = inlineFunction(OTHER_ACCOUNT);
        try (LambdaClient owner = lambda(AwsBasicCredentials.create(OTHER_ACCOUNT, "test"))) {
            owner.addPermission(r -> r.functionName(function).statementId("deployers")
                    .action("lambda:UpdateFunctionCode").principal(ACCOUNT));
        }
        String bucket = bucketWithPackage(ACCOUNT);
        AwsCredentials reader = user(policy(ALLOW_PUBLISH, ALLOW_READ));
        assertCreated(reader, bucket, null, PACKAGE);

        assertUpdated(reader, function, bucket);

        assertCode(OTHER_ACCOUNT, function, PACKAGE);
        assertEquals(sha256(PACKAGE), sha256(offeredCode(OTHER_ACCOUNT, function)));
    }

    /** A function deployed from another account's bucket follows its uploads, which S3 reports as the bucket's owner. */
    @Test
    void anUploadToAnotherAccountsBucketGivesTheFunctionsOwnerItsZipToo() throws Exception {
        String bucket = bucketWithPackage(OTHER_ACCOUNT);
        bucketPolicy(OTHER_ACCOUNT, bucket, statement("Allow", "{\"AWS\":\"" + ACCOUNT + "\"}", "s3:GetObject",
                object(bucket)));
        String function = "s3-function-" + suffix();
        try (LambdaClient reader = lambda(user(policy(ALLOW_PUBLISH, ALLOW_READ)))) {
            create(reader, function, bucket, null);
        }

        s3(OTHER_ACCOUNT, s3 -> s3.putObject(r -> r.bucket(bucket).key(KEY), RequestBody.fromBytes(NEWER)));

        assertCode(ACCOUNT, function, NEWER);
        assertEquals(sha256(NEWER), sha256(offeredCode(ACCOUNT, function)));
    }

    /** What GetFunction offers for download. */
    private byte[] offeredCode(String account, String function) throws IOException, InterruptedException {
        String location;
        try (LambdaClient root = lambda(AwsBasicCredentials.create(account, "test"))) {
            location = root.getFunction(r -> r.functionName(function)).code().location();
        }
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpResponse<byte[]> answer = client.send(HttpRequest.newBuilder(URI.create(location)).build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, answer.statusCode(), location);
            return answer.body();
        }
    }

    @Test
    void aStackReadsTheCodeAsTheCallerOfItsOperationOrItsRole() {
        String bucket = bucketWithPackage(ACCOUNT);
        AwsCredentials publisher = user(policy(ALLOW_PUBLISH));
        AwsCredentials reader = user(policy(ALLOW_PUBLISH, ALLOW_READ));

        assertStackRefused(publisher, null, template("s3-stack-" + suffix(), bucket, KEY), "s3:GetObject");
        assertStackRefused(reader, stackRole(policy(ALLOW_PUBLISH)), template("s3-stack-" + suffix(), bucket, KEY),
                "s3:GetObject");
        assertStack(reader, null, template("s3-stack-" + suffix(), bucket, KEY), "CREATE_COMPLETE");
        assertStack(publisher, stackRole(policy(ALLOW_PUBLISH, ALLOW_READ)),
                template("s3-stack-" + suffix(), bucket, KEY), "CREATE_COMPLETE");
    }

    @Test
    void aStackUpdateReadsNewCodeAsItsCallerAndUnchangedCodeNotAtAll() {
        String bucket = bucketWithPackage(ACCOUNT);
        String newKey = "packages/newer.zip";
        s3(ACCOUNT, s3 -> s3.putObject(r -> r.bucket(bucket).key(newKey), RequestBody.fromBytes(NEWER)));
        String function = "s3-stack-" + suffix();
        String template = template(function, bucket, KEY);
        AwsCredentials reader = user(policy(ALLOW_PUBLISH, ALLOW_READ));
        AwsCredentials publisher = user(policy(ALLOW_PUBLISH));
        String stack = assertStack(reader, null, template, "CREATE_COMPLETE");

        updateStack(publisher, stack, template.replace("\"Timeout\": 3", "\"Timeout\": 9"), "UPDATE_COMPLETE");
        assertCode(ACCOUNT, function, PACKAGE);

        String newer = template(function, bucket, newKey);
        updateStack(publisher, stack, newer, "UPDATE_ROLLBACK_COMPLETE");
        assertCode(ACCOUNT, function, PACKAGE);

        updateStack(reader, stack, newer, "UPDATE_COMPLETE");
        assertCode(ACCOUNT, function, NEWER);
    }

    /** Whichever way a SAM template gives the location, it is the function's S3 code. */
    @Test
    void aSamFunctionsCodeUriNeedsWhatItsLocationDoes() {
        String bucket = bucketWithPackage(ACCOUNT);
        String version = versionBeforeNewer(bucket);
        String uri = "s3://" + bucket + "/" + KEY + "?versionId=" + version;
        AwsCredentials publisher = user(policy(ALLOW_PUBLISH));
        AwsCredentials reader = user(policy(ALLOW_PUBLISH, ALLOW_READ));
        AwsCredentials versionReader = user(policy(ALLOW_PUBLISH, ALLOW_READ, ALLOW_READ_VERSION));

        for (String codeUri : List.of("\"" + uri + "\"", "{\"Ref\": \"Package\"}",
                "{\"Bucket\": \"%s\", \"Key\": \"%s\", \"Version\": \"%s\"}".formatted(bucket, KEY, version))) {
            String function = "s3-sam-" + suffix();
            String role = EnforcementFixtures.createLambdaRole(cleanup, endpoint.getPort(), ACCOUNT);
            String template = """
                    {"Transform": "AWS::Serverless-2016-10-31",
                     "Parameters": {"Package": {"Type": "String", "Default": "%s"}},
                     "Resources": {"Function": {"Type": "AWS::Serverless::Function", "Properties": {
                       "FunctionName": "%s", "Runtime": "nodejs22.x", "Handler": "index.handler", "Role": "%s",
                       "CodeUri": %s}}}}
                    """.formatted(uri, function, role, codeUri);

            assertStackRefused(publisher, null, template, "s3:GetObject");
            assertStackRefused(reader, null, template, "s3:GetObjectVersion");
            assertStack(versionReader, null, template, "CREATE_COMPLETE");
            assertCode(ACCOUNT, function, PACKAGE);
        }
    }

    /** Has {@link #NEWER} follow {@link #PACKAGE} in the bucket, and returns the version of the latter. */
    private String versionBeforeNewer(String bucket) {
        return s3(ACCOUNT, s3 -> {
            s3.putBucketVersioning(r -> r.bucket(bucket).versioningConfiguration(
                    v -> v.status(BucketVersioningStatus.ENABLED)));
            String first = s3.putObject(r -> r.bucket(bucket).key(KEY), body()).versionId();
            s3.putObject(r -> r.bucket(bucket).key(KEY), RequestBody.fromBytes(NEWER));
            return first;
        });
    }

    private void updateStack(AwsCredentials caller, String stack, String template, String status) {
        try (CloudFormationClient client = AwsTestClients.create(CloudFormationClient.builder(), caller, REGION,
                endpoint)) {
            client.updateStack(r -> r.stackName(stack).templateBody(template));
            CfnStackWaits.awaitStatus(client, stack, status);
        }
    }

    private void assertCreateRefused(AwsCredentials caller, String bucket, String version, String message) {
        String name = "s3-function-" + suffix();
        try (LambdaClient lambda = lambda(caller)) {
            assertRefused(message, () -> create(lambda, name, bucket, version));
        }
        try (LambdaClient root = lambda(AwsBasicCredentials.create(ACCOUNT, "test"))) {
            assertThrows(ResourceNotFoundException.class, () -> root.getFunction(r -> r.functionName(name)));
        }
    }

    private void assertCreated(AwsCredentials caller, String bucket, String version, byte[] code) {
        String name = "s3-function-" + suffix();
        try (LambdaClient lambda = lambda(caller)) {
            create(lambda, name, bucket, version);
        }
        assertCode(ACCOUNT, name, code);
    }

    private void create(LambdaClient lambda, String name, String bucket, String version) {
        String role = EnforcementFixtures.createLambdaRole(cleanup, endpoint.getPort(), ACCOUNT);
        lambda.createFunction(r -> r.functionName(name).runtime(Runtime.NODEJS22_X).handler("index.handler").role(role)
                .code(code -> code.s3Bucket(bucket).s3Key(KEY).s3ObjectVersion(version)));
        removeLater(ACCOUNT, name);
    }

    /** Neither the update nor its dry run is let through, and the function keeps the code it has. */
    private void assertUpdateRefused(AwsCredentials caller, String account, String function, String bucket,
                                     String message) {
        String before = codeSha256(account, function);
        try (LambdaClient lambda = lambda(caller)) {
            assertRefused(message, () -> update(lambda, function, bucket, true));
            assertRefused(message, () -> update(lambda, function, bucket, false));
        }
        assertEquals(before, codeSha256(account, function));
    }

    private void assertUpdated(AwsCredentials caller, String function, String bucket) {
        try (LambdaClient lambda = lambda(caller)) {
            lambda.updateFunctionCode(r -> r.functionName(function).zipFile(SdkBytes.fromByteArray(INLINE)));
            assertEquals(sha256(INLINE), update(lambda, function, bucket, true).codeSha256());
            assertEquals(sha256(PACKAGE), update(lambda, function, bucket, false).codeSha256());
        }
    }

    private static UpdateFunctionCodeResponse update(LambdaClient lambda, String function, String bucket,
                                                     boolean dryRun) {
        return lambda.updateFunctionCode(r -> r.functionName(function).s3Bucket(bucket).s3Key(KEY).dryRun(dryRun));
    }

    private static void assertRefused(String message, Executable call) {
        LambdaException refused = assertThrows(LambdaException.class, call);
        assertEquals(403, refused.statusCode());
        assertEquals("AccessDeniedException", refused.awsErrorDetails().errorCode());
        assertThat(refused.awsErrorDetails().errorMessage(), containsString(message));
    }

    /** The ARN of a function of {@code account} with the code {@link #INLINE}. */
    private String inlineFunction(String account) {
        String name = "s3-function-" + suffix();
        String role = EnforcementFixtures.createLambdaRole(cleanup, endpoint.getPort(), account);
        try (LambdaClient root = lambda(AwsBasicCredentials.create(account, "test"))) {
            String arn = root.createFunction(r -> r.functionName(name).runtime(Runtime.NODEJS22_X)
                    .handler("index.handler").role(role).code(code -> code.zipFile(SdkBytes.fromByteArray(INLINE))))
                    .functionArn();
            removeLater(account, name);
            return arn;
        }
    }

    private void removeLater(String account, String function) {
        cleanup.register(() -> {
            try (LambdaClient root = lambda(AwsBasicCredentials.create(account, "test"))) {
                root.deleteFunction(r -> r.functionName(function));
            }
        });
    }

    private void assertCode(String account, String function, byte[] code) {
        assertEquals(sha256(code), codeSha256(account, function));
    }

    private String codeSha256(String account, String function) {
        try (LambdaClient root = lambda(AwsBasicCredentials.create(account, "test"))) {
            return root.getFunctionConfiguration(r -> r.functionName(function)).codeSha256();
        }
    }

    private LambdaClient lambda(AwsCredentials caller) {
        return AwsTestClients.create(LambdaClient.builder(), caller, REGION, endpoint);
    }

    private String template(String function, String bucket, String key) {
        String role = EnforcementFixtures.createLambdaRole(cleanup, endpoint.getPort(), ACCOUNT);
        return """
                {"Resources": {"Function": {"Type": "AWS::Lambda::Function", "Properties": {
                  "FunctionName": "%s", "Runtime": "nodejs22.x", "Handler": "index.handler", "Role": "%s",
                  "Timeout": 3, "Code": {"S3Bucket": "%s", "S3Key": "%s"}}}}}
                """.formatted(function, role, bucket, key);
    }

    private static String sha256(byte[] bytes) {
        try {
            return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
