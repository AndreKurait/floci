"""What SageMaker's guide asks of AWS KMS is copied with its condition or not at all."""
import json

import pytest

import fetch_sagemaker_kms_permissions as f

DOMAIN = ["sagemaker:CreateDomain", "Required if a KMS customer managed key is specified for KmsKeyId:",
          "elasticfilesystem:CreateFileSystem", "kms:CreateGrant", "kms:GenerateDataKeyWithoutPlainText",
          "Required to create a domain that supports RStudio:", "sagemaker:CreateApp"]
ENDPOINT = ["sagemaker:CreateEndpoint",
            "kms:CreateGrant (required only if the associated EndPointConfig has a KmsKeyId specified)"]
OR_ROLE = "and the associated role does not have a policy that permits this action"
JOB = ["sagemaker:CreateTrainingJob", "iam:PassRole",
       f"kms:CreateGrant (required only if the associated ResourceConfig has a specified VolumeKmsKeyId {OR_ROLE})"]
TUNING = ["sagemaker:CreateHyperParameterTuningJob", "The following permission is required only if any of the "
          f"associated ResourceConfig have a specified VolumeKmsKeyId {OR_ROLE}:", "kms:CreateGrant"]
NOTEBOOK = ["sagemaker:StartNotebookInstance", "The following permissions are required only if you specified an "
            "encryption key when you created the notebook instance:", "kms:DescribeKey", "kms:CreateGrant"]
ROWS = {"CreateDomain": DOMAIN, "CreateEndpoint": ENDPOINT, "CreateHyperParameterTuningJob": TUNING,
        "CreateTrainingJob": JOB, "DeleteEndpoint": ["sagemaker:DeleteEndpoint"], "StartNotebookInstance": NOTEBOOK}


def page(rows=None, columns=f.COLUMNS, tables=1, more=""):
    said = "".join(f"<tr><td><p><code>\n {name}</code></p></td><td>" + "".join(f"<p>{each}</p>" for each in cell)
                   + "</td><td><p>*</p></td></tr>" for name, cell in (ROWS if rows is None else rows).items())
    table = "<table><thead><tr>" + "".join(f"<th>{column}</th>" for column in columns) + f"</tr></thead>{said}</table>"
    return f'<div id="main-col-body">{table * tables}{more}</div><div class="prev-next"></div>'


GRANT = ("Every training job that specifies <code>VolumeKmsKeyId</code> needs\n <code>kms:CreateGrant</code>. When the "
         "job starts, SageMaker AI creates a grant on the key. The grant lets SageMaker AI create the encrypted Amazon "
         "EBS volume, and it allows <code>Encrypt</code>, <code>ReEncryptFrom</code>, and <code>CreateGrant</code>. "
         "SageMaker AI retires the grant when the job ends.")
ROLE = ("SageMaker AI creates the volume grant with the execution role. For a training job that you create directly, "
        "if the execution role lacks permission, SageMaker AI tries again with the credentials of the principal that "
        "called <code>CreateTrainingJob</code>. Training jobs that a hyperparameter tuning job creates don't have this "
        "fallback.")
DIRECT = ("<code>AllowSageMakerVolumeEncryption</code> allows <code>kms:CreateGrant</code>. It has no "
          "<code>kms:ViaService</code> condition because SageMaker AI calls <code>CreateGrant</code> directly with the "
          "execution role, not through another AWS service.")


def training(*said):
    return ('<div id="main-col-body">' + "".join(f"<p>{each}</p>" for each in said or (GRANT, ROLE, DIRECT))
            + '</div><div class="prev-next"></div>')


def served(text=None, more=None):
    return {f.PAGE: text or page(), f.TRAINING_PAGE: more or training()}.__getitem__


def test_each_operation_has_its_actions_with_the_condition_that_names_the_key():
    built = f.build(page(), training())
    assert built["_source"]["pages"] == [f.PAGE, f.TRAINING_PAGE]
    # An action of another service, one without a condition and one under the next condition are left out.
    assert {name: (row["actions"], row["member"], row["of"], row["orRole"])
            for name, row in built["operations"].items()} == {
        "CreateDomain": (["kms:CreateGrant", "kms:GenerateDataKeyWithoutPlainText"], "KmsKeyId", None, False),
        "CreateEndpoint": (["kms:CreateGrant"], "KmsKeyId", "EndPointConfig", False),
        "CreateHyperParameterTuningJob": (["kms:CreateGrant"], "VolumeKmsKeyId", "ResourceConfig", True),
        "CreateTrainingJob": (["kms:CreateGrant"], "VolumeKmsKeyId", "ResourceConfig", True),
        "StartNotebookInstance": (["kms:DescribeKey", "kms:CreateGrant"], None, None, False)}
    assert built["operations"]["CreateDomain"]["condition"] == DOMAIN[1][:-1]


def test_the_grant_for_a_training_jobs_volume_has_its_operations_and_whose_permission_it_takes():
    assert f.build(page(), training())["volumeGrant"] == {
        "operation": "CreateTrainingJob", "action": "kms:CreateGrant",
        "allows": ["Encrypt", "ReEncryptFrom", "CreateGrant"],
        "role": "SageMaker AI creates the volume grant with the execution role. For a training job that you create "
                "directly, if the execution role lacks permission, SageMaker AI tries again with the credentials of "
                "the principal that called CreateTrainingJob.",
        "direct": "It has no kms:ViaService condition because SageMaker AI calls CreateGrant directly with the "
                  "execution role, not through another AWS service."}


@pytest.mark.parametrize("said", [
    (GRANT, ROLE), (GRANT, DIRECT), (ROLE, DIRECT), (GRANT, GRANT, ROLE, DIRECT),
    (GRANT, ROLE.replace("tries again", "fails"), DIRECT), (GRANT, ROLE, DIRECT.replace("no <code>", "a <code>")),
])
def test_other_words_on_that_grant_are_refused(said):
    with pytest.raises(ValueError, match="its wording changed"):
        f.build(page(), training(*said))


@pytest.mark.parametrize("text, refusal", [
    (page(columns=["Operation", "Permissions", "Resources"]), "has 0 tables"),
    (page(tables=2), "has 2 tables"),
    (page({"DeleteEndpoint": ["sagemaker:DeleteEndpoint"]}), "names no action of AWS KMS"),
    (page({"CreateEndpoint": ["kms:CreateGrant"]}), "its wording changed"),
    (page({"CreateEndpoint": ["kms:CreateGrant (required only if you like)"]}), "its wording changed"),
    (page({"CreateEndpoint": ["kms:CreateGrant, sometimes"]}), "in words this script does not know"),
    (page({"CreateEndpoint": [*ENDPOINT, "kms:Decrypt (required only if you specify an encryption key)"]}),
     "its wording changed"),
    (page().replace("<td><p>*</p></td>", ""), "a row of 2 columns"),
])
def test_a_changed_page_is_refused(text, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.build(text, training())


CHANGED = page({**ROWS, "CreateEndpoint": ["sagemaker:CreateEndpoint"]})


def test_drift_is_detected_and_the_date_changes_nothing():
    original = f.build(page(), training())
    original["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(original, *f.fetch_all(served()))
    assert f.stale(original, *f.fetch_all(served(CHANGED)))
    other = training(GRANT.replace("ReEncryptFrom", "Decrypt"), ROLE, DIRECT)
    assert f.stale(original, *f.fetch_all(served(more=other)))


def test_the_vendored_file_is_written_and_verified(tmp_path, monkeypatch, capsys):
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "sagemaker.json")
    monkeypatch.setattr(f, "__file__", str(tmp_path / "fetch.py"))
    assert f.main([], fetch=served()) == 0
    assert json.loads(f.OUTPUT.read_text())["operations"]["CreateEndpoint"]["actions"] == ["kms:CreateGrant"]
    assert f.main(["--verify"], fetch=served()) == 0
    assert f.main(["--verify"], fetch=served(CHANGED)) == 1
    assert "make iam-authorized-actions-sync" in capsys.readouterr().err

    def unreachable(url):
        raise OSError("no network")
    assert f.main(["--verify"], fetch=unreachable) == 2
