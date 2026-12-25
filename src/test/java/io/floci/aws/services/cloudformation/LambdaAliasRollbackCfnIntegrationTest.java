package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.GetAliasResponse;

import java.util.List;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a failed update of an {@code AWS::Lambda::Alias} leaves behind, read back through the AWS SDK's
 * GetAlias: a later resource fails the update after the alias moved to a new version with a new description
 * and a traffic split, and the rollback gives the alias the version, description and routing it had.
 */
@QuarkusTest
class LambdaAliasRollbackCfnIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-alias-rollback");

    // Catches: an alias whose update moved it to another version kept that version, its description and its
    // traffic split after the rollback, so callers of the alias ran code the stack had given back.
    @Test
    void aLaterFailureGivesTheAliasItsPreviousVersionDescriptionAndRouting() {
        LambdaClient lambda = stack.client(LambdaClient.builder());
        String function = stack.name() + "-fn";
        Stack created = stack.create(template(function, false, ""));
        String first = output(created, "FirstVersion");

        stack.update(template(function, true, CfnStackWaits.failingResourceAfter("Live")),
                "UPDATE_ROLLBACK_COMPLETE");

        GetAliasResponse alias = lambda.getAlias(request -> request.functionName(function).name("live"));
        assertEquals(first, alias.functionVersion());
        assertEquals("initial", alias.description());
        assertTrue(alias.routingConfig() == null || alias.routingConfig().additionalVersionWeights().isEmpty(),
                "the traffic split the update added is gone: " + alias.routingConfig());
    }

    @Test
    void anAliasSomebodyElseMadeIsNotTakenOverByAnotherName() {
        LambdaClient lambda = stack.client(LambdaClient.builder());
        String function = stack.name() + "-fn";
        Stack created = stack.create(template(function, false, "").replace("\"live\"", "\"staging\""));
        String first = output(created, "FirstVersion");
        lambda.createAlias(request -> request.functionName(function).name("live").functionVersion(first)
                .description("theirs"));

        stack.update(template(function, true, ""), "UPDATE_ROLLBACK_COMPLETE");

        String reason = CfnStackWaits.failedResourceReason(stack.name());
        assertTrue(reason.contains("Alias already exists"), reason);
        assertEquals(List.of("live theirs " + first, "staging initial " + first),
                lambda.listAliases(request -> request.functionName(function)).aliases().stream()
                        .map(alias -> alias.name() + " " + alias.description() + " " + alias.functionVersion())
                        .sorted().toList());
        // It names the stack's version, which can't be deleted with the stack as long as the alias is there.
        lambda.deleteAlias(request -> request.functionName(function).name("live"));
    }

    private static String template(String function, boolean moved, String failing) {
        String second = moved ? """
                ,
                    "Second": {
                      "Type": "AWS::Lambda::Version",
                      "Properties": {"FunctionName": {"Ref": "Fn"}, "Description": "second"}
                    }""" : "";
        String properties = moved ? """
                "FunctionVersion": {"Fn::GetAtt": ["Second", "Version"]},
                        "Description": "changed",
                        "RoutingConfig": {"AdditionalVersionWeights": [
                          {"FunctionVersion": {"Fn::GetAtt": ["First", "Version"]}, "FunctionWeight": 0.1}]}"""
                : """
                "FunctionVersion": {"Fn::GetAtt": ["First", "Version"]},
                        "Description": "initial"
                """;
        return """
                {
                  "Resources": {
                    "Role": {
                      "Type": "AWS::IAM::Role",
                      "Properties": {
                        "AssumeRolePolicyDocument": {"Version": "2012-10-17", "Statement": [
                          {"Effect": "Allow", "Principal": {"Service": "lambda.amazonaws.com"},
                           "Action": "sts:AssumeRole"}]}
                      }
                    },
                    "Fn": {
                      "Type": "AWS::Lambda::Function",
                      "Properties": {
                        "FunctionName": "%s",
                        "Runtime": "python3.12",
                        "Handler": "index.handler",
                        "Role": {"Fn::GetAtt": ["Role", "Arn"]},
                        "Code": {"ZipFile": "def handler(e, c): return 'ok'"}
                      }
                    },
                    "First": {
                      "Type": "AWS::Lambda::Version",
                      "Properties": {"FunctionName": {"Ref": "Fn"}, "Description": "first"}
                    }%s,
                    "Live": {
                      "Type": "AWS::Lambda::Alias",
                      "Properties": {
                        "FunctionName": {"Ref": "Fn"},
                        "Name": "live",
                        %s
                      }
                    }%s
                  },
                  "Outputs": {
                    "FirstVersion": {"Value": {"Fn::GetAtt": ["First", "Version"]}}
                  }
                }
                """.formatted(function, second, properties, failing);
    }
}
