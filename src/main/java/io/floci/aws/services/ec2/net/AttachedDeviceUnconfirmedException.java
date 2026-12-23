package io.floci.aws.services.ec2.net;

/**
 * An attached interface was not given its device, and Docker doesn't confirm that the namespace holds none and gets
 * none: a connect it didn't answer can still add one.
 */
public final class AttachedDeviceUnconfirmedException extends IllegalStateException {

    public AttachedDeviceUnconfirmedException(String network, RuntimeException failure) {
        super("Docker does not confirm that the namespace is off " + network + ": " + failure.getMessage(), failure);
    }
}
