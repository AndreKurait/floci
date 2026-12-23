package io.floci.aws.services.lambda;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.InvalidParameterValueException;
import software.amazon.awssdk.services.lambda.model.Layer;
import software.amazon.awssdk.services.lambda.model.LayerVersionsListItem;
import software.amazon.awssdk.services.lambda.model.PublishLayerVersionResponse;
import software.amazon.awssdk.services.lambda.model.ResourceNotFoundException;
import software.amazon.awssdk.services.lambda.model.Runtime;

import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import java.util.stream.LongStream;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * What the Lambda Developer Guide says under "Deleting a layer version": functions that have the version keep it, no
 * other can get it, and its number is never used again.
 */
@QuarkusTest
class LambdaDeletedLayerVersionIntegrationTest {

    private static final String ACCOUNT = "741681410031";

    @TestHTTPResource("/")
    URI endpoint;

    @Test
    void functionsAndVersionsThatHaveADeletedLayerVersionKeepIt() throws IOException {
        String name = "deleted-layer-" + UUID.randomUUID();
        try (LambdaClient lambda = client()) {
            PublishLayerVersionResponse layer = publish(lambda, name);
            String archive = lambda.getLayerVersion(request -> request.layerName(name).versionNumber(1L)).content()
                    .location();
            createFunction(lambda, name, layer.layerVersionArn());
            lambda.publishVersion(request -> request.functionName(name));

            lambda.deleteLayerVersion(request -> request.layerName(name).versionNumber(1L));

            assertEquals("VALUE = 1", lambda.invoke(request -> request.functionName(name)).payload().asUtf8String()
                    .replace("\"", ""), "a function that starts after the deletion");
            assertEquals(List.of(layer.layerVersionArn()), lambda.getFunctionConfiguration(request -> request
                    .functionName(name)).layers().stream().map(Layer::arn).toList());
            assertThrows(ResourceNotFoundException.class, () -> lambda.getLayerVersion(request -> request
                    .layerName(name).versionNumber(1L)));
            assertEquals(List.of(), lambda.listLayerVersions(request -> request.layerName(name)).layerVersions());
            assertEquals(List.of(), lambda.listLayers().layers().stream()
                    .filter(listed -> listed.layerName().equals(name)).toList());
            assertThrows(InvalidParameterValueException.class, () -> createFunction(lambda, name + "-late",
                    layer.layerVersionArn()));

            lambda.updateFunctionConfiguration(request -> request.functionName(name).layers(List.of()));
            assertEquals(200, given().urlEncodingEnabled(false).get(archive).statusCode(), "version 1 has the layer");
            lambda.deleteFunction(request -> request.functionName(name).qualifier("1"));
            assertEquals(404, given().urlEncodingEnabled(false).get(archive).statusCode(), "nobody has it any more");
            lambda.deleteFunction(request -> request.functionName(name));
        }
    }

    @Test
    void theLastFunctionTakesADeletedLayerVersionWithIt() throws IOException {
        String name = "deleted-layer-" + UUID.randomUUID();
        try (LambdaClient lambda = client()) {
            PublishLayerVersionResponse layer = publish(lambda, name);
            String archive = lambda.getLayerVersion(request -> request.layerName(name).versionNumber(1L)).content()
                    .location();
            createFunction(lambda, name + "-first", layer.layerVersionArn());
            createFunction(lambda, name + "-second", layer.layerVersionArn());
            lambda.deleteLayerVersion(request -> request.layerName(name).versionNumber(1L));

            lambda.deleteFunction(request -> request.functionName(name + "-first"));
            assertEquals(200, given().urlEncodingEnabled(false).get(archive).statusCode());
            lambda.deleteFunction(request -> request.functionName(name + "-second"));
            assertEquals(404, given().urlEncodingEnabled(false).get(archive).statusCode());
        }
    }

    @Test
    void theNumberOfADeletedVersionIsNotUsedAgain() throws IOException {
        String name = "deleted-layer-" + UUID.randomUUID();
        try (LambdaClient lambda = client()) {
            assertEquals(1, publish(lambda, name).version());
            assertEquals(2, publish(lambda, name).version());
            lambda.deleteLayerVersion(request -> request.layerName(name).versionNumber(2L));
            assertEquals(3, publish(lambda, name).version());
            for (long version : new long[] {3, 1}) {
                lambda.deleteLayerVersion(request -> request.layerName(name).versionNumber(version));
            }
            assertEquals(4, publish(lambda, name).version());
            assertEquals(List.of(4L), lambda.listLayerVersions(request -> request.layerName(name)).layerVersions()
                    .stream().map(LayerVersionsListItem::version).toList());
            lambda.deleteLayerVersion(request -> request.layerName(name).versionNumber(4L));
        }
    }

    @Test
    void versionsPublishedAtTheSameTimeHaveNumbersOfTheirOwn() throws Exception {
        String name = "deleted-layer-" + UUID.randomUUID();
        int publishers = 8;
        CyclicBarrier together = new CyclicBarrier(publishers);
        try (LambdaClient lambda = client(); ExecutorService callers = Executors.newFixedThreadPool(publishers)) {
            List<Future<Long>> published = IntStream.range(0, publishers).mapToObj(caller -> callers.submit(() -> {
                together.await(10, TimeUnit.SECONDS);
                return publish(lambda, name).version();
            })).toList();
            long[] versions = new long[publishers];
            for (int caller = 0; caller < publishers; caller++) {
                versions[caller] = published.get(caller).get(30, TimeUnit.SECONDS);
            }
            assertEquals(LongStream.rangeClosed(1, publishers).boxed().toList(),
                    LongStream.of(versions).sorted().boxed().toList());
            for (long version : versions) {
                lambda.deleteLayerVersion(request -> request.layerName(name).versionNumber(version));
            }
        }
    }

    private static PublishLayerVersionResponse publish(LambdaClient lambda, String name) throws IOException {
        SdkBytes archive = SdkBytes.fromByteArray(LambdaLayerFixtures.layerArchive());
        return lambda.publishLayerVersion(request -> request.layerName(name).content(content -> content.zipFile(archive)));
    }

    /** The function answers with what the layer brings it. */
    private static void createFunction(LambdaClient lambda, String name, String layer) {
        SdkBytes code = SdkBytes.fromByteArray(LambdaCodeFixtures.nodeJsZip(
                "exports.handler = async () => require('fs').readFileSync('/opt/python/shared.py', 'utf8');"));
        lambda.createFunction(request -> request.functionName(name).runtime(Runtime.NODEJS20_X)
                .handler("index.handler").role("arn:aws:iam::" + ACCOUNT + ":role/any").timeout(30).layers(layer)
                .code(source -> source.zipFile(code)));
    }

    private LambdaClient client() {
        return AwsTestClients.create(LambdaClient.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
    }
}
