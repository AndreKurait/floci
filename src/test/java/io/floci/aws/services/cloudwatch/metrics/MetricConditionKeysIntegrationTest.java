package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.CloudWatchException;
import software.amazon.awssdk.services.cloudwatch.model.Dimension;
import software.amazon.awssdk.services.cloudwatch.model.MetricDatum;
import software.amazon.awssdk.services.cloudwatch.model.Statistic;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.GzipFixtures.gzip;
import static io.floci.aws.testing.UniqueNames.Hex8.suffix;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * With a prefix for them, a policy reads which metric a request is about: a workload allowed the metrics of one tenant
 * publishes and reads those, and a publication that also holds another tenant's is refused as a whole.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class MetricConditionKeysIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final Region REGION = Region.US_EAST_1;
    private static final String SERVICE = "Example/Service";
    private static final String OWN_TENANT = """
            {"StringEquals":{"example:namespace":"Example/Service","example:dimension/TenantId":"tenant-1"}}""";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureAwsContentTypes() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void everyMetricOfAPublicationHasToBeTheWorkloadsOwn() {
        try (CloudWatchClient workload = client(allowedWhen("cloudwatch:PutMetricData", OWN_TENANT))) {
            workload.putMetricData(r -> r.namespace(SERVICE).metricData(latencyOf("tenant-1"), latencyOf("tenant-1")));
            denied(() -> workload.putMetricData(r -> r.namespace(SERVICE)
                    .metricData(latencyOf("tenant-1"), latencyOf("tenant-2"))));
            denied(() -> workload.putMetricData(r -> r.namespace("Example/Other").metricData(latencyOf("tenant-1"))));
            denied(() -> workload.putMetricData(r -> r.namespace(SERVICE)
                    .metricData(MetricDatum.builder().metricName("Latency").value(1.0).build())));
            denied(() -> workload.putMetricData(r -> r.namespace(SERVICE).metricData(latencyOf("tenant-1"))
                    .strictEntityValidation(false).entityMetricData(e -> e.metricData(latencyOf("tenant-2")))));
        }
    }

    @ParameterizedTest
    @CsvSource({"query, 403", "json, 400", "gzip, 400"})
    void everyProtocolIsHeldToThem(String protocol, int refused) throws IOException {
        UserCredentials workload = allowedWhen("cloudwatch:PutMetricData", OWN_TENANT);

        publish(protocol, workload, "tenant-1", 200);
        publish(protocol, workload, "tenant-2", refused);
    }

    @Test
    void statisticsAreThoseOfTheWorkloadsOwnMetrics() {
        try (CloudWatchClient workload = client(allowedWhen("cloudwatch:GetMetricStatistics", OWN_TENANT))) {
            statistics(workload, "tenant-1");
            denied(() -> statistics(workload, "tenant-2"));
        }
    }

    @Test
    void aPolicyCanNameTheMetricAndTheDimensionsItMayHave() {
        try (CloudWatchClient workload = client(allowedWhen("cloudwatch:PutMetricData", """
                {"StringLike":{"example:metricname":"Lat*"},
                 "ForAllValues:StringEquals":{"example:dimensions":["TenantId","Host"]}}"""))) {
            workload.putMetricData(r -> r.namespace(SERVICE).metricData(latencyOf("tenant-1")));
            workload.putMetricData(r -> r.namespace(SERVICE)
                    .metricData(MetricDatum.builder().metricName("Latency").value(1.0).build()));
            denied(() -> workload.putMetricData(r -> r.namespace(SERVICE)
                    .metricData(latencyOf("tenant-1").toBuilder().metricName("Errors").build())));
            denied(() -> workload.putMetricData(r -> r.namespace(SERVICE).metricData(MetricDatum.builder()
                    .metricName("Latency").value(1.0).dimensions(dimension("Secret", "x")).build())));
        }
    }

    private static MetricDatum latencyOf(String tenant) {
        return MetricDatum.builder().metricName("Latency").value(1.0).dimensions(dimension("TenantId", tenant)).build();
    }

    private static Dimension dimension(String name, String value) {
        return Dimension.builder().name(name).value(value).build();
    }

    private static void statistics(CloudWatchClient client, String tenant) {
        Instant now = Instant.now();
        client.getMetricStatistics(r -> r.namespace(SERVICE).metricName("Latency").dimensions(dimension("TenantId", tenant))
                .startTime(now.minusSeconds(600)).endTime(now).period(60).statistics(Statistic.SUM));
    }

    private void publish(String protocol, UserCredentials user, String tenant, int status) throws IOException {
        RequestSpecification request = given().port(endpoint.getPort())
                .header("Authorization", auth(user.accessKeyId(), "monitoring"));
        if ("query".equals(protocol)) {
            request.formParam("Action", "PutMetricData").formParam("Version", "2010-08-01")
                    .formParam("Namespace", SERVICE).formParam("MetricData.member.1.MetricName", "Latency")
                    .formParam("MetricData.member.1.Value", "1").formParam("MetricData.member.1.Dimensions.member.1.Name", "TenantId")
                    .formParam("MetricData.member.1.Dimensions.member.1.Value", tenant);
        } else {
            byte[] body = """
                    {"Namespace":"Example/Service","MetricData":[{"MetricName":"Latency","Value":1,"Dimensions":[
                     {"Name":"TenantId","Value":"%s"}]}]}""".formatted(tenant).getBytes(StandardCharsets.UTF_8);
            request.header("X-Amz-Target", "GraniteServiceVersion20100801.PutMetricData")
                    .contentType("application/x-amz-json-1.0");
            if ("gzip".equals(protocol)) {
                request.header("Content-Encoding", "gzip").body(gzip(body));
            } else {
                request.body(body);
            }
        }
        request.post("/").then().statusCode(status);
    }

    private UserCredentials allowedWhen(String action, String condition) {
        String name = "metrics-" + suffix();
        String authorization = auth(ACCOUNT, REGION.id(), "iam");
        UserCredentials user = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), authorization, name);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), authorization, name, "own", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"%s","Resource":"*","Condition":%s}]}"""
                .formatted(action, condition));
        return user;
    }

    private CloudWatchClient client(UserCredentials user) {
        return AwsTestClients.create(CloudWatchClient.builder(), user.accessKeyId(), user.secretAccessKey(), REGION,
                endpoint);
    }

    private static void denied(Executable call) {
        assertEquals(403, assertThrows(CloudWatchException.class, call).statusCode());
    }
}
