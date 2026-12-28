package io.floci.aws.services.iam;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.URI;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;

/**
 * A policy that allows GetWebIdentityToken for some audiences, scopes or subject modes, or AssumeRoot for some task
 * policies, allows a request that gives those and refuses one that gives others.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class StsRequestConditionKeysIamIntegrationTest {

    private static final String ACCOUNT = "111111111111";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {"ForAllValues:StringEquals":{"sts:IdentityTokenAudience":["https://api.example.com"]},\
            "Null":{"sts:IdentityTokenAudience":"false"}} \
            | Audience.member.1=https://api.example.com \
            | Audience.member.1=https://api.example.com&Audience.member.2=https://other.example.com
            {"ForAllValues:StringEquals":{"sts:IdentityTokenScope":["read","write"]},\
            "Null":{"sts:IdentityTokenScope":"false"}} \
            | Scope=read write | Scope=read admin
            {"ForAllValues:StringEquals":{"sts:IdentityTokenScope":["read","write"]},\
            "Null":{"sts:IdentityTokenScope":"false"}} \
            | Scope=write | Audience.member.1=https://api.example.com
            {"StringEquals":{"sts:SubjectMode":"AWSIdentity"}} \
            | Audience.member.1=https://api.example.com | SubjectMode=OriginIdentity
            {"StringEquals":{"sts:SubjectMode":"AWSIdentity"}} | SubjectMode=AWSIdentity | TokenType=JWT_SVID
            """)
    void aTokenIsGivenForWhatThePolicyNamesAlone(String condition, String allowed, String refused) {
        String key = user("[\"sts:GetWebIdentityToken\",\"sts:SetWebIdentityTokenScope\"]", condition);
        send(key, "GetWebIdentityToken", allowed).body(not(containsString("not authorized")));
        send(key, "GetWebIdentityToken", refused).statusCode(403)
                .body(containsString("is not authorized to perform: sts:GetWebIdentityToken"));
    }

    @ParameterizedTest
    @CsvSource({"Scope=read, true", "Scope=admin, false"})
    void theScopePermissionIsCheckedWithTheScopesToo(String scope, boolean allowed) {
        String key = user(EnforcementFixtures.statement("Allow", "sts:GetWebIdentityToken", "*") + ","
                + statement("\"sts:SetWebIdentityTokenScope\"",
                "{\"ForAnyValue:StringEquals\":{\"sts:IdentityTokenScope\":\"read\"}}"));
        ValidatableResponse answer = send(key, "GetWebIdentityToken", scope);
        if (allowed) {
            answer.body(not(containsString("not authorized")));
        } else {
            answer.statusCode(403)
                    .body(containsString("is not authorized to perform: sts:SetWebIdentityTokenScope"));
        }
    }

    @ParameterizedTest
    @CsvSource({"IAMAuditRootUserCredentials, true", "IAMDeleteRootUserCredentials, false"})
    void aRootSessionIsGivenForTheTaskPolicyThePolicyNamesAlone(String task, boolean allowed) {
        String policies = "arn:aws:iam::aws:policy/root-task/";
        String key = user("\"sts:AssumeRoot\"", "{\"ArnEquals\":{\"sts:TaskPolicyArn\":\"" + policies
                + "IAMAuditRootUserCredentials\"}}");
        ValidatableResponse answer = send(key, "AssumeRoot", "TargetPrincipal=222222222222&TaskPolicyArn.arn="
                + policies + task);
        // One the policy allows is refused further on, as the account manages no others.
        answer.statusCode(403).body(containsString("is not authorized to perform: sts:AssumeRoot "
                + (allowed ? "because it is not the management account" : "on resource: ")));
    }

    private ValidatableResponse send(String key, String action, String parameters) {
        RequestSpecification request = given().contentType("application/x-www-form-urlencoded")
                .header("Authorization", auth(key, "sts")).formParam("Action", action)
                .formParam("Version", "2011-06-15").formParam("SigningAlgorithm", "RS256");
        for (String parameter : parameters.split("&")) {
            int equals = parameter.indexOf('=');
            request.formParam(parameter.substring(0, equals), parameter.substring(equals + 1));
        }
        return request.when().post("/").then();
    }

    private static String statement(String actions, String condition) {
        return "{\"Effect\":\"Allow\",\"Action\":" + actions + ",\"Resource\":\"*\",\"Condition\":" + condition + "}";
    }

    private String user(String actions, String condition) {
        return user(statement(actions, condition));
    }

    private String user(String statements) {
        String name = EnforcementFixtures.uniqueName("token-");
        String key = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), auth(ACCOUNT, "iam"), name)
                .accessKeyId();
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), auth(ACCOUNT, "iam"), name, "grant",
                EnforcementFixtures.policyOf(statements));
        return key;
    }
}
