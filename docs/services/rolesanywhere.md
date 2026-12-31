# IAM Roles Anywhere

**Protocol:** REST JSON
**Endpoint:** `http://localhost:4566` (SigV4 service `rolesanywhere`)

Floci emulates the IAM Roles Anywhere control plane (API version `2018-05-10`): trust anchors,
profiles, attribute mappings, certificate revocation lists (CRLs), subjects, notification
settings, and tagging. Resources are persisted and isolated by account and region.

It also serves `CreateSession`, the data plane call that the
[credential helper](https://github.com/aws/rolesanywhere-credential-helper) signs with the private key of
an X.509 certificate.

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `CreateSession` | - |
| `CreateTrustAnchor` | - |
| `GetTrustAnchor` | - |
| `UpdateTrustAnchor` | - |
| `DeleteTrustAnchor` | - |
| `EnableTrustAnchor` | - |
| `DisableTrustAnchor` | - |
| `ListTrustAnchors` | - |
| `PutNotificationSettings` | - |
| `ResetNotificationSettings` | - |
| `CreateProfile` | - |
| `GetProfile` | - |
| `UpdateProfile` | - |
| `DeleteProfile` | - |
| `EnableProfile` | - |
| `DisableProfile` | - |
| `ListProfiles` | - |
| `PutAttributeMapping` | - |
| `DeleteAttributeMapping` | - |
| `ImportCrl` | - |
| `GetCrl` | - |
| `UpdateCrl` | - |
| `DeleteCrl` | - |
| `EnableCrl` | - |
| `DisableCrl` | - |
| `ListCrls` | - |
| `GetSubject` | - |
| `ListSubjects` | - |
| `ListTagsForResource` | - |
| `TagResource` | - |
| `UntagResource` | - |
<!-- floci:actions:end -->

## CreateSession

Point the credential helper at Floci with `--endpoint`:

```bash
aws_signing_helper credential-process \
  --endpoint http://localhost:4566 --region us-east-1 \
  --certificate client.pem --private-key client-key.pem \
  --trust-anchor-arn "$TRUST_ANCHOR_ARN" --profile-arn "$PROFILE_ARN" --role-arn "$ROLE_ARN"
```

Floci checks a request in this order, and refuses it with `AccessDeniedException` where nothing else is named:

1. **Signature.** SigV4 with an RSA, EC or ML-DSA key, checked with the certificate in `X-Amz-X509`, not more than
   15 minutes from Floci's clock. This and every check below run whether or not signature validation and IAM
   enforcement are on.
2. **Trust anchor.** It exists (`ResourceNotFoundException`), is enabled, and is in the Region the request is
   signed for. The session belongs to its account.
3. **Certificate.** X.509v3, not a CA, with the Digital Signature key usage, a subject and a SHA-256 or stronger
   signature. Its path, through the certificates in `X-Amz-X509-Chain`, ends at a certificate of the bundle that is
   valid now and has `CA:true` and the Certificate Sign key usage.
4. **Revocation.** No certificate of the path is in an enabled CRL that the trust anchor holds and that the
   certificate's own issuer signed. As on AWS, the CRL's `nextUpdate` is not read. When the trust anchor sets
   `crlDpRevocationEnabled`, no certificate below the trust anchor names a CRL distribution point that AWS checks: an
   HTTP or HTTPS URL without a CRL issuer. Floci downloads no CRL, and AWS refuses a certificate whose CRL
   [it can't obtain](https://docs.aws.amazon.com/rolesanywhere/latest/userguide/trust-model.html).
5. **Profile.** It exists (`ResourceNotFoundException`), is enabled, and lists the role.
6. **Role.** It is in the trust anchor's account, as [AWS asks](https://docs.aws.amazon.com/rolesanywhere/latest/userguide/introduction.html).
   Its trust policy allows `rolesanywhere.amazonaws.com` to call `sts:AssumeRole`, `sts:SetSourceIdentity` and
   `sts:TagSession`. Conditions can read `aws:SourceArn`, `aws:SourceAccount` and `sts:RoleSessionName`. The session is
   not longer than the role's `MaxSessionDuration`.

The session lasts for the shorter of the profile's and the request's `durationSeconds`, and carries the profile's
session policy and managed policies. The certificate is recorded on the subject that `ListSubjects` and `GetSubject`
return.

Floci logs why it refused a certificate or a role, as the answer does not say.

## CloudFormation

A stack makes `AWS::RolesAnywhere::TrustAnchor`, `AWS::RolesAnywhere::Profile` and `AWS::RolesAnywhere::CRL`. `Ref`
returns the ID. An update changes the resource in place, only another `RequireInstanceProperties` makes another profile,
and a rollback puts back what the update found.

- A setting that the template drops stays as it is. Mappings that it drops from `AttributeMappings` are deleted, and
  settings that it drops from `NotificationSettings` are reset to the default.
- `CrlData` is the CRL as PEM or in Base64. AWS does not say which of the two it takes.
- The API has no request that gives a CRL another trust anchor, so an update with another `TrustAnchorArn` fails. AWS
  documents such an update as one without interruption and does not say what it does.

With IAM enforcement on, the stack's caller needs the action of each request on the ARN of the resource, and
`iam:PassRole` for each role of a profile when it is created or changed.

## Limitations

- `CreateTrustAnchor` only checks that a bundle is PEM certificates, and `ImportCrl` only that a CRL is base64. What
  AWS refuses there (a certificate that is not a CA, data that is not a CRL) shows at `CreateSession`: the certificate
  is not trusted, and the CRL refuses every session of its trust anchor while it is enabled.
- `requireInstanceProperties` is stored without effect, as AWS documents it as unused.
- A trust anchor with an `AWS_ACM_PCA` source authenticates no certificate: Floci does not read the certificate of an
  [AWS Private CA](acm-pca.md) for it.
- AWS publishes no error for some refusals, such as a bad signature, a disabled trust anchor or an expired
  certificate. The messages for those are Floci's own.
- A session has no session tags. AWS maps the certificate's subject, issuer and alternative names
  [into them](https://docs.aws.amazon.com/rolesanywhere/latest/userguide/attribute-mapping.html), and Floci does not
  know which. An Allow with a condition on `aws:PrincipalTag/x509Subject/CN`, or on another name under `x509Subject/`,
  `x509Issuer/` or `x509SAN/`, does not apply and a Deny does, whatever the operator, in every request of the session.
  In the role's trust policy the same holds for these names under `aws:RequestTag/` and for `aws:TagKeys`. Attribute
  mappings are stored and reported without effect, and a new profile starts with none, where AWS gives it default ones.
- A session does not have the certificate's identity in the
  [`aws:OriginIdentity` condition keys](https://docs.aws.amazon.com/rolesanywhere/latest/APIReference/API_TipConfiguration.html)
  that AWS adds where the profile's `tipConfiguration` is `ENABLED`. With such a profile, an Allow with a condition on
  one of them does not apply and a Deny does, in the role's trust policy, in every request of the session and in those
  of a session it opens with `AssumeRole` or `AssumeRoot` in its own account or organization. AWS
  [issues no session](https://docs.aws.amazon.com/rolesanywhere/latest/userguide/trusted-identity-propagation.html)
  for a certificate without a value for the propagated subject, or with one it does not take. Floci does.
- A session has no source identity, and `CreateSession` returns no `sourceIdentity`. AWS makes one from the
  certificate by its
  [source identity rules](https://docs.aws.amazon.com/rolesanywhere/latest/userguide/trust-model.html). In the role's
  trust policy, an Allow with a condition on `sts:SourceIdentity` does not apply and a Deny does, whatever the operator.
  The same holds for `aws:SourceIdentity` in every request of the session, of one it assumes and of one it opens with
  `AssumeRoot`. Assuming a role with the session needs `sts:SetSourceIdentity`, and cannot name a `SourceIdentity`.
- A `trustAnchorId` is checked against the UUID part of the model's pattern only. AWS checks and quotes the
  whole pattern, which also allows an ARN or an alias around the UUID. Reading those forms needs the IAM tables,
  so an ARN or alias in `trustAnchorId` is refused as an invalid ID for now.
- Aliases of trust anchors and CRLs are reported as `alias/trust-anchor/<name>` and `alias/crl/<name>`, as the
  profile alias is `alias/profile/<name>`. Floci does not download CRLs from a certificate's
  distribution points: only imported CRLs revoke, and a trust anchor with `crlDpRevocationEnabled` refuses a certificate
  that names one.
- Default notification settings (`CA_CERTIFICATE_EXPIRY` and `END_ENTITY_CERTIFICATE_EXPIRY`,
  threshold `45`, channel `ALL`) are initialized on each trust anchor with `configuredBy` set to
  the `rolesanywhere` service principal. Custom settings record the caller's account ID.
