package io.floci.aws.config;

import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import java.io.ByteArrayInputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Base64;
import java.util.List;

import static io.floci.aws.config.TlsTestSupport.dnsSans;
import static io.floci.aws.services.cognito.CognitoRestAssuredUtils.cognitoJson;
import static io.floci.aws.testing.RestAssuredJsonUtils.awsActionJson;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End to end, with TLS on and the real certificate manager: an ACM certificate is requested, the
 * three custom domain operations are called over the wire with their normal responses, and a
 * client that trusts only the chain ACM returned, sends each domain as SNI and verifies the
 * server's identity for it completes the handshake, where it failed before the domain existed.
 * A reset takes the names back. The fixture leaf carries no 127.0.0.1 SAN and the socket connects
 * by IP, so the SNI name is the only one the identity check can match.
 */
@QuarkusTest
@TestProfile(SelfSignedTlsProfile.class)
class CustomDomainTlsIntegrationTest {

    static final String API_DOMAIN = "api.custom-domain-it.localhost.floci.io";
    static final String IOT_DOMAIN = "iot.custom-domain-it.localhost.floci.io";
    static final String AUTH_DOMAIN = "auth.custom-domain-it.localhost.floci.io";
    static final String OWN_DOMAIN = "api.custom-domain-it.example";

    @ConfigProperty(name = "quarkus.http.test-ssl-port", defaultValue = "0")
    int sslPort;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void customDomainsAreServedUnderTheAcmChainAsSoonAsTheyExist() throws Exception {
        JsonNode requested = awsActionJson("CertificateManager", "RequestCertificate",
                "{\"DomainName\": \"*.custom-domain-it.localhost.floci.io\", \"ValidationMethod\": \"DNS\"}");
        String certificateArn = requested.path("CertificateArn").asString();
        String chain = awsActionJson("CertificateManager", "GetCertificate",
                "{\"CertificateArn\": \"" + certificateArn + "\"}").path("CertificateChain").asString();
        assertTrue(chain.contains("BEGIN CERTIFICATE"), chain);

        for (String domain : List.of(API_DOMAIN, IOT_DOMAIN, AUTH_DOMAIN)) {
            assertThrows(SSLHandshakeException.class, () -> handshake(chain, domain, true),
                    "precondition: " + domain + " is not served before it is created");
        }

        given().contentType(ContentType.JSON)
                .body("{\"domainName\":\"" + API_DOMAIN + "\",\"regionalCertificateArn\":\"" + certificateArn + "\","
                        + "\"endpointConfiguration\":{\"types\":[\"REGIONAL\"]}}")
                .when().post("/domainnames").then().statusCode(201);
        given().contentType(ContentType.JSON)
                .body("{\"domainName\":\"" + IOT_DOMAIN + "\",\"serverCertificateArns\":[\"" + certificateArn + "\"]}")
                .when().post("/domainConfigurations/custom-domain-it").then().statusCode(200);
        String poolId = cognitoJson("CreateUserPool", "{\"PoolName\": \"custom-domain-it\"}")
                .path("UserPool").path("Id").asString();
        JsonNode created = cognitoJson("CreateUserPoolDomain", "{\"Domain\": \"" + AUTH_DOMAIN + "\", \"UserPoolId\": \""
                + poolId + "\", \"CustomDomainConfig\": {\"CertificateArn\": \"" + certificateArn + "\"}}");
        assertTrue(created.path("CloudFrontDomain").asString().endsWith(".cloudfront.net"), created.toString());

        for (String domain : List.of(API_DOMAIN, IOT_DOMAIN, AUTH_DOMAIN)) {
            X509Certificate served = handshake(chain, domain, true);
            assertTrue(dnsSans(served).contains(domain), domain + " not in " + dnsSans(served));
            assertEquals(parse(chain).get(0).getSubjectX500Principal(), served.getIssuerX500Principal(),
                    "the served leaf is issued by the CA in the ACM chain");
        }

        given().when().post("/_floci/state/reset").then().statusCode(200);

        for (String domain : List.of(API_DOMAIN, IOT_DOMAIN, AUTH_DOMAIN)) {
            assertThrows(SSLHandshakeException.class, () -> handshake(chain, domain, true),
                    "reset drops " + domain);
        }
        assertFalse(dnsSans(handshake(chain, API_DOMAIN, false)).contains(API_DOMAIN));
    }

    // Catches: a domain of its customer's own name answered with Floci's certificate, which may not name it.
    @Test
    void aDomainOfAnyNameIsServedWithTheCertificateItNames() throws Exception {
        String first = selfSigned();
        String certificateArn = importCertificate(first, null);
        assertThrows(SSLHandshakeException.class, () -> handshake(first, OWN_DOMAIN, true));

        createDomain(OWN_DOMAIN, certificateArn);
        assertEquals(parse(first).getFirst(), handshake(first, OWN_DOMAIN, true));

        String renewed = selfSigned();
        importCertificate(renewed, certificateArn);
        assertEquals(parse(renewed).getFirst(), handshake(renewed, OWN_DOMAIN, true));

        // Floci's own certificate takes up a name, with which the listener gets new options.
        createDomain("later.custom-domain-it.localhost.floci.io", certificateArn);
        assertEquals(parse(renewed).getFirst(), handshake(renewed, OWN_DOMAIN, true));

        given().when().delete("/domainnames/" + OWN_DOMAIN).then().statusCode(202);
        assertThrows(SSLHandshakeException.class, () -> handshake(renewed, OWN_DOMAIN, true));
    }

    @ParameterizedTest
    @CsvSource({"222222222222, us-east-1", "000000000000, eu-west-1"})
    void aDomainAnswersOnlyWithACertificateOfItsOwnAccountAndRegion(String account, String region) throws Exception {
        String pem = selfSigned();
        String certificateArn = importCertificate(pem, null);
        String owner = "AWS4-HMAC-SHA256 Credential=" + account + "/20260101/" + region + "/apigateway/aws4_request";

        given().header("Authorization", owner).contentType(ContentType.JSON)
                .body(regionalDomain(OWN_DOMAIN, certificateArn)).when().post("/domainnames").then().statusCode(201);
        try {
            assertThrows(SSLHandshakeException.class, () -> handshake(pem, OWN_DOMAIN, true));
        } finally {
            given().header("Authorization", owner).when().delete("/domainnames/" + OWN_DOMAIN).then().statusCode(202);
        }
    }

    private static void createDomain(String domain, String certificateArn) {
        given().contentType(ContentType.JSON)
                .body(regionalDomain(domain, certificateArn)).when().post("/domainnames").then().statusCode(201);
    }

    private static String regionalDomain(String domain, String certificateArn) {
        return "{\"domainName\":\"" + domain + "\",\"regionalCertificateArn\":\"" + certificateArn + "\","
                + "\"endpointConfiguration\":{\"types\":[\"REGIONAL\"]}}";
    }

    /** The certificate and its key, as one PEM text. */
    private static String selfSigned() {
        CertificateGenerator.GeneratedCertificate certificate = new CertificateGenerator()
                .generateSelfSignedCertificate(OWN_DOMAIN, List.of(), KeyAlgorithm.EC_prime256v1);
        return certificate.certificatePem() + certificate.privateKeyPem();
    }

    private static String importCertificate(String pem, String certificateArn) throws Exception {
        int key = pem.indexOf("-----BEGIN", 1);
        Base64.Encoder base64 = Base64.getEncoder();
        return awsActionJson("CertificateManager", "ImportCertificate", "{\"Certificate\": \""
                + base64.encodeToString(pem.substring(0, key).getBytes(StandardCharsets.US_ASCII))
                + "\", \"PrivateKey\": \""
                + base64.encodeToString(pem.substring(key).getBytes(StandardCharsets.US_ASCII)) + "\""
                + (certificateArn == null ? "" : ", \"CertificateArn\": \"" + certificateArn + "\"") + "}")
                .path("CertificateArn").asString();
    }

    /**
     * TLS by IP trusting only {@code chainPem}, sending {@code sniHost} as SNI and, when asked,
     * verifying the server's identity for that name the way an SDK does.
     */
    private X509Certificate handshake(String chainPem, String sniHost, boolean verifyIdentity) throws Exception {
        KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType());
        trust.load(null, null);
        int i = 0;
        for (X509Certificate ca : parse(chainPem)) {
            trust.setCertificateEntry("chain-" + i++, ca);
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(trust);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, tmf.getTrustManagers(), null);
        try (SSLSocket socket = (SSLSocket) ctx.getSocketFactory().createSocket()) {
            socket.connect(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), sslPort), 5000);
            SSLParameters params = socket.getSSLParameters();
            params.setServerNames(List.of(new SNIHostName(sniHost)));
            if (verifyIdentity) {
                params.setEndpointIdentificationAlgorithm("HTTPS");
            }
            socket.setSSLParameters(params);
            socket.startHandshake();
            return (X509Certificate) socket.getSession().getPeerCertificates()[0];
        }
    }

    private static List<X509Certificate> parse(String text) throws Exception {
        int key = text.indexOf("PRIVATE KEY");
        String pem = key < 0 ? text : text.substring(0, text.lastIndexOf("-----BEGIN", key));
        return CertificateFactory.getInstance("X.509")
                .generateCertificates(new ByteArrayInputStream(pem.getBytes(StandardCharsets.UTF_8)))
                .stream().map(X509Certificate.class::cast).toList();
    }
}
