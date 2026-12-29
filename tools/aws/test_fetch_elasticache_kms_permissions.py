"""What the ElastiCache user guide says of a customer managed key is copied whole or not at all."""
import json

import pytest

import fetch_elasticache_kms_permissions as f

CACHE = "Encrypting an ElastiCache cache using KMS key requires one grant per cache."
BACKUP = "Additionally, one grant per backup is used during backup creation."
VIA = ("To use kms:ViaService with ElastiCache, include both ViaService names in the condition key value: "
       "elasticache.AWS_region.amazonaws.com and dax.AWS_region.amazonaws.com.")


def page(cache=CACHE, backup=BACKUP, via=VIA, section=f.SECTION):
    return (f'<div id="main-col-body"><h2 id="{section}">Customer managed keys</h2><ul><li><p>ElastiCache supports '
            f'keys. {via} For more information, see the guide.</p></li><li><p>{cache} It lasts. <span>{backup} It is '
            f'retired then.</span></p></li></ul><h2 id="other">Other</h2></div><div class="prev-next"></div>')


def served(text=None):
    return {f.PAGE: text or page()}.__getitem__


def test_copies_what_takes_a_grant_and_the_endpoints():
    built = f.build(served())
    assert built["_source"]["pages"] == [f.PAGE]
    assert built["grants"] == {"cache": CACHE, "backup": BACKUP}
    assert built["viaService"] == {"sentence": VIA, "endpoints": ["elasticache", "dax"]}


@pytest.mark.parametrize("text, refusal", [
    (page(section="moved"), "has no section " + f.SECTION),
    (page(cache=CACHE.replace("requires", "can use")), "the grant of a cache"),
    (page(cache=CACHE + " " + CACHE), "the grant of a cache"),
    (page(backup=BACKUP.replace("one grant", "two grants")), "the grant of a backup"),
    (page(via=VIA.replace("include both", "include one of the")), "the names kms:ViaService has"),
    (page(via=VIA.replace(" and dax.AWS_region.amazonaws.com", "")), "the names kms:ViaService has"),
])
def test_a_changed_page_is_refused(text, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.build(served(text))


def test_drift_is_detected_and_the_date_changes_nothing():
    original = f.build(served())
    original["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(original, *f.fetch_all(served()))
    assert f.stale(original, *f.fetch_all(served(page(via=VIA.replace("dax", "memorydb")))))


def test_the_vendored_file_is_written_and_verified(tmp_path, monkeypatch, capsys):
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "elasticache.json")
    monkeypatch.setattr(f, "__file__", str(tmp_path / "fetch.py"))
    assert f.main([], fetch=served()) == 0
    assert json.loads(f.OUTPUT.read_text())["viaService"]["endpoints"] == ["elasticache", "dax"]
    assert f.main(["--verify"], fetch=served()) == 0
    assert f.main(["--verify"], fetch=served(page(via=VIA.replace("dax", "memorydb")))) == 1
    assert "make iam-authorized-actions-sync" in capsys.readouterr().err

    def unreachable(url):
        raise OSError("no network")
    assert f.main(["--verify"], fetch=unreachable) == 2
