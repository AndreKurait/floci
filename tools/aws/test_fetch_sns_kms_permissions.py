"""Tests for fetch_sns_kms_permissions.py: what AWS's Amazon SNS pages say a publisher to an encrypted topic needs of AWS KMS."""
import pytest

import fetch_sns_kms_permissions as f

PUBLISHER_POLICY = """<pre class="programlisting"><code class="code">{
  "Version": "2012-10-17",
  "Statement": [{
    "Effect": "Allow",
    "Action": ["kms:GenerateDataKey*", "kms:Decrypt"],
    "Resource": "arn:aws:kms:us-east-2:123456789012:key/1234abcd-12ab-34cd-56ef-1234567890ab"
  }, {
    "Effect": "Allow",
    "Action": "sns:Publish",
    "Resource": "arn:aws:sns:*:123456789012:MyTopic"
  }]
}</code></pre>"""
EVENT_SOURCE_POLICY = """<pre class="programlisting"><code class="code">{
  "Version": "2012-10-17",
  "Statement": [{
    "Effect": "Allow",
    "Principal": {"Service": "service.amazonaws.com"},
    "Action": ["kms:GenerateDataKey*", "kms:Decrypt"],
    "Resource": "*"
  }]
}</code></pre>"""
KEY_MANAGEMENT = f"""<div id="main-col-body">
<p>The publisher must have the <code class="code">kms:GenerateDataKey*</code> and <code class="code">kms:Decrypt</code>
permissions for the AWS KMS key.</p>
{PUBLISHER_POLICY}
<p>To allow the AWS service to have the <code class="code">kms:GenerateDataKey*</code> and
<code class="code">kms:Decrypt</code> permissions, add the following statement to the KMS policy.</p>
{EVENT_SOURCE_POLICY}
<table><thead><tr><th>Event source</th><th>Service principal</th></tr></thead>
<tr><td>Amazon CloudWatch Events</td><td><code class="code">events.amazonaws.com</code></td></tr>
<tr><td>Amazon Simple Storage Service</td><td><code class="code">s3.amazonaws.com</code></td></tr>
<tr><td>AWS Systems Manager Incident Manager</td><td><code class="code">ssm-incidents.amazonaws.com</code>;
<code class="code">ssm-contacts.amazonaws.com</code></td></tr></table>
<p>Some Amazon SNS event sources require you to provide an IAM role (rather than the service principal) in the AWS KMS
key policy:</p>
<ul><li><p>Amazon EC2 Auto Scaling</p></li><li><p>AWS CodePipeline</p></li></ul>
<p>Adding the aws:SourceAccount, aws:SourceArn, and aws:SourceOrgID to a AWS KMS policy is not supported for
EventBridge-to-encrypted topics.</p>
<p>D is the data key reuse period (in seconds&#8212;Amazon SNS reuses a data key for up to 5 minutes).</p>
<p>P is the number of publishing principals that send to the Amazon SNS topic.</p>
<dl><dt><span class="term"><b>KMSAccessDeniedException</b></span></dt><dd><p>The ciphertext references a key that
doesn't exist or that you don't have access to.</p><p>HTTP Status Code: 400</p></dd>
<dt><span class="term"><b>KMSDisabledException</b></span></dt><dd><p>The key isn't enabled.</p><p>HTTP Status Code: 400</p></dd>
<dt><span class="term"><b>KMSInvalidStateException</b></span></dt><dd><p>The state isn't valid.</p><p>HTTP Status Code: 400</p></dd>
<dt><span class="term"><b>KMSNotFoundException</b></span></dt><dd><p>It can't be found.</p><p>HTTP Status Code: 400</p></dd>
<dt><span class="term"><b>KMSOptInRequired</b></span></dt><dd><p>Needs a subscription.</p><p>HTTP Status Code: 403</p></dd>
<dt><span class="term"><b>KMSThrottlingException</b></span></dt><dd><p>Throttled.</p><p>HTTP Status Code: 400</p></dd></dl>
</div>"""
ENCRYPTION = """<div id="main-col-body">
<p>All requests to topics with SSE enabled must use HTTPS and Signature Version 4.</p>
<p>Amazon SNS only supports symmetric encryption KMS keys. You can't use an asymmetric key.</p>
<ul><li><p>A message is encrypted only if it is sent after the encryption of a topic is enabled. Amazon SNS doesn't
encrypt backlogged messages.</p></li><li><p>Any encrypted message remains encrypted even if the encryption of its topic is
disabled.</p></li></ul>
<p>While the alias of the AWS managed AWS KMS for Amazon SNS is always alias/aws/sns, the key ARN differs per account.</p>
</div>"""


def api_page(suffix: str = "") -> str:
    """An API page listing the six KMS errors, each name followed by `suffix`."""
    errors = {"KMSAccessDenied": 400, "KMSDisabled": 400, "KMSInvalidState": 400, "KMSNotFound": 400,
              "KMSOptInRequired": 403, "KMSThrottling": 400}
    return '<div id="main-col-body"><dl>' + "".join(
        f'<dt><span class="term"><b>{name}{suffix}</b></span></dt><dd><p>{name} text.</p>'
        f'<p>HTTP Status Code: {status}</p></dd>' for name, status in errors.items()) + "</dl></div>"


PAGES = {f.KEY_MANAGEMENT: KEY_MANAGEMENT, f.ENCRYPTION: ENCRYPTION, f.PUBLISH_API: api_page(),
         f.PUBLISH_BATCH_API: api_page()}


def test_what_a_publisher_needs_is_read() -> None:
    producer = f.producer(KEY_MANAGEMENT)
    assert producer["needed"] == ["kms:GenerateDataKey*", "kms:Decrypt"]
    assert producer["example"] == {"actions": ["kms:GenerateDataKey*", "kms:Decrypt"], "alsoAllows": ["sns:Publish"]}


def test_a_publisher_page_in_another_wording_or_without_its_example_is_refused() -> None:
    with pytest.raises(ValueError, match="what a publisher needs of AWS KMS"):
        f.producer(KEY_MANAGEMENT.replace("The publisher must have", "The publisher should have"))
    with pytest.raises(ValueError, match="one example policy allowing a publisher"):
        f.producer(KEY_MANAGEMENT.replace('"kms:GenerateDataKey*", "kms:Decrypt"]', '"kms:Decrypt"]', 1))
    with pytest.raises(ValueError, match="one example policy allowing a publisher"):
        f.producer(KEY_MANAGEMENT.replace('"sns:Publish"', '"sns:Subscribe"'))


def test_the_event_sources_and_what_their_statement_allows_are_read() -> None:
    sources = f.event_sources(KEY_MANAGEMENT)
    assert sources["actions"] == ["kms:GenerateDataKey*", "kms:Decrypt"]
    assert sources["sources"] == {"AWS Systems Manager Incident Manager": ["ssm-incidents.amazonaws.com",
                                                                            "ssm-contacts.amazonaws.com"],
                                  "Amazon CloudWatch Events": ["events.amazonaws.com"],
                                  "Amazon Simple Storage Service": ["s3.amazonaws.com"]}
    assert sources["roleSources"] == ["Amazon EC2 Auto Scaling", "AWS CodePipeline"]
    assert sources["eventBridgeWithout"]["conditionKeys"] == ["aws:SourceAccount", "aws:SourceArn", "aws:SourceOrgID"]


def test_an_event_source_page_that_changed_is_refused() -> None:
    with pytest.raises(ValueError, match="what an AWS service publishing to a topic needs of AWS KMS"):
        f.event_sources(KEY_MANAGEMENT.replace("To allow the AWS service", "To let the AWS service"))
    with pytest.raises(ValueError, match="allowing an event source's service principal"):
        f.event_sources(KEY_MANAGEMENT.replace("service.amazonaws.com", "other.amazonaws.com"))
    with pytest.raises(ValueError, match="no longer lists the services"):
        f.event_sources(KEY_MANAGEMENT.replace("<tr><td>", "<tr><th>").replace("</td></tr>", "</th></tr>"))
    with pytest.raises(ValueError, match="which event sources name an IAM role"):
        f.event_sources(KEY_MANAGEMENT.replace("Some Amazon SNS event sources", "Some event sources"))
    with pytest.raises(ValueError, match="which condition keys EventBridge cannot be given"):
        f.event_sources(KEY_MANAGEMENT.replace("is not supported for", "is supported for"))


def test_the_reuse_period_is_read() -> None:
    reuse = f.reuse(KEY_MANAGEMENT)
    assert reuse["upToMinutes"] == 5
    assert reuse["perPublishingPrincipal"].startswith("P is the number of publishing principals")
    with pytest.raises(ValueError, match="how long Amazon SNS reuses a data key"):
        f.reuse(KEY_MANAGEMENT.replace("for up to 5 minutes", "for 5 minutes"))
    with pytest.raises(ValueError, match="per publishing principal"):
        f.reuse(KEY_MANAGEMENT.replace("number of publishing principals", "number of principals"))


def test_what_an_encrypted_topic_takes_is_read() -> None:
    said = f.encryption(ENCRYPTION)
    assert said["signatureVersion4"].startswith("All requests to topics with SSE enabled")
    assert said["managedKeyAlias"] == "alias/aws/sns"
    assert said["sentAfter"].startswith("A message is encrypted only if it is sent after")
    assert said["remains"].startswith("Any encrypted message remains encrypted")


def test_an_encryption_page_in_another_wording_is_refused() -> None:
    with pytest.raises(ValueError, match="Signature Version 4 requests"):
        f.encryption(ENCRYPTION.replace("must use HTTPS", "should use HTTPS"))
    with pytest.raises(ValueError, match="alias of the AWS managed key"):
        f.encryption(ENCRYPTION.replace("alias/aws/sns", "alias/aws/other"))
    with pytest.raises(ValueError, match="only symmetric encryption KMS keys"):
        f.encryption(ENCRYPTION.replace("only supports", "supports"))
    with pytest.raises(ValueError, match="stays encrypted"):
        f.encryption(ENCRYPTION.replace("remains encrypted", "is decrypted"))


def test_the_errors_of_both_operations_and_the_guide_are_read() -> None:
    said = f.errors(PAGES)
    assert sorted(said["Publish"]) == sorted(f.KMS_ERROR_NAMES)
    assert said["Publish"]["KMSAccessDenied"]["httpStatus"] == 400
    assert said["PublishBatch"]["KMSOptInRequired"]["httpStatus"] == 403
    assert sorted(said["guide"]) == sorted(f.KMS_ERROR_NAMES)


def test_errors_that_disagree_or_are_missing_are_refused() -> None:
    with pytest.raises(ValueError, match="lists the AWS KMS errors"):
        f.errors({**PAGES, f.PUBLISH_API: api_page().replace("KMSThrottling", "Throttling")})
    with pytest.raises(ValueError, match="different HTTP statuses"):
        f.errors({**PAGES, f.PUBLISH_BATCH_API: api_page().replace("HTTP Status Code: 403", "HTTP Status Code: 400")})
    with pytest.raises(ValueError, match="a description and an HTTP status"):
        f.errors({**PAGES, f.PUBLISH_API: api_page().replace("HTTP Status Code: 400", "Status: 400")})


def test_a_page_that_no_longer_says_something_is_stale() -> None:
    built = f.build(PAGES)
    assert f.stale(built, PAGES) is False
    changed = {**PAGES, f.KEY_MANAGEMENT: KEY_MANAGEMENT.replace("up to 5 minutes", "up to 10 minutes")}
    assert f.stale(built, changed) is True
