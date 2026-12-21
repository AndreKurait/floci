package io.floci.aws.core.common;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The vendored REST model, by its key in the routes file, whose routes alone are the operations a REST controller
 * serves. A request the controller is dispatched is matched on that model's routes only, never on another model's of
 * its credential scope, and under IAM enforcement one that matches none of them is refused rather than served
 * unchecked. Amazon Managed Service for Prometheus serves its Prometheus-compatible APIs beneath the workspace paths its
 * control plane's model gives {@code GET} and {@code DELETE} on, so a data-plane path of no API's would otherwise be
 * matched as DescribeWorkspace or DeleteWorkspace.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface IamRouteModel {

    String value();
}
