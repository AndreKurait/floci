"""Tests for regen_ec2_instance_types.

Run with: pytest tools/aws -q  (or: make aws-data-test)
"""
from __future__ import annotations

import json

import pytest

import regen_ec2_instance_types as r

CATALOG = """instanceTypes:
  - instanceType: m9x.large
    processorManufacturer: AWS
    vcpu: 2
    memoryMib: 8192
    supportedArchitectures:
    - arm64
    currentGeneration: true
    encryptionInTransitSupported: true
    defaultNetworkCardIndex: 0
    ipv4AddressesPerInterface: 10
    networkCards:
    - networkCardIndex: 0
      maximumNetworkInterfaces: 3

  # Where the next row comes from.
  - instanceType: d1.xlarge
    processorManufacturer: Intel
    vcpu: 4
    memoryMib: 16384
    supportedArchitectures:
      - x86_64
    currentGeneration: true
    encryptionInTransitSupported: false
    defaultNetworkCardIndex: 0
    ipv4AddressesPerInterface: 15
    networkCards:
      - networkCardIndex: 0
        maximumNetworkInterfaces: 4
# The end.
"""


def answer(name: str, interfaces: int, addresses: int, **changed) -> dict:
    return {"InstanceType": name, "CurrentGeneration": True, "FreeTierEligible": False,
            "SupportedUsageClasses": ["on-demand", "spot"], "BareMetal": False,
            "ProcessorInfo": {"SupportedArchitectures": ["arm64"], "SustainedClockSpeedInGhz": 2.8,
                              "Manufacturer": "AWS"},
            "VCpuInfo": {"DefaultVCpus": 2, "DefaultCores": 2}, "MemoryInfo": {"SizeInMiB": 8192},
            "InstanceStorageSupported": False,
            "NetworkInfo": {"MaximumNetworkInterfaces": interfaces, "DefaultNetworkCardIndex": 0,
                            "NetworkCards": [{"NetworkCardIndex": 0, "MaximumNetworkInterfaces": interfaces}],
                            "Ipv4AddressesPerInterface": addresses, "EncryptionInTransitSupported": True}} | changed


def the_catalogs_types() -> list[dict]:
    d1 = answer("d1.xlarge", 4, 15, VCpuInfo={"DefaultVCpus": 4}, MemoryInfo={"SizeInMiB": 16384},
                ProcessorInfo={"SupportedArchitectures": ["x86_64"], "Manufacturer": "Intel"})
    d1["NetworkInfo"]["EncryptionInTransitSupported"] = False
    return [d1, answer("m9x.large", 3, 10)]


def test_a_catalog_that_says_the_same_stays_as_it_is_to_the_byte():
    assert r.differences(CATALOG, the_catalogs_types()) == []
    assert r.updated(CATALOG, the_catalogs_types()) == CATALOG


def test_a_value_that_differs_is_named_and_only_its_row_is_written_anew():
    answers = the_catalogs_types()
    answers[1]["CurrentGeneration"] = False
    assert r.differences(CATALOG, answers) == ["m9x.large: currentGeneration is True and not False"]
    new = r.updated(CATALOG, answers)
    assert r.differences(new, answers) == []
    end = CATALOG.index("\n  # Where the next row comes from.")
    assert new.endswith(CATALOG[end:]) and new.startswith("instanceTypes:\n  - instanceType: m9x.large\n")


def test_a_type_with_local_disks_two_network_cards_and_other_usage_classes_reads_as_it_was_written():
    large = answer("d9x.48xlarge", 12, 50, SupportedUsageClasses=["capacity-block", "on-demand"],
                   InstanceStorageInfo={"TotalSizeInGB": 11400, "NvmeSupport": "required",
                                        "Disks": [{"SizeInGB": 1900, "Count": 6, "Type": "ssd"}]})
    large["NetworkInfo"]["NetworkCards"].append({"NetworkCardIndex": 1, "MaximumNetworkInterfaces": 12})
    row = r.catalog_row(large)
    assert r.read_row(r.render(row)) == row
    assert row["disks"] == [{"count": 6, "sizeInGB": 1900, "type": "ssd"}]
    assert row["networkCards"][1] == {"networkCardIndex": 1, "maximumNetworkInterfaces": 12}
    assert row["supportedUsageClasses"] == ["capacity-block", "on-demand"]
    assert "supportedUsageClasses" not in r.catalog_row(answer("m9x.large", 3, 10))


def test_a_launch_that_names_no_architecture_finds_x86_64_first():
    both = answer("t1x.micro", 2, 2, ProcessorInfo={"SupportedArchitectures": ["i386", "x86_64"],
                                                    "Manufacturer": "Intel"})
    assert r.catalog_row(both)["supportedArchitectures"] == ["x86_64", "i386"]


def test_a_family_gets_the_virtual_sizes_that_the_catalog_lacks_from_small_to_large_at_the_end():
    answers = the_catalogs_types() + [
        answer("m9x.12xlarge", 8, 30), answer("m9x.metal-24xl", 15, 50, BareMetal=True),
        answer("m9x.2xlarge", 4, 15), answer("m9x.xlarge", 4, 15), answer("m9xd.large", 3, 10)]
    chosen = r.chosen(answers, set(r.rows_of(CATALOG)), ["m9x"])
    new = r.updated(CATALOG, chosen)
    assert list(r.rows_of(new)) == ["m9x.large", "d1.xlarge", "m9x.xlarge", "m9x.2xlarge", "m9x.12xlarge"]
    assert new.startswith(CATALOG) and r.differences(new, chosen) == []
    with pytest.raises(ValueError, match="no virtual size of m8x"):
        r.chosen(answers, set(), ["m8x"])
    with pytest.raises(ValueError, match="does not describe gone.large"):
        r.chosen(answers, {"gone.large"}, [])


def test_the_source_keeps_a_type_a_line_and_nothing_that_the_catalog_has_no_place_for():
    source = r.render_source(the_catalogs_types(), "2026-12-24")
    assert [line.split('"')[3] for line in source.splitlines() if line.startswith('{"InstanceType"')] == [
        "d1.xlarge", "m9x.large"]
    read = json.loads(source)
    assert r.differences(CATALOG, read["InstanceTypes"]) == []
    assert "FreeTierEligible" not in source and "DefaultCores" not in source
    assert read["_source"]["retrieved"] == "2026-12-24"


def test_without_credentials_nothing_is_written(monkeypatch, tmp_path, capsys):
    catalog, source = tmp_path / "catalog.yaml", tmp_path / "source.json"
    catalog.write_text(CATALOG)
    monkeypatch.setattr(r, "CATALOG", catalog)
    monkeypatch.setattr(r, "SOURCE", source)

    def refused():
        raise r.subprocess.CalledProcessError(255, "aws", stderr="Unable to locate credentials")

    monkeypatch.setattr(r, "describe", refused)
    assert r.main([]) == 1
    assert catalog.read_text() == CATALOG and not source.exists()
    assert "Unable to locate credentials; source and catalog are unchanged" in capsys.readouterr().err


def test_the_catalog_says_what_aws_answered():
    assert r.main(["--check"]) == 0
