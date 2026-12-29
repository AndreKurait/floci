package io.floci.aws.services.eventbridge;

import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.eventbridge.model.ConnectionAuthorizationType;
import software.amazon.awssdk.services.eventbridge.model.ResourceNotFoundException;

/**
 * The requests that give an event bus, an archive or a connection a customer managed key, each on the one called
 * {@code name}, for the classes that test what is asked for the key.
 */
enum EventBridgeKeyRequest {

    CREATE_EVENT_BUS, UPDATE_EVENT_BUS, CREATE_ARCHIVE, UPDATE_ARCHIVE, CREATE_CONNECTION, UPDATE_CONNECTION;

    /** Makes the event bus an archive is of and, for an update, what it changes, which has no key. */
    void prepare(EventBridgeClient root, String name) {
        if (this == CREATE_ARCHIVE || this == UPDATE_ARCHIVE) {
            root.createEventBus(create -> create.name(source(name)));
        }
        switch (this) {
            case UPDATE_EVENT_BUS -> CREATE_EVENT_BUS.send(root, name, null);
            case UPDATE_ARCHIVE -> CREATE_ARCHIVE.send(root, name, null);
            case UPDATE_CONNECTION -> CREATE_CONNECTION.send(root, name, null);
            default -> { }
        }
    }

    void send(EventBridgeClient client, String name, String key) {
        switch (this) {
            case CREATE_EVENT_BUS -> client.createEventBus(create -> create.name(name).kmsKeyIdentifier(key));
            case UPDATE_EVENT_BUS -> client.updateEventBus(update -> update.name(name).kmsKeyIdentifier(key));
            case CREATE_ARCHIVE -> client.createArchive(create -> create.archiveName(name).kmsKeyIdentifier(key)
                    .eventSourceArn(client.describeEventBus(bus -> bus.name(source(name))).arn()));
            case UPDATE_ARCHIVE -> client.updateArchive(update -> update.archiveName(name).kmsKeyIdentifier(key));
            case CREATE_CONNECTION -> client.createConnection(create -> create.name(name).kmsKeyIdentifier(key)
                    .authorizationType(ConnectionAuthorizationType.API_KEY).authParameters(given -> given
                            .apiKeyAuthParameters(apiKey -> apiKey.apiKeyName("x-orders").apiKeyValue("not-a-key"))));
            case UPDATE_CONNECTION -> client.updateConnection(update -> update.name(name).kmsKeyIdentifier(key));
        }
    }

    /** Whether there is what the request makes or changes. */
    boolean isMade(EventBridgeClient root, String name) {
        try {
            keyOf(root, name);
            return true;
        } catch (ResourceNotFoundException absent) {
            return false;
        }
    }

    /** The key of what the request makes or changes, null for none. */
    String keyOf(EventBridgeClient root, String name) {
        return switch (this) {
            case CREATE_EVENT_BUS, UPDATE_EVENT_BUS -> root.describeEventBus(read -> read.name(name))
                    .kmsKeyIdentifier();
            case CREATE_ARCHIVE, UPDATE_ARCHIVE -> root.describeArchive(read -> read.archiveName(name))
                    .kmsKeyIdentifier();
            case CREATE_CONNECTION, UPDATE_CONNECTION -> root.describeConnection(read -> read.name(name))
                    .kmsKeyIdentifier();
        };
    }

    /** What the encryption context of the key's requests holds: the ARN of the event bus, or a connection's secret. */
    String encrypts(String account, String name) {
        return switch (this) {
            case CREATE_EVENT_BUS, UPDATE_EVENT_BUS -> "arn:aws:events:us-east-1:" + account + ":event-bus/" + name;
            case CREATE_ARCHIVE, UPDATE_ARCHIVE -> "arn:aws:events:us-east-1:" + account + ":event-bus/"
                    + source(name);
            case CREATE_CONNECTION, UPDATE_CONNECTION -> "arn:aws:secretsmanager:us-east-1:" + account
                    + ":secret:events!connection/" + name + "/*";
        };
    }

    /** Deletes everything these requests made in the account. */
    static void deleteAll(EventBridgeClient root) {
        root.listArchives(all -> { }).archives().forEach(archive ->
                root.deleteArchive(delete -> delete.archiveName(archive.archiveName())));
        root.listConnections(all -> { }).connections().forEach(connection ->
                root.deleteConnection(delete -> delete.name(connection.name())));
        root.listEventBuses(all -> { }).eventBuses().stream().filter(bus -> !"default".equals(bus.name()))
                .forEach(bus -> root.deleteEventBus(delete -> delete.name(bus.name())));
    }

    private static String source(String name) {
        return name + "-source";
    }
}
