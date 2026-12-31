package io.floci.aws.services.cloudformation;

/**
 * Whom a StackSet deploys as: with self-managed permissions CloudFormation assumes the administration role in the
 * StackSet's own account, and as it the execution role of the target account.
 *
 * @param stackSetArn           the StackSet the roles are assumed for, or null where none is known
 * @param serviceManaged        whether StackSets makes the roles itself, so that the StackSet names none
 * @param administrationRoleArn the {@code AdministrationRoleARN} of the StackSet, or null for the default role
 * @param executionRoleName     its {@code ExecutionRoleName}, or null for the default role
 * @param roleBoundaryArn       the permissions boundary the roles its instances make carry, which the delegation of
 *                              whoever made or changed the StackSet registers, or null
 */
public record StackSetRoles(String stackSetArn, boolean serviceManaged, String administrationRoleArn,
                            String executionRoleName, String roleBoundaryArn) {

    /** The default roles of self-managed permissions. */
    static final StackSetRoles DEFAULTS = new StackSetRoles(null, false, null, null, null);
}
