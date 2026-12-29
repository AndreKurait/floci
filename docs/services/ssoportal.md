# AWS IAM Identity Center Access Portal

**Protocol:** REST JSON

**Endpoint:** `http://localhost:4566`

Floci emulates the IAM Identity Center access portal API used by authenticated workforce users to discover their assigned AWS accounts and roles and obtain local role credentials.

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `ListAccounts` | Lists the AWS accounts effectively assigned to the user represented by the OIDC access token, including assignments inherited through Identity Store groups. |
| `ListAccountRoles` | Lists permission-set role names effectively assigned to the authenticated user for a specified AWS account. |
| `GetRoleCredentials` | Returns registered Floci IAM temporary credentials for an account role assigned to the authenticated user. |
| `Logout` | Invalidates the current IAM Identity Center access and refresh token pair while leaving already issued IAM role credentials valid until their own expiration. |
<!-- floci:actions:end -->

`ListAccounts` accepts the bearer token in the AWS-compatible `x-amz-sso_bearer_token` header and supports the documented `max_result` and `next_token` query parameters. The access token must have been completed through Floci's local OIDC authorization flow with a user principal. Direct user assignments and group assignments are resolved from SSO Admin and Identity Store state. Account names and email addresses are populated from Organizations when that account exists in the owning organization; these fields are optional in the AWS `AccountInfo` model.

`ListAccountRoles` accepts `account_id`, `max_result`, and `next_token` exactly as the AWS Portal API documents. Each effective SSO Admin permission-set assignment is exposed using the permission set's friendly name as `roleName`, with duplicate direct/group paths collapsed.

`GetRoleCredentials` validates that the requested permission-set name is effectively assigned to the authenticated user for the requested account. It returns AWS-shaped `ASIA...` temporary credentials, registers the session with Floci IAM so those credentials route subsequent signed requests to the target account, and uses the provisioned role session duration for the expiration timestamp. AWS returns this expiration as Unix epoch milliseconds. With IAM enforcement on, the credentials end with the role: once the user's account has no assignment of the permission set left, which deletes the role, they are refused as [those of any deleted role](iam.md#bypass-rules).

The session uses the real IAM role created when SSO Admin provisioned the permission set or
created its account assignment. With IAM enforcement enabled, that role's policies and
permissions boundary govern subsequent requests. Permission-set edits do not change the
role's permissions or session duration until reprovisioning succeeds. A stale provisioned
copy remains usable; a missing role or legacy provisioning record without a role requires
explicit reprovisioning before credentials are issued.

These three operations need a token with the scope `sso:account:access` and answer any other with `UnauthorizedException`. An application gets the scope from `PutApplicationAccessScope`, as AWS [describes](https://docs.aws.amazon.com/singlesignon/latest/userguide/enable-account-access-customer-managed-apps.html), and asks for it in `CreateTokenWithIAM`, or leaves `scope` out. A public client names it in `RegisterClient`; one registered with no scopes at all, as the AWS CLI registers itself for a profile without an `sso-session`, is not restricted.

`Logout` invalidates the current server-side OIDC access and refresh token pair and returns an empty HTTP 200 response. Refresh exchanges rotate the stored token pair so an older refresh token cannot recreate a session after logout. As AWS documents, IAM role credentials already returned by `GetRoleCredentials` are independent and remain usable until their configured expiration.

A user who is disabled (`UserStatus` `DISABLED`, or `active` `false` over SCIM) or deleted loses the portal at once, as AWS [describes](https://docs.aws.amazon.com/singlesignon/latest/userguide/authconcept.html): their access token is refused with `UnauthorizedException`, they cannot sign in or refresh a token, and an identity context issued for them is not accepted. Role credentials they already have go on until they expire. A disabled user who is enabled again has access again.

Portal errors use the AWS service exception names such as `UnauthorizedException` and `InvalidRequestException`, rather than the OAuth error envelope used by the OIDC API.

See the [IAM Identity Center Access Portal API Reference](https://docs.aws.amazon.com/singlesignon/latest/PortalAPIReference/Welcome.html).

## Configuration

The access portal shares IAM Identity Center's `sso` namespace and the SSO Admin enablement flag.

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_SSOADMIN_ENABLED` | `true` | Enable or disable the IAM Identity Center `sso` namespace, including access portal routes |
