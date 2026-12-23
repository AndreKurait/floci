package com.floci.test;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.CreateFunctionRequest;
import software.amazon.awssdk.services.lambda.model.DeleteFunctionRequest;
import software.amazon.awssdk.services.lambda.model.FunctionCode;
import software.amazon.awssdk.services.lambda.model.InvokeRequest;
import software.amazon.awssdk.services.lambda.model.InvokeResponse;
import software.amazon.awssdk.services.lambda.model.Runtime;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

@DisplayName("Lambda code large enough to be served from a code volume")
class LambdaCodeVolumeTest {

    private static final List<String> FUNCTION_NAMES = List.of(
            TestFixtures.uniqueName("code-volume-fn-a"), TestFixtures.uniqueName("code-volume-fn-b"));

    private static LambdaClient lambda;

    @BeforeAll
    static void setup() {
        assumeTrue(TestFixtures.isLambdaDispatchAvailable(),
                "Skipping code volume test: Docker dispatch not available in this environment");
        lambda = TestFixtures.lambdaClient();
    }

    @AfterAll
    static void cleanup() {
        if (lambda == null) {
            return;
        }
        for (String name : FUNCTION_NAMES) {
            try {
                lambda.deleteFunction(DeleteFunctionRequest.builder().functionName(name).build());
            } catch (Exception ignored) {
                // The function does not exist if the test failed before creating it. Cleanup must not hide the test's own result.
            }
        }
        lambda.close();
    }

    @Test
    @DisplayName("Invoke - two functions with the same 33 MB of unzipped code run from one read-only copy")
    void functionsWithTheSameLargeCodeShareOneReadOnlyCopy() throws IOException {
        SdkBytes code = SdkBytes.fromByteArray(largeCodeZip());
        List<String> results = new ArrayList<>();
        for (String name : FUNCTION_NAMES) {
            lambda.createFunction(CreateFunctionRequest.builder()
                    .functionName(name)
                    .runtime(Runtime.NODEJS20_X)
                    .role("arn:aws:iam::000000000000:role/lambda-role")
                    .handler("index.handler")
                    .timeout(60)
                    .code(FunctionCode.builder().zipFile(code).build())
                    .build());

            InvokeResponse response = lambda.invoke(InvokeRequest.builder().functionName(name).build());

            assertThat(response.functionError()).isNull();
            results.add(response.payload().asUtf8String());
        }

        assertThat(results.get(0)).startsWith("{\"write\":\"EROFS\",\"changed\":");
        // The time a file was last changed is the time it was copied, so a second copy would have another.
        assertThat(results.get(1)).isEqualTo(results.get(0));
    }

    /** Zeros compress to almost nothing, so the zip stays small while the unzipped code passes 32 MB. */
    private static byte[] largeCodeZip() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("index.js"));
            zip.write("""
                    const fs = require('fs');
                    exports.handler = async () => {
                      let write = 'allowed';
                      try {
                        fs.writeFileSync('/var/task/written', '');
                      } catch (error) {
                        write = error.code;
                      }
                      return { write, changed: fs.statSync('/var/task/padding.bin').ctimeMs };
                    };
                    """.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("padding.bin"));
            zip.write(new byte[33 * 1024 * 1024]);
            zip.closeEntry();
        }
        return bytes.toByteArray();
    }
}
