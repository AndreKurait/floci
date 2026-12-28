"""The options of RDS for SQL Server are read from the guide's tables, and a table this cannot read is refused."""
import json

import pytest

import fetch_rds_sqlserver_options as f

CLDR = '<mapZone other="Romance Standard Time" territory="001" type="Europe/Paris"/>\n' \
       '<mapZone other="Romance Standard Time" territory="ES" type="Europe/Madrid Africa/Ceuta"/>\n' \
       '<mapZone other="UTC-02" territory="001" type="Etc/GMT+2"/>\n'
PAGES = {
    f.COLLATIONS: "| Collation | Description | \n| --- | --- | \n"
                  "| **Greek\\_CS\\_AS (default)** | Greek, case-sensitive | \n| Arabic\\_CI\\_AS | Arabic | \n\n| Other | Table | \n",
    f.TIME_ZONES: "| Time zone | Standard time offset | Description | Notes | \n| --- | --- | --- | --- | \n"
                  "| Romance Standard Time | (UTC\\+01:00) | Paris |  | \n"
                  "| Kamchatka Standard Time | (UTC\\+12:00) | Petropavlovsk-Kamchatsky |  | \n"
                  "| UTC\u201302 | (UTC\u201302:00) | Coordinated Universal Time-02 |  | \n",
    f.PROCESSORS: "| Instance type | Default vCPUs | Default CPU cores | Valid threads per core | Valid CPU cores | \n"
                  "| --- | --- | --- | --- | --- | \n| `db.m7i.xlarge, db.m8i.xlarge` | 4 | 2 | 2 | 1,2 | \n\n"
                  "| Instance type | Default vCPUs | Default CPU cores | Valid threads per core | Valid CPU cores | \n"
                  "| --- | --- | --- | --- | --- | \n| `db.x2m.2xlarge` | 4 | 4 | 1 | 1,2,3,4 | \n",
    f.WINDOWS_ZONES: CLDR,
}


def test_reads_each_table():
    built = f.build(PAGES.__getitem__)
    assert built["defaultCollation"] == "Greek_CS_AS"
    assert built["collations"] == {"Arabic_CI_AS": "Arabic", "Greek_CS_AS": "Greek, case-sensitive"}
    assert built["timeZones"] == {"Kamchatka Standard Time": "Asia/Kamchatka",
                                  "Romance Standard Time": "Europe/Paris", "UTC-02": "Etc/GMT+2"}
    assert list(built["processorFeatures"]) == ["db.m7i.xlarge", "db.m8i.xlarge", "db.x2m.2xlarge"]
    assert built["processorFeatures"]["db.m8i.xlarge"] == {
        "coreCount": 2, "threadsPerCore": 2, "validCoreCounts": [1, 2]}


@pytest.mark.parametrize("url, old, new, message", [
    (f.COLLATIONS, "| Collation |", "| Name |", "no table of Collation"),
    (f.COLLATIONS, "| Arabic |", "| Arabic | old |", "a row this cannot read"),
    (f.COLLATIONS, " (default)", "", "marks 0 collations"),
    (f.TIME_ZONES, "Romance", "Martian", "no zone for Martian"),
    (f.PROCESSORS, "| 4 | 2 | 2 |", "| 8 | 2 | 2 |", "other default cores"),
])
def test_refuses_what_it_cannot_read(url, old, new, message):
    changed = PAGES | {url: PAGES[url].replace(old, new)}
    with pytest.raises(ValueError, match=message):
        f.build(changed.__getitem__)


def test_verify_fails_on_drift(tmp_path, monkeypatch):
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "options.json")
    assert f.main([], fetch=PAGES.__getitem__) == 0
    assert '"validCoreCounts": [1, 2]' in f.OUTPUT.read_text()
    assert json.loads(f.OUTPUT.read_text())["_source"]["fetcher"] == "tools/aws/fetch_rds_sqlserver_options.py"
    assert f.main(["--verify"], fetch=PAGES.__getitem__) == 0
    changed = PAGES | {f.COLLATIONS: PAGES[f.COLLATIONS].replace("Greek, case-sensitive", "Greek")}
    assert f.main(["--verify"], fetch=changed.__getitem__) == 1
