package io.floci.aws.testing;

import java.util.HashMap;
import java.util.Map;

/**
 * IAM enforcement and signature validation on, over the sidecar containers' namespace and port, for
 * the classes that check what a role, a caller or a service may do when AppSync, EventBridge, Redshift Spectrum, Athena
 * or the billing service acts for it. Quarkus builds
 * the application once per distinct profile class, and keeps every one it built for the rest of the
 * test JVM, so they share this one rather than each declaring their own.
 *
 * <p>The overrides, and who relies on them:
 * <ul>
 *   <li>{@link SidecarContainersProfile#containerOverrides()} names the containers and points a
 *   launched container's callbacks at the port the application listens on.
 *   {@code AppSyncHttpDataSourceSidecarIntegrationTest} and
 *   {@code EventBridgeAppSyncSidecarIntegrationTest} run the GraphQL sidecar and rely on it.</li>
 *   <li>{@code floci.services.iam.enforcement-enabled=true} evaluates every request against the
 *   caller's policies. Every class here checks a decision it makes: the role an HTTP data source
 *   signs as, the role an EventBridge target and a DynamoDB data source act as, the last in
 *   {@code DynamoDbDataSourceIamIntegrationTest} on each native request its invoker sends, and, in
 *   {@code RedshiftSpectrumIamEnforcementDockerNightlyIntegrationTest}, the cluster role floci-duck reads an
 *   external table as while S3's own {@code enforce-auth} stays off; in
 *   {@code AthenaForwardAccessSidecarIntegrationTest}, the caller whose S3 permissions a query reads and writes
 *   with; in {@code CurDeliveryIamEnforcementDockerNightlyIntegrationTest}, the bucket policy a report's
 *   delivery by the billing service needs; in {@code FlociDuckUnsignedRequestSidecarIntegrationTest}, that a
 *   floci-duck request naming no key is the anonymous caller, whom only a bucket policy allowing everyone serves; and
 *   in {@code ApsAlertPublishIamEnforcementDockerNightlyIntegrationTest}, the topic policy AMP's alerts need, and that
 *   the key they publish with reaches no Cortex log.</li>
 *   <li>{@code floci.auth.validate-signatures=true} rejects a request whose SigV4 signature does not
 *   match its credentials. {@code AppSyncHttpDataSourceSidecarIntegrationTest} and
 *   {@code AwsIamHttpDataSourceIntegrationTest} check the signature an AWS_IAM HTTP data source
 *   sends with it. The Spectrum, Athena and CUR classes' floci-duck requests sign with the session Floci mints
 *   for them, and their own with the SDK. {@code FlociDuckUnsignedRequestSidecarIntegrationTest} relies on it to
 *   refuse a floci-duck request signed with a key Floci does not hold; its other floci-duck requests are unsigned on
 *   purpose, and signature validation passes an unsigned request to S3 to decide. The AMP class's alerts are signed
 *   with the key Floci mints for the workspace, which only SNS's signature check verifies.</li>
 *   <li>{@code floci.services.athena.mock=false} runs a query through floci-duck, where the test configuration
 *   otherwise marks it succeeded without running it. {@code AthenaForwardAccessSidecarIntegrationTest} relies on it:
 *   the reads and writes it checks are made only by a query that runs. No other class starts an Athena query.</li>
 * </ul>
 *
 * <p>The namespace never reaches {@code AwsIamHttpDataSourceIntegrationTest}, which starts no
 * container, and the port is the one it already sends to. Neither reaches
 * {@code DynamoDbDataSourceIamIntegrationTest}, which starts no container and sends no HTTP request,
 * so signature validation never reaches it either. {@code EventBridgeAppSyncSidecarIntegrationTest}
 * sends every request through an SDK client, which signs it, so signature validation passes it.
 *
 * <p>A class joins if every setting here is either one it relies on or one that never reaches its
 * requests, and if it signs every request it sends.
 */
public class SidecarIamEnforcementProfile extends SidecarContainersProfile {

    @Override
    public Map<String, String> getConfigOverrides() {
        Map<String, String> overrides = new HashMap<>(containerOverrides());
        overrides.put("floci.services.iam.enforcement-enabled", "true");
        overrides.put("floci.auth.validate-signatures", "true");
        overrides.put("floci.services.athena.mock", "false");
        return overrides;
    }
}
