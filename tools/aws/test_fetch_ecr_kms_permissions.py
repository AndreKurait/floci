"""What an ECR repository's KMS key needs is copied from the user guide's sentences and event, drift refused."""
import json

import pytest

import fetch_ecr_kms_permissions as f

DESCRIBED = ("When creating a repository, Amazon ECR sends a <code>DescribeKey</code> call to AWS KMS to validate and "
             "retrieve the Amazon Resource Name (ARN) of the KMS key specified in the encryption configuration.")
GRANTED = ("Amazon ECR sends two <code>CreateGrant</code> requests to AWS KMS to create grants on the KMS key to allow "
           "Amazon ECR to encrypt and decrypt data using the data key.")
RETIRED = ("When a repository is deleted, Amazon ECR sends two <code>RetireGrant</code>\n requests to AWS KMS to "
           "retire the grants that it created for the repository.")
CREATOR = ("The IAM user, IAM role, or AWS account creating your repositories must have the "
           "<code>kms:CreateGrant</code>, <code>kms:RetireGrant</code>, and <code>kms:DescribeKey</code> "
           "permission in addition to the necessary "
           "Amazon ECR permissions.")
DELETER = ("However, the IAM principal that deletes the repository must have the <code>kms:RetireGrant</code> "
           "permission.")
VIA = ("To allow the KMS key to be used only for requests that originate in Amazon ECR, you can use the "
       "kms:ViaService condition key with the <code>ecr.&lt;region&gt;.amazonaws.com</code> value.")
ARN = "arn:aws:ecr:us-west-2:111122223333:repository/testrepo"


def part(name, *said):
    return f'<h2 id="{name}">Title</h2>' + "".join(f"<p>{each}</p>" for each in said)


def page(*parts):
    return f'<div id="main-col-body">{"".join(parts)}<h2 id="next">Next</h2></div><div class="prev-next"></div>'


def encryption(requests=(DESCRIBED, GRANTED, RETIRED), managed=(DELETER,), customer=(CREATOR, VIA)):
    return page(part(f.REQUESTS_SECTION, "Encrypts.", *requests), part(f.MANAGED_KEY_SECTION, *managed),
                part(f.CUSTOMER_KEY_SECTION, *customer))


def event(name="CreateGrant", context=None, **changed):
    sent = {"keyId": "4b55e5bf", "granteePrincipal": "ecr.us-west-2.amazonaws.com",
            "operations": ["GenerateDataKey", "Decrypt"], "retiringPrincipal": "ecr.us-west-2.amazonaws.com",
            "constraints": {"encryptionContextSubset": context or {"aws:ecr:arn": ARN}}, **changed}
    return json.dumps({"eventName": name, "awsRegion": "us-west-2", "requestParameters": sent})


def events(*given, heading=f.GRANT_SECTION):
    return page(f'<h2 id="{heading}">Title</h2>' + "".join(
        f'<pre class="programlisting"><code>{each}</code></pre>' for each in given or (event(),)))


def served(encrypted=None, recorded=None):
    return {f.ENCRYPTION_PAGE: encrypted or encryption(), f.EVENTS_PAGE: recorded or events()}.__getitem__


def test_copies_the_sentences_and_the_grant_of_the_event():
    built = f.build(served())
    assert {name: {key: value for key, value in built[name].items() if key != "sentence"} for name in f.FIELDS} == {
        "described": {"verb": "creating", "action": "DescribeKey"},
        "granted": {"count": "two", "action": "CreateGrant"},
        "retired": {"verb": "deleted", "count": "two", "action": "RetireGrant"},
        "customerManagedKey": {"actions": ["kms:CreateGrant", "kms:RetireGrant", "kms:DescribeKey"]},
        "awsManagedKey": {"actions": ["kms:RetireGrant"]},
        "viaService": {"value": "ecr.<region>.amazonaws.com"},
        "grant": {"granteePrincipal": "ecr.<Region>.amazonaws.com", "retiringPrincipal": "ecr.<Region>.amazonaws.com",
                  "operations": ["Decrypt", "GenerateDataKey"],
                  "encryptionContextSubset": {"key": "aws:ecr:arn", "service": "ecr", "resource": "repository"}}}
    assert built["awsManagedKey"]["sentence"] == DELETER.replace("<code>", "").replace("</code>", "")


@pytest.mark.parametrize("changed, refusal", [
    ({"encrypted": encryption(requests=(GRANTED, RETIRED))}, "gives 0 sentences"),
    ({"encrypted": encryption(requests=(DESCRIBED, DESCRIBED, GRANTED, RETIRED))}, "gives 2 sentences"),
    ({"encrypted": encryption(requests=(DESCRIBED, GRANTED.replace("CreateGrant", "Grant it"), RETIRED))},
     "gives 0 sentences"),
    ({"encrypted": encryption(managed=(CREATOR,))}, "gives 0 sentences"),
    ({"encrypted": encryption(customer=(CREATOR,))}, "gives 0 sentences"),
    ({"encrypted": encryption(customer=(CREATOR.replace(", and <code>kms:DescribeKey</code>", ""), VIA))},
     "gives 0 sentences"),
    ({"encrypted": page(part("other", DESCRIBED))}, "has no section " + f.REQUESTS_SECTION),
    ({"recorded": events(heading="other")}, "has no section " + f.GRANT_SECTION),
    ({"recorded": events(event("RetireGrant"))}, "not one CreateGrant"),
    ({"recorded": events(event(), event())}, "not one CreateGrant"),
    ({"recorded": events(event(name="CreateGrant", grantTokens=[]))}, "not to one pair"),
    ({"recorded": events(event(context={"aws:ecr:arn": ARN, "other": "b"}))}, "not to one pair"),
    ({"recorded": events(event(context={"aws:ecr:arn": "testrepo"}))}, "not an ARN"),
])
def test_a_changed_page_is_refused(changed, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.build(served(**changed))


def test_drift_is_detected_and_the_date_changes_nothing():
    original = f.build(served())
    original["_source"]["retrieved"] = "2000-01-01"
    pages = f.fetch_all(served())
    assert not f.stale(original, *pages)
    assert f.stale(original, encryption(requests=(DESCRIBED, GRANTED.replace("two", "three"), RETIRED)), pages[1])
    assert f.stale(original, pages[0], events(event(operations=["Decrypt"])))


def test_the_vendored_file_is_written_and_verified(tmp_path, monkeypatch, capsys):
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "ecr.json")
    monkeypatch.setattr(f, "__file__", str(tmp_path / "fetch.py"))
    assert f.main([], fetch=served()) == 0
    assert json.loads(f.OUTPUT.read_text())["_source"]["pages"] == [f.ENCRYPTION_PAGE, f.EVENTS_PAGE]
    assert f.main(["--verify"], fetch=served()) == 0
    assert f.main(["--verify"], fetch=served(recorded=events(event(operations=["Decrypt"])))) == 1
    assert "make iam-authorized-actions-sync" in capsys.readouterr().err

    def unreachable(url):
        raise OSError("no network")
    assert f.main(["--verify"], fetch=unreachable) == 2
