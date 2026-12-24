package io.floci.aws.services.lightsail;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;

/** Lightsail's calls that name a resource by its {@code resourceName} are checked on the ARN it has. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class LightsailResourceIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "eu-west-1";
    private static final String TAGS = "'tags':[{'key':'seen','value':'yes'}]";
    private static final Map<String, String> CREATES = Map.of(
            "Instance", "CreateInstances {'instanceNames':['NAME'],'availabilityZone':'" + REGION + "a',"
                    + "'blueprintId':'ubuntu_22_04','bundleId':'nano_3_0','tags':TEAM}",
            "Disk", "CreateDisk {'diskName':'NAME','availabilityZone':'" + REGION + "a','sizeInGb':8,'tags':TEAM}",
            "KeyPair", "CreateKeyPair {'keyPairName':'NAME','tags':TEAM}",
            "StaticIp", "AllocateStaticIp {'staticIpName':'NAME'}");
    private static final Map<String, String> READS = Map.of("Instance", "GetInstance {'instanceName':'NAME'} instance",
            "Disk", "GetDisk {'diskName':'NAME'} disk", "KeyPair", "GetKeyPair {'keyPairName':'NAME'} keyPair",
            "StaticIp", "GetStaticIp {'staticIpName':'NAME'} staticIp");

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String user = EnforcementFixtures.uniqueName("sail");
    private String caller;

    private record Held(String name, String arn) {

        String in(String body) {
            return body.replace("TAGS", TAGS).replace("NAME", name).replace("ARN", arn);
        }
    }

    @BeforeAll
    static void readAwsJson() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createAUser() {
        caller = EnforcementFixtures.createUser(cleanup, RestAssured.port, iam(), user).accessKeyId();
    }

    /** An Allow on the ARN of the one is enough for it alone, and a Deny on it holds for it alone. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            Instance | GetSetupHistory | {'resourceName':'NAME'}
            Instance | CreateGUISessionAccessDetails | {'resourceName':'NAME'}
            Instance | StartGUISession | {'resourceName':'NAME'}
            Instance | StopGUISession | {'resourceName':'NAME'}
            Instance | SetIpAddressType | {'resourceType':'Instance','resourceName':'NAME','ipAddressType':'ipv4'}
            Instance | SetResourceAccessForBucket | {'bucketName':'none','resourceName':'NAME','access':'allow'}
            Instance | GetCostEstimate | {'resourceName':'NAME','startTime':1,'endTime':2}
            Disk | GetCostEstimate | {'resourceName':'NAME','startTime':1,'endTime':2}
            Instance | TagResource | {'resourceName':'NAME',TAGS}
            Instance | TagResource | {'resourceName':'NAME','resourceArn':null,TAGS}
            Instance | TagResource | {'resourceName':'NAME','resourceArn':'',TAGS}
            Instance | TagResource | {'resourceName':'none','resourceArn':'ARN',TAGS}
            Disk | TagResource | {'resourceName':'NAME',TAGS}
            KeyPair | TagResource | {'resourceName':'NAME',TAGS}
            StaticIp | TagResource | {'resourceName':'NAME',TAGS}
            Instance | UntagResource | {'resourceName':'NAME','tagKeys':['seen']}
            Disk | UntagResource | {'resourceName':'NAME','tagKeys':['seen']}
            """)
    void aCallIsCheckedOnTheResourceItNames(String type, String action, String body) {
        Held own = held(type, "blue");
        Held other = held(type, "red");
        String bucket = "arn:aws:lightsail:" + REGION + ":" + ACCOUNT + ":Bucket/*";
        policy(EnforcementFixtures.statement("Allow", "lightsail:" + action, own.arn()) + ","
                + EnforcementFixtures.statement("Allow", "lightsail:" + action, bucket));
        refused(action, body, other);
        allowed(action, body, own);
        policy(EnforcementFixtures.statement("Allow", "lightsail:*", "*") + ","
                + EnforcementFixtures.statement("Deny", "lightsail:" + action, own.arn()));
        refused(action, body, own);
        allowed(action, body, other);
    }

    @Test
    void aNameTwoResourcesShareIsCheckedOnBoth() {
        String name = EnforcementFixtures.uniqueName("shared");
        Held instance = made("Instance", name, "blue");
        Held disk = made("Disk", name, "red");
        policy(EnforcementFixtures.statement("Allow", "lightsail:TagResource", instance.arn()));
        refused("TagResource", "{'resourceName':'NAME',TAGS}", disk);
        allowed("TagResource", "{'resourceName':'NAME','resourceArn':'ARN',TAGS}", instance);
    }

    @Test
    void aTagConditionReadsTheTagsOfTheResourceNamed() {
        policy("{\"Effect\":\"Allow\",\"Action\":\"lightsail:TagResource\",\"Resource\":\"*\",\"Condition\":"
                + "{\"StringEquals\":{\"aws:ResourceTag/team\":\"blue\"}}}");
        refused("TagResource", "{'resourceName':'NAME',TAGS}", held("Disk", "red"));
        call(caller, "TagResource", held("Disk", "blue").in("{'resourceName':'NAME',TAGS}")).statusCode(200);
    }

    private Held held(String type, String team) {
        return made(type, EnforcementFixtures.uniqueName(team), team);
    }

    private Held made(String type, String name, String team) {
        String[] create = CREATES.get(type).replace("NAME", name)
                .replace("TEAM", "[{'key':'team','value':'" + team + "'}]").split(" ", 2);
        call(ACCOUNT, create[0], create[1]).statusCode(200);
        String[] read = READS.get(type).replace("NAME", name).split(" ");
        String delete = "StaticIp".equals(type) ? "ReleaseStaticIp" : "Delete" + type;
        cleanup.register(() -> call(ACCOUNT, delete, read[1]));
        return new Held(name, call(ACCOUNT, read[0], read[1]).statusCode(200).extract().path(read[2] + ".arn"));
    }

    private void policy(String statements) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, iam(), user, "sail",
                EnforcementFixtures.policyOf(statements));
    }

    /** Only that the caller may make the call is asked: Floci serves some of them no further. */
    private void allowed(String action, String body, Held held) {
        call(caller, action, held.in(body)).body(not(containsString("not authorized")));
    }

    private void refused(String action, String body, Held held) {
        call(caller, action, held.in(body)).statusCode(400)
                .body("__type", equalTo("AccessDeniedException"))
                .body(containsString("on resource: " + held.arn()));
    }

    private static ValidatableResponse call(String accessKeyId, String action, String body) {
        return given().contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "Lightsail_20161128." + action)
                .header("Authorization", EnforcementFixtures.auth(accessKeyId, REGION, "lightsail"))
                .body(body.replace('\'', '"'))
                .when().post("/").then();
    }

    private static String iam() {
        return EnforcementFixtures.auth(ACCOUNT, "iam");
    }
}
