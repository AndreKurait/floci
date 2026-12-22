package io.floci.aws.services.lambda;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AwsManagedLayersTest {

    @Test
    void theAppConfigAgentOfARegionIsRecognisedForBothArchitectures() {
        AwsManagedLayers.Match x86 = AwsManagedLayers.find("arn:aws:lambda:eu-west-1:434848589818:layer:AWS-AppConfig-Extension:331").orElseThrow();
        assertEquals(AwsManagedLayers.Kind.APPCONFIG_AGENT, x86.kind());
        assertFalse(x86.arm64());
        AwsManagedLayers.Match arm = AwsManagedLayers.find("arn:aws:lambda:eu-west-1:434848589818:layer:AWS-AppConfig-Extension-Arm64:269").orElseThrow();
        assertEquals(AwsManagedLayers.Kind.APPCONFIG_AGENT, arm.kind());
        assertTrue(arm.arm64());
    }

    @Test
    void lambdaInsightsIsANoopInItsOwnersAccount() {
        assertEquals(AwsManagedLayers.Kind.NOOP,
                AwsManagedLayers.find("arn:aws:lambda:us-east-1:580247275435:layer:LambdaInsightsExtension:66")
                        .orElseThrow().kind());
        assertEquals(AwsManagedLayers.Kind.NOOP,
                AwsManagedLayers.find("arn:aws:lambda:af-south-1:012438385374:layer:LambdaInsightsExtension-Arm64:5")
                        .orElseThrow().kind());
    }

    @Test
    void aLayerOfThatNameInAnotherAccountOrRegionIsNotAWsManaged() {
        // The account of eu-west-1 is not the account of us-east-1, and an arbitrary account owns no AWS layer.
        assertTrue(AwsManagedLayers.find("arn:aws:lambda:us-east-1:434848589818:layer:AWS-AppConfig-Extension:1").isEmpty());
        assertTrue(AwsManagedLayers.find("arn:aws:lambda:eu-west-1:111122223333:layer:AWS-AppConfig-Extension:1").isEmpty());
        assertTrue(AwsManagedLayers.find("arn:aws:lambda:eu-west-1:434848589818:layer:Some-Other-Layer:1").isEmpty());
        assertTrue(AwsManagedLayers.find("arn:aws:lambda:eu-west-1:434848589818:layer:AWS-AppConfig-Extension").isEmpty());
        assertTrue(AwsManagedLayers.find("not an arn").isEmpty());
    }
}
