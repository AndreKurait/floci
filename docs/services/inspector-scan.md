# Amazon Inspector Scan

**Protocol:** REST JSON

**Endpoint:** `http://localhost:4566`

Floci implements `ScanSbom` so that build and validation pipelines that submit a CycloneDX SBOM to Amazon Inspector can run locally. Floci has no vulnerability database: every scan is a canned **no findings** result. Do not use it to judge whether an SBOM is vulnerable.

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `ScanSbom` | - |
<!-- floci:actions:end -->

## Supported behavior

`ScanSbom` requires an `sbom` JSON document in CycloneDX format and accepts `outputFormat` `INSPECTOR` (the default when omitted), `INSPECTOR_ALT` or `CYCLONE_DX_1_5`. An SBOM may carry up to 5000 components.

Findings are always empty: `vulnerabilities` is an empty array and every count is zero, whatever the SBOM contains.

- `INSPECTOR` and `INSPECTOR_ALT` return a report with exactly three members: `messages` (empty), `vulnerabilities` (empty) and `vulnerability_count` with `critical`, `high`, `medium`, `low` and `other` all `0`. Floci returns the same report for both Inspector formats.
- `CYCLONE_DX_1_5` returns a CycloneDX 1.5 document with `bomFormat`, `specVersion`, a new `serialNumber`, the submitted `components`, an empty `vulnerabilities` array and service-written `metadata`: a `tools.services` entry named `Amazon Inspector Scan SBOM API`, the `amazon:inspector:sbom_scanner:*` count properties (all `"0"`) and the scan `timestamp`. As on AWS, the submitted `version` and `metadata` are not returned, and any vulnerabilities in the submitted document are dropped.

AWS also returns per-component `messages` (for example, a component it skipped) and adds properties to components. Floci does not model these.

The scan keeps no state.

## AWS-compatible failures

All failures are `ValidationException` (HTTP 400) with `message`, `reason` and `fields`.

| Condition | Message | Reason |
|---|---|---|
| `bomFormat` missing or not `CycloneDX` (for example, an SPDX document) | `Input SBOM failed validation: Invalid value for "bomFormat"` | `UNSUPPORTED_SBOM_TYPE` |
| More than 5000 components | `Input SBOM failed validation: Max number of components exceeded (5000)` | `FIELD_VALIDATION_FAILED` |
| `sbom` missing | `sbom is required.` | `FIELD_VALIDATION_FAILED` |
| `sbom` not a JSON object | `sbom must be a CycloneDX 1.5 JSON document.` | `CANNOT_PARSE` |
| `outputFormat` outside the modeled values | `outputFormat must be one of CYCLONE_DX_1_5, INSPECTOR, INSPECTOR_ALT.` | `FIELD_VALIDATION_FAILED` |

The two SBOM messages match AWS. The `reason` values are chosen from the modeled `ValidationExceptionReason` enum.

AWS also models internal, throttling and access-denied failures. Floci does not synthesize provider-side failures without a local triggering condition.

See the [Amazon Inspector Scan API Reference](https://docs.aws.amazon.com/inspector/v2/APIReference/API_Operations_Inspector_Scan.html).

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_INSPECTOR_SCAN_ENABLED` | `true` | Enable or disable Amazon Inspector Scan |
