package io.floci.aws.services.ec2;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.SessionCredential;
import io.floci.aws.services.ssm.SsmService;
import io.floci.aws.testing.AllowingAuthorizers;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.OrganizationsFixture;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.config.EncoderConfig;
import io.restassured.config.RestAssuredConfig;
import io.restassured.parsing.Parser;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.auth.signer.Aws4Signer;
import software.amazon.awssdk.auth.signer.params.Aws4SignerParams;
import software.amazon.awssdk.http.SdkHttpFullRequest;
import software.amazon.awssdk.http.SdkHttpMethod;
import software.amazon.awssdk.regions.Region;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/**
 * An EC2 instance registering itself for Default Host Management Configuration signs with its instance-identity
 * credential, which carries no identity policy, so the call needs no identity-policy Allow. The account's service
 * control policies still decide it, with the keys the Systems Manager service authorization reference gives
 * {@code ssm:RegisterManagedInstance}: {@code ssm:NodeAccountId} and {@code ssm:NodeOrgId}.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SsmEc2RegistrationScpIntegrationTest {

    /** Its own management account, so no other class under this profile meets this organization. */
    private static final String MANAGEMENT = "636363636363";
    private static final String REGION = "us-east-1";
    private static final String DEFAULT_HOST_MANAGEMENT_ROLE = "/ssm/managed-instance/default-ec2-instance-management-role";

    @Inject IamService iam;
    @Inject Ec2Service ec2;
    @Inject SsmService ssm;
    @Inject ObjectMapper mapper;
    @TestHTTPResource URI endpoint;

    private final OrganizationsFixture organizations = new OrganizationsFixture();
    private final List<Runnable> undo = new ArrayList<>();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @AfterEach
    void cleanup() {
        for (Runnable step : undo.reversed()) {
            step.run();
        }
        undo.clear();
        organizations.cleanup();
    }

    @Test
    void anInstanceOfAMemberAccountRegistersWhenNoScpRefusesIt() throws Exception {
        Member member = member();

        register(member).then().defaultParser(Parser.JSON).statusCode(200)
                .body("InstanceId", equalTo(member.instance().getInstanceId()));
    }

    @Test
    void anScpDenyingRegistrationRefusesIt() throws Exception {
        Member member = member();
        attachDeny(member, null);

        register(member).then().defaultParser(Parser.JSON).statusCode(400)
                .body("__type", equalTo("AccessDeniedException"));
    }

    /** A Deny keyed on another account's nodes leaves the instance registered; one keyed on its own refuses it. */
    @Test
    void anScpKeyedOnTheNodesAccountDecidesItsRegistration() throws Exception {
        Member member = member();
        String other = attachDeny(member, "{\"StringEquals\":{\"ssm:NodeAccountId\":\"999999999999\"}}");
        register(member).then().statusCode(200);
        detach(member, other);

        attachDeny(member, "{\"StringEquals\":{\"ssm:NodeAccountId\":\"" + member.account() + "\"}}");
        register(member).then().defaultParser(Parser.JSON).statusCode(400)
                .body("__type", equalTo("AccessDeniedException"));
    }

    @Test
    void anScpKeyedOnTheNodesOrganizationDecidesItsRegistration() throws Exception {
        Member member = member();
        String other = attachDeny(member, "{\"StringEquals\":{\"ssm:NodeOrgId\":\"o-notthisone\"}}");
        register(member).then().statusCode(200);
        detach(member, other);

        attachDeny(member, "{\"StringEquals\":{\"ssm:NodeOrgId\":\"" + member.organizationId() + "\"}}");
        register(member).then().defaultParser(Parser.JSON).statusCode(400)
                .body("__type", equalTo("AccessDeniedException"));
    }

    /** An organization with SCPs on, a member account in an OU, and a running instance of that account. */
    private Member member() throws Exception {
        organizations.request(MANAGEMENT, "CreateOrganization", "{\"FeatureSet\":\"ALL\"}")
                .post("/").then().statusCode(200);
        String organizationId = organizations.request(MANAGEMENT, "DescribeOrganization", "{}")
                .post("/").then().statusCode(200).extract().jsonPath().getString("Organization.Id");
        String rootId = organizations.request(MANAGEMENT, "ListRoots", "{}")
                .post("/").then().statusCode(200).extract().jsonPath().getString("Roots[0].Id");
        organizations.request(MANAGEMENT, "EnablePolicyType", "{\"RootId\":\"" + rootId
                + "\",\"PolicyType\":\"SERVICE_CONTROL_POLICY\"}").post("/").then().statusCode(200);
        String unitId = organizations.createOu(MANAGEMENT, rootId, "nodes");
        String account = organizations.createAccount(MANAGEMENT, "nodes@example.com", "nodes", unitId, rootId);

        String id = given().header("Authorization", rootAuthorization(account, "ec2"))
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "RunInstances").formParam("ImageId", "ami-0abcdef1234567890")
                .formParam("InstanceType", "t3.micro").formParam("MinCount", "1").formParam("MaxCount", "1")
                .post("/").then().statusCode(200).extract().path("RunInstancesResponse.instancesSet.item.instanceId");
        undo.add(() -> given().header("Authorization", rootAuthorization(account, "ec2"))
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "TerminateInstances").formParam("InstanceId.1", id).post("/"));
        Instance instance = ec2.findInstanceForAccount(account, REGION, id).orElseThrow();
        instance.setState(InstanceState.running());
        Ec2InstanceCredentials issuer = new Ec2InstanceCredentials(iam, AllowingAuthorizers.allowServiceRoles());
        issuer.register(instance);
        undo.add(issuer::clear);
        SessionCredential credential = issuer.identity(instance, account, Instant.now()).orElseThrow();

        RequestScopes.runAs(account, REGION, () -> ssm.updateServiceSetting(DEFAULT_HOST_MANAGEMENT_ROLE,
                "service-role/AWSSystemsManagerDefaultEC2InstanceManagementRole", REGION));
        undo.add(() -> RequestScopes.runAs(account, REGION,
                () -> ssm.resetServiceSetting(DEFAULT_HOST_MANAGEMENT_ROLE, REGION)));
        return new Member(organizationId, unitId, account, instance, credential);
    }

    /** A Deny of ssm:RegisterManagedInstance, under {@code condition} when given, attached to the member's OU. */
    private String attachDeny(Member member, String condition) {
        String content = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Deny\","
                + "\"Action\":\"ssm:RegisterManagedInstance\",\"Resource\":\"*\""
                + (condition == null ? "" : ",\"Condition\":" + condition) + "}]}";
        String policyId = organizations.request(MANAGEMENT, "CreatePolicy",
                "{\"Name\":\"deny-registration-" + System.nanoTime() + "\",\"Type\":\"SERVICE_CONTROL_POLICY\","
                        + "\"Description\":\"deny registration\",\"Content\":" + quoted(content) + "}")
                .post("/").then().statusCode(200).extract().jsonPath().getString("Policy.PolicySummary.Id");
        organizations.request(MANAGEMENT, "AttachPolicy", "{\"PolicyId\":\"" + policyId
                + "\",\"TargetId\":\"" + member.unitId() + "\"}").post("/").then().statusCode(200);
        undo.add(() -> {
            organizations.request(MANAGEMENT, "DetachPolicy", "{\"PolicyId\":\"" + policyId
                    + "\",\"TargetId\":\"" + member.unitId() + "\"}").post("/");
            organizations.request(MANAGEMENT, "DeletePolicy", "{\"PolicyId\":\"" + policyId + "\"}").post("/");
        });
        return policyId;
    }

    private void detach(Member member, String policyId) {
        organizations.request(MANAGEMENT, "DetachPolicy", "{\"PolicyId\":\"" + policyId
                + "\",\"TargetId\":\"" + member.unitId() + "\"}").post("/").then().statusCode(200);
    }

    private Response register(Member member) throws Exception {
        KeyPairGenerator keys = KeyPairGenerator.getInstance("RSA");
        keys.initialize(2048);
        String publicKey = Base64.getEncoder().encodeToString(keys.generateKeyPair().getPublic().getEncoded());
        byte[] body = mapper.writeValueAsString(Map.of("Fingerprint", member.instance().getInstanceId(),
                "PublicKey", publicKey, "PublicKeyType", "Rsa")).getBytes(StandardCharsets.UTF_8);
        SdkHttpFullRequest request = SdkHttpFullRequest.builder().uri(endpoint).method(SdkHttpMethod.POST)
                .putHeader("X-Amz-Target", "AmazonSSM.RegisterManagedInstance")
                .putHeader("Content-Type", "application/x-amz-json-1.1")
                .contentStreamProvider(() -> new ByteArrayInputStream(body)).build();
        SessionCredential credential = member.credential();
        SdkHttpFullRequest signed = Aws4Signer.create().sign(request, Aws4SignerParams.builder()
                .awsCredentials(AwsSessionCredentials.create(credential.getAccessKeyId(),
                        credential.getSecretAccessKey(), credential.getSessionToken()))
                .signingName("ssm").signingRegion(Region.of(REGION)).build());
        RequestSpecification client = given().config(RestAssuredConfig.config().encoderConfig(
                EncoderConfig.encoderConfig().appendDefaultContentCharsetToContentTypeIfUndefined(false)));
        signed.headers().forEach((name, values) -> values.forEach(value -> client.header(name, value)));
        return client.body(body).post("/");
    }

    private static String rootAuthorization(String account, String service) {
        return "AWS4-HMAC-SHA256 Credential=" + account + "/20261113/" + REGION + "/" + service
                + "/aws4_request, SignedHeaders=host, Signature=abc";
    }

    private static String quoted(String json) {
        return "\"" + json.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private record Member(String organizationId, String unitId, String account, Instance instance,
                          SessionCredential credential) {}
}
