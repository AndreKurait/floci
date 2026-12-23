package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A guest's own metadata transport asks the token response to name the instance's current HttpPutResponseHopLimit, which
 * it then applies to the token's real packets. Any other caller gets AWS's response unchanged.
 */
@ResourceLock(ParallelLocks.PORTS)
class Ec2MetadataHopLimitHeaderTest {

    private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private Ec2MetadataTestFixture fixture;
    private Instance instance;

    @BeforeEach
    void startServer() throws Exception {
        fixture = new Ec2MetadataTestFixture();
        fixture.start();
        instance = fixture.instance();
        instance.setGuestVm(true);
    }

    @AfterEach
    void stopServer() throws Exception {
        fixture.close();
    }

    @Test
    void anAwsClientsTokenResponseNamesNoHopLimit() throws Exception {
        HttpResponse<String> response = fixture.putToken("60");
        assertEquals(200, response.statusCode());
        assertTrue(response.headers().firstValue(Ec2MetadataServer.HOP_LIMIT_HEADER).isEmpty());
    }

    @Test
    void anInstanceThatIsNoGuestVmNeverNamesItsHopLimitEvenWhenAsked() throws Exception {
        instance.setGuestVm(false);
        instance.setMetadataOptions(options(3));
        assertEquals(Optional.empty(), hopLimitOfAToken());
    }

    @Test
    void theGuestTransportLearnsTheLaunchDefaultAndEachLaterChange() throws Exception {
        assertEquals(Optional.of("1"), hopLimitOfAToken());

        instance.setMetadataOptions(options(3));
        assertEquals(Optional.of("3"), hopLimitOfAToken());

        instance.setMetadataOptions(options(64));
        assertEquals(Optional.of("64"), hopLimitOfAToken());
    }

    @Test
    void storedOptionsWithoutAHopLimitMeanTheDefaultOfOne() throws Exception {
        LaunchTemplateData.MetadataOptions options = LaunchTemplateData.MetadataOptions.launchDefaults();
        options.setHttpPutResponseHopLimit(null);
        instance.setMetadataOptions(options);
        assertEquals(Optional.of("1"), hopLimitOfAToken());
    }

    private Optional<String> hopLimitOfAToken() throws Exception {
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(
                        URI.create(fixture.endpoint() + "/latest/api/token"))
                .timeout(Duration.ofSeconds(5))
                .header(Ec2MetadataTestFixture.TTL_HEADER, "60")
                .header(Ec2MetadataServer.HOP_LIMIT_REQUEST_HEADER, "1")
                .PUT(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        assertEquals(32, response.body().length());
        return response.headers().firstValue(Ec2MetadataServer.HOP_LIMIT_HEADER);
    }

    private static LaunchTemplateData.MetadataOptions options(int hopLimit) {
        LaunchTemplateData.MetadataOptions options = LaunchTemplateData.MetadataOptions.launchDefaults();
        options.setHttpPutResponseHopLimit(hopLimit);
        return options;
    }
}
