import csv
import json

from presto import benchmark
from presto.benchmark import Settings, _sample_record, plan
from presto.cli import main
from presto.dns import Lookup, Profile
from presto.hls import Segment, Trailer, Variant
from presto.http import Transfer
from presto.model import ByteRange
from presto.report import write_csv, write_json
from presto.statistics import distribution, rankings
from presto.windows import Environment, Interface, RouteEvidence


def test_deduplicates_shared_endpoint_and_identical_resource_only():
    segments = (
        Segment(1, 4, "https://a.example/object", ByteRange(0, 100)),
        Segment(2, 4, "https://a.example/object", ByteRange(100, 100)),
        Segment(3, 4, "https://a.example/object", ByteRange(0, 100)),
        Segment(4, 4, "https://b.example/object", ByteRange(0, 100)),
    )
    replies = {"a.example": {"one": ["17.253.117.135"], "two": ["17.253.117.135"]},
               "b.example": {"one": ["17.253.117.135"]}}
    jobs = plan(segments, replies, None)
    assert len(jobs) == 3
    assert jobs[0].profiles == {"one", "two"}
    assert list(jobs[0].segments) == [1, 3]
    assert jobs[1].span == ByteRange(100, 100)
    assert jobs[2].segment.hostname == "b.example"


def _observation(profile: str, address: str, usable=True, speed=40.0):
    segment = Segment(1, 4.0, "https://media.example/segment?signature=example")
    job, = plan((segment,), {"media.example": {profile: [address]}}, None)
    seconds = 8_000_000 / (speed * 1_000_000)
    transfer = Transfer(segment.hostname, RouteEvidence(status="physical_socket_verified"),
                        status="complete" if usable else "timeout", total_s=seconds, bytes_received=1_000_000,
                        ttfb_s=0.01, tls_verified=True)
    return _sample_record(job, transfer, False)


def test_ranking_always_accounts_for_failures_and_excludes_budget_cut_family():
    profiles = ["fast", "steady"]
    normal = {"comparable_families": [4, 6], "dns": [], "selected_segments": [{"hostname": "media.example"}]}
    first = normal | {"samples": [_observation("fast", "17.253.117.135", speed=100),
                                  _observation("steady", "17.253.117.136", speed=30),
                                  _observation("fast", "2606:4700::1111", speed=120)]}
    second = normal | {"samples": [_observation("fast", "17.253.117.135", False, speed=200),
                                   _observation("steady", "17.253.117.136", speed=30)]}
    cut = first | {"comparable_families": []}
    rows = rankings([first, second, cut], profiles, (4, 6), False)
    assert [row["profile"] for row in rows["4"]] == ["steady", "fast"]
    assert rows["4"][1]["success_rate"] == 0.5
    assert rows["4"][1]["end_to_end_mbps"]["median"] == 100
    assert rows["6"][0]["profile"] == "fast"
    assert rows["4"][0]["provisional"]
    assert distribution([10, 20, 30]) == {"count": 3, "mean": 20, "median": 20, "p10": 12.0,
                                           "cv": distribution([10, 20, 30])["cv"]}
    assert distribution([5])["p10"] is None


def test_partial_quick_range_has_no_media_duration_ratio():
    segment = Segment(1, 5, "https://media.example/segment")
    job, = plan((segment,), {segment.hostname: {"test": ["17.253.117.135"]}}, 100)
    transfer = Transfer(segment.hostname, RouteEvidence(status="physical_socket_verified"),
                        status="complete", tls_verified=True, total_s=1, bytes_received=100,
                        headers={"content-range": "bytes 0-99/10000"})
    result = _sample_record(job, transfer, True)
    assert result["usable"] and result["segments"][0]["download_to_duration"] is None


def test_standard_rounds_compare_the_same_consecutive_complete_segments(monkeypatch):
    starts = []
    media_host = "media.example"
    variant = Variant(f"https://{media_host}/media.m3u8", "ap")

    class Metadata:
        http_log = []
        dns_log = []
        issues = []

        def __init__(self, *args):
            pass

        def choose(self, manual, count):
            segments = tuple(Segment(i, 4, f"https://{media_host}/{i}") for i in range(count))
            return Trailer("Programme", "Preview", None, None, variant, (variant,), None, segments)

    class Resolver:
        def __init__(self, *args):
            pass

        def lookup(self, name, record_type, profile, interface, **kwargs):
            addresses = ["17.253.117.135"] if record_type == "A" else []
            return Lookup(profile, name, record_type, "resolved" if addresses else "no_data", addresses)

    class Transport:
        def __init__(self, budget, timeout):
            self.budget = budget

        def request(self, url, kind, cap, **kwargs):
            assert kind == "segment" and kwargs["span"] is None
            with self.budget.http(kind, cap):
                self.budget.receive(1000)
            starts.append(url)
            result = Transfer(media_host, RouteEvidence(status="physical_socket_verified"), status="complete",
                              total_s=1, ttfb_s=0.1, tls_verified=True, bytes_received=1000)
            return result, b"", None

    monkeypatch.setattr(benchmark, "Discovery", Metadata)
    monkeypatch.setattr(benchmark, "Dns", Resolver)
    monkeypatch.setattr(benchmark, "Https", Transport)
    settings = Settings("standard", 3, 2, 260_000, 60, 3, 3, 100_000, None, 0, (4,), 5)
    interface = Interface(25, "WLAN", "Wi-Fi", ("10.0.0.2",), {4: 20})
    env = Environment([interface], [], False, False)
    selected = [Profile(resolver, "udp", "8.8.8.8") for resolver in ("one", "two")]
    report = benchmark.run(settings, env, None, selected, None)
    assert starts == [f"https://{media_host}/0", f"https://{media_host}/1"] * 3
    for row in report["rankings"]["4"]:
        assert row["rank"] == 1 and row["completed"] == 6
        assert not row["provisional"] and row["download_to_duration"]["median"] == 0.25


def test_exports_results_to_csv_and_json_without_resource_urls(tmp_path):
    observation = _observation("steady", "17.253.117.136")
    report = {"schema_version": 1, "settings": {"mode": "quick"}, "discovery_http": [], "discovery_dns": [],
              "rankings": {}, "rounds": [{"number": 1, "dns": [], "samples": [observation]}]}
    json_path = tmp_path / "run.json"
    csv_path = tmp_path / "run.csv"
    write_json(report, json_path)
    write_csv(report, csv_path)
    assert json.loads(json_path.read_text(encoding="utf-8"))["settings"]["mode"] == "quick"
    with csv_path.open(encoding="utf-8-sig", newline="") as stream:
        rows = list(csv.DictReader(stream))
    assert [row["kind"] for row in rows] == ["run", "round", "segment"]
    assert json.loads(rows[2]["details_json"])["route"]["status"] == "physical_socket_verified"
    assert "signature" not in json_path.read_text(encoding="utf-8")


def test_cli_selectable_service_and_invalid_range(capsys):
    assert main(["resolvers"]) == 0
    assert "quad101" in capsys.readouterr().out
    assert main(["benchmark", "--mode", "standard", "--range-kib", "64"]) == 2
    assert "quick mode only" in capsys.readouterr().err
