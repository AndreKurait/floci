package io.floci.aws.config;

import io.floci.aws.testutil.LogCapture;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.vertx.http.runtime.ProxyConfig;
import io.smallrye.config.EnvConfigSource;
import io.smallrye.config.SmallRyeConfigBuilder;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ForwardedHeadersWarningTest {

    private static final String FORWARDING = "QUARKUS_HTTP_PROXY_PROXY_ADDRESS_FORWARDING";
    private static final String TRUSTED_PROXIES = "QUARKUS_HTTP_PROXY_TRUSTED_PROXIES";

    @Test
    void warnsOnceWhenForwardingIsOnAndNoProxyIsNamed() {
        List<String> warnings = warnings(Map.of(FORWARDING, "true", "QUARKUS_HTTP_PROXY_ALLOW_FORWARDED", "true"));

        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.getFirst().contains("QUARKUS_HTTP_PROXY_TRUSTED_PROXIES"), warnings.toString());
    }

    @Test
    void warnsWhenTheListOfProxiesIsEmpty() {
        assertEquals(1, warnings(Map.of(FORWARDING, "true", TRUSTED_PROXIES, "")).size());
    }

    @Test
    void staysQuietWhenAProxyIsNamedByItsAddress() {
        assertEquals(List.of(), warnings(Map.of(FORWARDING, "true", TRUSTED_PROXIES, "192.0.2.1,198.51.100.0/24")));
    }

    @Test
    void staysQuietWhenAProxyIsNamedByItsCertificate() {
        assertEquals(List.of(), warnings(Map.of(FORWARDING, "true",
                "QUARKUS_HTTP_PROXY_TRUSTED_PROXY_0__SUBJECT_DN", "CN=proxy")));
    }

    @Test
    void staysQuietWhenForwardingIsOff() {
        assertEquals(List.of(), warnings(Map.of()));
        assertEquals(List.of(), warnings(Map.of("QUARKUS_HTTP_PROXY_ALLOW_FORWARDED", "true")));
    }

    private static List<String> warnings(Map<String, String> environment) {
        ProxyConfig proxy = new SmallRyeConfigBuilder().addDefaultInterceptors()
                .withMapping(ProxyConfig.class, "quarkus.http.proxy")
                .withSources(new EnvConfigSource(environment, 300))
                .build().getConfigMapping(ProxyConfig.class, "quarkus.http.proxy");
        return LogCapture.warnings(LogCapture.captureFromThisThread(ForwardedHeadersWarning.class,
                () -> new ForwardedHeadersWarning(proxy).onStart(new StartupEvent())));
    }
}
