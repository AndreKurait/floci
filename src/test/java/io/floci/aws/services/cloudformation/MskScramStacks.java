package io.floci.aws.services.cloudformation;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static io.restassured.RestAssured.given;

/** Templates of an MSK cluster's SCRAM secrets, and the requests that read and set them directly. */
final class MskScramStacks {

    private MskScramStacks() {
    }

    /** Clusters {@code First} and {@code Second} that take SCRAM clients and secrets {@code One} and {@code Two}. */
    static String clustersAndSecrets(String name) {
        String secret = """
                {"Type": "AWS::SecretsManager::Secret", "Properties": {"Name": "AmazonMSK_%s-%s",
                  "KmsKeyId": {"Fn::GetAtt": ["Key", "Arn"]},
                  "SecretString": "{\\"username\\": \\"%2$s\\", \\"password\\": \\"password\\"}"}}""";
        String cluster = """
                {"Type": "AWS::MSK::Cluster", "Properties": {
                  "ClusterName": "%s-%s", "KafkaVersion": "3.6.0", "NumberOfBrokerNodes": 2,
                  "BrokerNodeGroupInfo": {"InstanceType": "kafka.m5.large",
                    "ClientSubnets": ["subnet-aaa", "subnet-bbb"]},
                  "ClientAuthentication": {"Sasl": {"Scram": {"Enabled": true}}}}}""";
        return """
                {"Resources": {
                  "Key": {"Type": "AWS::KMS::Key", "Properties": {}},
                  "One": %s, "Two": %s, "First": %s, "Second": %s},
                 "Outputs": {
                  "One": {"Value": {"Ref": "One"}}, "Two": {"Value": {"Ref": "Two"}},
                  "First": {"Value": {"Ref": "First"}}, "Second": {"Value": {"Ref": "Second"}}}}"""
                .formatted(secret.formatted(name, "one"), secret.formatted(name, "two"),
                        cluster.formatted(name, "first"), cluster.formatted(name, "second"));
    }

    /** The resource {@code Associated} giving {@code cluster} the {@code secrets}, and the resources {@code more}. */
    static String association(String more, String cluster, String... secrets) {
        return """
                {"Resources": {"Associated": {"Type": "AWS::MSK::BatchScramSecret", "Properties": {
                  "ClusterArn": "%s", "SecretArnList": [%s]}}%s}}""".formatted(cluster, quoted(secrets), more);
    }

    static void associate(String authorization, String cluster, String... secrets) {
        given().header("Authorization", authorization).contentType("application/json")
                .body("{\"secretArnList\": [" + quoted(secrets) + "]}")
                .post("/v1/clusters/{arn}/scram-secrets", cluster).then().statusCode(200);
    }

    static Set<String> secrets(String authorization, String cluster) {
        List<String> arns = given().header("Authorization", authorization)
                .get("/v1/clusters/{arn}/scram-secrets", cluster).then().statusCode(200)
                .extract().jsonPath().getList("secretArnList", String.class);
        return Set.copyOf(arns);
    }

    private static String quoted(String... values) {
        return Arrays.stream(values).map(value -> '"' + value + '"').collect(Collectors.joining(","));
    }
}
