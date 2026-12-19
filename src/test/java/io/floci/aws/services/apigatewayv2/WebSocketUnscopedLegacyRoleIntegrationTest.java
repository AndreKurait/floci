package io.floci.aws.services.apigatewayv2;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;

@QuarkusTest
@TestProfile(LegacyWebSocketIamProfile.class)
class WebSocketUnscopedLegacyRoleIntegrationTest extends WebSocketUnscopedPolicyFixture {

    @Override
    boolean legacyRoleConstructor() {
        return true;
    }
}
