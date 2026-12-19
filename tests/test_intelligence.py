import base64
import io
import json
from dataclasses import replace
from hashlib import sha256
from pathlib import Path
from types import SimpleNamespace
from urllib.parse import parse_qs, urlsplit

import pytest

from presto import benchmark, http
from presto.attribution import NetworkLookup, identify
from presto.cli import _configuration, main, parser
from presto.dns import Lookup, Profile, answer_changes
from presto.hls import (
    Discovery,
    Initialisation,
    Segment,
    Trailer,
    Variant,
    media_timeline,
    pair_variants,
    select_segments,
    select_variant,
)
from presto.http import Transfer
from presto.ledger import Ledger, SharedBudget
from presto.measurement import MIB, Group, MeasurementPlan, Selection, SteeringOptions, candidate_order
from presto.model import Budget, BudgetExhausted, ByteRange, PrestoError
from presto.report import summarise
from presto.steering import observe
from presto.windows import Environment, Interface, RouteEvidence

FIXTURE = json.loads((Path(__file__).parent / "fixtures/v020-contract.json").read_text(encoding="utf-8"))
CONTROL = Profile("hinet", "udp", "168.95.1.1")
OTHER = Profile("quad101", "udp", "101.101.101.101")
HOST = "ap.media.example"
EDGE = "17.253.117.135"
BASE = f"https://{HOST}/playlist?sig=synthetic"


def test_portable_order_fixture():
    case = FIXTURE["ordering"]
    for order in ("random", "alternating"):
        assert candidate_order(case["items"], order, case["seed"], case["round"], case["scope"]) == case[order]
    assert candidate_order(case["items"], "listed", case["seed"], case["round"], case["scope"]) == case["items"]


def test_flags_save_and_replay_plan_with_common_controls(tmp_path, capsys):
    target = tmp_path / "plan.json"
    flags = ["--programme", "public.programme", "--preview", "public.preview", "--stable-variant", "stable",
             "--resolution", "1920x800", "--codecs", "hvc1.2", "--video-range", "SDR", "--pathway", "ak",
             "--sequence", "21", "--group", "west=quad101/udp/6", "--group", "east=google/doh/4",
             "--record-type", "AAAA", "--seed", "2026", "--order", "alternating", "--save-plan", str(target)]
    assert main(["plan", *flags]) == 0
    plan = MeasurementPlan.read(target)
    assert plan.selection == Selection("public.programme", "public.preview", "stable", (1920, 800), "hvc1.2",
                                       "SDR", ("ak",), (21,))
    assert plan.record_types == ("AAAA",) and plan.families == (6,)
    assert all(set(plan.controls) <= set(group.profiles) for group in plan.groups)
    assert "://" not in target.read_text()
    loaded = parser().parse_args(["benchmark", "--plan", str(target), "--no-export"])
    settings, selected, manual, *_ = _configuration(loaded)
    assert settings.seed == 2026 and len(selected) == 4 and manual is None
    assert main(["benchmark", "--plan", str(target), "--sequence", "22"]) == 2
    assert "output, interface" in capsys.readouterr().err


def test_android_replay_fixture_uses_windows_plan_and_candidate_order(tmp_path):
    record = FIXTURE["measurement_plan"]
    target = tmp_path / "portable.plan.json"
    target.write_text(json.dumps(record), encoding="utf-8")
    plan = MeasurementPlan.read(target)
    assert json.loads(json.dumps(plan.record())) == record
    arguments = parser().parse_args(["benchmark", "--plan", str(target), "--no-export"])
    settings, candidates, manual, *_ = _configuration(arguments)
    assert arguments.experiment == plan and settings.pace_s == 0.002 and manual is None
    assert {profile.id for profile in candidates} == {profile for group in plan.groups for profile in group.profiles}
    groups = {group.id: group for group in plan.groups}
    for case in FIXTURE["plan_order"]:
        number, label = case["round"], case["group"]
        members = groups[label].profiles
        dns = candidate_order(members, plan.order, plan.seed, number, f"dns|{label}|vod-ap-aoc.tv.apple.com")
        assert dns == [members[index] for index in case["dns"]]
        peers = [index for sequence in plan.selection.sequences for index in candidate_order(
            [0, 1], plan.order, plan.seed, number, f"media|{label}|4|0|{sequence}")]
        assert peers == case["peers"]


def test_ledger_settles_partial_and_preserves_uncertain_on_reopen(tmp_path):
    path = tmp_path / "shared.presto-ledger"
    Ledger.create(path, 90, 4)
    with Ledger(path) as ledger:
        budget = SharedBudget(200, 10, ledger)
        budget.begin("dns_udp")
        with pytest.raises(KeyboardInterrupt), budget.http("segment", 30) as cap:
            assert cap == 30
            budget.receive(9)
            raise KeyboardInterrupt
        with pytest.raises(PrestoError, match="already in use"):
            with Ledger(path):
                pytest.fail("Two commands acquired the same ledger")
        ledger.charge("segment", 34)
    with Ledger(path) as ledger:
        budget = SharedBudget(100, 10, ledger)
        assert budget.remaining == 47 and budget.remaining_requests == 1
        assert ledger.totals()["uncertain_reserved_bytes"] == 34
        with budget.http("manifest", 80) as cap:
            assert cap == 47
            budget.receive(10)
        with pytest.raises(BudgetExhausted):
            budget.begin("dns_udp")
        assert ledger.totals()["confirmed_bytes"] == 19
        assert ledger.totals()["requests_used"] == 4


def test_zero_body_budget_still_allows_dns(tmp_path):
    path = tmp_path / "shared.presto-ledger"
    Ledger.create(path, 8, 5)
    with Ledger(path) as ledger:
        budget = SharedBudget(100, 10, ledger)
        with budget.http("segment", 8):
            budget.receive(8)
    with Ledger(path) as ledger:
        budget = SharedBudget(100, 10, ledger)
        budget.begin("dns_udp")
        with pytest.raises(BudgetExhausted), budget.http("segment", 8):
            pytest.fail("A body cannot be requested without allowance")


def test_timeline_pairs_disc_map_and_implicit_ranges():
    source = """#EXTM3U
#EXT-X-MEDIA-SEQUENCE:21
#EXT-X-DISCONTINUITY-SEQUENCE:4
#EXT-X-MAP:URI="whole",BYTERANGE="50@0"
#EXTINF:4,
#EXT-X-BYTERANGE:80@50
whole
#EXT-X-DISCONTINUITY
#EXT-X-MAP:URI="whole",BYTERANGE="20"
#EXTINF:4,
#EXT-X-BYTERANGE:80
whole
#EXT-X-ENDLIST
"""
    ap = media_timeline(source, BASE, "ap")
    ak = media_timeline(source, "https://ak.media.example/playlist", "ak")
    assert ap[1].initialisation.span == ByteRange(50, 20)
    assert ap[1].span == ByteRange(130, 80) and ap[1].discontinuity_sequence == 5
    [left, right] = select_segments((ap, ak), 1, Selection(sequences=(22,)), None)
    assert (left.pathway_id, right.pathway_id) == ("ap", "ak")
    for alteration in (replace(ak[1], duration=5), replace(ak[1], discontinuity=False),
                       replace(ak[1], span=ByteRange(129, 80)), replace(ak[1], initialisation=None)):
        with pytest.raises(PrestoError, match="timelines"):
            select_segments((ap, (ak[0], alteration)), 1, Selection(sequences=(22,)), None)
    with pytest.raises(PrestoError, match="fixed media sequence"):
        select_segments((ap, ak), 1, Selection(sequences=(20,)), None)


def test_stable_variant_pairing_rejects_ambiguous_rows():
    ap = Variant(BASE, "ap", "stable", (1920, 800), "hvc1.1,ec-3", video_range="SDR", average_bps=3002, peak_bps=4000)
    ak = replace(ap, pathway_id="ak", url="https://ak.media.example/playlist", codecs="ec-3,hvc1.1", average_bps=3000)
    assert pair_variants((ap, ak), ap, ("ap", "ak")) == (ap, ak)
    enhanced = replace(ap, supplemental_codecs="dvh1.08.06/db1p")
    assert select_variant((ap, enhanced), Selection(codecs="dvh1.08.06/db1p")) == enhanced
    for candidates in ((ap, replace(ak, codecs="avc1.1")), (ap, ak, replace(ak, url=ak.url + "?other=mock"))):
        with pytest.raises(PrestoError, match="unambiguous"):
            pair_variants(candidates, ap, ("ap", "ak"))


def test_fixed_preview_is_refreshed_and_unavailable_is_explicit(monkeypatch):
    def catalogue(self, programme):
        assert programme == "public.programme"
        return [("Clip", "different.preview", BASE)]

    monkeypatch.setattr(Discovery, "_catalogue", catalogue)
    discovery = Discovery(None, None, None, [], None)
    with pytest.raises(PrestoError, match="fixed public preview"):
        discovery.choose(None, 1, selection=Selection("public.programme", "public.preview"))


def mock_benchmark(monkeypatch, condition, max_bytes=8 * MIB, groups=None, max_requests=40):
    case = FIXTURE["round_budget"]
    variant = Variant(BASE, "ap", "stable", (1920, 800), "hvc1.1", video_range="SDR")
    other = replace(variant, url="https://ak.media.example/playlist", pathway_id="ak")
    segments = tuple(Segment(21, FIXTURE["delivery"]["duration_seconds"], f"https://{v.hostname}/video?sig=mock",
                             pathway_id=v.pathway_id, initialisation=Initialisation(f"https://{v.hostname}/init"))
                     for v in (variant, other))
    calls = []

    class MockDiscovery:
        http_log, dns_log, issues = [], [], []

        def __init__(self, *_):
            pass

        def choose(self, manual, count, **kwargs):
            return Trailer("Programme", "Preview", "public.programme", "public.preview", variant,
                           (variant, other), None, segments, (variant, other))

    class MockDns:
        def __init__(self, http, *_):
            self.budget = http.budget

        def lookup(self, host, kind, profile, interface, **_):
            assert kind == "A"
            self.budget.begin("dns_udp")
            return Lookup(profile, host, kind, "resolved", [EDGE])

    class MockHttp:
        def __init__(self, budget, timeout):
            self.budget = budget

        def request(self, url, kind, cap, **kwargs):
            assert kwargs["hash_body"]
            host = urlsplit(url).hostname
            calls.append((host, kind))
            status = ("interrupted" if condition == "interrupted" and len(calls) == 1 else
                      "timeout" if condition == "partial" and host.startswith("ak.") and kind == "segment"
                      else "complete")
            payload = b"def" if condition in ("different", "init") and host.startswith("ak.") and (
                condition == "different" or kind == "initialisation") else b"abc"
            with self.budget.http(kind, cap):
                self.budget.receive(len(payload) if status == "complete" else 1)
            route = RouteEvidence(peer_ip=EDGE, source_ip="10.0.0.2", status="physical_socket_verified")
            transfer = Transfer(host, route, status, tls_verified=True, total_s=FIXTURE["delivery"]["completion_seconds"],
                                bytes_received=len(payload) if status == "complete" else 1,
                                sha256=sha256(payload).hexdigest() if status == "complete" else None)
            return transfer, b"", None

    monkeypatch.setattr(benchmark, "Discovery", MockDiscovery)
    monkeypatch.setattr(benchmark, "Dns", MockDns)
    monkeypatch.setattr(benchmark, "Https", MockHttp)
    ids = (CONTROL.id, OTHER.id)
    experiment = MeasurementPlan(groups or (Group("default", ids),), 1,
                                 selection=Selection(pathways=("ap", "ak")), controls=(CONTROL.id,),
                                 families=(4,), record_types=("A",), max_bytes=max_bytes, order="listed",
                                 max_segment_bytes=case["object_cap_bytes"], pace_s=0, max_requests=max_requests)
    settings = benchmark.Settings("standard", 1, 1, max_bytes, max_requests, 5, 2, case["object_cap_bytes"], None,
                                  0, (4,), 1)
    interface = Interface(25, "WLAN", "Wi-Fi", ("10.0.0.2",), {4: 20})
    environment = Environment([interface], [], False, False)
    return benchmark.run(settings, environment, None, [CONTROL, OTHER], None, experiment=experiment), calls


@pytest.mark.parametrize(("condition", "expected", "ranked"), [
    ("complete", ("byte_equivalent", "byte_equivalent"), True),
    ("partial", ("partially_verified", "byte_equivalent"), False),
    ("different", ("different_bytes", "different_bytes"), False),
    ("init", ("byte_equivalent", "different_bytes"), False),
])
def test_cross_pathway_gate_and_shared_job_accounting(monkeypatch, condition, expected, ranked):
    report, calls = mock_benchmark(monkeypatch, condition)
    [round_] = report["rounds"]
    [admission] = round_["admission"]
    assert len(calls) == admission["required_requests"] == FIXTURE["round_budget"]["unique_jobs"]
    assert admission["required_bytes"] == FIXTURE["round_budget"]["bytes_required"]
    assert len(round_["samples"][0]["profiles"]) == 2
    assert tuple(row["status"] for row in round_["equivalence"]["4"]) == expected
    assert (round_["comparable_families"] == [4]) == ranked
    assert all(bool(row["rank"]) == ranked for row in report["pathway_rankings"]["default"]["4"])
    assert "sig=mock" not in json.dumps(report)
    if ranked:
        assert report["pathway_rankings"]["default"]["4"][0]["real_time_delivery_success_rate"] == 1
        assert report["budget"]["bytes_received"] == 12
        assert round_["samples"][0]["sha256"] == FIXTURE["sha256"]["digest"]
        assert round_["samples"][0]["segments"][0]["download_to_duration"] == FIXTURE["delivery"]["ratio"]


def test_preflight_defers_whole_family_and_keeps_refreshed_dns(monkeypatch):
    report, calls = mock_benchmark(monkeypatch, "complete", max_bytes=3 * MIB)
    [round_] = report["rounds"]
    assert not calls and len(round_["dns"]) == 4 and round_["budget_cut_families"] == [4]
    assert round_["admission"][0]["status"] == "deferred_budget"
    assert round_["comparable_families"] == []
    assert report["budget"]["bytes_received"] == 0


def test_preflight_checks_requests_as_well_as_body_bytes(monkeypatch):
    report, calls = mock_benchmark(monkeypatch, "complete", max_requests=8)
    [row] = report["rounds"][0]["admission"]
    assert not calls and row["status"] == "deferred_budget"
    assert row["required_requests"] == 4 and row["available_requests"] == 3


def test_interrupted_request_retains_partial_sample_and_excludes_round(monkeypatch):
    report, calls = mock_benchmark(monkeypatch, "interrupted")
    [round_] = report["rounds"]
    assert len(calls) == 1 and report["interrupted"]
    assert round_["samples"][0]["bytes_received"] == 1
    assert round_["admission"][0]["status"] == "interrupted"
    assert not round_["comparable_families"]


def test_control_transfers_and_rankings_stay_in_each_group(monkeypatch):
    groups = (Group("west", (CONTROL.id,)), Group("east", (CONTROL.id, OTHER.id)))
    report, calls = mock_benchmark(monkeypatch, "complete", groups=groups)
    assert len(calls) == 8 and report["rankings"] == {}
    assert len(report["group_rankings"]["west"]["4"]) == 1
    assert len(report["group_rankings"]["east"]["4"]) == 2


def test_steering_waits_each_ttl_resolves_relative_uri_and_strips_secrets():
    document = {"VERSION": 1, "TTL": 3, "PATHWAY-PRIORITY": ["ap", "ak"],
                "RELOAD-URI": "https://steer.example/initial?secret=mock"}
    tag = SimpleNamespace(pathway_id="ap", uri="data:application/json;base64," +
                          base64.b64encode(json.dumps(document).encode()).decode())
    elapsed, calls = [0], []

    class FakeHttp:
        budget = Budget(1000, 10)

        def request(self, url, kind, cap, **kwargs):
            calls.append((url, elapsed[0], kwargs["timeout_s"]))
            new = document | {"TTL": 4, "PATHWAY-PRIORITY": ["ak", "ap"], "RELOAD-URI": "next?secret=mock2"}
            return Transfer("steer.example", status="complete", tls_verified=True), json.dumps(new).encode(), None

    result = observe(tag, BASE, FakeHttp(), SteeringOptions(2, 5, 7, "ap", 1000),
                     clock=lambda: elapsed[0], wait=lambda n: elapsed.__setitem__(0, elapsed[0] + n))
    assert [when for _, when, _ in calls] == [3, 7]
    assert all(timeout == 5 for _, _, timeout in calls)
    assert urlsplit(calls[1][0]).path == "/next"
    assert parse_qs(urlsplit(calls[0][0]).query) == {
        "secret": ["mock"], "_HLS_pathway": ["ap"], "_HLS_throughput": ["1000"]}
    assert result["observations"][1]["pathway_priority"] == ["ak", "ap"]
    assert result["stop_reason"] == "reload_limit" and "secret" not in json.dumps(result)
    blocked = observe(tag, BASE, FakeHttp(), SteeringOptions(1, max_wait_s=2),
                      clock=lambda: 0, wait=lambda _: pytest.fail("Wait bound must be checked"))
    assert blocked["stop_reason"] == "wait_limit"


def test_network_attribution_keeps_provider_separate_and_handles_conflict():
    route = RouteEvidence(peer_ip="200.25.8.144", status="physical_socket_verified")
    transfer = Transfer(HOST, route, tls_verified=True, headers={"via": "HTTP/1.1 example.ec.edge.apple (acdn/1)"})
    sample = transfer.record() | {"profiles": [CONTROL.id]}
    edgeuno = {"status": "complete", "network_prefix": "200.25.8.0/24", "origin_asn": 7195,
               "origin_asns": [7195], "network_operator": "EdgeUno"}
    result = identify(sample, [], edgeuno)
    assert result["network_operator"] == "EdgeUno" and result["cdn_provider"] == "Apple CDN"
    fastly = sample | {"headers": {"via": "HTTP/1.1 example.ec.edge.apple (acdn/1), 1.1 varnish",
                                   "x-served-by": "cache-example"}}
    assert identify(fastly, [])["cdn_provider"] == "Fastly"
    conflict = fastly | {"headers": fastly["headers"] | {"x-cache": "TCP_MISS (AkamaiGHost)"}}
    assert identify(conflict, [])["attribution_confidence"] == "conflicting"


def test_external_cache_sends_only_edge_and_as_number(tmp_path):
    calls = []

    class FakeHttp:
        def request(self, url, kind, cap, **kwargs):
            calls.append(parse_qs(urlsplit(url).query)["resource"][0])
            data = {"prefix": "17.253.116.0/23", "asns": [6185]} if len(calls) == 1 else {"holder": "Apple Inc."}
            return Transfer("stat.ripe.net", status="complete", tls_verified=True), json.dumps({"data": data}).encode(), None

    path = tmp_path / "cache.json"
    lookup = NetworkLookup(FakeHttp(), path, ["8.8.8.8", "10.0.0.2"])
    assert lookup.edge("8.8.8.8")["status"] == "ineligible_address"
    assert lookup.edge("10.0.0.2")["status"] == "ineligible_address"
    assert lookup.edge(EDGE)["network_operator"] == "Apple Inc."
    lookup.save()
    assert NetworkLookup(FakeHttp(), path, []).edge(EDGE)["cached"]
    assert calls == [EDGE, "AS6185"]


@pytest.mark.parametrize(("declared", "expected"), [(3, "complete"), (5, "incomplete")])
def test_real_http_reader_hashes_only_when_fully_received(monkeypatch, declared, expected):
    class FakeSocket:
        def __enter__(self):
            return self

        def __exit__(self, *_):
            pass

        def settimeout(self, _):
            pass

        def version(self):
            return "TLSv1.3"

        def sendall(self, _):
            pass

        def makefile(self, _):
            payload = f"HTTP/1.1 200 OK\r\nContent-Length: {declared}\r\n\r\nabc".encode()
            return io.BufferedReader(io.BytesIO(payload))

    monkeypatch.setattr(http, "connect", lambda *_: FakeSocket())
    budget = Budget(32, 2)
    client = http.Https(budget, 5)
    client.context = SimpleNamespace(wrap_socket=lambda sock, **_: sock)
    transfer, body, _ = client.request(BASE, "segment", 32, interface=object(), peer=EDGE, hash_body=True)
    assert transfer.status == expected and body == b""
    assert transfer.sha256 == (FIXTURE["sha256"]["digest"] if declared == 3 else None)
    assert budget.bytes_received == 3


def test_screen_answer_changes_keep_shared_edges_per_round():
    first = {"number": 1, "group": "default", "dns": [
        {"profile": {"resolver": p.resolver, "transport": p.transport, "address": p.address},
         "name": HOST, "status": "resolved", "record_type": "A", "addresses": [EDGE]} for p in (CONTROL, OTHER)]}
    second = first | {"number": 2, "dns": [first["dns"][0] | {"addresses": ["17.253.117.136"]}]}
    changes = answer_changes([first, second])
    assert changes["shared_nodes"][0]["profiles"] == [CONTROL.id, OTHER.id]
    assert len(changes["address_set_changes"][0]["answer_sets"]) == 2


def test_legacy_and_new_windows_require_matched_identity_and_controls(tmp_path):
    variant = Variant(BASE, "ap", "stable", (1920, 800), "hvc1.1").public_record()
    asset = {"catalogue_id": "public.programme", "preview_id": "public.preview", "variant": variant}
    ranking = [{"profile": CONTROL.id, "rank": 1, "success_rate": 1.0, "real_time_delivery_success_rate": 1.0},
               {"profile": OTHER.id, "rank": 2, "success_rate": 0.5, "real_time_delivery_success_rate": 0.5}]

    def report(schema, sequence, suffix):
        output = tmp_path / f"{suffix}.json"
        content = {"schema_version": schema, "settings": {"mode": "standard", "request_timeout_s": 5,
                   "max_segment_bytes": MIB}, "rounds": [{"asset": asset, "comparable_families": [4],
                   "selected_segments": [{"hostname": HOST, "sequence": sequence, "duration_s": 4.0}]}],
                   "rankings": {"4": ranking}}
        if schema == 1:
            content["rankings"] = {"4": [{"profile": CONTROL.id, "rank": 1, "success_rate": 1.0}]}
        output.write_text(json.dumps(content))
        return output

    files = [report(1, 21, "legacy"), report(2, 21, "release"), report(3, 21, "new"),
             report(3, 22, "different")]
    result = summarise(files)
    assert len(result["windows"]) == 4
    [pair] = result["paired_comparisons"]
    assert pair["common_controls"] == [CONTROL.id]
    assert pair["deltas"][1]["on_time_rate_relative_to_controls"] == [-0.5, -0.5]


def test_android_platform_dns_ranks_stay_in_their_own_windows(tmp_path):
    dynamic = "current-network-dns"
    asset = {"catalogue_id": "public.programme", "preview_id": "public.preview",
             "variant": Variant(BASE, "ap", "stable", (1920, 800), "hvc1.1").public_record()}
    settings = {"mode": "standard", "request_timeout_s": 5, "max_segment_bytes": MIB}
    rounds = [{"asset": asset, "comparable_families": [4], "selected_segments": [
        {"hostname": HOST, "sequence": 21, "duration_s": 4.0}]}]
    platform_rank = {"profile": dynamic, "rank": 1, "success_rate": 1.0,
                     "real_time_delivery_success_rate": 0.8, "provisional": True}
    catalogue_rank = {"profile": CONTROL.id, "rank": 2, "success_rate": 0.7,
                      "real_time_delivery_success_rate": 0.6, "provisional": False}

    def report(name, rankings, controls, mode="standard"):
        path = tmp_path / f"{name}.json"
        content = {"schema_version": 3, "platform": "android", "settings": settings | {"mode": mode},
                   "rounds": rounds, "group_rankings": {"default": {"4": rankings}},
                   "measurement_plan": {"controls": controls}}
        path.write_text(json.dumps(content), encoding="utf-8")
        return path

    left = report("left", [platform_rank, catalogue_rank], [CONTROL.id, dynamic])
    right = report("right", [platform_rank, catalogue_rank], [CONTROL.id, dynamic])
    dynamic_only = report("dynamic", [platform_rank], [dynamic])
    quick = report("quick", [{"profile": dynamic, "rank": 3}], [], mode="quick")
    output = tmp_path / "summary.json"
    assert main(["summarise", *map(str, (left, right, dynamic_only, quick)), "--json", str(output)]) == 0
    result = json.loads(output.read_text(encoding="utf-8"))
    left_window, right_window, dynamic_window, quick_window = result["windows"]
    assert left_window["rankings"] == right_window["rankings"] == [
        {"profile": dynamic, "rank": 1, "provisional": True, "control": False,
         "comparable_rounds": 1, "on_time_rate": 0.8, "http_success_rate": 1.0},
        {"profile": CONTROL.id, "rank": 2, "provisional": False, "control": True,
         "comparable_rounds": 1, "on_time_rate": 0.6, "http_success_rate": 0.7},
    ]
    assert dynamic_window["rankings"] == left_window["rankings"][:1]
    assert quick_window["rankings"] == [
        {"profile": dynamic, "rank": 3, "provisional": None, "control": False,
         "comparable_rounds": 1, "on_time_rate": None, "http_success_rate": None},
    ]
    [pair] = result["paired_comparisons"]
    assert pair["common_controls"] == [CONTROL.id]
    assert pair["deltas"] == [{"profile": CONTROL.id, "on_time_rate_relative_to_controls": [0.0, 0.0]}]


def test_schema_one_plan_rejects_the_android_platform_dns_identity(tmp_path):
    plan = json.loads(json.dumps(FIXTURE["measurement_plan"]))
    plan["groups"][0]["profiles"].append("current-network-dns")
    path = tmp_path / "plan.json"
    path.write_text(json.dumps(plan), encoding="utf-8")
    with pytest.raises(PrestoError, match="Use distinct resolver profiles"):
        MeasurementPlan.read(path)


def test_ordinary_android_report_preserves_ranks_without_assigning_default_controls(tmp_path):
    asset = {"catalogue_id": "public.programme", "preview_id": "public.preview",
             "variant": Variant(BASE, "ap", "stable", (1920, 800), "hvc1.1").public_record()}
    round_ = {"asset": asset, "comparable_families": [4],
              "selected_segments": [{"hostname": HOST, "sequence": 21, "duration_s": 4.0}]}
    settings = {"mode": "standard", "max_segment_bytes": 128 * MIB, "request_timeout_s": 15}
    ranks = [{"profile": "current-network-dns", "rank": 1, "success_rate": 1.0, "provisional": True},
             {"profile": CONTROL.id, "rank": 2, "success_rate": 1.0, "real_time_delivery_success_rate": 0.5}]
    ordinary = settings | {"execution_policy": "ordinary", "max_bytes": None, "max_requests": None,
                           "run_timeout_s": None}
    base = {"schema_version": 3, "platform": "android", "rounds": [round_], "rankings": {"4": ranks}}
    reports = [
        base | {"settings": ordinary, "budget": {"max_bytes": None, "max_requests": None}},
        base | {"settings": settings},  # Historical schema 3 report.
        base | {"settings": settings | {"request_timeout_s": None}},
    ]
    paths = []
    for idx, report in enumerate(reports):
        path = tmp_path / f"window-{idx}.json"
        path.write_text(json.dumps(report), encoding="utf-8")
        paths.append(path)
    result = summarise(paths)
    window, historical, incomplete = result["windows"]
    assert window["identity"] == historical["identity"] == incomplete["identity"]
    assert window["transport_limits"] == historical["transport_limits"]
    assert incomplete["transport_limits"] is None
    assert [(row["profile"], row["rank"], row["on_time_rate"], row["control"]) for row in window["rankings"]] == [
        ("current-network-dns", 1, None, False), (CONTROL.id, 2, 0.5, False),
    ]
    assert historical["rankings"][1]["control"]
    assert result["paired_comparisons"] == []
