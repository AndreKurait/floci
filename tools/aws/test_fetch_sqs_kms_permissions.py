"""Tests for fetch_sqs_kms_permissions.py: what AWS's Amazon SQS pages say a caller of an encrypted queue needs of AWS KMS."""
import pytest

import fetch_sqs_kms_permissions as f

EVENT_SOURCE_POLICY = """<pre class="programlisting"><code class="code">{
  "Version":"2012-10-17",
  "Statement": [ {
    "Effect": "Allow",
    "Principal": { "Service": "<code class="replaceable">service</code>.amazonaws.com" },
    "Action": [ "kms:Decrypt", "kms:GenerateDataKey" ],
    "Resource": "*"
  }]
}</code></pre>"""
KEY_MANAGEMENT = f"""<div id="main-col-body">
<p>When changing the KMS key for encrypting your Amazon SQS messages, be aware that existing messages encrypted with
the old KMS key will remain encrypted with that key. To decrypt these messages, you must retain the old KMS key and
ensure that its key policy grants Amazon SQS the permissions for <code class="code">kms:Decrypt</code> and
<code class="code">kms:GenerateDataKey</code>. After updating to a new KMS key, process the old messages.</p>
{EVENT_SOURCE_POLICY}
<p>Replace "service" in the above example with the <em>Service name</em> of the event source.</p>
<table><thead><tr><th>Event source</th><th>Service name</th></tr></thead>
<tr><td><a href="x">Amazon CloudWatch Events</a></td><td><code class="code">events.amazonaws.com</code></td></tr>
<tr><td><a href="y">Amazon S3 event notifications</a></td><td><code class="code">s3.amazonaws.com</code></td></tr>
<tr><td><a href="z">Amazon SNS topic subscriptions</a></td><td><code class="code">sns.amazonaws.com</code></td></tr></table>
<p>When the data key reuse period expires, the producer's next call to <code class="code">SendMessage</code> or
<code class="code">SendMessageBatch</code> also triggers calls to <code class="code">kms:Decrypt</code> and
<code class="code">kms:GenerateDataKey</code>. The call to <code class="code">kms:Decrypt</code> is to verify the integrity
of the new data key before using it. Therefore, the producer must have the <code class="code">kms:Decrypt</code> and
<code class="code">kms:GenerateDataKey</code> permissions for the KMS key.</p>
<p>When the data key reuse period expires, the consumer's next call to <code class="code">ReceiveMessage</code> also
triggers a call to <code class="code">kms:Decrypt</code>, to verify the integrity of the new data key before using it.
Therefore, the consumer must have the <code class="code">kms:Decrypt</code> permission for any KMS key that is used to
encrypt the messages in the specified queue. If the queue acts as a <a href="d">dead-letter queue</a>, the consumer must
also have the <code class="code">kms:Decrypt</code> permission for any KMS key that is used to encrypt the messages in
the source queue. Add the following statement to the IAM policy of the consumer.</p>
<p>The data key reuse period defines the maximum duration for Amazon SQS to reuse the same data key. When the data key
reuse period ends, Amazon SQS generates a new data key.</p>
<p>Although the data key is cached separately for encryption and for decryption, the reuse period applies to both
copies of the data key.</p>
<p>When the data key reuse period ends, the next call to <code class="code">SendMessage</code> or
<code class="code">SendMessageBatch</code> typically triggers a call to the AWS KMS <code class="code">GenerateDataKey</code>
method to get a new data key. Also, the next calls to <code class="code">SendMessage</code> and
<code class="code">ReceiveMessage</code> will each trigger a call to AWS KMS <code class="code">Decrypt</code> to verify the
integrity of the data key before using it.</p>
<p>Principals (AWS accounts or users) don't share data keys (messages sent by unique principals always get unique data
keys). Therefore, the volume of calls to AWS KMS is a multiple of the number of unique principals.</p>
</div>"""
ENCRYPTION = """<div id="main-col-body">
<p>Encrypting a message makes its contents unavailable to unauthorized or anonymous users. With SSE enabled, anonymous
<code class="code">SendMessage</code> and <code class="code">ReceiveMessage</code> requests to the encrypted queue will
be rejected. Amazon SQS security best practices recommends against using anonymous requests.</p>
<ul><li><p>A message is encrypted only if it is sent after the encryption of a queue is enabled. Amazon SQS doesn't
encrypt backlogged messages.</p></li><li><p>Any encrypted message remains encrypted even if the encryption of its
queue is disabled.</p></li></ul>
<ul><li><p>When Amazon SQS moves a message from an encrypted source queue to an unencrypted dead-letter queue, the message
remains encrypted.</p></li><li><p>When Amazon SQS moves a message from an unencrypted source queue to an encrypted
dead-letter queue, the message remains unencrypted.</p></li></ul>
<p>The length of time, in seconds, for which Amazon SQS can reuse a data key to encrypt or decrypt messages before
calling AWS KMS again. An integer representing seconds, between 60 seconds (1 minute) and 86,400 seconds (24 hours).
The default is 300 (5 minutes). For more information, see Understanding the data key reuse period.</p>
<p>In the unlikely event of being unable to reach AWS KMS, Amazon SQS continues to use the cached data key until a
connection is reestablished.</p>
</div>"""
TROUBLESHOOTING = """<div id="main-col-body"><pre class="programlisting">An error occurred (KMS.AccessDeniedException)
when calling the SendMessage operation: User: arn:aws:iam::xxxxx:user/xxxx is not authorized to perform:
kms:GenerateDataKey on resource: arn:aws:kms:us-east-1:xxxx:key/xxxx with an explicit deny.</pre></div>"""
LAMBDA = """<div id="main-col-body"><p>Optionally, if you're using an encrypted queue, you also need to add the
following permission to your execution role:</p><ul class="itemizedlist"><li class="listitem"><p><a href="k">kms:Decrypt</a>
</p></li></ul></div>"""
PAGES = {f.KEY_MANAGEMENT: KEY_MANAGEMENT, f.ENCRYPTION: ENCRYPTION, f.TROUBLESHOOTING: TROUBLESHOOTING,
         f.LAMBDA: LAMBDA}


def test_what_a_producer_and_a_consumer_need_is_read() -> None:
    producer = f.producer(KEY_MANAGEMENT)
    assert producer["operations"] == ["SendMessage", "SendMessageBatch"]
    assert producer["needed"] == ["kms:Decrypt", "kms:GenerateDataKey"]
    consumer = f.consumer(KEY_MANAGEMENT)
    assert consumer["operations"] == ["ReceiveMessage"]
    assert consumer["needed"] == ["kms:Decrypt"]
    assert consumer["deadLetter"]["needed"] == ["kms:Decrypt"]


def test_a_producer_page_in_another_wording_is_refused() -> None:
    with pytest.raises(ValueError, match="what a producer needs of AWS KMS"):
        f.producer(KEY_MANAGEMENT.replace("the producer must have", "the producer should have"))
    with pytest.raises(ValueError, match="what a consumer needs of AWS KMS"):
        f.consumer(KEY_MANAGEMENT.replace("Therefore, the consumer must have", "Therefore, the consumer needs"))


def test_the_dead_letter_sentence_is_required_of_the_consumer_paragraph() -> None:
    with pytest.raises(ValueError, match="what a consumer needs of AWS KMS"):
        f.consumer(KEY_MANAGEMENT.replace("also have the", "have the"))


def test_the_event_sources_and_the_statement_allowing_them_are_read() -> None:
    sources = f.event_sources(KEY_MANAGEMENT)
    assert sources["actions"] == ["kms:Decrypt", "kms:GenerateDataKey"]
    assert sources["sources"] == {"Amazon CloudWatch Events": "events.amazonaws.com",
                                  "Amazon S3 event notifications": "s3.amazonaws.com",
                                  "Amazon SNS topic subscriptions": "sns.amazonaws.com"}


def test_a_page_without_the_event_source_statement_or_table_is_refused() -> None:
    with pytest.raises(ValueError, match="allowing an event source's service principal"):
        f.event_sources(KEY_MANAGEMENT.replace('"service<', '"other<').replace("service</code>.amazonaws", "x.amazonaws"))
    with pytest.raises(ValueError, match="no longer lists the services"):
        f.event_sources(KEY_MANAGEMENT.replace("<tr><td>", "<tr><th>").replace("</td></tr>", "</th></tr>"))


def test_the_reuse_period_sentences_are_read() -> None:
    reuse = f.reuse(KEY_MANAGEMENT)
    assert reuse["cachedSeparately"].startswith("Although the data key is cached separately")
    assert "each trigger a call to AWS KMS Decrypt" in reuse["nextCalls"]
    assert reuse["notShared"].startswith("Principals (AWS accounts or users) don't share data keys")
    assert f.old_key(KEY_MANAGEMENT)["needed"] == ["kms:Decrypt", "kms:GenerateDataKey"]
    with pytest.raises(ValueError, match="that principals do not share data keys"):
        f.reuse(KEY_MANAGEMENT.replace("don't share data keys", "share data keys"))


def test_the_range_default_and_lifetime_of_messages_are_read() -> None:
    said = f.encryption(ENCRYPTION)
    assert (said["reusePeriod"]["minimumSeconds"], said["reusePeriod"]["maximumSeconds"],
            said["reusePeriod"]["defaultSeconds"]) == (60, 86400, 300)
    assert said["movedToDeadLetter"]["encrypted to unencrypted"]["stays"] == "encrypted"
    assert said["movedToDeadLetter"]["unencrypted to encrypted"]["stays"] == "unencrypted"
    assert said["anonymous"].startswith("With SSE enabled, anonymous SendMessage and ReceiveMessage requests")


def test_an_encryption_page_in_another_wording_is_refused() -> None:
    with pytest.raises(ValueError, match="range and default"):
        f.encryption(ENCRYPTION.replace("The default is 300", "It starts at 300"))
    with pytest.raises(ValueError, match="rejects anonymous requests"):
        f.encryption(ENCRYPTION.replace("will\nbe rejected", "will\nbe accepted"))
    with pytest.raises(ValueError, match="what happens to a message moved to a dead-letter queue"):
        f.encryption(ENCRYPTION.replace("remains unencrypted", "is encrypted"))


def test_the_error_of_a_refused_caller_and_the_lambda_role_are_read() -> None:
    denied = f.access_denied(TROUBLESHOOTING)
    assert (denied["code"], denied["operation"], denied["action"]) == ("KMS.AccessDeniedException", "SendMessage",
                                                                       "kms:GenerateDataKey")
    assert f.lambda_role(LAMBDA)["needed"] == ["kms:Decrypt"]
    with pytest.raises(ValueError, match="refused by the KMS key"):
        f.access_denied(TROUBLESHOOTING.replace("KMS.AccessDeniedException", "AccessDenied"))
    with pytest.raises(ValueError, match="execution role"):
        f.lambda_role(LAMBDA.replace("kms:Decrypt", "kms:Encrypt"))


def test_a_page_that_no_longer_says_something_is_stale() -> None:
    built = f.build(PAGES)
    assert f.stale(built, PAGES) is False
    changed = {**PAGES, f.ENCRYPTION: ENCRYPTION.replace("between 60 seconds", "between 30 seconds")}
    assert f.stale(built, changed) is True
