package io.floci.aws.services.opensearch;

import io.floci.aws.services.opensearch.model.Domain;

/**
 * Clients of domains that Floci itself runs for another service, such as the exporter beside a managed Prometheus
 * collector, each known by the address its requests come from. A domain's host asks, for each of their requests,
 * whether the client may reach the domain, before the domain's access policy decides on it as on anyone's.
 */
public interface OpenSearchDomainClients {

    /** Whether one of these clients has {@code address}, an IP literal, and reads {@code domainArn}. Never blocks. */
    boolean holds(String domainArn, String address);

    /** Whether the client at {@code address} may reach {@code domain} as things stand now. May block. */
    boolean mayReach(Domain domain, String address);

    /** The domain answered a request of the client at {@code address} with {@code status}, 401 or 403. Never blocks. */
    void refused(Domain domain, String address, int status);
}
