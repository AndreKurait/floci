package io.floci.aws.services.amplify;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.amplify.model.App;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.container.ContainerRequestContext;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AmplifySiteFilterTest {

    @Test
    @SuppressWarnings("unchecked")
    void visitThatGen3TookStaysWithGen3() {
        Instance<AmplifyService> amplify = mock(Instance.class);
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        when(request.getHeaderString("Host")).thenReturn("www.shop.test");
        when(request.getProperty(AmplifySiteFilter.ROUTED_PROPERTY)).thenReturn(Boolean.TRUE);

        new AmplifySiteFilter(amplify, mock(Instance.class), mock(CurrentVertxRequest.class)).filter(request);

        verifyNoInteractions(amplify);
        verify(request, never()).setRequestUri(any());
    }

    /** The wildcard of a domain {@code floci.io} covers it too. */
    @Test
    @SuppressWarnings("unchecked")
    void requestToFlocisOwnNameStaysWithTheApi() {
        AmplifyService service = mock(AmplifyService.class);
        when(service.hostedApp("localhost.floci.io:4566")).thenReturn(Optional.of(
                new AmplifyService.HostedApp("000000000000", "us-east-1", new App(), "main", null)));
        Instance<AmplifyService> amplify = mock(Instance.class);
        when(amplify.get()).thenReturn(service);
        EmulatorConfig settings = mock(EmulatorConfig.class);
        when(settings.hostname()).thenReturn(Optional.empty());
        when(settings.baseUrl()).thenReturn("http://floci:4566");
        EmulatorConfig.DnsConfig dns = mock(EmulatorConfig.DnsConfig.class);
        when(settings.dns()).thenReturn(dns);
        Instance<EmulatorConfig> config = mock(Instance.class);
        when(config.get()).thenReturn(settings);
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        when(request.getHeaderString("Host")).thenReturn("localhost.floci.io:4566");

        new AmplifySiteFilter(amplify, config, mock(CurrentVertxRequest.class)).filter(request);

        verify(request, never()).setRequestUri(any());
    }
}
