package io.floci.aws.services.eventbridgev2;

/** The checks the bus calls of the tests take, for the tests that are not about the KMS permissions they need. */
public final class EventBusV2TestChecks {

    /** Decides nothing: a test of a bus call, not of the permissions the call needs. */
    public static final EventBusV2KeyAuthorizer.Checks UNCHECKED = new EventBusV2KeyAuthorizer.Checks() {
        @Override
        public void create(String keyIdentifier, String busArn) {
        }

        @Override
        public void update(String currentKey, String newKey, String busArn) {
        }

        @Override
        public void publish(String keyIdentifier, String busArn) {
        }

        @Override
        public void subscriber(String keyIdentifier, String busArn) {
        }
    };

    private EventBusV2TestChecks() {
    }
}
